package io.github.nitsuya.aa.display.xposed.audio

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Binder
import android.os.Process
import io.github.nitsuya.aa.display.BuildConfig
import io.github.nitsuya.aa.display.xposed.log
import io.github.nitsuya.aa.display.xposed.logDebug
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * system_server 侧 AAP 媒体音频采集。
 *
 * 用 `REMOTE_SUBMIX` 抓手机播放混音（48 kHz stereo s16），写进 drop-to-live 环；
 * App 通过 [pull] 取 PCM，再按 AAP `AudioChannel` 发给车机。不需要 Shizuku，也不需要
 * App 的 RECORD_AUDIO。
 *
 * 当前只支持 MEDIA。GUIDANCE / SYSTEM 的独立通道后续再加；导航 TTS 多数走
 * USAGE_MEDIA，会随 MEDIA 混音一起被采集。
 */
object SystemAudioCapture {
    private const val TAG = "AADisplay_AapAudioCap"

    /** AADisplay app process — the only legitimate consumer of this tap. */
    private const val APP_PACKAGE = "io.github.nitsuya.aa.display"

    /** A dead reader is rearmed at most this often while the session still wants audio. */
    private const val REARM_MIN_GAP_MS = 8_000L
    private const val IDLE_READ_SLEEP_MS = 5L
    /** No app pull for this long means the consumer is gone: release the tap. */
    private const val PULL_TIMEOUT_MS = 60_000L
    private const val WATCHDOG_PERIOD_MS = 10_000L
    /** 常规运行不刷 logcat/Xposed；真错误仍然记录。 */
    private val verbose = BuildConfig.DEBUG

    private val opLock = Any()
    private val desired = AtomicBoolean(false)
    private val armed = AtomicBoolean(false)
    private val lastArmAttemptMs = AtomicLong(0L)

    private val mediaRing = PcmRing(
        AudioTapFormats.MEDIA_RING_BYTES,
        AudioTapFormats.MEDIA_HIGH_WATERMARK_BYTES,
        AudioTapFormats.MEDIA_LOW_WATERMARK_BYTES,
    )

    private var appContext: Context? = null
    /**
     * 可选的 AudioRecord attribution Context。
     *
     * system_server 里保持 null（Root 基线行为）；Shizuku UserService 以 shell uid 运行时
     * 由调用方传入 com.android.shell 的 Context，满足 AudioFlinger 的归属校验。
     * 共享实现不感知 Shizuku 类型，避免原路径依赖 Shizuku 代码。
     */
    private var audioAttributionContext: Context? = null
    private var appUid: Int = -1
    private var mediaRecord: AudioRecord? = null
    private var readerRunning = AtomicBoolean(false)
    @Volatile
    private var readerThread: Thread? = null
    @Volatile
    private var mediaMode: String = "none"
    private val writtenBytes = AtomicLong(0L)
    private val pulledBytes = AtomicLong(0L)
    private val readFaults = AtomicLong(0L)
    private val lastPullMs = AtomicLong(0L)
    @Volatile
    private var watchdogStarted = false

    private fun logi(message: String, t: Throwable? = null) {
        if (verbose || t != null) log(TAG, message, t)
    }

    private fun logd(message: String) {
        if (verbose) logDebug(TAG, message)
    }

    fun install(context: Context, attributionContext: Context? = null) {
        synchronized(opLock) {
            if (appContext != null) return
            val ctx = context.applicationContext ?: context
            appContext = ctx
            audioAttributionContext = attributionContext
            appUid = runCatching {
                ctx.packageManager.getPackageUid(APP_PACKAGE, 0)
            }.getOrDefault(-1)
            startWatchdogLocked()
            logd("installed (appUid=$appUid)")
        }
    }

