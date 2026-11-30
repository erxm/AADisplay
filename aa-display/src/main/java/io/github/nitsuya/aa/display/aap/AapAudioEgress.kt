package io.github.nitsuya.aa.display.aap

import android.os.Handler
import android.os.Looper
import android.os.Process
import android.util.Log
import io.github.nitsuya.aa.display.BuildConfig
import aap_protobuf.service.control.message.AudioFocusStateTypeOuterClass.AudioFocusStateType
import aap_protobuf.service.media.shared.message.AudioConfigurationOuterClass.AudioConfiguration
import aap_protobuf.service.media.shared.message.MediaCodecTypeOuterClass.MediaCodecType
import aap_protobuf.service.media.sink.message.AudioStreamTypeOuterClass.AudioStreamType
import io.github.nitsuya.aa.display.CoreApi
import io.github.nitsuya.aa.display.media.pcm.AudioPullRing
import io.github.nitsuya.aa.display.xposed.audio.AudioTapFormats
import net.prototux.aare.aap.channels.AudioChannel
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlin.math.pow

/**
 * AAP 媒体音频出口（第一阶段只做 MEDIA）。
 *
 * system_server 用 REMOTE_SUBMIX 采集手机播放混音，App 通过 [CoreApi.pullAapAudio]
 * 拉进本地 [AudioPullRing]；这里按 20 ms 一包把原始 s16 PCM 发给车机的
 * [AudioChannel]。GUIDANCE / SYSTEM 独立通道、麦克风上行和手机静音后续再做。
 */
class AapAudioEgress {

    private val tag = AapConsts.TAG
    private val running = AtomicBoolean(false)
    private val mediaFocused = AtomicBoolean(false)
    private val pumping = AtomicBoolean(false)

    @Volatile
    private var channel: AudioChannel? = null
    @Volatile
    private var worker: Thread? = null

    // 音频可调项：会话启动前由 AapEgress 从 SharedPreferences 读入并 configure()。
    @Volatile
    private var enabled = true
    @Volatile
    private var packetIntervalMs = DEFAULT_PACKET_MS
    @Volatile
    private var gainMultiplier = 1f
    @Volatile
    private var focusGate = true

    private val main = Handler(Looper.getMainLooper())

    /** 常规运行不刷 logcat；排查时用 debug 包。 */
    private fun logi(msg: String) {
        if (BuildConfig.DEBUG) Log.i(tag, msg)
    }
    private val fallbackStart = Runnable {
        if (running.get() && !pumping.get()) {
            logi("AapAudio focus timeout — starting MEDIA anyway")
            startPump()
        }
    }

    /**
     * 本地 drop-to-live 环：容量 600 ms，超过 100 ms 裁到 20 ms。
     * 系统侧环更紧（60 ms），这里主要吸收 Binder 抖动。
     */
    private val pcm = AudioPullRing(
        label = "aap-media",
        capacityBytes = AudioTapFormats.MEDIA_BYTES_PER_MS * 600,
        highWatermarkBytes = AudioTapFormats.MEDIA_BYTES_PER_MS * 100,
        lowWatermarkBytes = AudioTapFormats.MEDIA_BYTES_PER_MS * 20,
        pull = { maxBytes -> CoreApi.pullAapAudio(maxBytes) },
    )

    fun attach(audioChannel: AudioChannel) {
        if (audioChannel.streamType != AudioStreamType.AUDIO_STREAM_MEDIA) {
            logi("AapAudio ignore ${audioChannel.streamType} (phase 1: MEDIA only)")
            return
        }
        if (audioChannel.codecType != MediaCodecType.MEDIA_CODEC_AUDIO_PCM) {
            Log.w(tag, "AapAudio skip MEDIA codec=${audioChannel.codecType} (PCM only)")
            return
        }
        val cfg = audioChannel.config
        if (cfg != null && !matches(cfg)) {
            Log.w(
                tag,
                "AapAudio skip MEDIA cfg=${cfg.samplingRate}/${cfg.numberOfChannels}/${cfg.numberOfBits} " +
                    "(need ${AudioTapFormats.MEDIA_SAMPLE_RATE}/${AudioTapFormats.MEDIA_CHANNELS}/16)",
            )
            return
        }
        channel = audioChannel
        logi("AapAudio MEDIA bound ready=${audioChannel.ready} cfg=${cfg?.let(::describe)}")
        main.post { maybeStart() }
    }

