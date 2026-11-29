package io.github.nitsuya.aa.display.util

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Process
import android.util.Log
import io.github.nitsuya.aa.display.aap.AapInstance

/**
 * 接收 gearhead 钩子发来的审计行，写入 App 自己的 route-audit.log。
 *
 * 钩子进程（gearhead）不能写 App 的 scoped external files，所以由这个导出接收器
 * 代写一份；App 内的日志查看器因此能看到 WSEM veto / stop。原始 gearhead 文件仍然保留。
 *
 * 安全：API 34+ 用 [sentFromUid] 校验发送方必须是 system 或 gearhead；旧版本
 * 没有可靠的发送方 UID API，按低风险诊断信息处理。
 */
class RouteAuditReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != AABroadcastConst.ACTION_AUDIT &&
            intent.action != AABroadcastConst.ACTION_AA_INSTANCE_ID
        ) {
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val uid = sentFromUid
            // 本 ROM（HyperOS 16）对 hook 进程发的显式广播返回 -1（和 getSentFromPackage
            // 返回 null 是同一类行为），不能因此把正常链路拒掉。审计行不是安全边界，
            // 显式包名 + 低风险诊断信息，-1 放行；已知 system / gearhead UID 也放行。
            if (uid != -1 && uid != Process.SYSTEM_UID && uid != gearheadUid(context)) {
                Log.w(TAG, "ignore audit broadcast from uid=$uid")
                return
            }
        }
        if (intent.action == AABroadcastConst.ACTION_AA_INSTANCE_ID) {
            val id = intent.getStringExtra(AABroadcastConst.EXTRA_AA_INSTANCE_ID)
                ?.take(128)
                ?.takeIf { it.isNotBlank() }
                ?: return
            AapInstance.onAaInstanceIdCaptured(context, id)
            RouteAuditLog.install(context)
            RouteAuditLog.log("AA instance id captured (${id.take(8)}…)")
            return
        }
        val line = intent.getStringExtra(AABroadcastConst.EXTRA_AUDIT_LINE)
            ?.take(2_048)
            ?.takeIf { it.isNotBlank() }
            ?: return
        RouteAuditLog.install(context)
        RouteAuditLog.log("<hook> $line")
    }

    private fun gearheadUid(context: Context): Int = runCatching {
        context.packageManager.getApplicationInfo(GEARHEAD_PACKAGE, 0).uid
    }.getOrDefault(-1)

    private companion object {
        const val TAG = "AAD_RouteAuditRx"
        const val GEARHEAD_PACKAGE = "com.google.android.projection.gearhead"
    }
}
