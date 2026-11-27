package io.github.nitsuya.aa.display.aap

import android.content.Context
import com.topjohnwu.superuser.Shell
import io.github.nitsuya.aa.display.util.AADisplayConfig
import io.github.nitsuya.aa.display.util.RouteAuditLog
import io.github.nitsuya.aa.display.util.SharedPreferencesAccess
import java.io.File

/**
 * AAP 路线的 root 常驻守护。
 *
 * 背景：HyperOS 会阻止后台广播冷启动 App，manifest 蓝牙接收器在 App 已死/被冻结时
 * 不可靠。这里用 root 起一个独立 keeper（/data/adb/aadisplay/aap-keeper.sh）：
 * - 每 30 秒检查 AapEgressService 是否在跑，不在就用 root `am start-foreground-service` 拉起；
 * - 读取 AapRoute / AapEnabled / AapRootKeepAlive，切回原版或关闭开关后自行退出；
 * - 写入 /data/adb/service.d 启动脚本，重启后 boot 时先等待 /data/data 解锁可读，再拉起服务。
 *
 * 注意：AapEgressService 本身仍以 App uid 运行（Android Service 不能跑在 uid 0）；
 * "root 身份"指的是这个独立守护进程。写入的是 /data/adb，不碰系统分区。
 */
object AapRootKeeper {
    private const val KEEPER_DIR = "/data/adb/aadisplay"
    private const val KEEPER_PATH = "$KEEPER_DIR/aap-keeper.sh"
    private const val BOOT_PATH = "/data/adb/service.d/aadisplay-aap-keeper.sh"
    private const val PID_FILE = "/data/local/tmp/aadisplay-aap-keeper.pid"

    fun sync(context: Context) {
        val appContext = context.applicationContext
        Thread({
            runCatching {
                RouteAuditLog.install(appContext)
                val route = AapEgressService.route(appContext)
                val auto = AapEgressService.autoConnectEnabled(appContext)
                val keep = AADisplayConfig.AapRootKeepAlive.get(
                    SharedPreferencesAccess.openForHooks(appContext, AADisplayConfig.ConfigName)
                )
                RouteAuditLog.log("root keeper sync: route=$route auto=$auto keep=$keep")
                if (route == AapConsts.ROUTE_AAP && auto && keep) {
                    start(appContext)
                } else {
                    stop(removeBoot = !keep)
                }
            }.onFailure {
                RouteAuditLog.log("root keeper sync failed", it)
            }
        }, "aad-root-keeper-sync").start()
    }

    /** 用户主动停止 AAP 时只杀当前 keeper，不删 boot 脚本。 */
    fun stopNow(context: Context) {
        val appContext = context.applicationContext
        Thread({
            runCatching {
                RouteAuditLog.install(appContext)
                stop(removeBoot = false)
            }.onFailure { RouteAuditLog.log("root keeper stopNow failed", it) }
        }, "aad-root-keeper-stop").start()
    }

    private fun start(context: Context) {
        val keeperLocal = File(context.filesDir, "aap-keeper.sh")
        val bootLocal = File(context.filesDir, "aap-keeper-boot.sh")
        keeperLocal.writeText(
            context.assets.open("aap-root-keeper.sh").bufferedReader().use { it.readText() }
        )
        bootLocal.writeText(
            context.assets.open("aap-root-keeper-boot.sh").bufferedReader().use { it.readText() }
        )

        val shell = Shell.getShell()
        if (!shell.isRoot) {
            RouteAuditLog.log("root keeper: no root; skip")
            return
        }
        val result = shell.newJob()
            .add("mkdir -p $KEEPER_DIR /data/adb/service.d")
            .add("cp '${keeperLocal.absolutePath}' $KEEPER_PATH")
            .add("cp '${bootLocal.absolutePath}' $BOOT_PATH")
            .add("chmod 700 $KEEPER_PATH $BOOT_PATH")
            .add(
                "if [ -f $PID_FILE ]; then OLD=\$(cat $PID_FILE); " +
                    "if tr '\\0' ' ' < /proc/\$OLD/cmdline 2>/dev/null | grep -q aap-keeper.sh; " +
                    "then kill \$OLD 2>/dev/null; fi; fi"
            )
            .add(
                "if command -v setsid >/dev/null 2>&1; " +
                    "then (setsid sh $KEEPER_PATH </dev/null >/dev/null 2>&1 &); " +
                    "else (nohup sh $KEEPER_PATH </dev/null >/dev/null 2>&1 &); fi"
            )
            .exec()
        RouteAuditLog.log(
            "root keeper start: ok=${result.isSuccess} code=${result.code} " +
                "out=${result.out.joinToString(" | ").take(300)} " +
                "err=${result.err.joinToString(" | ").take(300)}"
        )
    }

    private fun stop(removeBoot: Boolean) {
        val shell = Shell.getShell()
        if (!shell.isRoot) {
            RouteAuditLog.log("root keeper stop: no root")
            return
        }
        val job = shell.newJob().add(
            "if [ -f $PID_FILE ]; then OLD=\$(cat $PID_FILE); " +
                "if tr '\\0' ' ' < /proc/\$OLD/cmdline 2>/dev/null | grep -q aap-keeper.sh; " +
                "then kill \$OLD 2>/dev/null; fi; rm -f $PID_FILE; fi"
        )
        if (removeBoot) job.add("rm -f $BOOT_PATH")
        val result = job.exec()
        RouteAuditLog.log(
            "root keeper stop: ok=${result.isSuccess} removeBoot=$removeBoot"
        )
    }
}