    fun onChannelReady(audioChannel: AudioChannel, config: AudioConfiguration) {
        if (!matches(config)) {
            Log.w(
                tag,
                "AapAudio MEDIA ready with unexpected cfg=${config.samplingRate}/" +
                    "${config.numberOfChannels}/${config.numberOfBits}",
            )
            return
        }
        channel = audioChannel
        logi("AapAudio MEDIA ready cfg=${describe(config)}")
        main.post {
            maybeStart()
            if (running.get() && !pumping.get()) main.postDelayed(fallbackStart, FOCUS_FALLBACK_MS)
        }
    }

    fun onAudioFocus(state: AudioFocusStateType) {
        // Called on the AAP reader thread: never block it on ring flush / socket writes.
        main.post { handleFocus(state) }
    }

    private fun handleFocus(state: AudioFocusStateType) {
        when (state) {
            AudioFocusStateType.AUDIO_FOCUS_STATE_GAIN,
            AudioFocusStateType.AUDIO_FOCUS_STATE_GAIN_MEDIA_ONLY,
            AudioFocusStateType.AUDIO_FOCUS_STATE_GAIN_TRANSIENT,
            AudioFocusStateType.AUDIO_FOCUS_STATE_LOSS_TRANSIENT_CAN_DUCK,
            -> {
                mediaFocused.set(true)
                logi("AapAudio focus=$state mediaGain=true")
                if (running.get()) startPump()
            }
            else -> {
                mediaFocused.set(false)
                logi("AapAudio focus=$state mediaGain=false")
                // 关掉焦点门控时车机不回 focus 也继续发（个别后装盒子）。
                if (focusGate) stopPump()
            }
        }
    }

    fun onUnderflow(audioChannel: AudioChannel) {
        Log.w(
            tag,
            "AapAudio MEDIA HU UNDERFLOW n=${audioChannel.underflows} " +
                "dropped=${audioChannel.droppedChunks} started=${audioChannel.started}",
        )
    }

    /**
     * 会话启动前下发音频选项。采样率/声道/位深由车机协商固定（48 kHz/2ch/16bit），
     * 这里只调包长、手机侧增益和焦点策略。
     */
    fun configure(enabled: Boolean, packetMs: Int, gainDb: Int, focusGate: Boolean) {
        this.enabled = enabled
        packetIntervalMs = packetMs.takeIf { it == 10 || it == 20 || it == 40 } ?: DEFAULT_PACKET_MS
        gainMultiplier = if (gainDb == 0) 1f else 10.0.pow(gainDb / 20.0).toFloat()
        this.focusGate = focusGate
        logi(
            "AapAudio config enabled=$enabled packetMs=$packetIntervalMs " +
                "gainDb=$gainDb focusGate=$focusGate",
        )
    }

    fun start() {
        if (!enabled) {
            logi("AapAudio disabled by config")
            return
        }
        if (!running.compareAndSet(false, true)) return
        runCatching { CoreApi.setAapAudioEnabled(true) }
            .onFailure { Log.w(tag, "setAapAudioEnabled(true) failed", it) }
        pcm.start()
        logi("AapAudio started (waiting for MEDIA + focus)")
        main.post {
            maybeStart()
            if (!pumping.get()) main.postDelayed(fallbackStart, FOCUS_FALLBACK_MS)
        }
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        main.removeCallbacks(fallbackStart)
        stopPump()
        pcm.stop()
        channel = null
        mediaFocused.set(false)
        runCatching { CoreApi.setAapAudioEnabled(false) }
            .onFailure { Log.w(tag, "setAapAudioEnabled(false) failed", it) }
        logi("AapAudio stopped")
    }

    private fun maybeStart() {
        if (running.get() && (!focusGate || mediaFocused.get())) startPump()
    }

    private fun startPump() {
        val ch = channel ?: return
        if (!running.get()) return
        if (!ch.ready) {
            logi("AapAudio MEDIA wait channel ready")
            return
        }
        if (!pumping.compareAndSet(false, true)) return
        main.removeCallbacks(fallbackStart)
        pcm.start()
        worker = thread(name = "aap-audio-media", isDaemon = true) {
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
            // Ring flush waits for the puller; startPlayback writes the session queue.
            // Both belong on the audio thread, never on the AAP reader/main thread.
            pcm.flushUpstream()
            val started = runCatching { ch.startPlayback() }
                .onFailure { Log.w(tag, "MEDIA startPlayback failed", it) }
                .isSuccess
            if (!started || !ch.started) {
                pumping.set(false)
                Log.w(tag, "MEDIA startPlayback no-op (started=${ch.started})")
                return@thread
            }
            logi("AapAudio MEDIA pump started packetMs=$packetIntervalMs gain=$gainMultiplier")
            pump(ch)
        }
    }

    private fun stopPump() {
        if (!pumping.compareAndSet(true, false)) return
        worker?.interrupt()
        worker = null
        runCatching { channel?.stopPlayback() }
        logi("AapAudio MEDIA pump stopped")
    }

