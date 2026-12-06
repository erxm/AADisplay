package io.github.nitsuya.aa.display.aap

import android.content.Context
import com.topjohnwu.superuser.Shell
import io.github.nitsuya.aa.display.util.AADisplayConfig
import io.github.nitsuya.aa.display.util.RouteAuditLog
import io.github.nitsuya.aa.display.util.SharedPreferencesAccess
import java.io.File
import java.util.concurrent.Executors

/**
 * AAP 路线的 root 常驻守护。
 *
 * 背景：HyperOS 会阻止后台广播冷启动 App，manifest 蓝牙接收器在 App 已死/被冻结时
 * 不可靠。这里用 root 起一个独立 keeper（/data/adb/aadisplay/aap-keeper.sh）：
 * - 每 30 秒检查 AapEgressService 是否在跑，不在就用 root `am start-foreground-service` 拉起；
 * - 读取 AapRoute / AapEnabled / AapRootKeepAlive，切回原版或关闭开关后自行退出；
 * - 写入 /data/adb/service.d 启动脚本，重启后 boot 时先等待 /data/data 完成 FBE 解密、可读后再拉起服务。
 *
 * 注意：AapEgressService 本身仍以 App uid 运行（Android Service 不能跑在 uid 0）；
 * "root 身份"指的是这个独立守护进程。写入的是 /data/adb，不碰系统分区。
 */
object AapRootKeeper {
    private const val KEEPER_DIR = "/data/adb/aadisplay"
    private const val KEEPER_PATH = "$KEEPER_DIR/aap-keeper.sh"
    private const val SERVICE_D = "/data/adb/service.d"
    private const val BOOT_PATH = "$SERVICE_D/aadisplay-aap-keeper.sh"
    private const val PID_FILE = "/data/local/tmp/aadisplay-aap-keeper.pid"

    /** root 操作串行化，避免 Application/路线开关/设置里的并发 sync 互相覆盖。 */
    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "aad-root-keeper").apply { isDaemon = true }
    }

    fun sync(context: Context) {
        val appContext = context.applicationContext
        executor.execute {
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
        }
    }

    /** 用户主动停止 AAP 时只杀当前 keeper，不删 boot 脚本。 */
    fun stopNow(context: Context) {
        val appContext = context.applicationContext
        executor.execute {
            runCatching {
                RouteAuditLog.install(appContext)
                stop(removeBoot = false)
                // keeper 可能在停止前刚发出 am；root 侧杀完后补一次服务停止，
                // 避免用户按了「停止」又被旧 keeper 拉起来。
                AapEgressService.stop(appContext)
                RouteAuditLog.log("root keeper stopNow: service stop requested")
            }.onFailure { RouteAuditLog.log("root keeper stopNow failed", it) }
        }
    }

    private fun start(context: Context) {
        val keeperLocal = File(context.filesDir, "aap-keeper.sh")
        val bootLocal = File(context.filesDir, "aap-keeper-boot.sh")
        keeperLocal.writeText(readShellAsset(context, "aap-root-keeper.sh"))
        bootLocal.writeText(readShellAsset(context, "aap-root-keeper-boot.sh"))

        val shell = Shell.getShell()
        if (!shell.isRoot) {
            RouteAuditLog.log("root keeper: no root; skip")
            return
        }
        val result = shell.newJob()
            .add("mkdir -p $KEEPER_DIR")
            // 原子替换：正在运行的旧 keeper 读的是旧 inode，不会被写到一半的脚本影响。
            .add("cp '${keeperLocal.absolutePath}' $KEEPER_PATH.new && mv -f $KEEPER_PATH.new $KEEPER_PATH")
            .add("chmod 700 $KEEPER_PATH")
            .add(
                "if [ -d $SERVICE_D ]; then " +
                    "cp '${bootLocal.absolutePath}' $BOOT_PATH.new && mv -f $BOOT_PATH.new $BOOT_PATH && " +
                    "chmod 700 $BOOT_PATH && echo boot=service.d; " +
                    "else echo boot=service.d-missing; fi"
            )
            // 旧版本 keeper 可能正在运行且不响应 PID 文件（e8 没有所有权判断）；
            // 按 ps 的精确 argv 杀掉所有 `sh /data/adb/aadisplay/aap-keeper.sh`，
            // 不依赖 /proc cmdline 的 NUL 解析，也不误伤 root shell。
            .add(killKeepersCommand())
            .add("sleep 1")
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

    /** 资产脚本必须是 LF；即使是 core.autocrlf=true 的 Windows checkout 也不能带 CR。 */
    private fun readShellAsset(context: Context, name: String): String =
        context.assets.open(name).bufferedReader().use { it.readText() }
            .replace("\r\n", "\n")

    private fun stop(removeBoot: Boolean) {
        val shell = Shell.getShell()
        if (!shell.isRoot) {
            RouteAuditLog.log("root keeper stop: no root")
            return
        }
        val job = shell.newJob()
            .add(killKeepersCommand())
            .add("rm -f $PID_FILE")
        if (removeBoot) job.add("rm -f $BOOT_PATH")
        val result = job.exec()
        RouteAuditLog.log(
            "root keeper stop: ok=${result.isSuccess} removeBoot=$removeBoot"
        )
    }

    /**
     * 按 `ps -A -o PID,ARGS` 的精确 argv 杀 keeper。
     *
     * 不要用 `/proc/<pid>/cmdline` + tr/sed：本机 toybox 对 `\0`/`\n` 转义行为
     * 不一致，e9 实测两个 keeper 并存（旧 e8 没有 PID 所有权退出）。ps 的字段
     * 解析稳定，且 root shell 自身的 argv 不是 `sh <keeper 路径>`，不会自杀。
     */
    private fun killKeepersCommand(): String =
        "ps -A -o PID,ARGS 2>/dev/null | while read -r P N A; do " +
            "if [ \"\$N\" = 'sh' ] && [ \"\$A\" = '$KEEPER_PATH' ]; then " +
            "kill -9 \$P 2>/dev/null; fi; done"
}
