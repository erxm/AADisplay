package io.github.nitsuya.aa.display.aap

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.MediaCodecList
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import android.view.Display
import android.view.InputDevice
import android.view.MotionEvent
import android.view.MotionEvent.PointerCoords
import android.view.MotionEvent.PointerProperties
import aap_protobuf.service.control.message.AudioFocusNotificationOuterClass.AudioFocusNotification
import aap_protobuf.service.control.message.AudioFocusRequestTypeOuterClass.AudioFocusRequestType
import aap_protobuf.service.control.message.ServiceDiscoveryResponseOuterClass.ServiceDiscoveryResponse
import aap_protobuf.service.inputsource.message.InputReportOuterClass.InputReport
import aap_protobuf.service.media.shared.message.AudioConfigurationOuterClass.AudioConfiguration
import aap_protobuf.service.media.sink.message.AudioStreamTypeOuterClass.AudioStreamType
import aap_protobuf.service.inputsource.message.KeyEventOuterClass.KeyEvent as AapKeyEvent
import aap_protobuf.service.inputsource.message.PointerActionOuterClass.PointerAction
import aap_protobuf.service.inputsource.message.RelativeEventOuterClass.RelativeEvent
import aap_protobuf.service.inputsource.message.TouchEventOuterClass.TouchEvent
import aap_protobuf.service.media.shared.message.MediaCodecTypeOuterClass.MediaCodecType
import aap_protobuf.service.media.sink.message.VideoCodecResolutionTypeOuterClass.VideoCodecResolutionType
import aap_protobuf.service.media.sink.message.VideoConfigurationOuterClass.VideoConfiguration
import aap_protobuf.service.media.sink.message.VideoFrameRateTypeOuterClass.VideoFrameRateType
import io.github.nitsuya.aa.display.CoreApi
import io.github.nitsuya.aa.display.util.AADisplayConfig
import io.github.nitsuya.aa.display.util.RouteAuditLog
import io.github.nitsuya.aa.display.util.SharedPreferencesAccess
import io.github.nitsuya.aa.display.xposed.IVirtualDisplayCreatedListener
import net.prototux.aare.aap.AapLog
import net.prototux.aare.aap.AapSession
import net.prototux.aare.aap.PhoneDescription
import net.prototux.aare.aap.ServiceChannel
import net.prototux.aare.aap.SessionOptions
import net.prototux.aare.aap.Transport
import net.prototux.aare.aap.channels.AudioChannel
import net.prototux.aare.aap.channels.InputChannel
import net.prototux.aare.aap.channels.VideoChannel

/**
 * AAP 出口的编排层：一条连接 = 一个 [AapSession]。
 *
 * 内容生产者仍然是本模块原有的那套：system_server 里建虚拟屏（[CoreApi.onCreateAapDisplay]），
 * App 只提供 GL 消费者的 surface，再画进编码器，于是“虚拟屏画的内容”变成 H.264 帧，
 * 由 AARE 的 [VideoChannel] 说给车机。这样 AAP 只替换出口，不替换内容来源。
 */
object AapEgress {

    private const val TAG = AapConsts.TAG

    private const val ADAPTIVE_INTERVAL_MS = 2_000L
    private const val WATCHDOG_INTERVAL_MS = 3_000L
    /** 3s × 4 = 12s 无新帧才判定停滞。 */
    private const val WATCHDOG_STALL_TICKS = 4
    private const val RECOVERY_COOLDOWN_MS = 30_000L

    private val log = object : AapLog {
        override fun i(msg: String) {
            Log.i(TAG, msg)
        }

        override fun w(msg: String, t: Throwable?) {
            Log.w(TAG, msg, t)
        }

        override fun e(msg: String, t: Throwable?) {
            Log.e(TAG, msg, t)
        }
    }

    @Volatile
    private var session: AapSession? = null

    @Volatile
    private var videoChannel: VideoChannel? = null

    @Volatile
    private var audioChannel: AudioChannel? = null

    /** AAP 媒体音频出口；会话 running 后启动，结束/停止时释放。 */
    private val audioEgress = AapAudioEgress()

    @Volatile
    private var encoder: AapVideoEncoder? = null

    /** AAP 视频先落进本进程 GL 消费者，再画进编码器。 */
    private var glConsumer: AapGlVideoConsumer? = null

    @Volatile
    private var transport: Transport? = null

    /** 用于强拉亮屏/注册屏幕广播的模块 App context。 */
    @Volatile
    private var appContext: Context? = null

    /** 会话结束通知：由 AapEgressService 用来做断线重连（含退避）。 */
    @Volatile
    var onSessionClosed: ((reason: String) -> Unit)? = null

    /** 会话就绪通知：用来把重连退避清零。 */
    @Volatile
    var onSessionRunning: (() -> Unit)? = null

    @Volatile
    private var downTimeMs = 0L

    /** 当前视频尺寸，滚轮注入要用它算屏幕中心。 */
    @Volatile
    private var videoWidth = AapConsts.FALLBACK_WIDTH

    @Volatile
    private var videoHeight = AapConsts.FALLBACK_HEIGHT

    // ---- 视频首帧可观测性（只记录，不改变重连/重建逻辑） ----
    @Volatile
    private var videoFocusProjected = false

    @Volatile
    private var encoderStartedAtMs = 0L

    @Volatile
    private var codecConfigSentAtMs = 0L

    @Volatile
    private var firstEncodedFrameAtMs = 0L

    private var firstFrameCheckStage = 0

    /** 本次视频管线的码率上限（自适应从该值往下调）。 */
    @Volatile
    private var bitrateCap = 0

    /** 是否启用基于 AARE 拥塞统计的码率自适应（仅码率=auto 时）。 */
    @Volatile
    private var adaptiveEnabled = false

    private var adaptiveCurrentBitrate = 0
    private var adaptiveLastDrops = 0L
    private var adaptiveStableTicks = 0

    /** 视频停滞看门狗：帧数连续多轮不变且最近有用户输入时才重建，避免误判静态画面。 */
    private var watchdogLastFrames = -1L
    private var watchdogStallTicks = 0
    @Volatile
    private var lastRecoveryAtMs = 0L
    @Volatile
    private var recoveryInFlight = false

    /** 最近一次车机输入（触摸/按键/旋钮）。 */
    @Volatile
    private var lastInputAtMs = 0L

    val isRunning: Boolean get() = session != null

    /** 当前连接方式（tcp/usb/localabstract），用于主界面状态展示；未连接时为 null。 */
    val transportName: String? get() = transport?.name

    /** 上一次成功的视频配置：息屏唤醒后要用它原样重建视频管线。 */
    @Volatile
    private var lastVideoConfig: VideoConfiguration? = null

    private var screenReceiver: BroadcastReceiver? = null
    /** 入睡（SCREEN_OFF）时刻的编码器累计帧数；-1=未记录或无编码器。 */
    @Volatile private var framesAtSleep: Long = -1
    /** 投屏期间保持亮屏的 WakeLock（SCREEN_BRIGHT）。 */
    private var keepAwakeLock: PowerManager.WakeLock? = null