    private fun pump(ch: AudioChannel) {
        val packetMs = packetIntervalMs
        val bytesPerPacket = AudioTapFormats.MEDIA_BYTES_PER_MS * packetMs
        val scratch = ByteArray(bytesPerPacket)
        var packets = 0L
        var pulled = 0L
        var silentPackets = 0L
        var nextAt = System.nanoTime()
        var lastShortLogMs = 0L
        try {
            while (running.get() && pumping.get() && !Thread.currentThread().isInterrupted) {
                val now = System.nanoTime()
                val sleepNs = nextAt - now
                if (sleepNs > 0L) {
                    Thread.sleep(sleepNs / 1_000_000L, (sleepNs % 1_000_000L).toInt())
                }
                val n = runCatching { pcm.readInto(scratch, packetMs.toLong()) }
                    .getOrElse {
                        Log.w(tag, "AapAudio pull failed", it)
                        0
                    }
                if (n < bytesPerPacket) {
                    // Reused scratch: zero the tail so a short read is padded with silence,
                    // not with the previous packet's samples.
                    java.util.Arrays.fill(scratch, n.coerceAtLeast(0), bytesPerPacket, 0.toByte())
                    if (n == 0) silentPackets++
                    if (System.currentTimeMillis() - lastShortLogMs > 2_000L) {
                        lastShortLogMs = System.currentTimeMillis()
                        Log.i(
                            tag,
                            "AapAudio short read=$n/$bytesPerPacket avail=${pcm.availableBytes}B " +
                                "ringDrop=${pcm.droppedBytes}B silent=$silentPackets " +
                                "underflow=${ch.underflows} dropped=${ch.droppedChunks}",
                        )
                    }
                } else {
                    pulled += n.toLong()
                }
                applyGain(scratch, bytesPerPacket)
                // sendPcm writes the 10-byte AAP header into the headroom; with offset 10
                // the vendor channel queues this array directly, so every packet needs its
                // own buffer (no reuse of the scratch array).
                val packet = ByteArray(10 + bytesPerPacket)
                System.arraycopy(scratch, 0, packet, 10, bytesPerPacket)
                ch.sendPcm(packet, 10, bytesPerPacket, System.nanoTime() / 1_000L)
                packets++
                if (packets == 1L || packets % 500L == 0L) {
                    Log.i(
                        tag,
                        "AapAudio MEDIA pkt=$packets pulled=${pulled / 1024}KB " +
                            "avail=${pcm.availableBytes}B ringDrop=${pcm.droppedBytes}B " +
                            "slowPulls=${pcm.slowPulls} maxPullMs=${pcm.maxPullMs}ms " +
                            "underflow=${ch.underflows} dropped=${ch.droppedChunks}",
                    )
                }
                nextAt += packetMs * 1_000_000L
            }
        } catch (_: InterruptedException) {
            // stop
        } catch (t: Throwable) {
            if (pumping.get()) Log.w(tag, "AapAudio MEDIA pump ended", t)
        } finally {
            pumping.set(false)
            logi("AapAudio MEDIA pump done packets=$packets pulled=${pulled / 1024}KB")
        }
    }

    /**
     * s16 little-endian PCM 软件增益。负 dB 直接缩放，正 dB 有削顶保护；
     * 增益 = 1 时整段跳过，正常路径零开销。
     */
    private fun applyGain(buf: ByteArray, len: Int) {
        val gain = gainMultiplier
        if (gain == 1f) return
        var i = 0
        while (i + 1 < len) {
            var sample = ((buf[i + 1].toInt() and 0xFF) shl 8) or (buf[i].toInt() and 0xFF)
            if (sample and 0x8000 != 0) sample -= 0x10000
            var scaled = Math.round(sample * gain)
            if (scaled > 32767) scaled = 32767
            if (scaled < -32768) scaled = -32768
            buf[i] = (scaled and 0xFF).toByte()
            buf[i + 1] = ((scaled shr 8) and 0xFF).toByte()
            i += 2
        }
    }

    private fun matches(c: AudioConfiguration): Boolean =
        c.samplingRate == AudioTapFormats.MEDIA_SAMPLE_RATE &&
            c.numberOfChannels == AudioTapFormats.MEDIA_CHANNELS &&
            c.numberOfBits == 16

    private fun describe(c: AudioConfiguration): String =
        "${c.samplingRate}Hz/${c.numberOfChannels}ch/${c.numberOfBits}bit"

    private companion object {
        const val DEFAULT_PACKET_MS = 20
        const val FOCUS_FALLBACK_MS = 2_000L
    }
}