    /** Release the tap if the app stops pulling (process death / silent session leak). */
    private fun startWatchdogLocked() {
        if (watchdogStarted) return
        watchdogStarted = true
        val t = Thread(
            {
                while (true) {
                    try {
                        Thread.sleep(WATCHDOG_PERIOD_MS)
                    } catch (_: InterruptedException) {
                        return@Thread
                    }
                    if (!desired.get() || !armed.get()) continue
                    val last = lastPullMs.get()
                    if (last != 0L && System.currentTimeMillis() - last < PULL_TIMEOUT_MS) continue
                    synchronized(opLock) {
                        if (desired.get() && armed.get()) {
                            logi("pull timeout — releasing capture tap")
                            val identity = Binder.clearCallingIdentity()
                            try {
                                desired.set(false)
                                disableLocked()
                            } finally {
                                Binder.restoreCallingIdentity(identity)
                            }
                        }
                    }
                }
            },
            "aad-aap-audio-watchdog",
        ).apply {
            isDaemon = true
            uncaughtExceptionHandler = Thread.UncaughtExceptionHandler { _, e ->
                logi("audio watchdog uncaught — swallowed to spare system_server", e)
            }
        }
        t.start()
    }

    /**
     * Start/stop the capture tap. Always called through the AIDL bridge from the app;
     * the capture itself runs as system_server so AudioRecord gets CAPTURE_AUDIO_OUTPUT.
     */
    fun setEnabled(enabled: Boolean) {
        if (!isAllowedCaller()) {
            logi("setEnabled($enabled) refused: caller uid=${Binder.getCallingUid()}")
            return
        }
        synchronized(opLock) {
            desired.set(enabled)
            if (enabled == armed.get()) {
                if (enabled) logd("setEnabled(true) ignored — already armed ($mediaMode)")
                return
            }
            val identity = Binder.clearCallingIdentity()
            try {
                if (enabled) enableLocked() else disableLocked()
            } finally {
                Binder.restoreCallingIdentity(identity)
            }
        }
    }

    /** Whether the system-side tap is currently recording. */
    fun isArmed(): Boolean = armed.get()

    /**
     * Pull up to [maxBytes] of 48 kHz stereo s16 PCM. Empty means no fresh audio yet.
     * Called from the app's puller thread; the ring itself is thread-safe.
     */
    fun pull(maxBytes: Int): ByteArray {
        if (!isAllowedCaller()) return ByteArray(0)
        lastPullMs.set(System.currentTimeMillis())
        if (!armed.get() && desired.get()) maybeRearm()
        val out = mediaRing.pull(maxBytes)
        if (out.isNotEmpty()) pulledBytes.addAndGet(out.size.toLong())
        return out
    }

    private fun maybeRearm() {
        val now = System.currentTimeMillis()
        val last = lastArmAttemptMs.get()
        if (last != 0L && now - last < REARM_MIN_GAP_MS) return
        synchronized(opLock) {
            if (!desired.get() || armed.get()) return
            lastArmAttemptMs.set(now)
            val identity = Binder.clearCallingIdentity()
            try {
                logi("rearm capture (desired, not armed)")
                enableLocked()
            } finally {
                Binder.restoreCallingIdentity(identity)
            }
        }
    }

    private fun isAllowedCaller(): Boolean {
        val uid = Binder.getCallingUid()
        return uid == Process.SYSTEM_UID || (appUid > 0 && uid == appUid)
    }

    @SuppressLint("MissingPermission")
    private fun enableLocked() {
        if (armed.get()) return
        lastArmAttemptMs.set(System.currentTimeMillis())
        mediaRing.clear()
        try {
            val rec = openRemoteSubmixRecord()
            if (rec == null) {
                logi("REMOTE_SUBMIX open failed — no audio")
                return
            }
            mediaRecord = rec
            mediaMode = "remote-submix"
            armed.set(true)
            readerRunning.set(true)
            lastPullMs.set(System.currentTimeMillis())
            writtenBytes.set(0L)
            pulledBytes.set(0L)
            readFaults.set(0L)
            startReaderLocked(rec)
            log(
                TAG,
                "armed media=remote-submix rate=${AudioTapFormats.MEDIA_SAMPLE_RATE} " +
                    "ch=${AudioTapFormats.MEDIA_CHANNELS} readBytes=${AudioTapFormats.MEDIA_READ_BYTES}",
            )
        } catch (t: Throwable) {
            logi("enable failed — staying idle", t)
            releaseRecordLocked()
            armed.set(false)
        }
    }