    /**
     * 息屏时 SF 不再给虚拟屏出 buffer，硬件编码器会停在最后一帧；部分机型唤醒后也不会自己恢复。
     * 这里在 SCREEN_ON 后检查编码器帧计数，一段时间没动就重建整条视频管线。
     */
    private fun registerScreenReceiver(ctx: Context) {
        if (screenReceiver != null) return
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                when (intent?.action) {
                    Intent.ACTION_SCREEN_ON -> checkVideoAfterWake()
                    Intent.ACTION_SCREEN_OFF -> {
                        // 记录入睡时刻的帧数：>0 说明管线息屏前就在出帧，
                        // 唤醒后 4s 没动才算真停滞；=0 说明管线还没出过帧
                        // （HUD 启动需要 ~2.3s），此时严禁提前重建。
                        framesAtSleep = encoder?.framesEmitted() ?: -1
                    }
                }
            }
        }
        runCatching { ctx.registerReceiver(receiver, IntentFilter().apply { addAction(Intent.ACTION_SCREEN_ON); addAction(Intent.ACTION_SCREEN_OFF) }) }
            .onFailure { Log.w(TAG, "register screen receiver failed", it) }
        screenReceiver = receiver
    }

    private fun unregisterScreenReceiver() {
        val ctx = appContext ?: return
        screenReceiver?.let { runCatching { ctx.unregisterReceiver(it) } }
        screenReceiver = null
    }

    // ------------------------------------------------------------ 保持亮屏

    /**
     * 投屏期间持 SCREEN_BRIGHT_WAKE_LOCK（与原版模块 interactiveMonitor 非 MIUI 分支同款）：
     * 手机不因超时息屏 → keyguard 不触发 → AAP 虚拟屏不会被 keyguard sleep token 睡掉。
     *
     * 背景（2026-11-21）：锁屏后车机画面变成锁屏时钟。已试过 `setShouldShowWithInsecureKeyguard(true)`
     * （display 11 上一次生效、display 2/12 上不生效，疑似 HyperOS 对非 trusted 屏不看这个标记）
     * 和 flags 加 CAN_SHOW_WITH_INSECURE_KEYGUARD（DisplayDeviceInfo 里存活但 WMS 不认），
     * 均不可靠；唯一稳定的路径就是不进 keyguard。按电源键显式锁屏仍会锁：Root 后端
     * 未开启 ScreenOffReplaceLockScreen 时如此，Shizuku 后端也无法拦截电源键。
     */
    private fun keepScreenAwake() {
        if (keepAwakeLock?.isHeld == true) return
        val ctx = appContext ?: return
        runCatching {
            // 默认策略与 Root 基线相同：SCREEN_BRIGHT|ACQUIRE_CAUSES_WAKEUP。
            // Shizuku 后端会替换成自己的策略（App 进程不持亮屏锁）。
            val lock = AapProjectionPower.acquire(ctx)
            keepAwakeLock = lock
            if (lock != null) {
                Log.i(TAG, "投屏期间保持亮屏")
            } else {
                Log.i(TAG, "投屏期间不持 App 亮屏锁（后端策略）")
            }
        }.onFailure { Log.w(TAG, "保持亮屏失败", it) }
    }

    private fun releaseScreenAwake() {
        runCatching {
            keepAwakeLock?.takeIf { it.isHeld }?.release()
            keepAwakeLock = null
        }
    }

    private fun checkVideoAfterWake() {
        if (session == null) return
        val enc = encoder ?: return
        // 编码器已经死了（息屏被系统回收/MediaCodec 失效）：帧数可能刚好 +1，
        // 不能再用“4s 后帧数是否有变化”判断，直接重建。
        if (!enc.isAlive()) {
            tryRecoverVideo("唤醒后编码器已失效")
            return
        }
        val before = enc.framesEmitted()
        // 2026-11-21 实测教训：HUD 首帧要 ~2.3s，1.2s 的检查窗会把"刚要出帧"的
        // 管线当成停滞拆掉（display 10→11→12 反复重建都是这个误判造成的）。
        // 用 4s 窗 + 入睡帧数佐证，只有"入睡时已在出帧、唤醒后 4s 一帧没动"才重建。
        mainHandler.postDelayed({
            if (session == null || encoder !== enc) return@postDelayed
            if (!enc.isAlive()) {
                tryRecoverVideo("唤醒后编码器已失效（检查时）")
                return@postDelayed
            }
            val after = enc.framesEmitted()
            if (after == before) {
                // 锁屏（keyguard 生效）时虚拟屏必然被 keyguard sleep token 睡掉，
                // 这时重建只是换一个 displayId 继续睡（2026-11-21 实测 10→11→12 打转）。
                val km = appContext?.getSystemService(Context.KEYGUARD_SERVICE) as? android.app.KeyguardManager
                if (km?.isKeyguardLocked == true) {
                    Log.i(TAG, "唤醒后无新帧（frames=$before），但 keyguard 已锁屏——预期行为，不重建")
                    return@postDelayed
                }
                if (framesAtSleep in 1..after) {
                    tryRecoverVideo(
                        "唤醒后视频停滞（frames=$before，入睡时=$framesAtSleep）",
                    )
                } else {
                    Log.i(TAG, "唤醒后暂无新帧（frames=$before，入睡时=$framesAtSleep）——管线未热身，不重建")
                }
            } else {
                Log.i(TAG, "唤醒后视频正常（frames=$before->$after）")
            }
        }, 4000L)
    }

    // ------------------------------------------------------------ 自适应码率

    private val adaptiveTick = object : Runnable {
        override fun run() {
            val enc = encoder
            val channel = videoChannel
            if (!adaptiveEnabled || enc == null || channel == null || session == null) return
            val drops = channel.congestionDrops
            val pending = channel.pendingFrames
            val ack = channel.ackLatencyMs
            val congested = drops > adaptiveLastDrops || pending >= 4 || ack > 250
            if (congested) {
                val next = (adaptiveCurrentBitrate * 0.85).toInt().coerceAtLeast(1_000_000)
                if (next < adaptiveCurrentBitrate) {
                    adaptiveCurrentBitrate = next
                    enc.setBitrate(next)
                    enc.requestKeyFrame()
                    Log.w(
                        TAG,
                        "自适应码率下调至 ${next / 1_000_000.0}Mbps（drops=$drops pending=$pending ack=${ack}ms）",
                    )
                }
                adaptiveStableTicks = 0
            } else if (adaptiveCurrentBitrate < bitrateCap) {
                adaptiveStableTicks++
                if (adaptiveStableTicks >= 5) {
                    val next = (adaptiveCurrentBitrate * 1.10).toInt().coerceAtMost(bitrateCap)
                    if (next > adaptiveCurrentBitrate) {
                        adaptiveCurrentBitrate = next
                        enc.setBitrate(next)
                        Log.i(
                            TAG,
                            "自适应码率恢复到 ${next / 1_000_000.0}Mbps（上限 ${bitrateCap / 1_000_000.0}）",
                        )
                    }
                    adaptiveStableTicks = 0
                }
            }
            adaptiveLastDrops = drops
            if (session != null && encoder != null) mainHandler.postDelayed(this, ADAPTIVE_INTERVAL_MS)
        }
    }

    private fun startAdaptiveBitrate() {
        mainHandler.removeCallbacks(adaptiveTick)
        if (!adaptiveEnabled) return
        adaptiveCurrentBitrate = bitrateCap
        adaptiveLastDrops = videoChannel?.congestionDrops ?: 0L
        adaptiveStableTicks = 0
        Log.i(TAG, "自适应码率启用：起始=上限=${bitrateCap / 1_000_000.0}Mbps")
        mainHandler.postDelayed(adaptiveTick, ADAPTIVE_INTERVAL_MS)
    }

    private fun stopAdaptiveBitrate() {
        mainHandler.removeCallbacks(adaptiveTick)
    }

    // ------------------------------------------------------------ 视频停滞看门狗

    /**
     * 静态画面本来就不会出帧，直接按“N 秒无新帧”重建会误伤。这里要求同时满足：
     * 最近 8 秒有车机输入（用户正在操作但画面不动），或 AARE 发送队列有积压（帧产出了但发不出去）。
     */
    private val watchdogTick = object : Runnable {
        override fun run() {
            val enc = encoder ?: return
            if (session == null) return
            // 编码器线程已经退出：不管有没有车机输入/发送积压，都立即重建。
            if (!enc.isAlive()) {
                mainHandler.postDelayed(this, WATCHDOG_INTERVAL_MS)
                tryRecoverVideo("看门狗：编码器已失效（frames=${enc.framesEmitted()}）")
                return
            }
            val ctx = appContext ?: return
            val pm = ctx.getSystemService(Context.POWER_SERVICE) as? PowerManager
            val km = ctx.getSystemService(Context.KEYGUARD_SERVICE) as? android.app.KeyguardManager
            if (pm?.isInteractive != true || km?.isKeyguardLocked == true) {
                watchdogLastFrames = -1
                watchdogStallTicks = 0
                mainHandler.postDelayed(this, WATCHDOG_INTERVAL_MS)
                return
            }
            val frames = enc.framesEmitted()
            if (watchdogLastFrames < 0) {
                watchdogLastFrames = frames
                watchdogStallTicks = 0
            } else if (frames == watchdogLastFrames) {
                watchdogStallTicks++
                val inputRecent = SystemClock.elapsedRealtime() - lastInputAtMs < 8_000L
                val pending = videoChannel?.pendingFrames ?: 0
                if (watchdogStallTicks >= WATCHDOG_STALL_TICKS &&
                    watchdogLastFrames > 0 && (inputRecent || pending > 0)
                ) {
                    tryRecoverVideo(
                        "看门狗：${watchdogStallTicks * (WATCHDOG_INTERVAL_MS / 1000)}s 无新帧" +
                            "（frames=$frames pending=$pending inputRecent=$inputRecent）",
                    )
                }
            } else {
                watchdogLastFrames = frames
                watchdogStallTicks = 0
            }
            if (session != null && encoder != null) mainHandler.postDelayed(this, WATCHDOG_INTERVAL_MS)
        }
    }

    private fun startStallWatchdog() {
        mainHandler.removeCallbacks(watchdogTick)
        watchdogLastFrames = -1
        watchdogStallTicks = 0
        mainHandler.postDelayed(watchdogTick, 4_000L)
    }

    private fun stopStallWatchdog() {
        mainHandler.removeCallbacks(watchdogTick)
        watchdogLastFrames = -1
        watchdogStallTicks = 0
    }

    /**
     * 首帧/视频焦点可观测性：只在 10s、30s 各记录一次，不触发重建。
     *
     * 用来区分“编码器没出帧”和“编码器出了帧但车机没拿到/没给视频焦点”。
     * 上一次首次连接黑屏时，App 侧 AapEgress 日志已轮转，只剩 route-audit；
     * 这个检查会写进 route-audit，下次可直接判断。
     */
    private val firstFrameCheck = object : Runnable {
        override fun run() {
            val enc = encoder ?: return
            if (session == null) return
            firstFrameCheckStage++
            val elapsed = if (encoderStartedAtMs > 0) {
                SystemClock.elapsedRealtime() - encoderStartedAtMs
            } else {
                -1L
            }
            val frames = enc.framesEmitted()
            val line = buildString {
                append("video first-frame check #$firstFrameCheckStage: ")
                append("elapsedMs=$elapsed frames=$frames focus=$videoFocusProjected ")
                append("codecConfig=${codecConfigSentAtMs > 0} ")
                append("firstEncoded=${firstEncodedFrameAtMs > 0}")
                if (encoderStartedAtMs > 0 && firstEncodedFrameAtMs > 0) {
                    append(" firstFrameAfterMs=${firstEncodedFrameAtMs - encoderStartedAtMs}")
                }
            }
            Log.i(TAG, line)
            RouteAuditLog.log(line)
            when {
                frames == 0L -> RouteAuditLog.log(
                    "WARN video: encoder produced 0 frames at check #$firstFrameCheckStage"
                )
                !videoFocusProjected -> RouteAuditLog.log(
                    "WARN video: $frames frames encoded but car video focus not projected " +
                        "at check #$firstFrameCheckStage"
                )
                !firstEncodedFrameAtMs.let { it > 0 } -> RouteAuditLog.log(
                    "WARN video: car focus projected but no encoded frame at check #$firstFrameCheckStage"
                )
            }
            if (firstFrameCheckStage < 2 && session != null && encoder != null) {
                mainHandler.postDelayed(this, 20_000L)
            }
        }
    }

    private fun startFirstFrameCheck() {
        mainHandler.removeCallbacks(firstFrameCheck)
        firstFrameCheckStage = 0
        mainHandler.postDelayed(firstFrameCheck, 10_000L)
    }

    private fun stopFirstFrameCheck() {
        mainHandler.removeCallbacks(firstFrameCheck)
        firstFrameCheckStage = 0
    }

    private fun tryRecoverVideo(reason: String) {
        val config = lastVideoConfig ?: return
        if (session == null || recoveryInFlight) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastRecoveryAtMs < RECOVERY_COOLDOWN_MS) {
            Log.i(TAG, "$reason；距离上次重建不足 ${RECOVERY_COOLDOWN_MS / 1000}s，跳过")
            return
        }
        lastRecoveryAtMs = now
        recoveryInFlight = true
        Log.w(TAG, "$reason，重建视频管线（保留悬浮窗）")
        Thread({
            runCatching { startVideo(config, keepPhoneWindows = true) }
                .onFailure { Log.e(TAG, "视频重建失败", it) }
            recoveryInFlight = false
        }, "aap-stall-recover").start()
    }

    // ------------------------------------------------------------ 延迟销毁
    // 车机拔线/断连之后不要立刻拆窗口和虚拟屏：用户可能只是想重插一下，
    // 立刻拆会导致“投屏整个消失 + 应用被甩回主屏”。这里按 DelayDestroyTime
    // 倒计时，期间能重连就取消，到点才真正销毁。

    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    private var destroyScheduled = false

    /** 读 DelayDestroyTime（0 = 立刻销毁）。 */
    private fun destroyDelaySeconds(): Int {
        val ctx = appContext ?: return 0
        return runCatching {
            val prefs = ctx.getSharedPreferences(
                io.github.nitsuya.aa.display.util.AADisplayConfig.ConfigName,
                Context.MODE_PRIVATE,
            )
            io.github.nitsuya.aa.display.util.AADisplayConfig.DelayDestroyTime.get(prefs)
        }.getOrDefault(0)
    }

    /** 延迟销毁任务：重连时取消。悬浮窗本身由 system_server 的 DisplayWindow 管理。 */
    private val teardownRunnable = Runnable { teardownNow("倒计时结束") }

    private fun scheduleTeardown(reason: String) {
        val delay = destroyDelaySeconds()
        if (delay <= 0) {
            teardownNow(reason)
            return
        }
        Log.i(TAG, "$reason：${delay}s 后销毁投屏管线（重连可取消）")
        destroyScheduled = true
        mainHandler.removeCallbacks(teardownRunnable)
        mainHandler.postDelayed(teardownRunnable, delay * 1000L)
    }

    private fun cancelPendingTeardown() {
        if (!destroyScheduled) return
        destroyScheduled = false
        mainHandler.removeCallbacks(teardownRunnable)
        Log.i(TAG, "重连成功，取消延迟销毁")
    }

    private fun teardownNow(reason: String) {
        mainHandler.removeCallbacks(teardownRunnable)
        destroyScheduled = false
        // 守卫：延迟销毁到点时新会话可能已经起来；会话活着就不拆管线。
        if (session != null) {
            Log.w(TAG, "销毁请求被忽略：AAP 会话仍在运行（$reason）")
            return
        }
        Log.i(TAG, "销毁投屏资源：$reason")
        teardownVideo()
        lastVideoConfig = null
        unregisterScreenReceiver()
    }


    @Synchronized
    fun start(context: Context, transport: Transport, echoHeadUnitVersion: Boolean = false) {
        if (session != null) {
            Log.i(TAG, "已有连接，忽略重复启动")
            return
        }
        // 上一轮可能还在延迟销毁倒计时里：重连就取消，别把刚起来的会话拆了。
        cancelPendingTeardown()
        // 新会话重新发现音频通道；旧出口若还在（异常路径）先关掉。
        runCatching { audioEgress.stop() }
        audioChannel = null
        val identity = AapIdentity.loadOrCreate(context)
        // 车机会直接拒签过期证书（auth -3）：到期前两周提醒，别在车上才发现。
        if (AapIdentity.expiringSoon(context)) {
            Log.w(TAG, "AAP 证书两周内到期——请在密钥管理里更新（在线下载或重抽），否则车机会拒签")
        }
        val phone = PhoneDescription(
            deviceName = AapInstance.deviceName(context),
            label = "Android",
            instanceId = AapInstance.id(context),
        )
        val callbacks = object : AapSession.Callbacks {
            override fun onServiceDiscovery(
                session: AapSession,
                response: ServiceDiscoveryResponse,
            ): List<ServiceChannel> = buildChannels(response)

            override fun onRunning(session: AapSession) {
                Log.i(TAG, "AAP 会话就绪：${session.headUnitVersion}")
                // 音频先起采集，再向车机要 focus；部分车机不回 focus，AapAudioEgress
                // 会在 2s 后兜底开泵，避免完全没声。选项在建会话时读一次。
                // buildChannels 已按配置/车机 codec 决定是否创建音频通道；没有通道时
                // 不要再要音频焦点，否则车机会静音手机却收不到任何 PCM。
                val audioOn = audioEnabled() && audioChannel != null
                audioEgress.configure(
                    enabled = audioOn,
                    packetMs = audioPacketMs(),
                    gainDb = audioGainDb(),
                    focusGate = audioFocusGate(),
                )
                if (audioOn) audioEgress.start()
                // 关掉媒体音频时不要再向车机要 focus，否则车机静音手机却收不到 PCM。
                if (audioOn) {
                    runCatching {
                        session.requestAudioFocus(AudioFocusRequestType.AUDIO_FOCUS_GAIN)
                    }.onFailure { Log.w(TAG, "requestAudioFocus failed", it) }
                }
                runCatching { onSessionRunning?.invoke() }
            }

            override fun onAudioFocus(session: AapSession, notification: AudioFocusNotification) {
                audioEgress.onAudioFocus(notification.focusState)
            }

            override fun onClosed(session: AapSession, reason: String, error: Throwable?) {
                // [A3] onClosed 与 start()/stop() 可能并发（读者线程死亡 vs 用户重连）。
                // 用同一把锁判定：只有“死掉的正是当前会话”才走拆管线流程；老会话迟到的
                // 死亡回调只关它自己的 transport（闭包捕获 start() 的入参），绝不碰当前会话
                // 的状态——否则重连瞬间老回调会把新 transport 关掉，新会话立刻死于 write failed。
                val isCurrent = synchronized(this@AapEgress) {
                    if (this@AapEgress.session === session) {
                        this@AapEgress.session = null
                        true
                    } else {
                        false
                    }
                }
                runCatching { transport.close() }
                if (!isCurrent) return
                Log.i(TAG, "AAP 会话结束：$reason", error)
                // 先把音频采集关掉，再拆视频管线：断开后没人消费虚拟屏画面，
                // 会堵死 SurfaceFlinger 合成。悬浮球/镜像窗留着走下面的延迟销毁倒计时。
                runCatching { audioEgress.stop() }
                runCatching { stopStreamingVideo() }
                scheduleTeardown("AAP 会话结束")
                // [A3] 只清掉仍属于自己的 transport，别误清新会话刚设置的。
                if (this@AapEgress.transport === transport) this@AapEgress.transport = null
                runCatching { onSessionClosed?.invoke(reason) }
            }
        }

        this.transport = transport
        val appCtx = context.applicationContext
        this.appContext = appCtx
        registerScreenReceiver(appCtx)
        // Adapter handshake: answer the AAP version request with the head unit's own version,
        // as the official phone does for aftermarket wireless boxes (AARE #252).
        val s = AapSession(
            transport, identity, phone, callbacks, log,
            SessionOptions(echoHeadUnitVersion = echoHeadUnitVersion),
        )
        session = s
        s.start()
        Log.i(TAG, "AAP 会话开始于 ${transport.name}")
    }

    @Synchronized
    fun stop() {
        val s = session
        session = null
        runCatching { audioEgress.stop() }
        runCatching { s?.stop() }
        // 显式停止（服务销毁/用户关闭）不等倒计时：立刻拆干净。
        // 会话已经断开、只剩延迟销毁倒计时时，s 为 null 也必须走这一步，
        // 否则服务销毁后倒计时/屏幕接收器还会留着。
        teardownNow("stop()")
        transport?.close()
        transport = null
    }

    /** 车机当前会话通告的视频编码（buildChannels 选中后固定）。 */
    @Volatile
    private var videoCodecType: MediaCodecType = MediaCodecType.MEDIA_CODEC_VIDEO_H264_BP

    /**
     * 非 H.264 编码器启动失败后置位：下一次重连强制 H.264，避免反复重建会话。
     * 用户在界面重新发起连接时由 [resetCodecFallback] 清掉。
     */
    @Volatile
    private var forceH264Fallback = false

    fun resetCodecFallback() {
        forceH264Fallback = false
    }

    /** 用户配置的编码器偏好；车机没宣告或手机无编码器时回退 H.264。 */
    private fun preferredVideoCodec(): String {
        if (forceH264Fallback) return "h264"
        return runCatching {
            AADisplayConfig.AapVideoCodec.get(
                appContext?.let { SharedPreferencesAccess.openForHooks(it, AADisplayConfig.ConfigName) },
            )
        }.getOrNull()?.takeIf { it.isNotBlank() } ?: "h264"
    }

    /** 用户配置的最大分辨率（像素数）；auto/空 = 跟随车机首选。 */
    private fun maxResolutionPixels(): Int? {
        val value = runCatching {
            AADisplayConfig.AapMaxResolution.get(
                appContext?.let { SharedPreferencesAccess.openForHooks(it, AADisplayConfig.ConfigName) },
            )
        }.getOrNull()?.trim()?.lowercase() ?: return null
        val parts = value.split("x")
        if (parts.size != 2) return null
        val w = parts[0].toIntOrNull() ?: return null
        val h = parts[1].toIntOrNull() ?: return null
        return if (w > 0 && h > 0) w * h else null
    }

    /**
     * 「投屏显示 → 虚拟屏 DPI」对 AAP 路线同样生效：
     * >50 时覆盖车机下发的 density，0/留空则跟随车机。
     */
    private fun virtualDisplayDpiOverride(): Int? = runCatching {
        AADisplayConfig.VirtualDisplayDpi.get(
            appContext?.let { SharedPreferencesAccess.openForHooks(it, AADisplayConfig.ConfigName) },
        )
    }.getOrNull()?.takeIf { it > 50 }

    private fun configPrefs(): android.content.SharedPreferences? =
        appContext?.let { SharedPreferencesAccess.openForHooks(it, AADisplayConfig.ConfigName) }

    /** AAP 媒体音频开关；默认开。 */
    private fun audioEnabled(): Boolean = runCatching {
        AADisplayConfig.AapAudioEnabled.get(configPrefs())
    }.getOrDefault(true)

    /** 音频包长：10 / 20 / 40 ms，非法值回默认 20。 */
    private fun audioPacketMs(): Int = runCatching {
        AADisplayConfig.AapAudioPacketMs.get(configPrefs())
            ?.toIntOrNull()
            ?.takeIf { it == 10 || it == 20 || it == 40 }
    }.getOrNull() ?: 20

    /** 软件增益（dB），限制在 [-18, 12] 防止误填。 */
    private fun audioGainDb(): Int = runCatching {
        AADisplayConfig.AapAudioGainDb.get(configPrefs())?.toIntOrNull()?.coerceIn(-18, 12)
    }.getOrNull() ?: 0

    /** 是否等车机下发音频焦点（默认等）。 */
    private fun audioFocusGate(): Boolean = runCatching {
        AADisplayConfig.AapAudioFocusGate.get(configPrefs())
    }.getOrDefault(true)

    /** 用户帧率偏好（30/60）；auto 或非法值返回 null。 */
    private fun fpsPreference(): Int? = runCatching {
        AADisplayConfig.AapVideoFps.get(configPrefs())?.toIntOrNull()?.takeIf { it == 30 || it == 60 }
    }.getOrNull()

    /**
     * 自定义 AAP **排版/虚拟屏**尺寸。宽高都填了且范围合理才生效；否则跟随车机
     * 内容区（`codec_resolution - width_margin/height_margin`）。
     *
     * 编码尺寸始终取车机**选中**的 `VideoConfiguration.codec_resolution`（随车机；
     * 800x480 / 720p / 1080p / 1440p / 4K 及竖屏），并按 margin 内缩内容区。
     * 自定义尺寸只改排版画布，GL 再缩放到内容区；奇数排版尺寸不会进入编码器。
     */
    private fun customVideoSize(): Pair<Int, Int>? {
        val prefs = configPrefs() ?: return null
        val width = AADisplayConfig.AapVideoWidth.get(prefs)?.toIntOrNull() ?: return null
        val height = AADisplayConfig.AapVideoHeight.get(prefs)?.toIntOrNull() ?: return null
        if (width !in 320..4096 || height !in 240..4096) return null
        return width to height
    }

    /** 用户固定码率（Mbps）；auto/非法值返回 null。 */
    private fun configuredBitrateMbps(): Int? = runCatching {
        AADisplayConfig.AapVideoBitrate.get(configPrefs())?.toIntOrNull()?.takeIf { it > 0 }
    }.getOrNull()

    /** 自动码率按约 0.1bpp 估算，1080p60 封顶 16Mbps。 */
    private fun bitrateFor(width: Int, height: Int, fps: Int): Int {
        configuredBitrateMbps()?.let { return it * 1_000_000 }
        return (width.toLong() * height * fps / 10)
            .coerceIn(1_000_000L, 16_000_000L)
            .toInt()
    }

    private fun iframeSeconds(): Int = runCatching {
        AADisplayConfig.AapIFrameInterval.get(configPrefs())?.toIntOrNull()?.coerceIn(1, 10)
    }.getOrNull() ?: 1

    private fun qualityProfile(): Boolean = runCatching {
        AADisplayConfig.AapVideoProfile.get(configPrefs()) == "quality"
    }.getOrDefault(false)

    private fun lowLatencyEncode(): Boolean = runCatching {
        AADisplayConfig.AapLowLatencyEncode.get(configPrefs())
    }.getOrDefault(false)

    private fun adaptiveBitrateEnabled(): Boolean = runCatching {
        // 固定码率时不做自适应（用户明确指定了上限/值）。
        configuredBitrateMbps() == null && AADisplayConfig.AapAdaptiveBitrate.get(configPrefs())
    }.getOrDefault(false)

    private fun useRealDensity(): Boolean = runCatching {
        AADisplayConfig.AapDensitySource.get(configPrefs()) == "real"
    }.getOrDefault(false)

    private fun hasEncoderFor(type: MediaCodecType): Boolean {
        val mime = mimeFor(type)
        return runCatching {
            MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.any { info ->
                info.isEncoder && info.supportedTypes.any { it.equals(mime, ignoreCase = true) }
            }
        }.getOrDefault(false)
    }

    private fun mimeFor(type: MediaCodecType): String = when (type) {
        MediaCodecType.MEDIA_CODEC_VIDEO_H265 -> "video/hevc"
        MediaCodecType.MEDIA_CODEC_VIDEO_VP9 -> "video/x-vnd.on2.vp9"
        MediaCodecType.MEDIA_CODEC_VIDEO_AV1 -> "video/av01"
        else -> "video/avc"
    }

    /**
     * 从车机通告的服务里挑出视频与输入通道。
     *
     * 车机按编码各宣告一个 media sink；这里按用户偏好选一个，未宣告或本机无编码器时
     * 回退 H.264。只开一个视频通道，避免同一会话里重复 SETUP。
     */
    private fun buildChannels(response: ServiceDiscoveryResponse): List<ServiceChannel> {
        val channels = mutableListOf<ServiceChannel>()
        val videoServices = response.channelsList.filter {
            it.hasMediaSinkService() && it.mediaSinkService.videoConfigsCount > 0
        }
        // 多屏车机会同时宣告主屏和仪表/副屏的 video sink；优先主屏（displayType 0），
        // 没有主屏标记时才退回全部，避免把仪表屏当投屏目标。
        val primary = videoServices.filter { it.mediaSinkService.displayType.number == 0 }
        val sinks = if (primary.isNotEmpty()) primary else videoServices
        if (videoServices.size > 1) {
            Log.i(TAG, "车机视频服务 ${videoServices.size} 个（displayType=" +
                videoServices.joinToString { "${it.mediaSinkService.displayType.number}" } +
                "），使用 ${sinks.size} 个主屏候选")
        }
        if (sinks.isNotEmpty()) {
            // available_type 缺省是 AUDIO_PCM；视频服务没填时按 H.264 处理，
            // 避免把音频 codec 当成视频 SETUP 出去。
            val byCodec = sinks.groupBy { service ->
                val type = service.mediaSinkService.availableType
                if (type == MediaCodecType.MEDIA_CODEC_VIDEO_H264_BP ||
                    type == MediaCodecType.MEDIA_CODEC_VIDEO_H265 ||
                    type == MediaCodecType.MEDIA_CODEC_VIDEO_VP9 ||
                    type == MediaCodecType.MEDIA_CODEC_VIDEO_AV1
                ) {
                    type
                } else {
                    MediaCodecType.MEDIA_CODEC_VIDEO_H264_BP
                }
            }
            val pref = preferredVideoCodec()
            val order = when (pref) {
                "h265" -> listOf(MediaCodecType.MEDIA_CODEC_VIDEO_H265, MediaCodecType.MEDIA_CODEC_VIDEO_H264_BP)
                "vp9" -> listOf(MediaCodecType.MEDIA_CODEC_VIDEO_VP9, MediaCodecType.MEDIA_CODEC_VIDEO_H264_BP)
                "av1" -> listOf(MediaCodecType.MEDIA_CODEC_VIDEO_AV1, MediaCodecType.MEDIA_CODEC_VIDEO_H264_BP)
                "auto" -> listOf(
                    MediaCodecType.MEDIA_CODEC_VIDEO_H264_BP,
                    MediaCodecType.MEDIA_CODEC_VIDEO_H265,
                    MediaCodecType.MEDIA_CODEC_VIDEO_VP9,
                    MediaCodecType.MEDIA_CODEC_VIDEO_AV1,
                )
                else -> listOf(MediaCodecType.MEDIA_CODEC_VIDEO_H264_BP)
            }
            val chosen = order.firstOrNull { byCodec.containsKey(it) && hasEncoderFor(it) }
                ?: byCodec.keys.firstOrNull { hasEncoderFor(it) }
                ?: byCodec.keys.first()
            val service = byCodec.getValue(chosen).first()
            val sink = service.mediaSinkService
            videoCodecType = chosen
            val ch = VideoChannel(service, VideoListener, chosen)
            videoChannel = ch
            channels += ch
            Log.i(
                TAG,
                "车机视频编码：$chosen（偏好=$pref，可用=${byCodec.keys.joinToString()}）" +
                    " 配置=${sink.videoConfigsList.map { describe(it) }}",
            )
            RouteAuditLog.log(
                "video channel selected: codec=$chosen pref=$pref avail=${byCodec.keys.joinToString()}" +
                    " configs=${sink.videoConfigsList.map { describe(it) }}"
            )
        }
        // 当前只开车机的 MEDIA 音频 sink。导航 TTS 多数走 USAGE_MEDIA，
        // 会随 REMOTE_SUBMIX 混音一起过来；GUIDANCE/SYSTEM 独立通道后续再加。
        val audioService = response.channelsList.firstOrNull {
            it.hasMediaSinkService() &&
                it.mediaSinkService.videoConfigsCount == 0 &&
                it.mediaSinkService.audioType == AudioStreamType.AUDIO_STREAM_MEDIA
        }
        if (audioService != null) {
            val sink = audioService.mediaSinkService
            // 车机在这个 sink 上宣告的 codec（available_type）。当前实现只会发 PCM，
            // 宣告 AAC 的车机（例如 2.4 GHz 热点下的 Open Headunit）会拒绝 PCM SETUP
            // 并断开整个会话；这种 sink 直接不开，保证视频先能出。
            val codec = sink.availableType
            when {
                !audioEnabled() ->
                    Log.i(TAG, "媒体音频已关闭，跳过音频通道（codec=$codec）")
                codec != MediaCodecType.MEDIA_CODEC_AUDIO_PCM ->
                    Log.w(TAG, "车机 MEDIA 音频 codec=$codec，不是 PCM；跳过音频通道，只投屏")
                else -> {
                    val audio = AudioChannel(audioService, AudioListener, codec = codec)
                    audioChannel = audio
                    audioEgress.attach(audio)
                    channels += audio
                    Log.i(
                        TAG,
                        "车机音频：MEDIA sink id=${audioService.id} codec=$codec " +
                            "configs=${sink.audioConfigsList.map { describe(it) }}",
                    )
                }
            }
        } else {
            Log.i(TAG, "车机未宣告 MEDIA 音频 sink；本次只投屏")
        }
        for (service in response.channelsList) {
            if (!service.hasInputSourceService()) continue
            channels += InputChannel(service, InputListener)
        }
        if (channels.isEmpty()) Log.w(TAG, "车机没有提供视频/音频/输入服务")
        return channels
    }

    private fun describe(config: VideoConfiguration): String =
        "${resolution(config).first}x${resolution(config).second}@${fpsOf(config)} dpi=${config.density}"

    private fun describe(config: AudioConfiguration): String =
        "${config.samplingRate}Hz/${config.numberOfChannels}ch/${config.numberOfBits}bit"

    private object AudioListener : AudioChannel.Listener {
        override fun onAudioReady(channel: AudioChannel, config: AudioConfiguration) {
            audioEgress.onChannelReady(channel, config)
        }

        override fun onUnderflow(channel: AudioChannel) {
            audioEgress.onUnderflow(channel)
        }
    }

    private object VideoListener : VideoChannel.Listener {
        override fun chooseConfiguration(configs: List<VideoConfiguration>, preferred: List<Int>): Int {
            val maxPixels = AapEgress.maxResolutionPixels()
            val fpsPref = AapEgress.fpsPreference()
            fun area(index: Int): Int = AapEgress.resolution(configs[index]).let { (w, h) -> w * h }
            val all = configs.indices.toList()
            val capped = if (maxPixels == null) all else all.filter { area(it) <= maxPixels }
            // 上限比车机所有配置都小时，选最小可用；不能回落到车机首选（可能是 4K）。
            val resolutionPool = capped.ifEmpty {
                all.minByOrNull { area(it) }?.let { listOf(it) } ?: all
            }
            val fpsPool = if (fpsPref != null) resolutionPool.filter { fpsOf(configs[it]) == fpsPref } else emptyList()
            // 帧率偏好只在分辨率上限内做 best-effort；没有匹配时回到分辨率池。
            val pool = fpsPool.ifEmpty { resolutionPool }
            val pick = preferred.firstOrNull { it in pool }
                ?: pool.maxByOrNull { area(it) }
                ?: pool.first()
            val note = buildString {
                append("最大分辨率=")
                append(maxPixels?.let { "${it / 1_000_000.0}MP" } ?: "车机首选")
                append("，帧率偏好=")
                append(fpsPref?.let { "${it}fps" } ?: "auto")
                if (maxPixels != null && capped.isEmpty()) append("，无配置满足上限→最小可用")
            }
            Log.i(TAG, "选择视频配置 #$pick ${AapEgress.describe(configs[pick])}（$note）")
            return pick
        }

        override fun onVideoStart(index: Int, config: VideoConfiguration) {
            Log.i(TAG, "车机选择视频配置 #$index: ${describe(config)}")
            RouteAuditLog.log("video start #$index: ${describe(config)}")
            // 会话建立/重协商时也保留悬浮窗：倒计时内重连（窗口还活着）不再闪一下重建，
            // 镜像窗保持打开；窗口死了的话 attach 会新建，行为不变。
            startVideo(config, keepPhoneWindows = true)
        }

        override fun onVideoFocus(projected: Boolean) {
            Log.i(TAG, "视频焦点：projected=$projected")
            videoFocusProjected = projected
            RouteAuditLog.log(
                "video focus projected=$projected " +
                    "frames=${encoder?.framesEmitted() ?: -1L}"
            )
        }

        override fun onKeyFrameNeeded() {
            RouteAuditLog.log("video key frame requested (frames=${encoder?.framesEmitted() ?: -1L})")
            encoder?.requestKeyFrame()
        }
    }

    private object InputListener : InputChannel.Listener {
        override fun onInput(report: InputReport) {
            when {
                report.hasTouchEvent() -> {
                    val touch = report.touchEvent
                    if (touch.action != PointerAction.ACTION_MOVED) {
                        val p0 = touch.pointerDataList.firstOrNull()
                        Log.i(
                            TAG,
                            "AAP 触摸：${touch.action} pointers=${touch.pointerDataList.size} " +
                                "x=${p0?.x} y=${p0?.y} index=${touch.actionIndex}",
                        )
                    }
                    forwardTouch(report.timestamp, touch)
                }
                report.hasKeyEvent() -> forwardKeys(report.keyEvent)
                report.hasRelativeEvent() -> forwardScroll(report.relativeEvent)
            }
        }
    }

    /**
     * 触摸转发：AAP 的 TouchEvent 带完整指针快照（多指时 pointer_data 有多个），
     * 这里按指针数重建 MotionEvent，而不是只取第一根手指。
     */
    private fun forwardTouch(timestampMs: Long, touch: TouchEvent) {
        val pointers = touch.pointerDataList
        if (pointers.isEmpty()) return
        lastInputAtMs = SystemClock.elapsedRealtime()
        val actionIndex = touch.actionIndex.coerceIn(0, pointers.size - 1)
        val action = when (touch.action) {
            PointerAction.ACTION_DOWN -> MotionEvent.ACTION_DOWN
            PointerAction.ACTION_MOVED -> MotionEvent.ACTION_MOVE
            PointerAction.ACTION_UP -> MotionEvent.ACTION_UP
            PointerAction.ACTION_POINTER_DOWN ->
                MotionEvent.ACTION_POINTER_DOWN or (actionIndex shl MotionEvent.ACTION_POINTER_INDEX_SHIFT)
            PointerAction.ACTION_POINTER_UP ->
                MotionEvent.ACTION_POINTER_UP or (actionIndex shl MotionEvent.ACTION_POINTER_INDEX_SHIFT)
            else -> return
        }
        val now = SystemClock.uptimeMillis()
        val eventTime = if (timestampMs > 0) timestampMs.takeIf { it in 1..now + 5_000 } ?: now else now
        if (action == MotionEvent.ACTION_DOWN || downTimeMs == 0L) downTimeMs = eventTime

        val props = Array(pointers.size) { index ->
            PointerProperties().apply {
                id = pointers[index].pointerId.toInt()
                toolType = MotionEvent.TOOL_TYPE_FINGER
            }
        }
        val coords = Array(pointers.size) { index ->
            PointerCoords().apply {
                x = pointers[index].x.toFloat()
                y = pointers[index].y.toFloat()
                pressure = 1f
                size = 1f
            }
        }
        val event = if (pointers.size == 1) {
            // 单指走最简单的重载：和早期可用版本保持完全一致（多指针构造在部分
            // ROM 上会被 InputDispatcher 静默丢弃）。
            MotionEvent.obtain(downTimeMs, eventTime, action, coords[0].x, coords[0].y, 0)
        } else {
            MotionEvent.obtain(
                downTimeMs, eventTime, action,
                pointers.size, props, coords,
                0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0,
            )
        }
        runCatching { CoreApi.touch(event) }
            .onFailure { Log.w(TAG, "注入触摸失败", it) }
        runCatching { event.recycle() }
        if (action == MotionEvent.ACTION_UP ||
            (action and MotionEvent.ACTION_MASK) == MotionEvent.ACTION_POINTER_UP && pointers.size == 1
        ) {
            downTimeMs = 0L
        }
    }

    /**
     * 按键转发：AAP 的 KeyEvent 是「一串 key + down/up」，但模块侧的 pressKey 一次
     * 就注入 down+up，所以只在按下时触发一次，抬起忽略（长按会退化成单击）。
     */
    private fun forwardKeys(event: AapKeyEvent) {
        lastInputAtMs = SystemClock.elapsedRealtime()
        for (key in event.keysList) {
            if (!key.down) continue
            val keyCode = key.keycode.toInt()
            if (keyCode == 0) continue
            Log.i(TAG, "车机按键：$keyCode")
            runCatching { CoreApi.pressKey(keyCode) }
                .onFailure { Log.w(TAG, "按键注入失败 keycode=$keyCode", it) }
        }
    }

    /**
     * 旋钮转发：AAP 的 RelativeEvent 是「一串 (keycode, delta)」。
     *
     * MotionEvent 的滚轮轴值（setAxisValue）是 @hide，普通应用改不了，所以这里把
     * 旋钮方向翻译成 DPAD 上下，交给列表/网格自己移动焦点——车机上够用。
     */
    private fun forwardScroll(event: RelativeEvent) {
        var delta = 0
        for (rel in event.dataList) delta += rel.delta
        if (delta == 0) return
        lastInputAtMs = SystemClock.elapsedRealtime()
        // 车机旋钮向前一般是负 delta，对应列表向上。
        val keyCode = if (delta > 0) android.view.KeyEvent.KEYCODE_DPAD_DOWN else android.view.KeyEvent.KEYCODE_DPAD_UP
        Log.i(TAG, "车机旋钮：delta=$delta -> keycode=$keyCode")
        runCatching { CoreApi.pressKey(keyCode) }
            .onFailure { Log.w(TAG, "旋钮按键注入失败", it) }
    }

    @Synchronized
    private fun startVideo(config: VideoConfiguration, keepPhoneWindows: Boolean = false) {
        // [A1] 守卫：唤醒自愈线程从“检查帧数”到真正起管线之间有数秒窗口，期间一次完整
        // teardown 可能已完成——不加守卫会把整条管线（编码器+EGL+虚拟屏+亮屏锁）建在死会话上。
        val s = session
        if (s == null) {
            Log.w(TAG, "AAP 会话已不存在，跳过视频管线启动")
            return
        }
        if (keepPhoneWindows) {
            // 唤醒自愈重建：只拆视频管线，保留悬浮球/镜像窗（重建完 attach 走软重连，
            // 镜像窗由 DisplayWindow.onResume 重新登记 mirror，用户视角窗口不闪）。
            stopStreamingVideo()
        } else {
            teardownVideo()
        }
        // teardownVideo 期间会话可能已被 stop()/倒计时收掉（stop() 先置 session=null），
        // 再核一次；videoChannel 属于当前会话的服务发现，绝不在 teardown 里清空——
        // 会话内重建视频（息屏唤醒）还要用它，清了会让后续帧静默丢弃。
        if (session !== s) {
            Log.w(TAG, "视频管线启动期间会话已切换，放弃")
            return
        }
        val carSize = resolution(config)
        val (width, height) = carSize
        // 车机选中的 codec_resolution（固定枚举，具体尺寸随车机）才是编码尺寸；
        // 自定义尺寸只改虚拟屏/排版画布。车机的 width_margin/height_margin 是内容区
        // 内缩（overscan/safe area），GL 会把它作为 viewport，margin 区留黑。
        val content = contentRect(config, width, height)
        val customSize = customVideoSize()
        val (uiWidth, uiHeight) = customSize ?: (content.width to content.height)
        videoWidth = width
        videoHeight = height
        if (customSize != null) {
            Log.i(
                TAG,
                "AAP 排版尺寸使用自定义 ${uiWidth}x$uiHeight；" +
                    "车机内容区 ${content.width}x${content.height}（margin=${config.widthMargin}x${config.heightMargin}）；" +
                    "编码 ${width}x$height（车机 codec 枚举）",
            )
        } else if (content.width != width || content.height != height) {
            Log.i(
                TAG,
                "AAP 排版尺寸跟随车机内容区 ${content.width}x${content.height}" +
                    "（margin=${config.widthMargin}x${config.heightMargin}）；编码 ${width}x$height",
            )
        }
        val fps = fpsOf(config)
        val carDpi = if (config.density > 0) config.density.toInt() else AapConsts.FALLBACK_DPI
        val realDpi = if (config.realDensity > 0) config.realDensity.toInt() else carDpi
        val densityBase = if (useRealDensity()) realDpi else carDpi
        // 与原版路线共用「虚拟屏 DPI」；0/留空时跟随车机（AAP 默认行为）。
        val dpi = virtualDisplayDpiOverride() ?: densityBase
        Log.i(
            TAG,
            "车机密度：density=$carDpi real=$realDpi " +
                "来源=${if (useRealDensity()) "real_density" else "density"} → 最终 dpi=$dpi",
        )
        val bitrate = bitrateFor(width, height, fps)
        bitrateCap = bitrate
        adaptiveEnabled = adaptiveBitrateEnabled()
        Log.i(
            TAG,
            "AAP 视频参数：UI ${uiWidth}x$uiHeight → 内容 ${content.width}x${content.height} " +
                "→ 编码 ${width}x$height@$fps dpi=$dpi " +
                "bitrate=${bitrate / 1_000_000.0}Mbps " +
                "profile=${if (qualityProfile()) "high" else "baseline"} iframe=${iframeSeconds()}s " +
                "lowLatency=${lowLatencyEncode()} adaptive=$adaptiveEnabled",
        )
        RouteAuditLog.log(
            "video pipeline start: ui=${uiWidth}x$uiHeight content=${content.width}x${content.height}" +
                "@(${content.left},${content.bottom}) encode=${width}x$height@$fps " +
                "dpi=$dpi bitrate=$bitrate"
        )
        videoFocusProjected = false
        codecConfigSentAtMs = 0L
        firstEncodedFrameAtMs = 0L
        encoderStartedAtMs = 0L

        val channel = videoChannel ?: return
        lastVideoConfig = config
        keepScreenAwake()
        attachAapDisplay(
            uiWidth, uiHeight, width, height,
            content.left, content.bottom, content.width, content.height,
            dpi, fps, bitrate, channel,
        )
    }

    /**
     * displayId 就绪后的公共处理。
     *
     * AAP 通道复用 system_server 的 DisplayWindow 作手机端悬浮窗（沿用原版）；
     * 这里只记录日志，窗口/任务由 system_server 的 onCreateAapDisplay 建屏路径负责。
     */
    private fun handleDisplayReady(displayId: Int, create: Boolean, width: Int, height: Int, dpi: Int) {
        Log.i(
            TAG,
            if (displayId == Display.INVALID_DISPLAY) "虚拟屏创建失败"
            else "虚拟屏就绪 displayId=$displayId create=$create"
        )
        RouteAuditLog.log(
            "display ready: displayId=$displayId create=$create size=${width}x$height dpi=$dpi"
        )
        if (displayId == Display.INVALID_DISPLAY) return
        // 手机端悬浮窗/任务托管已交给 system_server（沿用原版 DisplayWindow）。
    }

    /**
     * 非 H.264 编码不可用时，标记并断开当前会话；服务会自动用 H.264 重连。
     * 只回退一次，避免在“车机宣告了 H.265 但本机编不出来”时无限重连。
     */
    private fun fallbackToH264(reason: String) {
        if (videoCodecType == MediaCodecType.MEDIA_CODEC_VIDEO_H264_BP || forceH264Fallback) return
        forceH264Fallback = true
        Log.w(TAG, "$reason：$videoCodecType 不可用，自动回退 H.264 并重连")
        Thread({
            runCatching { session?.stop() }
            runCatching { transport?.close() }
        }, "aap-codec-fallback").start()
    }

    /**
     * AAP 视频：由当前特权后端创建 VirtualDisplay（Root 为 system_server，Shizuku 为
     * UserService），App 只提供 GL 消费者的 surface；任务托管 / 输入注入 / 镜像 /
     * 手机端悬浮窗分别由对应后端负责。
     */
    private fun attachAapDisplay(
        uiWidth: Int,
        uiHeight: Int,
        width: Int,
        height: Int,
        contentLeft: Int,
        contentBottom: Int,
        contentWidth: Int,
        contentHeight: Int,
        dpi: Int,
        fps: Int,
        bitrate: Int,
        channel: VideoChannel,
    ) {
        Log.i(
            TAG,
            "AAP 视频：请求创建虚拟屏 ${uiWidth}x$uiHeight，" +
                "内容区 ${contentWidth}x$contentHeight@($contentLeft,$contentBottom)，" +
                "编码 ${width}x$height，App 提供 GL surface",
        )
        val ctx = appContext
        if (ctx == null) {
            Log.e(TAG, "attachAapDisplay: appContext 为空，跳过")
            return
        }
        // [A1] 入口守卫：调用方 startVideo 已检查，这里再核一次（建屏要数秒）。
        if (session == null) {
            Log.w(TAG, "AAP 会话已不存在，跳过建屏")
            return
        }
        val enc = AapVideoEncoder(
            width = width,
            height = height,
            fps = fps,
            bitrate = bitrate,
            mime = mimeFor(videoCodecType),
            qualityProfile = qualityProfile(),
            iframeSeconds = iframeSeconds(),
            lowLatency = lowLatencyEncode(),
            onCodecConfig = { data ->
                if (codecConfigSentAtMs == 0L) {
                    codecConfigSentAtMs = SystemClock.elapsedRealtime()
                    RouteAuditLog.log("video codec config sent bytes=${data.size}")
                }
                channel.sendCodecConfig(data, 0, data.size)
            },
            onFrame = { buf, offset, length, ptsUs, key ->
                if (firstEncodedFrameAtMs == 0L) {
                    firstEncodedFrameAtMs = SystemClock.elapsedRealtime()
                    val after = if (encoderStartedAtMs > 0) firstEncodedFrameAtMs - encoderStartedAtMs else -1L
                    RouteAuditLog.log("video first encoded frame bytes=$length key=$key afterMs=$after")
                }
                channel.sendFrame(buf, offset, length, ptsUs, key) { }
            },
            onFailure = {
                mainHandler.post {
                    if (session == null) return@post
                    val pm = appContext?.getSystemService(Context.POWER_SERVICE) as? PowerManager
                    if (pm?.isInteractive != true) {
                        // 息屏导致的失效：等 SCREEN_ON 的检查统一处理，避免在入睡过渡里重建。
                        Log.w(TAG, "编码器失效（息屏中），等 SCREEN_ON 后重建")
                    } else {
                        tryRecoverVideo("编码器失效")
                    }
                }
            },
        )
        encoder = enc
        runCatching { enc.start() }
            .onFailure {
                Log.e(TAG, "启动编码器失败（${mimeFor(videoCodecType)}）", it)
                encoder = null
                // 非 H.264 编码器在本机不可用：标记后断开，让服务用 H.264 重连。
                fallbackToH264("编码器启动失败")
                return
            }
        encoderStartedAtMs = SystemClock.elapsedRealtime()
        RouteAuditLog.log(
            "video encoder started: codec=$videoCodecType encode=${width}x$height@$fps bitrate=$bitrate"
        )
        startFirstFrameCheck()
        val gl = AapGlVideoConsumer(
            uiWidth, uiHeight, width, height,
            contentLeft, contentBottom, contentWidth, contentHeight,
            enc.inputSurface, targetFps = fps,
        )
        try {
            gl.start()
            glConsumer = gl
        } catch (t: Throwable) {
            Log.e(TAG, "GL 消费者启动失败，编码器先停掉", t)
            runCatching { gl.stop() }
            runCatching { enc.stop() }
            encoder = null
            return
        }
        val glSurface = gl.surface
        if (glSurface == null) {
            Log.e(TAG, "GL surface 为空，跳过本次视频")
            runCatching { gl.stop() }
            runCatching { enc.stop() }
            encoder = null
            return
        }
        // 由当前特权后端建 VirtualDisplay（Root: system_server；Shizuku: UserService）。
        // App uid 自建 VD 无法脱离默认 display group，手机 Dozing 时会跟默认屏一起休眠；
        // 这里只把 GL 消费者的 surface 交给 CoreApi，任务托管/输入/镜像由对应后端负责。
        Log.i(TAG, "请求创建 AAP 虚拟屏，App 提供 GL surface")
        CoreApi.onCreateAapDisplay(uiWidth, uiHeight, dpi, glSurface, object : IVirtualDisplayCreatedListener.Stub() {
            override fun onAvailableDisplay(displayId: Int, create: Boolean) {
                handleDisplayReady(displayId, create, uiWidth, uiHeight, dpi)
            }
        })
        startAdaptiveBitrate()
        startStallWatchdog()
    }

    @Synchronized
    private fun teardownVideo() {
        stopStreamingVideo()
    }

    /**
     * 只停视频管线（编码器 + 虚拟屏），保留手机端悬浮球/镜像窗。
     *
     * 会话断开以后没人再消费虚拟屏的画面，硬件编码器的输入队列会塞满，
     * 虚拟屏的生产端跟着卡住，SurfaceFlinger 合成就会永久阻塞（实测整机冻结、
     * system_server 被 Watchdog 杀掉）。所以断开的第一时间就要把这条管线拆掉，
     * 悬浮窗本身留着走延迟销毁倒计时。
     */
    @Synchronized
    private fun stopStreamingVideo() {
        stopAdaptiveBitrate()
        stopStallWatchdog()
        stopFirstFrameCheck()
        // 顺序很重要：先让虚拟屏摘掉输出面并释放，再停编码器。
        // 反过来会让虚拟屏攥着一个已被销毁 buffer 生产者的 surface，
        // SurfaceFlinger 合成线程会一直等帧，把整机拖死。
        releaseScreenAwake()
        runCatching { CoreApi.onDestroyDisplay() }
        // GL 消费者先停（它持有 SurfaceTexture 与编码器 surface 的 EGL 绑定），再停编码器。
        val gl = glConsumer
        glConsumer = null
        gl?.let { runCatching { it.stop() } }
        encoder?.let {
            runCatching { it.stop() }
            encoder = null
        }
    }

    private data class ContentRect(
        val left: Int,
        val bottom: Int,
        val width: Int,
        val height: Int,
    )

    /**
     * 车机 `VideoConfiguration` 的内容区（overscan/safe area）。
     *
     * 与原版 gearhead 的取法一致：左右各取 widthMargin/2，上下各取 heightMargin/2，
     * 内容尺寸 = codec - margin。margin 区由 GL 清黑，不把 UI 铺进去。
     * 车机通常给 0；非零时必须按这个矩形渲染，否则不同车机的边缘会被裁切。
     */
    private fun contentRect(
        config: VideoConfiguration,
        codecWidth: Int,
        codecHeight: Int,
    ): ContentRect {
        val mw = config.widthMargin.coerceAtLeast(0)
        val mh = config.heightMargin.coerceAtLeast(0)
        val left = (mw / 2).coerceIn(0, (codecWidth - 1).coerceAtLeast(0))
        val bottom = (mh / 2).coerceIn(0, (codecHeight - 1).coerceAtLeast(0))
        var width = (codecWidth - mw).coerceAtLeast(1)
        var height = (codecHeight - mh).coerceAtLeast(1)
        if (width > codecWidth - left) width = (codecWidth - left).coerceAtLeast(1)
        if (height > codecHeight - bottom) height = (codecHeight - bottom).coerceAtLeast(1)
        if (mw >= codecWidth || mh >= codecHeight) {
            Log.w(TAG, "车机 margin ${mw}x$mh 不小于编码 ${codecWidth}x$codecHeight，内容区已收敛")
        }
        return ContentRect(left, bottom, width, height)
    }

    private fun resolution(config: VideoConfiguration): Pair<Int, Int> =
        when (config.codecResolution) {
            VideoCodecResolutionType.VIDEO_800x480 -> 800 to 480
            VideoCodecResolutionType.VIDEO_1280x720 -> 1280 to 720
            VideoCodecResolutionType.VIDEO_1920x1080 -> 1920 to 1080
            VideoCodecResolutionType.VIDEO_2560x1440 -> 2560 to 1440
            VideoCodecResolutionType.VIDEO_3840x2160 -> 3840 to 2160
            VideoCodecResolutionType.VIDEO_720x1280 -> 720 to 1280
            VideoCodecResolutionType.VIDEO_1080x1920 -> 1080 to 1920
            VideoCodecResolutionType.VIDEO_1440x2560 -> 1440 to 2560
            VideoCodecResolutionType.VIDEO_2160x3840 -> 2160 to 3840
            else -> AapConsts.FALLBACK_WIDTH to AapConsts.FALLBACK_HEIGHT
        }

    private fun fpsOf(config: VideoConfiguration): Int =
        if (config.frameRate == VideoFrameRateType.VIDEO_FPS_60) 60 else AapConsts.FALLBACK_FPS
}
