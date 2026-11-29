// 跳过 WifiNetworkSpecifier 首次的“连接到此设备”系统弹窗。
// Android 只对已保存/已批准的网络静默加入；AARE #254 用 Shizuku 执行
// `cmd wifi network-requests-set-user-approved <pkg> yes` 在请求期间临时批准，
// 收到结果后再 `... no` 撤销。本模块已有 root，走同一条命令。
package io.github.nitsuya.aa.display.aap.wireless

import android.content.Context
import android.util.Log
import com.topjohnwu.superuser.Shell
import io.github.nitsuya.aa.display.util.AADisplayConfig
import io.github.nitsuya.aa.display.util.RouteAuditLog
import io.github.nitsuya.aa.display.util.SharedPreferencesAccess

internal object WifiApproval {
    private const val TAG = "AADisplayWifiApproval"

    /** true 表示已用 root 批准；调用方在请求结束后应 [revoke]。 */
    fun approve(context: Context): Boolean = setUserApproved(context, true)

    fun revoke(context: Context): Boolean = setUserApproved(context, false)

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
                val out = result.out.joinToString(" | ").take(200)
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
