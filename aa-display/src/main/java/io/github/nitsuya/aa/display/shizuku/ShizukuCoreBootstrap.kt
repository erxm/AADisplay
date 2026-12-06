package io.github.nitsuya.aa.display.shizuku

import android.content.Context
import io.github.nitsuya.aa.display.PrivilegeState
import io.github.nitsuya.aa.display.aap.AapConsts
import io.github.nitsuya.aa.display.aap.AapProjectionPower
import io.github.nitsuya.aa.display.clearShizukuCoreBackend
import io.github.nitsuya.aa.display.util.AADisplayConfig
import io.github.nitsuya.aa.display.util.RouteAuditLog
import io.github.nitsuya.aa.display.util.SharedPreferencesAccess

/**
 * AAP + Shizuku 后端的启动入口。
 *
 * 只在模块 App 进程调用；gearhead/system_server 里的 CoreApi 仍然走原来的
 * system_server binder。这样同一个 APK 既能作为 LSPosed 模块运行，也能在
 * 没有 LSPosed 的设备上以 Shizuku shell 身份运行。
 */
object ShizukuCoreBootstrap {
    @Volatile
    private var started = false

    fun onBinderDead() {
        started = false
        PrivilegeState.invalidate()
        clearShizukuCoreBackend()
        AapProjectionPower.setPolicy(null)
        ShizukuPhoneWindows.deactivate()
        RouteAuditLog.log("shizuku binder dead: backend reset")
    }

    fun maybeStart(context: Context) {
        val appContext = context.applicationContext
        // 模块/root 可用时绝不初始化 Shizuku 后端；root 路线保持 Root 基线行为。
        if (PrivilegeState.isRoot()) {
            clearShizukuCoreBackend()
            AapProjectionPower.setPolicy(null)
            ShizukuPhoneWindows.deactivate()
            RouteAuditLog.log("shizuku backend skipped: root/module backend active")
            return
        }
        val prefs = SharedPreferencesAccess.openForHooks(appContext, AADisplayConfig.ConfigName)
        val route = AADisplayConfig.AapRoute.get(prefs)
        val running = ShizukuSupport.isRunning()
        val granted = ShizukuSupport.isGranted()
        android.util.Log.i(
            "AAD_ShizukuBootstrap",
            "maybeStart route=$route running=$running granted=$granted started=$started service=${ShizukuCoreClient.service != null}",
        )
        if (route != AapConsts.ROUTE_AAP) {
            AapProjectionPower.setPolicy(null)
            ShizukuPhoneWindows.deactivate()
            return
        }
        if (!running) {
            AapProjectionPower.setPolicy(null)
            ShizukuPhoneWindows.deactivate()
            RouteAuditLog.log("shizuku backend skipped: Shizuku not running")
            return
        }
        if (!granted) {
            AapProjectionPower.setPolicy(null)
            ShizukuPhoneWindows.deactivate()
            RouteAuditLog.log("shizuku backend skipped: permission not granted")
            return
        }
        if (started && ShizukuCoreClient.service != null) return

        started = true
        AapProjectionPower.setPolicy(ShizukuProjectionPower)
        ShizukuPhoneWindows.activate(appContext)
        ShizukuConfigSnapshot.write(appContext)
        RouteAuditLog.log(
            "shizuku backend start: uid=${ShizukuSupport.uid()} " +
                "version=${rikka.shizuku.Shizuku.getVersion()}"
        )
        ShizukuCoreClient.bindCore(appContext) { svc ->
            if (svc == null) {
                started = false
                clearShizukuCoreBackend()
                AapProjectionPower.setPolicy(null)
                ShizukuPhoneWindows.deactivate()
                RouteAuditLog.log("shizuku backend bind failed: ${ShizukuCoreClient.lastError}")
            } else {
                RouteAuditLog.log("shizuku backend ready: ${ShizukuCoreClient.describe(svc)}")
                // 后端就绪后按当前设置/路线同步 Android Auto 避让状态。
                ShizukuAaDisabler.sync(appContext)
                // 启动后先补一次悬浮窗 appop；MIUI 可能在启动/重装时清掉。
                ShizukuPhoneWindows.ensureOverlayPermission(appContext)
                // 加入省电白名单，避免息屏后 MIUI GreezeManager 冻结 App。
                Thread({
                    runCatching {
                        svc.testCode(ShizukuTestCode.batteryAllow(appContext.packageName))
                    }.onFailure {
                        RouteAuditLog.log("battery whitelist failed", it)
                    }
                }, "aad-battery-whitelist").start()
            }
        }
    }

    fun onPermissionGranted(context: Context) {
        started = false
        PrivilegeState.invalidate()
        maybeStart(context)
    }
}
