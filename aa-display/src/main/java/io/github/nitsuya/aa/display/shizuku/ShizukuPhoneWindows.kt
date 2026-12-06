package io.github.nitsuya.aa.display.shizuku

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Display
import android.view.MotionEvent
import android.view.SurfaceControl
import io.github.nitsuya.aa.display.CoreApi
import io.github.nitsuya.aa.display.model.RecentTask
import io.github.nitsuya.aa.display.ui.window.DisplayWindow
import io.github.nitsuya.aa.display.ui.window.PhoneWindowHost
import io.github.nitsuya.aa.display.util.AADisplayConfig
import io.github.nitsuya.aa.display.util.SharedPreferencesAccess
import io.github.nitsuya.aa.display.util.RouteAuditLog
import io.github.nitsuya.aa.display.xposed.TipUtil
import io.github.nitsuya.aa.display.xposed.util.Instances
import io.github.qauxv.ui.CommonContextWrapper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Shizuku 路线的手机端悬浮窗。
 *
 * 原版路线里 DisplayWindow 跑在 system_server；Shizuku 没有 system_server 宿主，
 * 所以把窗口放到 App 进程：App 有 overlay 权限，DisplayWindow 的布局/拖动/镜像
 * 逻辑原样复用，输入/镜像/任务操作通过 [PhoneWindowHost] 转发给 UserService。
 *
 * 只有 [activate] 后（Shizuku 后端已启用）才会创建窗口；LSPosed/root 路线不会走到这里，
 * system_server 仍按原逻辑创建自己的 DisplayWindow。
 */
object ShizukuPhoneWindows {
    private const val TAG = "AAD_ShizukuPhoneWindows"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val handler = Handler(Looper.getMainLooper())

    @Volatile
    var isActive: Boolean = false
        private set

    private var appContext: Context? = null
    private var window: DisplayWindow? = null

    fun activate(context: Context) {
        val app = context.applicationContext
        appContext = app
        // DisplayWindow 用 Instances 取默认屏/电源服务；App 进程没有 hook 入口，需要显式初始化。
        Instances.init(app)
        TipUtil.init(app)
        isActive = true
        RouteAuditLog.log("shizuku phone windows activated")
    }

    fun deactivate() {
        isActive = false
        val w = window
        window = null
        if (w != null) scope.launch { w.onDestroyPromptly() }
        RouteAuditLog.log("shizuku phone windows deactivated")
    }

    fun onDisplayReady(context: Context, displayId: Int, width: Int, height: Int, dpi: Int) {
        if (!isActive || displayId == Display.INVALID_DISPLAY) return
        val app = appContext ?: context.applicationContext.also { activate(it) }
        val config = SharedPreferencesAccess.openForHooks(app, AADisplayConfig.ConfigName)
        val host = ShizukuPhoneWindowHost(displayId, dpi)
        scope.launch {
            val old = window
            window = null
            old?.onDestroyPromptly()
            val w = DisplayWindow(
                CommonContextWrapper.createAppCompatContext(app),
                host,
                width,
                height,
                dpi,
                config,
            )
            window = w
            w.onResume(width, height)
            // MIUI 会在窗口创建时把 SYSTEM_ALERT_WINDOW 改回 ignore（Reject top-s）。
            // 等一帧后再用 Shizuku 重新授权，WMS 收到 appop 变化会把已存在的窗口放出来。
            scheduleOverlayRecovery(app, attempts = 2)
        }
    }

    /**
     * 悬浮窗 appop 自愈：MIUI 可能在任何一次窗口创建/重装后收回权限。
     * 只对已经启用 Shizuku 后端的场景生效；失败只提示，不反复弹。
     */
    fun ensureOverlayPermission(context: Context, notify: Boolean = false) {
        val app = context.applicationContext
        if (runCatching { Settings.canDrawOverlays(app) }.getOrDefault(false)) return
        val svc = ShizukuCoreClient.service ?: return
        Thread({
            val ok = runCatching {
                svc.testCode(ShizukuTestCode.overlayAllow(app.packageName))
                true
            }.getOrDefault(false)
            val granted = runCatching { Settings.canDrawOverlays(app) }.getOrDefault(false)
            RouteAuditLog.log("overlay permission regrant ok=$ok granted=$granted")
            if (!granted && notify) {
                handler.post {
                    runCatching { TipUtil.showToast("悬浮窗权限被系统收回，请到设置中授权") }
                }
            }
        }, "aad-overlay-grant").start()
    }

    private fun scheduleOverlayRecovery(context: Context, attempts: Int) {
        if (attempts <= 0) return
        handler.postDelayed({
            if (!isActive) return@postDelayed
            if (runCatching { Settings.canDrawOverlays(context) }.getOrDefault(false)) {
                return@postDelayed
            }
            ensureOverlayPermission(context, notify = attempts == 1)
            scheduleOverlayRecovery(context, attempts - 1)
        }, 1_500L)
    }

    fun onSessionEnd() {
        if (!isActive) return
        val w = window ?: return
        scope.launch {
            w.onDestroy {
                if (window === w) window = null
            }
        }
    }

    private class ShizukuPhoneWindowHost(
        private val id: Int,
        private val dpi: Int,
    ) : PhoneWindowHost {
        override val displayId: Int get() = id
        override val densityDpi: Int get() = dpi

        override fun onPressKey(keyCode: Int) {
            CoreApi.pressKey(keyCode)
        }

        override fun startLauncher() {
            CoreApi.startLauncher()
        }

        override fun moveSecondTaskToFront() {
            CoreApi.moveSecondTaskToFront()
        }

        override fun onTouch(event: MotionEvent) {
            CoreApi.touch(event)
        }

        override fun addMirror(surfaceControl: SurfaceControl) {
            CoreApi.addMirror(surfaceControl)
        }

        override fun removeMirror(surfaceControl: SurfaceControl) {
            CoreApi.removeMirror(surfaceControl)
        }

        override fun getRecentTaskForWindow(withSnapshot: Boolean): RecentTask = CoreApi.getRecentTask()
    }
}
