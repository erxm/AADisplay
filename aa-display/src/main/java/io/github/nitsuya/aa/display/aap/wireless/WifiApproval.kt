// 跳过 WifiNetworkSpecifier 的“连接到此设备”系统弹窗。
// Android 只对已保存/已批准的网络静默加入；AARE #254 用 Shizuku 执行
// `cmd wifi network-requests-set-user-approved <pkg> yes` 在请求期间临时批准。
// 本模块已有 root，走同一条命令。
//
// 注意：本 ROM 的 WifiNetworkFactory.mApprovedApp 是一个普通字段，shell 线程写、
// Wi-Fi 线程读，没有同步；如果每次请求前才 yes、请求后立刻 no，第二次及以后的请求
// 可能读到旧的 null 又弹框（2026-12-01 中午实测）。所以这里改成整个 AAP 会话保持
// 批准，服务停止/切回原版时再撤销，并且回读一次 has-user-approved 写进审计日志。
package io.github.nitsuya.aa.display.aap.wireless

import android.content.Context
import android.util.Log
import com.topjohnwu.superuser.Shell
import io.github.nitsuya.aa.display.util.AADisplayConfig
import io.github.nitsuya.aa.display.util.RouteAuditLog
import io.github.nitsuya.aa.display.util.SharedPreferencesAccess

internal object WifiApproval {
    private const val TAG = "AADisplayWifiApproval"

    @Volatile
    private var sessionAlive = false

    @Volatile
    private var sessionApproved = false

    /** 服务 onCreate 同步调用，标记会话开始；随后的 approveSession 在后台线程执行。 */
    fun beginSession() {
        sessionAlive = true
    }

    /** AAP 服务启动时调用：整个会话期间保持批准，避免逐请求写入的可见性竞态。 */
    @Synchronized
    fun approveSession(context: Context): Boolean {
        if (!sessionAlive) return false
        val ok = setUserApproved(context, true)
        // 等待 root 命令期间服务可能已经被销毁：不要在会话结束后留下批准。
        if (!sessionAlive) {
            if (ok) setUserApproved(context, false)
            return false
        }
        sessionApproved = ok
        if (ok) verify(context)
        return ok
    }

    /** 服务停止 / 切回原版时撤销会话批准（即使 approveSession 还没跑完也要撤销）。 */
    @Synchronized
    fun releaseSession(context: Context) {
        sessionAlive = false
        sessionApproved = false
        setUserApproved(context, false)
    }

    /** 保持批准；会话已批准时只是再刷新一次（幂等）。 */
    fun approve(context: Context): Boolean =
        if (sessionAlive) setUserApproved(context, true) else false

    fun revoke(context: Context): Boolean = setUserApproved(context, false)

    /** 回读一次框架状态，确认 root 命令真的生效（仅用于排查）。 */
    private fun verify(context: Context) {
        runCatching {
            val shell = Shell.getShell()
            if (!shell.isRoot) return@runCatching
            val pkg = context.packageName
            val result = shell.newJob()
                .add("cmd wifi network-requests-has-user-approved $pkg")
                .exec()
            val out = (result.out + result.err).joinToString(" | ").take(200)
            Log.i(TAG, "network-requests-has-user-approved pkg=$pkg code=${result.code} out=$out")
            RouteAuditLog.log("wifi approval verify pkg=$pkg code=${result.code} out=$out")
        }.onFailure {
            Log.w(TAG, "network-requests-has-user-approved failed", it)
            RouteAuditLog.log("wifi approval verify failed", it)
        }
    }

    private fun setUserApproved(context: Context, approved: Boolean): Boolean {
        val prefs = SharedPreferencesAccess.openForHooks(context, AADisplayConfig.ConfigName)
        if (!AADisplayConfig.AapRootWifiApproval.get(prefs)) return false
        RouteAuditLog.install(context)
        val value = if (approved) "yes" else "no"
        return runCatching {
            val shell = Shell.getShell()
            if (!shell.isRoot) {
                Log.w(TAG, "root unavailable, cannot set network-requests-user-approved=$value")
                RouteAuditLog.log("wifi approval $value skipped: root unavailable")
                false
            } else {
                val cmd = "cmd wifi network-requests-set-user-approved ${context.packageName} $value"
                val result = shell.newJob().add(cmd).exec()
                val out = (result.out + result.err).joinToString(" | ").take(200)
                Log.i(
                    TAG,
                    "network-requests-set-user-approved $value ok=${result.isSuccess} " +
                        "code=${result.code} out=$out"
                )
                RouteAuditLog.log(
                    "wifi approval $value ok=${result.isSuccess} code=${result.code} out=$out"
                )
                result.isSuccess
            }
        }.onFailure {
            Log.w(TAG, "network-requests-set-user-approved $value failed", it)
            RouteAuditLog.log("wifi approval $value failed", it)
        }.getOrDefault(false)
    }
}
