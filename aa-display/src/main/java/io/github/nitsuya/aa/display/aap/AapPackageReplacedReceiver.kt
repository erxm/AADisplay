package io.github.nitsuya.aa.display.aap

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import io.github.nitsuya.aa.display.util.RouteAuditLog

/**
 * 安装/覆盖安装后把 AAP 常驻守护同步起来。
 *
 * 覆盖安装会 force-stop App，root keeper 也随之退出；如果用户没有手动打开 App，
 * AAP 路线要等到下一次车机蓝牙 ACL 广播才会恢复，主动找车机的功能也就不会运行。
 * MY_PACKAGE_REPLACED 只发给本包，收到后重新部署 keeper，由它拉起前台服务。
 */
class AapPackageReplacedReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        RouteAuditLog.install(context)
        RouteAuditLog.log("package replaced; resync AAP root keeper")
        runCatching { AapRootKeeper.sync(context) }
            .onFailure { Log.w("AADisplay_AapPackage", "resync keeper failed", it) }
    }
}