    private fun disableLocked() {
        readerRunning.set(false)
        readerThread?.interrupt()
        readerThread = null
        releaseRecordLocked()
        mediaRing.clear()
        armed.set(false)
        mediaMode = "none"
        lastArmAttemptMs.set(0L)
        log(
            TAG,
            "disarmed: written=${writtenBytes.get() / 1024}KB pulled=${pulledBytes.get() / 1024}KB " +
                "drop=${mediaRing.dropped / 1024}KB faults=${readFaults.get()}",
        )
    }

    private fun releaseRecordLocked() {
        val rec = mediaRecord
        mediaRecord = null
        runCatching { rec?.stop() }.onFailure { logd("AudioRecord.stop failed: ${it.message}") }
        runCatching { rec?.release() }.onFailure { logd("AudioRecord.release failed: ${it.message}") }
    }

    @SuppressLint("MissingPermission")
    private fun openRemoteSubmixRecord(): AudioRecord? {
        val minBuf = AudioRecord.getMinBufferSize(
            AudioTapFormats.MEDIA_SAMPLE_RATE,
            AudioTapFormats.MEDIA_CHANNEL_MASK,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        if (minBuf <= 0) {
            logi("getMinBufferSize failed: $minBuf")
            return null
        }
        val bufferBytes = maxOf(minBuf * 2, AudioTapFormats.MEDIA_READ_BYTES * 4)
        val fmt = AudioFormat.Builder()
            .setSampleRate(AudioTapFormats.MEDIA_SAMPLE_RATE)
            .setChannelMask(AudioTapFormats.MEDIA_CHANNEL_MASK)
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .build()
        val builder = AudioRecord.Builder()
            .setAudioSource(MediaRecorder.AudioSource.REMOTE_SUBMIX)
            .setAudioFormat(fmt)
            .setBufferSizeInBytes(bufferBytes)
        // 调用方给出的归属 Context（Shizuku UserService 用 com.android.shell）。
        // AudioFlinger 会校验 attributionSource 的包名必须属于调用 uid，否则 -20。
        // system_server 路径不传，保持 Root 基线行为完全不变。
        audioAttributionContext?.let { ctx ->
            runCatching {
                builder.javaClass
                    .getMethod("setContext", Context::class.java)
                    .invoke(builder, ctx)
            }.onFailure {
                logi("AudioRecord.Builder.setContext(attribution) failed", it)
            }
        }
        val rec = builder.build()
        if (rec.state != AudioRecord.STATE_INITIALIZED) {
            logi("AudioRecord not initialized state=${rec.state}")
            runCatching { rec.release() }
            return null
        }
        rec.startRecording()
        if (rec.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
            logi("AudioRecord startRecording failed state=${rec.recordingState}")
            runCatching { rec.release() }
            return null
        }
        return rec
    }

    private fun startReaderLocked(record: AudioRecord) {
        val t = Thread(
            {
                Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
                val buf = ByteArray(AudioTapFormats.MEDIA_READ_BYTES)
                while (readerRunning.get() && !Thread.currentThread().isInterrupted) {
                    val n = try {
                        record.read(buf, 0, buf.size)
                    } catch (e: Throwable) {
                        readFaults.incrementAndGet()
                        logi("media AudioRecord.read failed", e)
                        break
                    }
                    if (n > 0) {
                        // s16 stereo = 4-byte frame; a partial frame shifts every later sample.
                        val aligned = n - (n % 4)
                        if (aligned > 0) {
                            mediaRing.write(buf, 0, aligned)
                            writtenBytes.addAndGet(aligned.toLong())
                        }
                    } else {
                        readFaults.incrementAndGet()
                        try {
                            Thread.sleep(IDLE_READ_SLEEP_MS)
                        } catch (_: InterruptedException) {
                            break
                        }
                    }
                }
                logd("reader stopped written=${writtenBytes.get() / 1024}KB")
            },
            "aad-aap-audio-reader",
        ).apply {
            uncaughtExceptionHandler = Thread.UncaughtExceptionHandler { _, e ->
                logi("audio reader uncaught — swallowed to spare system_server", e)
            }
        }
        readerThread = t
        t.start()
    }
}
