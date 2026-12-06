package io.github.nitsuya.aa.display.aap

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Bundle
import android.util.Log
import android.view.Surface
import java.nio.ByteBuffer

/**
 * Surface → H.264 / H.265 / VP9 / AV1 编码器。
 *
 * 输入面由本进程 GL 消费者写入；虚拟屏由当前特权后端创建（Root: system_server；
 * Shizuku: UserService，统一经 `CoreApi.onCreateAapDisplay`），所以这里不需要
 * MediaProjection，也不需要再抓一次屏。
 *
 * 输出按 AAP 视频通道的约定：每帧 10 字节头部由 [net.prototux.aare.aap.channels.VideoChannel.sendFrame]
 * 自己写，调用方只要保证给的 ByteArray 在 offset 之前留出 10 字节即可。
 */
class AapVideoEncoder(
    private val width: Int,
    private val height: Int,
    private val fps: Int,
    private val bitrate: Int,
    private val mime: String = MediaFormat.MIMETYPE_VIDEO_AVC,
    /** H.264 编码模式：false = Baseline + Level 3.1 优先，true = High（失败自动回退）。 */
    private val qualityProfile: Boolean = false,
    /** I 帧间隔（秒）。 */
    private val iframeSeconds: Int = 1,
    /** 请求低延迟/实时编码参数；不支持时 configure 失败会回退下一组。 */
    private val lowLatency: Boolean = false,
    private val onCodecConfig: (ByteArray) -> Unit,
    private val onFrame: (buf: ByteArray, offset: Int, length: Int, ptsUs: Long, key: Boolean) -> Unit,
    /** 编码器非主动失效时回调（息屏/系统回收等）；主动 stop() 不会触发。 */
    private val onFailure: (() -> Unit)? = null,
) {

    private companion object {
        const val TAG = AapConsts.TAG
        const val TIMEOUT_US = 10_000L
        const val HEADROOM = 10
    }

    private var codec: MediaCodec? = null
    private var thread: Thread? = null

    /** 编码器仍可产帧；drain 线程异常退出或 stop() 后为 false。 */
    @Volatile
    private var alive = false

    /** 主动停止中：此时 drain 线程的异常不应触发上层重建。 */
    @Volatile
    private var stopping = false

    /** 诊断计数：每秒打一条，用来判断 SF 挂死时编码器是否还在出帧。 */
    private val outFrames = java.util.concurrent.atomic.AtomicLong()
    private val outBytes = java.util.concurrent.atomic.AtomicLong()
    @Volatile
    private var lastStatsMs = 0L

    @Volatile
    private var running = false

    /** 编码器输入面：把它交给虚拟屏，虚拟屏画什么车机就看到什么。 */
    lateinit var inputSurface: Surface
        private set

    /** 单次 configure/start 的参数组合；失败后释放 codec 再换下一组。 */
    private data class Attempt(
        val level31: Boolean,
        val cbr: Boolean,
        val highProfile: Boolean = false,
        val lowLatency: Boolean = false,
    )

    /**
     * 优先硬件编码器：createEncoderByType 在部分 ROM 上会落到软编。
     *
     * 传入的尺寸必须来自车机选中的 codec 枚举（均为偶数）。QTI V4L2 硬件编码器
     * 要求宽高都是偶数（msm_vidc: Width or height has to be multiple of 2），
     * 所以奇数排版尺寸必须在 GL 侧缩放到偶数编码面，不能直接交给编码器。
     */
    private fun createEncoder(): MediaCodec {
        val hardware = runCatching {
            MediaCodecList(MediaCodecList.ALL_CODECS).codecInfos.firstOrNull { info ->
                info.isEncoder && info.isHardwareAccelerated &&
                    info.supportedTypes.any { it.equals(mime, ignoreCase = true) }
            }
        }.getOrNull()
        if (hardware != null) {
            runCatching { MediaCodec.createByCodecName(hardware.name) }
                .onSuccess {
                    Log.i(TAG, "使用硬件编码器 ${hardware.name} ($mime)")
                    return it
                }
                .onFailure { Log.w(TAG, "硬件编码器 ${hardware.name} 创建失败，回退默认", it) }
        }
        return MediaCodec.createEncoderByType(mime)
    }

    fun start() {
        val isAvc = mime == MediaFormat.MIMETYPE_VIDEO_AVC
        // H.264 兼容模式优先 Baseline + Level 3.1（车机最保守的口味）；画质模式优先
        // High，失败再回退兼容组合。部分编码器不支持低延迟键，configure 失败即去掉重试。
        val attempts = if (isAvc) {
            buildList {
                if (qualityProfile) {
                    if (lowLatency) add(Attempt(false, true, highProfile = true, lowLatency = true))
                    add(Attempt(false, true, highProfile = true))
                    // High 不可用时退到已知兼容的 Baseline + Level 3.1。
                    add(Attempt(true, true))
                } else {
                    if (lowLatency) add(Attempt(true, true, lowLatency = true))
                    add(Attempt(true, true))
                }
                add(Attempt(false, true))
                add(Attempt(false, false))
            }.distinct()
        } else {
            buildList {
                if (lowLatency) add(Attempt(false, true, lowLatency = true))
                add(Attempt(false, true))
                add(Attempt(false, false))
            }.distinct()
        }
        var lastError: Throwable? = null
        for ((i, attempt) in attempts.withIndex()) {
            val c = runCatching { createEncoder() }.getOrElse {
                // 找不到该编码器：换参数也没用，直接抛给上层回退。
                throw it
            }
            try {
                val format = MediaFormat.createVideoFormat(mime, width, height).apply {
                    setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                    setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
                    setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                    setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, iframeSeconds.coerceIn(1, 10))
                    if (isAvc) {
                        if (attempt.highProfile) {
                            setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileHigh)
                        } else {
                            // Baseline 不插 B 帧，避免部分车机花屏。
                            setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline)
                            if (attempt.level31) {
                                setInteger(MediaFormat.KEY_LEVEL, MediaCodecInfo.CodecProfileLevel.AVCLevel31)
                            }
                        }
                    }
                    if (attempt.lowLatency) {
                        setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
                        setInteger(MediaFormat.KEY_OPERATING_RATE, fps)
                        setInteger(MediaFormat.KEY_CAPTURE_RATE, fps)
                    }
                    if (attempt.cbr) {
                        setInteger(
                            MediaFormat.KEY_BITRATE_MODE,
                            MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR,
                        )
                    }
                    setInteger("ts-schema", 0)
                }
                c.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                inputSurface = c.createInputSurface()
                c.start()
                codec = c
                running = true
                stopping = false
                alive = true
                thread = Thread(::drainLoop, "aap-video-encoder").apply {
                    isDaemon = true
                    start()
                }
                Log.i(
                    TAG,
                    "视频编码器启动 $mime ${width}x$height@$fps bitrate=$bitrate iframe=${iframeSeconds}s " +
                        "(high=${attempt.highProfile}, level31=${attempt.level31}, " +
                        "cbr=${attempt.cbr}, lowLatency=${attempt.lowLatency})",
                )
                return
            } catch (t: Throwable) {
                lastError = t
                // [B1] configure/createInputSurface/start 中途抛异常时必须释放 codec，
                // 否则每次重试泄漏一个 MediaCodec（息屏唤醒自愈反复重试会放大）。
                runCatching { if (::inputSurface.isInitialized) inputSurface.release() }
                runCatching { c.release() }
                Log.w(TAG, "编码器尝试 #${i + 1} 失败（$mime high=${attempt.highProfile} " +
                    "level31=${attempt.level31} lowLatency=${attempt.lowLatency}）：${t.message}")
            }
        }
        throw lastError ?: IllegalStateException("no encoder attempt for $mime")
    }

    /** 已产出的帧数；息屏/唤醒后用来判断编码器是不是停了。 */
    fun framesEmitted(): Long = outFrames.get()

    /** drain 线程仍在运行且未失效。用于区分“静态画面没新帧”和“编码器已死”。 */
    fun isAlive(): Boolean = alive && running

    /** 车机丢帧后会要求关键帧，这里强制下一条编码为 IDR。 */
    fun requestKeyFrame() {
        val c = codec ?: return
        runCatching {
            c.setParameters(android.os.Bundle().apply {
                putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
            })
        }.onFailure { Log.w(TAG, "请求关键帧失败", it) }
    }

    /** 运行中调整码率（自适应码率用）。部分编码器会忽略，不影响画面。 */
    fun setBitrate(bps: Int) {
        val c = codec ?: return
        runCatching {
            c.setParameters(Bundle().apply { putInt(MediaFormat.KEY_BIT_RATE, bps) })
        }.onFailure { Log.w(TAG, "动态码率 ${bps / 1_000_000}Mbps 设置失败", it) }
    }

    fun stop() {
        stopping = true
        alive = false
        running = false
        thread?.join(500)
        thread = null
        val c = codec
        codec = null
        if (c != null) {
            runCatching { c.stop() }
            runCatching { c.release() }
        }
        if (::inputSurface.isInitialized) runCatching { inputSurface.release() }
    }

    private fun drainLoop() {
        val info = MediaCodec.BufferInfo()
        while (running) {
            val c = codec ?: break
            val index = try {
                c.dequeueOutputBuffer(info, TIMEOUT_US)
            } catch (e: IllegalStateException) {
                Log.w(TAG, "编码器已失效", e)
                alive = false
                if (!stopping) {
                    runCatching { onFailure?.invoke() }
                }
                break
            }
            when {
                index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    val out = c.outputFormat
                    val csd = buildList {
                        for (name in listOf("csd-0", "csd-1")) {
                            val buf = out.getByteBuffer(name) ?: continue
                            add(buf.toByteArray())
                        }
                    }
                    if (csd.isNotEmpty()) onCodecConfig(csd.reduce { a, b -> a + b })
                }
                index >= 0 -> {
                    val buffer = c.getOutputBuffer(index)
                    if (buffer != null && info.size > 0) {
                        val data = ByteArray(info.size + HEADROOM)
                        buffer.position(info.offset)
                        buffer.limit(info.offset + info.size)
                        buffer.get(data, HEADROOM, info.size)
                        val key = info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0
                        outFrames.incrementAndGet()
                        outBytes.addAndGet(info.size.toLong())
                        onFrame(data, HEADROOM, info.size, info.presentationTimeUs, key)
                    }
                    runCatching { c.releaseOutputBuffer(index, false) }
                    logStatsMaybe()
                }
                else -> logStatsMaybe()
            }
        }
    }

    /** 每秒一条：编码器还在出帧说明视频管线活着，卡住的那一套是 SF 侧的合成。 */
    private fun logStatsMaybe() {
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - lastStatsMs < 1_000L) return
        lastStatsMs = now
        Log.i(TAG, "enc stats out=${outFrames.get()} bytes=${outBytes.get()}")
    }

    private fun ByteBuffer.toByteArray(): ByteArray {
        position(0)
        val out = ByteArray(remaining())
        get(out)
        return out
    }
}
