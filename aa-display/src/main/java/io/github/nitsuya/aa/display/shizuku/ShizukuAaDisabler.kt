package io.github.nitsuya.aa.display.shizuku

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.SystemClock
import android.util.Log
import com.topjohnwu.superuser.Shell
import io.github.nitsuya.aa.display.PrivilegeState
import io.github.nitsuya.aa.display.aap.AapConsts
import io.github.nitsuya.aa.display.aap.AapEgressService
import io.github.nitsuya.aa.display.util.AADisplayConfig
import io.github.nitsuya.aa.display.util.RouteAuditLog
import io.github.nitsuya.aa.display.util.SharedPreferencesAccess
import java.util.concurrent.Executors

/**
 * Shizuku 后端下的 Android Auto 避让。
 *
 * 没有 LSPosed 模块时，AA 的无线 setup 不会被 WSEM 拦截，可能先占住车机的
 * RFCOMM/Wi-Fi，导致 AAP 自动连接失败。这里在“Shizuku 后端 + AAP 路线”时
 * 用 UserService(shell) 执行 `pm suspend` 临时挂起 AA；退出该组合时 `pm unsuspend`。
 *
 * 只恢复本模块执行过 `pm suspend` 的状态：如果 AA 在开启本功能前就已经被用户
 * 禁用/挂起，不会接管，也不会在退出时擅自启用。
 *
 * Root 路径不执行挂起；但如果上一次 Shizuku 会话留下了 suspend 状态、而模块/Root
 * 已经恢复，则用 root 兜底恢复一次，避免 AA 永久不可用。
 */
object ShizukuAaDisabler {
    private const val TAG = "AAD_ShizukuAa"
    private const val GEARHEAD_PACKAGE = "com.google.android.projection.gearhead"
    private const val KEY_DISABLED_BY_US = "ShizukuAaDisabledByUs"

    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "aad-shizuku-aa").apply { isDaemon = true }
    }

    /** 异步同步一次；可在主线程调用。 */
    fun sync(context: Context) {
        val appContext = context.applicationContext
        executor.execute {
            runCatching { syncNow(appContext) }
                .onFailure {
                    Log.w(TAG, "sync failed", it)
                    RouteAuditLog.log("shizuku AA sync failed", it)
                }
        }
    }

    private fun syncNow(context: Context) {
        PrivilegeState.invalidate()
        val prefs = SharedPreferencesAccess.openForHooks(context, AADisplayConfig.ConfigName)
        val wantDisable = AADisplayConfig.ShizukuDisableAa.get(prefs)
        val route = AapEgressService.route(context)
        val shizuku = PrivilegeState.isShizuku()
        val owned = prefs.getBoolean(KEY_DISABLED_BY_US, false)
        val shouldDisable = wantDisable && shizuku && route == AapConsts.ROUTE_AAP

        if (shouldDisable) {
            if (isAaSuspended(context)) {
                if (!owned) Log.i(TAG, "AA already suspended (not by us); leave as-is")
                else Log.i(TAG, "AA already suspended by us")
                return
            }
            if (isAaDisabled(context)) {
                Log.i(TAG, "AA disabled by user; treat as already blocked")
                return
            }
            if (setEnabled(context, false)) {
                prefs.edit().putBoolean(KEY_DISABLED_BY_US, true).commit()
                RouteAuditLog.log("shizuku AA: suspended for AAP (uid=${ShizukuSupport.uid()})")
                Log.i(TAG, "Android Auto suspended for Shizuku AAP")
            } else {
                Log.w(TAG, "suspend Android Auto failed")
                RouteAuditLog.log("shizuku AA: suspend failed")
            }
            return
        }

        if (!owned) return

        val restored = if (shizuku) {
            // Shizuku 后端已选中时不要把 root 当兜底：服务还没 bind 就交给
            // ShizukuCoreBootstrap 的“backend ready”同步重试。
            if (ShizukuCoreClient.service == null) {
                Log.i(TAG, "waiting for Shizuku service before restoring AA")
                return
            }
            setEnabled(context, true)
        } else {
            // 模块/Root 已恢复（或既无模块也无 Shizuku）时，用 root 恢复一次，
            // 避免上一次 Shizuku 会话把 AA 永久留成 suspended。
            setEnabledViaRoot(context, true)
        }
        if (restored) {
            prefs.edit().putBoolean(KEY_DISABLED_BY_US, false).commit()
            RouteAuditLog.log("shizuku AA: restored (unsuspend)")
            Log.i(TAG, "Android Auto unsuspended")
        } else {
            val root = runCatching { Shell.getShell().isRoot }.getOrDefault(false)
            Log.w(TAG, "restore Android Auto failed (shizuku=$shizuku root=$root)")
            RouteAuditLog.log("shizuku AA: restore failed (shizuku=$shizuku root=$root)")
        }
    }

    /** AA 是否处于 suspend 状态（本模块的避让手段）。 */
    private fun isAaSuspended(context: Context): Boolean = runCatching {
        context.packageManager.isPackageSuspended(GEARHEAD_PACKAGE)
    }.getOrElse {
        runCatching {
            val pm = context.packageManager
            (pm.getApplicationInfo(GEARHEAD_PACKAGE, 0).flags and ApplicationInfo.FLAG_SUSPENDED) != 0
        }.getOrDefault(false)
    }

    /** 用户自己禁用 AA 的情况；此时不需要再 suspend，也不在退出时启用。 */
    private fun isAaDisabled(context: Context): Boolean = runCatching {
        val setting = context.packageManager.getApplicationEnabledSetting(GEARHEAD_PACKAGE)
        setting == PackageManager.COMPONENT_ENABLED_STATE_DISABLED_USER ||
            setting == PackageManager.COMPONENT_ENABLED_STATE_DISABLED
    }.getOrDefault(false)

    private fun setEnabled(context: Context, enabled: Boolean): Boolean {
        val service = ShizukuCoreClient.service ?: return false
        val sent = runCatching {
            service.testCode(if (enabled) ShizukuTestCode.aaEnable() else ShizukuTestCode.aaDisable())
            true
        }.onFailure { Log.w(TAG, "testCode aa failed enabled=$enabled", it) }
            .getOrDefault(false)
        if (!sent) return false
        return waitForAaSuspended(context, suspended = !enabled)
    }

    private fun setEnabledViaRoot(context: Context, enabled: Boolean): Boolean {
        val shell = runCatching { Shell.getShell() }.getOrNull() ?: return false
        if (!shell.isRoot) return false
        val cmd = if (enabled) {
            "pm unsuspend --user 0 $GEARHEAD_PACKAGE"
        } else {
            "pm suspend --user 0 $GEARHEAD_PACKAGE"
        }
        val result = runCatching { shell.newJob().add(cmd).exec() }.getOrNull() ?: return false
        if (!result.isSuccess) return false
        return waitForAaSuspended(context, suspended = !enabled)
    }

    private fun waitForAaSuspended(
        context: Context,
        suspended: Boolean,
        timeoutMs: Long = 2_000L,
    ): Boolean {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (true) {
            if (isAaSuspended(context) == suspended) return true
            if (SystemClock.elapsedRealtime() >= deadline) return false
            try {
                Thread.sleep(150L)
            } catch (_: InterruptedException) {
                return false
            }
        }
    }
}
