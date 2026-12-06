package io.github.nitsuya.aa.display.shizuku

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Intent
import android.content.IntentFilter
import android.content.AttributionSource
import android.content.Context
import android.content.ContextWrapper
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.Parcel
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import android.util.Log
import android.view.Display
import android.view.InputDevice
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Surface
import android.view.SurfaceControl
import androidx.annotation.Keep
import androidx.core.graphics.drawable.toBitmap
import io.github.nitsuya.aa.display.BuildConfig
import io.github.nitsuya.aa.display.model.RecentTask
import io.github.nitsuya.aa.display.model.RecentTaskInfo
import io.github.nitsuya.aa.display.xposed.ICoreManager
import io.github.nitsuya.aa.display.xposed.IVirtualDisplayCreatedListener
import io.github.nitsuya.aa.display.xposed.audio.SystemAudioCapture
import io.github.nitsuya.aa.display.xposed.util.Instances
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Shizuku UserService：以 shell（uid 2000）或 root（uid 0）身份运行特权操作。
 *
 * 当前覆盖 AAP 出画面与手机端控制需要的链路：
 * - 用 shell 身份创建 VirtualDisplay（App 只提供 GL surface）；
 * - 设置 IME/锁屏/system decor 等显示策略；
 * - 通过 `am start --display` 启动车机 launcher/车机应用；
 * - 注入触摸和按键、托管任务、镜像、最近任务与 REMOTE_SUBMIX 音频采集。
 *
 * 手机端悬浮窗由 App 进程的 `ShizukuPhoneWindows` 创建，通过 `PhoneWindowHost`
 * 把输入/镜像/任务转发到这里。
 */
@Keep
class ShizukuCoreService(private val serviceContext: Context) : ICoreManager.Stub() {

    companion object {
        private const val TAG = "AAD_ShizukuCore"
        private const val SHELL_PACKAGE = "com.android.shell"
    }

    init {
        Instances.init(serviceContext)
        // REMOTE_SUBMIX 采集：从 system_server 搬到 UserService 后仍以 shell 身份运行，
        // 使用 CAPTURE_AUDIO_OUTPUT（shell 持有）；失败时音频静音，不影响视频/触摸。
        runCatching { SystemAudioCapture.install(serviceContext, ShellContexts.wrap(serviceContext)) }
            .onFailure { Log.w(TAG, "SystemAudioCapture.install failed", it) }
        startScreenWatchdog()
    }

    @Volatile
    private var watchdogRunning = true

    /** 投屏期间保持亮屏、阻止自动锁屏（shell 身份执行；有密码时不能绕过安全锁屏）。 */
    @Volatile
    private var screenKeepAlive = false
    private var screenWakeLock: PowerManager.WakeLock? = null
    private var savedScreenOffTimeout: String? = null
    private var savedStayOn: String? = null
    private var savedLockDisabled: String? = null

    /** 虚拟屏专属 wake lock（AARE 的 newWakeLock(flags, tag, displayId) 做法）。 */
    private var displayWakeLock: PowerManager.WakeLock? = null
    private var screenOffReceiver: BroadcastReceiver? = null
    private var screenOffReceiverContext: Context? = null
    @Volatile
    private var lastForceWakeAt = 0L

    /**
     * 息屏 watchdog。
     *
     * MIUI GreezeManager 会在 SCREEN_OFF 广播送达前/送达时冻结 App，等 App 自己拆管线已经太晚：
     * 虚拟屏还在、GL 消费者却停了，SurfaceFlinger 合成被反压，SystemUI 的 SCREEN_OFF
     * 广播会 ANR，手机就“亮屏但卡住”。UserService 是 shell(uid 2000)，不会被 greeze 冻结；
     * 这里直接轮询交互状态，一熄屏就释放虚拟屏，切断反压源头。
     */
    private fun startScreenWatchdog() {
        Thread({
            val pm = runCatching {
                serviceContext.getSystemService(PowerManager::class.java)
            }.getOrNull()
            var lastInteractive = runCatching { pm?.isInteractive ?: true }.getOrDefault(true)
            while (watchdogRunning && !Thread.currentThread().isInterrupted) {
                try {
                    Thread.sleep(250L)
                } catch (_: InterruptedException) {
                    break
                }
                val interactive = runCatching { pm?.isInteractive ?: true }.getOrDefault(true)
                if (!interactive) {
                    if (lastInteractive) Log.i(TAG, "screen off detected; forcing screen back on")
                    forceWake("poll")
                }
                lastInteractive = interactive
            }
        }, "aad-screen-watch").apply { isDaemon = true }.start()
    }

    private val scheduler: ScheduledExecutorService =
        Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "shizuku-core").apply { isDaemon = true }
        }

    /** 输入注入专用线程：不能和建屏/启动应用共用队列，否则连续 MOVE 会排队。 */
    private val inputExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "aad-shizuku-input").apply { isDaemon = true }
    }
    private val pendingInputs = AtomicInteger(0)

    private val motionSetDisplayId = runCatching {
        MotionEvent::class.java.getMethod("setDisplayId", Int::class.javaPrimitiveType)
    }.getOrNull()
    private val keySetDisplayId = runCatching {
        KeyEvent::class.java.getMethod("setDisplayId", Int::class.javaPrimitiveType)
    }.getOrNull()

    @Volatile
    private var virtualDisplay: VirtualDisplay? = null

    @Volatile
    private var displayId: Int = Display.INVALID_DISPLAY

    @Volatile
    private var audioEnabled = false

    /** 手机端镜像小窗：app SurfaceControl -> UserService 侧 mirror SurfaceControl。 */
    private val mirroredSurfaceControls = mutableMapOf<SurfaceControl, SurfaceControl>()

    /**
     * Shizuku 的保留 destroy 事务。
     *
     * 服务版本变化 / unbind(remove=true) 时 Shizuku 会发这个事务；不处理的话旧进程
     * 会一直留着（实测重装多次后堆了 8 个 :shizuku 进程）。16777114 是 AIDL 声明值，
     * 16777115 是文档里的实际事务码，两者都接。
     */
    override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
        if (code == 16777114 || code == 16777115) {
            Log.i(TAG, "destroy transaction code=$code")
            watchdogRunning = false
            runCatching { disableScreenKeepAlive() }
            runCatching { destroyAapDisplay() }
            runCatching { SystemAudioCapture.setEnabled(false) }
            runCatching { inputExecutor.shutdownNow() }
            runCatching { scheduler.shutdownNow() }
            System.exit(0)
            return true
        }
        return super.onTransact(code, data, reply, flags)
    }

    // ---- ICoreManager: version / identity ----

    override fun getVersionName(): String = BuildConfig.VERSION_NAME

    override fun getVersionCode(): Int = BuildConfig.VERSION_CODE

    override fun getUid(): Int = Process.myUid()

    override fun getBuildTime(): Long = BuildConfig.BUILD_TIME

    // ---- AAP 建屏 / 销毁 ----

    override fun onCreateAapDisplay(
        width: Int,
        height: Int,
        densityDpi: Int,
        surface: Surface?,
        listener: IVirtualDisplayCreatedListener?,
    ) {
        scheduler.execute {
            val created = runCatching { createAapDisplay(width, height, densityDpi, surface) }
                .onFailure { Log.e(TAG, "create AAP display failed ${width}x$height@$densityDpi", it) }
                .getOrDefault(Display.INVALID_DISPLAY)
            runCatching { listener?.onAvailableDisplay(created, created != Display.INVALID_DISPLAY) }
                .onFailure { Log.w(TAG, "listener callback failed", it) }
            if (created != Display.INVALID_DISPLAY) {
                enableScreenKeepAlive()
                applyDisplayPolicies(created)
                launchConfiguredApps(created)
            }
        }
    }

    override fun setDisplaySurface(surface: Surface?) {
        runCatching { virtualDisplay?.surface = surface }
            .onFailure { Log.w(TAG, "setDisplaySurface failed display=$displayId", it) }
    }

    override fun onDestroyDisplay() {
        disableScreenKeepAlive()
        scheduler.execute { destroyAapDisplay() }
    }

    override fun onExternalDisplayAttached(
        displayId: Int,
        width: Int,
        height: Int,
        densityDpi: Int,
        listener: IVirtualDisplayCreatedListener?,
    ) {
        // Shizuku 后端自己建屏，不接管外部屏。
        runCatching { listener?.onAvailableDisplay(Display.INVALID_DISPLAY, false) }
    }

    override fun onCreateDisplay(
        with: Int,
        height: Int,
        densityDpi: Int,
        surface: Surface?,
        listener: IVirtualDisplayCreatedListener?,
    ) {
        // 原版（gearhead）路线依赖 LSPosed hook，Shizuku 后端不支持。
        Log.w(TAG, "onCreateDisplay ignored: Shizuku backend only supports AAP")
        runCatching { listener?.onAvailableDisplay(Display.INVALID_DISPLAY, false) }
    }

    // ---- 启动应用 ----

    override fun startLauncher() {
        val component = config()?.optString("launcherComponent").orEmpty()
        startComponent(component)
    }

    override fun startActivity(packageName: String?, userId: Int) {
        val pkg = packageName?.trim().orEmpty()
        if (pkg.isEmpty()) return
        val component = runCatching {
            serviceContext.packageManager.getLaunchIntentForPackage(pkg)?.component?.flattenToShortString()
        }.getOrNull() ?: pkg
        startComponent(component)
    }

    override fun startTaskId(taskId: Int, packageName: String?, userId: Int) {
        startActivity(packageName, userId)
    }

    // ---- 输入 ----

    override fun touch(motionEvent: MotionEvent?) {
        val event = motionEvent ?: return
        val id = displayId
        if (id == Display.INVALID_DISPLAY) {
            event.recycle()
            return
        }
        // 队列积压时丢弃旧的 MOVE，保证 DOWN/UP 和最新位置优先。
        if (event.actionMasked == MotionEvent.ACTION_MOVE && pendingInputs.get() > 8) {
            event.recycle()
            return
        }
        pendingInputs.incrementAndGet()
        inputExecutor.execute {
            try {
                motionSetDisplayId?.invoke(event, id)
                Instances.iInputManager.injectInputEvent(event, 0)
            } catch (t: Throwable) {
                Log.w(TAG, "inject touch failed display=$id", t)
            } finally {
                runCatching { event.recycle() }
                pendingInputs.decrementAndGet()
            }
        }
    }

    override fun pressKey(action: Int) {
        val id = displayId
        if (id == Display.INVALID_DISPLAY) return
        inputExecutor.execute {
            val now = SystemClock.uptimeMillis()
            val down = buildKeyEvent(now, KeyEvent.ACTION_DOWN, action, id)
            val up = buildKeyEvent(now, KeyEvent.ACTION_UP, action, id)
            try {
                Instances.iInputManager.injectInputEvent(down, 0)
                Instances.iInputManager.injectInputEvent(up, 0)
            } catch (t: Throwable) {
                Log.w(TAG, "inject key failed keycode=$action display=$id", t)
            } finally {
                // KeyEvent 没有 recycle；这里只做注入，不持有引用。
            }
        }
    }

    private fun buildKeyEvent(now: Long, action: Int, keyCode: Int, id: Int): KeyEvent {
        val event = KeyEvent(
            now,
            now,
            action,
            keyCode,
            0,
            0,
            KeyCharacterMap.VIRTUAL_KEYBOARD,
            0,
            KeyEvent.FLAG_FROM_SYSTEM or KeyEvent.FLAG_VIRTUAL_HARD_KEY,
            InputDevice.SOURCE_KEYBOARD,
        )
        runCatching { keySetDisplayId?.invoke(event, id) }
        return event
    }

    // ---- 任务 / 镜像 / 扩展动作 ----

    override fun moveTaskId(taskId: Int, isVirtualDisplay: Boolean) {
        // 手机端多任务面板左右拖动：在车机虚拟屏和主屏之间搬任务。
        // 只 moveTaskToFront 不会换 display，必须走 moveRootTaskToDisplay。
        scheduler.execute {
            val id = displayId
            if (id == Display.INVALID_DISPLAY) return@execute
            val targetDisplay = if (isVirtualDisplay) id else Display.DEFAULT_DISPLAY
            runCatching {
                Instances.iActivityTaskManager.moveRootTaskToDisplay(taskId, targetDisplay)
            }.onFailure { Log.w(TAG, "moveRootTaskToDisplay failed task=$taskId display=$targetDisplay", it) }
            runCatching {
                Instances.activityManager.moveTaskToFront(taskId, 0)
            }.onFailure { Log.w(TAG, "moveTaskToFront after display switch failed task=$taskId", it) }
        }
    }

    override fun moveTaskToFront(taskId: Int) {
        scheduler.execute {
            runCatching { Instances.activityManager.moveTaskToFront(taskId, 0) }
                .onFailure { Log.w(TAG, "moveTaskToFront failed task=$taskId", it) }
        }
    }

    override fun moveSecondTaskToFront() {
        scheduler.execute {
            val id = displayId
            if (id == Display.INVALID_DISPLAY) return@execute
            runCatching {
                val tasks = Instances.iActivityTaskManager
                    .getAllRootTaskInfosOnDisplay(id)
                    .filter { it.topActivity != null }
                if (tasks.size < 2) return@runCatching
                val launcherPkg = config()?.optString("launcherComponent")
                    .orEmpty().substringBefore('/')
                val target = if (tasks.size == 2 || tasks[1].topActivity?.packageName != launcherPkg) {
                    tasks[1]
                } else {
                    tasks[2]
                }
                Instances.activityManager.moveTaskToFront(target.taskId, 0)
            }.onFailure { Log.w(TAG, "moveSecondTaskToFront failed display=$id", it) }
        }
    }

    override fun removeTask(taskId: Int) {
        scheduler.execute {
            runCatching { Instances.iActivityTaskManager.removeTask(taskId) }
                .onFailure { Log.w(TAG, "removeTask failed task=$taskId", it) }
        }
    }

    override fun toggleDisplayPower() = Unit

    override fun displayPower(displayPower: Boolean) = Unit

    override fun addMirror(surfaceControl: SurfaceControl?) {
        val parent = surfaceControl ?: return
        val id = displayId
        if (id == Display.INVALID_DISPLAY) return
        scheduler.execute {
            runCatching {
                val ctor = SurfaceControl::class.java.getDeclaredConstructor().apply { isAccessible = true }
                val mirror = ctor.newInstance()
                if (!Instances.iWindowManager.mirrorDisplay(id, mirror)) {
                    mirror.release()
                    Log.w(TAG, "mirrorDisplay returned false display=$id")
                    return@runCatching
                }
                if (!mirror.isValid) {
                    mirror.release()
                    return@runCatching
                }
                SurfaceControl.Transaction().apply {
                    javaClass.getMethod("show", SurfaceControl::class.java).invoke(this, mirror)
                    reparent(mirror, parent)
                    apply()
                }
                mirroredSurfaceControls.put(parent, mirror)?.release()
                Log.i(TAG, "mirror added display=$id")
            }.onFailure { Log.w(TAG, "addMirror failed display=$id", it) }
        }
    }

    override fun removeMirror(surfaceControl: SurfaceControl?) {
        val parent = surfaceControl ?: return
        scheduler.execute {
            val mirror = mirroredSurfaceControls.remove(parent) ?: return@execute
            runCatching {
                SurfaceControl.Transaction().apply {
                    javaClass.getMethod("remove", SurfaceControl::class.java).invoke(this, mirror)
                    apply()
                }
                mirror.release()
                Log.i(TAG, "mirror removed")
            }.onFailure { Log.w(TAG, "removeMirror failed", it) }
        }
    }

    override fun getRecentTask(): RecentTask = runCatching {
        RecentTask(recentTaskInfo(Display.DEFAULT_DISPLAY), recentTaskInfo(displayId))
    }.getOrDefault(RecentTask(emptyList(), emptyList()))

    override fun testCode(action: String?) {
        // AIDL 保持 Root 基线原样，Shizuku 专属的 overlay/电池白名单/AA 开关通过 testCode 下发。
        val parsed = ShizukuTestCode.parse(action.orEmpty()) ?: return
        val (command, value) = parsed
        when (command) {
            "overlay" -> setOverlayPermissionInternal(value, true)
            "battery" -> setBatteryWhitelistInternal(value, true)
            ShizukuTestCode.AA ->
                setAaEnabledInternal(value == ShizukuTestCode.ENABLE)
        }
    }

    /** Shizuku 后端下挂起/恢复 Android Auto，避免 AA 抢占车机的 RFCOMM/Wi-Fi。 */
    private fun setAaEnabledInternal(enabled: Boolean) {
        val pkg = "com.google.android.projection.gearhead"
        // MIUI 禁止 shell 对系统包执行 disable-user/enable（SecurityException），
        // 但 pm suspend/unsuspend 作为 shell 可用，效果足够（AA 不再运行）。
        val cmd = if (enabled) {
            "pm unsuspend --user 0 $pkg"
        } else {
            "pm suspend --user 0 $pkg"
        }
        runCatching {
            val process = ProcessBuilder("sh", "-c", cmd).redirectErrorStream(true).start()
            val output = process.inputStream.bufferedReader().use { it.readText() }.trim()
            val code = process.waitFor()
            Log.i(TAG, "set Android Auto enabled=$enabled code=$code out=${output.take(300)}")
        }.onFailure { Log.w(TAG, "set Android Auto enabled=$enabled failed", it) }
    }

    override fun toast(msg: String?) {
        Log.i(TAG, "toast: ${msg.orEmpty()}")
    }

    override fun printLog(tag: String?, msg: String?) {
        Log.i(tag ?: TAG, msg.orEmpty())
    }

    override fun reportCoolwalkRailSnapshot(
        phase: Int,
        touchRailWidthPx: Int,
        fullHuWidthPx: Int,
        facetDisplayId: Int,
    ) = Unit

    override fun getCoolwalkRailSnapshot(): IntArray = intArrayOf(0, 0, 0, Display.INVALID_DISPLAY)

    override fun getCoolwalkReconnectEpochMs(): Long = 0L

    override fun notifyCoolwalkFullBleed() = Unit

    override fun notifyRouteChanged(route: String?) = Unit

    override fun connectBluetoothProfiles(address: String?): Boolean = false

    override fun setAapAudioEnabled(enabled: Boolean) {
        audioEnabled = enabled
        runCatching { SystemAudioCapture.setEnabled(enabled) }
            .onFailure { Log.w(TAG, "setAapAudioEnabled($enabled) failed", it) }
    }

    override fun pullAapAudio(maxBytes: Int): ByteArray =
        runCatching { SystemAudioCapture.pull(maxBytes) }.getOrDefault(ByteArray(0))

    override fun isAapAudioArmed(): Boolean = runCatching { SystemAudioCapture.isArmed() }.getOrDefault(false)

    /**
     * shell 身份把模块加入 Doze/省电白名单。
     *
     * MIUI 的 GreezeManager 会在息屏后冻结 App（PowerManager 日志里的 reason=greeze），
     * 导致编码线程停住、手机唤醒卡顿。这里用 shell 执行 deviceidle whitelist + 把
     * standby bucket 设为 active，尽量让系统不要冻结投屏进程。
     */
    private fun setBatteryWhitelistInternal(packageName: String?, allow: Boolean): Boolean {
        val pkg = packageName?.takeIf { it.isNotBlank() } ?: serviceContext.packageName
        return runCatching {
            val sign = if (allow) "+" else "-"
            val whitelist = ProcessBuilder("cmd", "deviceidle", "whitelist", "$sign$pkg")
                .redirectErrorStream(true)
                .start()
            val whitelistOut = whitelist.inputStream.bufferedReader().use { it.readText() }.trim()
            val whitelistCode = whitelist.waitFor()
            val bucket = runCatching {
                val p = ProcessBuilder("am", "set-standby-bucket", pkg, "active")
                    .redirectErrorStream(true)
                    .start()
                val out = p.inputStream.bufferedReader().use { it.readText() }.trim()
                p.waitFor() to out
            }.getOrNull()
            Log.i(
                TAG,
                "setBatteryWhitelist pkg=$pkg allow=$allow whitelistCode=$whitelistCode " +
                    "whitelistOut=${whitelistOut.take(120)} bucket=$bucket",
            )
            whitelistCode == 0
        }.onFailure {
            Log.w(TAG, "setBatteryWhitelist failed pkg=$pkg allow=$allow", it)
        }.getOrDefault(false)
    }

    /**
     * shell 身份设置 SYSTEM_ALERT_WINDOW appop。
     * 本 ROM 的 MIUI 会在窗口创建时把 appops 改回 ignore，所以设置页每次点击都重新执行；
     * 执行后由 App 侧用 Settings.canDrawOverlays() 复核，仍未放行就跳系统授权页。
     */
    private fun setOverlayPermissionInternal(packageName: String?, allow: Boolean): Boolean {
        val pkg = packageName?.takeIf { it.isNotBlank() } ?: serviceContext.packageName
        val value = if (allow) "allow" else "ignore"
        return runCatching {
            val process = ProcessBuilder("appops", "set", pkg, "SYSTEM_ALERT_WINDOW", value)
                .redirectErrorStream(true)
                .start()
            val output = process.inputStream.bufferedReader().use { it.readText() }.trim()
            val code = process.waitFor()
            Log.i(
                TAG,
                "setOverlayPermission pkg=$pkg value=$value code=$code out=${output.take(200)}",
            )
            code == 0
        }.onFailure {
            Log.w(TAG, "setOverlayPermission failed pkg=$pkg value=$value", it)
        }.getOrDefault(false)
    }

    // ---- 实现细节 ----

    private fun createAapDisplay(width: Int, height: Int, densityDpi: Int, surface: Surface?): Int {
        destroyAapDisplay()
        val dm = displayManager() ?: return Display.INVALID_DISPLAY
        val name = "AADisplay-Shizuku-${System.currentTimeMillis()}"
        // SECURE 需要 CAPTURE_SECURE_VIDEO_OUTPUT（shell 没有），AAP 自建内容屏不需要。
        val fullFlags = DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC or
            DisplayManager.VIRTUAL_DISPLAY_FLAG_PRESENTATION or
            DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY or
            (1 shl 10) or // TRUSTED
            (1 shl 11) or // OWN_DISPLAY_GROUP
            (1 shl 12) or // ALWAYS_UNLOCKED
            (1 shl 13)    // TOUCH_FEEDBACK_DISABLED
        val vd = try {
            dm.createVirtualDisplay(name, width, height, densityDpi, surface, fullFlags)
        } catch (t: Throwable) {
            Log.w(TAG, "full VD flags rejected, retry with basic flags", t)
            val basicFlags = DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC or
                DisplayManager.VIRTUAL_DISPLAY_FLAG_PRESENTATION or
                DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY
            dm.createVirtualDisplay(name, width, height, densityDpi, surface, basicFlags)
        }
        virtualDisplay = vd
        val id = vd.display.displayId
        displayId = id
        acquireDisplayWakeLock(id)
        Log.i(
            TAG,
            "AAP display created: id=$id ${width}x$height@$densityDpi " +
                "surface=${surface != null} uid=${Process.myUid()}",
        )
        return id
    }

    private fun destroyAapDisplay() {
        val vd = virtualDisplay ?: return
        val id = displayId
        // 先把虚拟屏上的任务清掉。只 release 屏幕的话任务会悬在已移除的 display 上，
        // 下一次同一 launcher（singleTask/affinity）再启动时会被这个幽灵任务接走，
        // 新虚拟屏拿不到任务 → mHasContent=false、编码器 0 帧。
        removeTasksOnDisplay(id)
        // Android 17：处于焦点的虚拟屏直接移除会留下错误的 launcher 焦点。
        // AARE 的做法是先把焦点交回另一块屏（通常是主屏）再 release。
        focusPhone(id)
        virtualDisplay = null
        displayId = Display.INVALID_DISPLAY
        releaseDisplayWakeLock()
        runCatching { vd.release() }
            .onSuccess { Log.i(TAG, "AAP display released") }
            .onFailure { Log.w(TAG, "release AAP display failed", it) }
    }

    private fun removeTasksOnDisplay(id: Int) {
        if (id == Display.INVALID_DISPLAY) return
        runCatching {
            val tasks = Instances.iActivityTaskManager.getAllRootTaskInfosOnDisplay(id)
            tasks.forEach { task ->
                runCatching { Instances.iActivityTaskManager.removeTask(task.taskId) }
                Log.i(TAG, "remove task ${task.taskId} on display $id before release")
            }
        }.onFailure { Log.w(TAG, "remove tasks on display $id failed", it) }
    }

    private fun applyDisplayPolicies(id: Int) {
        val prefs = config()
        val imePolicy = prefs?.optInt("imePolicy", 1) ?: 1
        runCatching {
            Instances.iWindowManager.setDisplayImePolicy(id, imePolicy)
        }.onFailure { Log.w(TAG, "setDisplayImePolicy failed", it) }
        runCatching {
            Instances.iWindowManager.setShouldShowWithInsecureKeyguard(id, true)
        }.onFailure { Log.w(TAG, "setShouldShowWithInsecureKeyguard failed", it) }
        runCatching {
            Instances.iWindowManager.setShouldShowSystemDecors(id, false)
        }.onFailure { Log.w(TAG, "setShouldShowSystemDecors failed", it) }
    }

    private fun launchConfiguredApps(id: Int) {
        val cfg = config() ?: return
        val launcher = cfg.optString("launcherComponent").orEmpty()
        val carApp = cfg.optString("carAppComponent").orEmpty()
        if (carApp.isNotEmpty()) {
            // “投屏后打开（可选）”：直接打开配置应用，不先显示车机桌面；
            // 启动失败再回退车机桌面，避免配置错误时黑屏。
            Log.i(TAG, "launch configured car app directly: $carApp (fallback=$launcher)")
            scheduler.schedule({
                if (displayId == id) {
                    launchOnDisplay(id, carApp, attempt = 1, fallbackComponent = launcher)
                }
            }, 300, TimeUnit.MILLISECONDS)
        } else if (launcher.isNotEmpty()) {
            scheduler.schedule({ if (displayId == id) startComponent(launcher) }, 300, TimeUnit.MILLISECONDS)
        }
    }

    private fun startComponent(component: String) {
        if (component.isEmpty() || displayId == Display.INVALID_DISPLAY) return
        launchOnDisplay(displayId, component, attempt = 1)
    }

    /**
     * 在目标虚拟屏上启动组件。
     *
     * 目标桌面/应用可能已经在别的屏（手机主屏或上一个虚拟屏）跑着：
     * 普通 `am start --display` 会把 intent 交给已有实例；即使加了 MULTIPLE_TASK，
     * 建屏后的过渡期间 AMS 也可能先把旧任务回收过来、随后又丢掉，新虚拟屏仍然没内容
     * （mHasContent=false、编码器 0 帧）。这里在启动后检查目标屏是否真的有该包的任务，
     * 没有就隔 1.5s 重试（最多 3 次），等 ATMS 完成建屏过渡。
     *
     * [fallbackComponent] 非空时（“投屏后打开”的应用），3 次仍没出现就回退到车机桌面。
     */
    private fun launchOnDisplay(
        id: Int,
        component: String,
        attempt: Int,
        fallbackComponent: String = "",
    ) {
        if (displayId != id) return
        val cmd = "am start --display $id --activity-multiple-task -n $component"
        runCatching {
            val process = ProcessBuilder("sh", "-c", cmd).redirectErrorStream(true).start()
            val output = process.inputStream.bufferedReader().use { it.readText() }.trim()
            process.waitFor()
            Log.i(TAG, "am start display=$id attempt=$attempt component=$component -> ${output.take(300)}")
        }.onFailure { Log.w(TAG, "am start failed component=$component display=$id", it) }
        if (attempt >= 3) {
            if (fallbackComponent.isNotEmpty()) {
                scheduler.schedule({
                    if (displayId != id) return@schedule
                    if (hasTaskOnDisplay(id, component)) return@schedule
                    Log.i(TAG, "component $component not on display $id; fallback to $fallbackComponent")
                    launchOnDisplay(id, fallbackComponent, attempt = 1, fallbackComponent = "")
                }, 1_500L, TimeUnit.MILLISECONDS)
            }
            return
        }
        scheduler.schedule({
            if (displayId != id) return@schedule
            if (hasTaskOnDisplay(id, component)) return@schedule
            Log.i(TAG, "component not on display $id yet; retry #${attempt + 1}: $component")
            launchOnDisplay(id, component, attempt + 1, fallbackComponent)
        }, 1_500L, TimeUnit.MILLISECONDS)
    }

    private fun hasTaskOnDisplay(id: Int, component: String): Boolean {
        val pkg = component.substringBefore('/')
        return runCatching {
            Instances.iActivityTaskManager.getAllRootTaskInfosOnDisplay(id).any { info ->
                info.topActivity?.packageName == pkg
            }
        }.getOrDefault(false)
    }

    /**
     * 投屏期间保持屏幕常亮、阻止自动锁屏。
     *
     * App 的 SCREEN_BRIGHT wake lock 会被 MIUI PowerKeeper 标成 DISABLED；这里改用
     * shell(uid 2000) 身份持有，并同时用 svc/settings/locksettings 兜底：
     * - svc power stayon true（保持唤醒）
     * - screen_off_timeout 设为最大（不自动熄屏）
     * - locksettings set-disabled true（尝试禁用锁屏；有密码时系统可能忽略）
     * 会话结束时按原值恢复。所有命令都只在 Shizuku UserService 里执行。
     */
    private fun enableScreenKeepAlive() {
        if (screenKeepAlive) return
        screenKeepAlive = true
        runCatching {
            val pm = serviceContext.getSystemService(PowerManager::class.java)
            val lock = pm.newWakeLock(
                PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP,
                "AADisplay:shizukuScreen",
            )
            lock.setReferenceCounted(false)
            lock.acquire()
            screenWakeLock = lock
        }.onFailure { Log.w(TAG, "screen wake lock failed", it) }

        savedStayOn = shellOutput("settings get global stay_on_while_plugged_in")
        savedScreenOffTimeout = shellOutput("settings get system screen_off_timeout")
        savedLockDisabled = shellOutput("locksettings get-disabled")
        shell("svc power stayon true")
        shell("settings put system screen_off_timeout 2147483647")
        shell("locksettings set-disabled true")
        registerScreenOffReceiver()
        Log.i(
            TAG,
            "screen keep-alive on: stayOn=$savedStayOn timeout=$savedScreenOffTimeout " +
                "lockDisabled=$savedLockDisabled",
        )
    }

    private fun disableScreenKeepAlive() {
        if (!screenKeepAlive) return
        screenKeepAlive = false
        runCatching { screenWakeLock?.release() }
        screenWakeLock = null
        savedScreenOffTimeout?.let { shell("settings put system screen_off_timeout $it") }
        savedStayOn?.let { shell("settings put global stay_on_while_plugged_in $it") }
        savedLockDisabled?.let { shell("locksettings set-disabled $it") }
        unregisterScreenOffReceiver()
        releaseDisplayWakeLock()
        Log.i(TAG, "screen keep-alive restored")
    }

    /**
     * 虚拟屏专属 wake lock：AARE 用隐藏的 newWakeLock(flags, tag, displayId)，
     * 让虚拟屏在物理屏熄灭时仍保持活跃。失败时保留普通亮屏锁兜底。
     */
    private fun acquireDisplayWakeLock(id: Int) {
        if (id == Display.INVALID_DISPLAY) return
        releaseDisplayWakeLock()
        runCatching {
            val pm = serviceContext.getSystemService(PowerManager::class.java)
            val method = PowerManager::class.java.getDeclaredMethod(
                "newWakeLock",
                Int::class.javaPrimitiveType,
                String::class.java,
                Int::class.javaPrimitiveType,
            ).apply { isAccessible = true }
            val lock = method.invoke(
                pm,
                PowerManager.SCREEN_BRIGHT_WAKE_LOCK,
                "AADisplay:vdisplay-$id",
                id,
            ) as PowerManager.WakeLock
            lock.setReferenceCounted(false)
            lock.acquire()
            displayWakeLock = lock
            Log.i(TAG, "display wake lock acquired display=$id")
        }.onFailure { Log.w(TAG, "display wake lock failed display=$id", it) }
    }

    private fun releaseDisplayWakeLock() {
        displayWakeLock?.let { runCatching { if (it.isHeld) it.release() } }
        displayWakeLock = null
    }

    private fun registerScreenOffReceiver() {
        if (screenOffReceiver != null) return
        val ctx = ShellContexts.wrap(serviceContext)
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent?.action == Intent.ACTION_SCREEN_OFF) {
                    forceWake("screen off broadcast")
                }
            }
        }
        runCatching {
            if (Build.VERSION.SDK_INT >= 33) {
                ctx.registerReceiver(receiver, IntentFilter(Intent.ACTION_SCREEN_OFF), Context.RECEIVER_NOT_EXPORTED)
            } else {
                @Suppress("UnspecifiedRegisterReceiverFlag")
                ctx.registerReceiver(receiver, IntentFilter(Intent.ACTION_SCREEN_OFF))
            }
            screenOffReceiver = receiver
            screenOffReceiverContext = ctx
            Log.i(TAG, "screen off receiver registered (shell context)")
        }.onFailure { Log.w(TAG, "screen off receiver failed", it) }
    }

    private fun unregisterScreenOffReceiver() {
        val receiver = screenOffReceiver ?: return
        val ctx = screenOffReceiverContext
        screenOffReceiver = null
        screenOffReceiverContext = null
        runCatching { ctx?.unregisterReceiver(receiver) }
    }

    /**
     * 唤醒手机。AARE 的经验：SCREEN_OFF 后先等 500ms，再执行
     * `/system/bin/cmd power wakeup`；太早注入 wake key 会落在 Dozing 过渡里被丢掉。
     * 失败再退回 KEYCODE_WAKEUP。
     */
    private fun forceWake(reason: String) {
        val now = SystemClock.elapsedRealtime()
        if (now - lastForceWakeAt < 800L) return
        lastForceWakeAt = now
        Log.i(TAG, "force wake ($reason)")
        Thread({
            runCatching {
                Thread.sleep(500L)
                runCatching {
                    val lock = screenWakeLock
                    if (lock != null && !lock.isHeld) lock.acquire()
                }
                runCatching { shell("/system/bin/cmd power wakeup") }
                runCatching { shell("wm dismiss-keyguard") }
                val awake = runCatching {
                    serviceContext.getSystemService(PowerManager::class.java)?.isInteractive ?: false
                }.getOrDefault(false)
                if (!awake) runCatching { shell("input keyevent 224") }
            }
        }, "aad-force-wake").apply { isDaemon = true }.start()
    }

    private fun shell(command: String): String = shellOutput(command)

    private fun shellOutput(command: String): String = runCatching {
        val process = ProcessBuilder("sh", "-c", command).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().use { it.readText() }.trim()
        process.waitFor()
        output
    }.getOrDefault("")

    /** 移除虚拟屏前把焦点交回下一块屏，避免 Android 17 的焦点/Recents 卡住。 */
    private fun focusPhone(gone: Int) {
        if (gone == Display.INVALID_DISPLAY) return
        runCatching {
            val atm = Class.forName("android.app.ActivityTaskManager")
                .getMethod("getService").invoke(null)
            @Suppress("UNCHECKED_CAST")
            val tasks = atm.javaClass.getMethod("getAllRootTaskInfos").invoke(atm) as List<Any?>
            val displays = tasks.mapNotNull { t ->
                t?.let { it.javaClass.getField("displayId").getInt(it) }
            }
            val next = displays.firstOrNull { it != gone } ?: Display.DEFAULT_DISPLAY
            runCatching {
                atm.javaClass.getMethod("focusTopTask", Int::class.javaPrimitiveType).invoke(atm, next)
            }.getOrElse {
                val binder = Class.forName("android.os.ServiceManager")
                    .getMethod("getService", String::class.java).invoke(null, "window") as android.os.IBinder
                val wm = Class.forName("android.view.IWindowManager\$Stub")
                    .getMethod("asInterface", android.os.IBinder::class.java).invoke(null, binder)
                wm.javaClass.getMethod("moveDisplayToTopIfAllowed", Int::class.javaPrimitiveType)
                    .invoke(wm, next)
            }
            Log.i(TAG, "focus on display $next before releasing display $gone")
        }.onFailure { Log.w(TAG, "focus hand-back failed (display=$gone)", it) }
    }

    private fun config() = runCatching { ShizukuConfigSnapshot.readForService(serviceContext) }.getOrNull()

    /** 手机端镜像小窗的最近任务面板（只取图标，不取快照，避免大批 Bitmap 过 Binder）。 */
    private fun recentTaskInfo(displayId: Int): List<RecentTaskInfo> {
        if (displayId == Display.INVALID_DISPLAY) return emptyList()
        val launcherPkg = config()?.optString("launcherComponent").orEmpty().substringBefore('/')
        return runCatching {
            Instances.iActivityTaskManager.getAllRootTaskInfosOnDisplay(displayId)
                .mapNotNull { info ->
                    val top = info.topActivity ?: return@mapNotNull null
                    val pkg = top.packageName
                    if (pkg == serviceContext.packageName || pkg == launcherPkg) return@mapNotNull null
                    val desc = info.taskDescription
                    val icon = desc?.icon ?: runCatching {
                        Instances.packageManager.getActivityIcon(top).toBitmap()
                    }.getOrNull() ?: return@mapNotNull null
                    val label = desc?.label ?: runCatching {
                        Instances.packageManager.getActivityInfo(top, 0)
                            .loadLabel(Instances.packageManager).toString()
                    }.getOrNull()
                    RecentTaskInfo(icon, info.taskId, label, null)
                }
        }.getOrDefault(emptyList())
    }

    /**
     * Android 17 的 DisplayManagerService 会校验建屏 packageName 必须属于调用 uid。
     *
     * Shizuku UserService 以 shell(uid 2000) 运行，但注入的 Context 仍带本 App 的包名，
     * 直接 getSystemService 会抛 "packageName must match the owner uid"。
     * 这里按 scrcpy FakeContext / AARE #464 的做法，用 com.android.shell 包装 Context，
     * 并用这个 Context 单独构造 DisplayManager（不能用 getSystemService 的缓存实例）。
     */
    private fun displayManager(): DisplayManager? {
        val caller = if (Process.myUid() == Process.SHELL_UID) shellContext() else serviceContext
        val dm = runCatching {
            DisplayManager::class.java
                .getDeclaredConstructor(Context::class.java)
                .newInstance(caller)
        }.onFailure {
            Log.w(TAG, "DisplayManager(context) unavailable: ${(it.cause ?: it).message}")
        }.getOrNull()
        return dm ?: caller.getSystemService(DisplayManager::class.java)
    }

    private fun shellContext(): Context = ShellContexts.wrap(serviceContext)
}
