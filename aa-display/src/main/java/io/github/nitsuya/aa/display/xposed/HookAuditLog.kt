package io.github.nitsuya.aa.display.xposed

import android.content.Context
import android.content.Intent
import android.os.Process
import android.os.SystemClock
import android.util.Log
import io.github.nitsuya.aa.display.BuildConfig
import io.github.nitsuya.aa.display.util.AABroadcastConst
import io.github.nitsuya.aa.display.util.AADisplayConfig
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * gearhead 进程侧的内审日志。
 *
 * 远程 adb 经常在车机连上后被车机 Wi-Fi 挤掉，logcat 也会轮转；WSEM 门禁有没有
 * 真的触发、停止旧会话是否成功，必须留下设备内证据。写到 gearhead 自己的
 * 外部 files 目录（adb pull）：
 *
 * `/sdcard/Android/data/com.google.android.projection.gearhead/files/aadisplay-route-audit-<process>.log`
 *
 * 每个进程一个文件，避免 :car/:projection/:shared 并发写同一文件互相踩行。
 */
object HookAuditLog {
    private const val TAG = "AAD_HookAudit"
    private const val MAX_BYTES = 512 * 1024L

    @Volatile
    private var file: File? = null

    @Volatile
    private var processName: String = ""

    @Volatile
    private var context: Context? = null

    private val lock = Any()
    private val format = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US)

    /** 配置是 Binder 实时值；每条日志都读一次太浪费，缓存 1s。 */
    @Volatile
    private var enabledCached = true
    @Volatile
    private var enabledCachedAt = 0L

    /**
     * 广播节流。App 进程已死时，HyperOS 会对每次广播打一条
     * `Unable to launch app ... for broadcast`；钩子进程启动时锚点日志是一串，
     * 逐条广播会把系统日志刷满并反复尝试唤醒 App。文件仍然逐条写，只限制广播频率。
     */
    private const val BROADCAST_MIN_INTERVAL_MS = 2_000L
    @Volatile
    private var lastBroadcastAt = 0L

    @Synchronized
    fun install(context: Context, process: String) {
        this.context = context.applicationContext
        if (file != null) return
        processName = process
        val dir = context.getExternalFilesDir(null) ?: run {
            Log.w(TAG, "no external files dir for $process; audit file disabled")
            return
        }
        val safeProcess = process.replace(':', '_').replace('/', '_')
        val target = File(dir, "aadisplay-route-audit-$safeProcess.log")
        if (target.exists() && target.length() > MAX_BYTES) {
            runCatching { target.renameTo(File(dir, target.name + ".old")) }
        }
        file = target
        log("hook process start pid=${Process.myPid()}")
    }

    private fun isEnabled(): Boolean {
        val now = SystemClock.elapsedRealtime()
        if (now - enabledCachedAt < 1_000L) return enabledCached
        val value = runCatching {
            AADisplayConfig.RouteAudit.get(HookPreferences.get())
        }.getOrDefault(true)
        enabledCached = value
        enabledCachedAt = now
        return value
    }

    /** 把 AA 的 instance_id 发给模块 App（不节流：一个车机连接只抓一次）。 */
    fun sendInstanceId(id: String) {
        val ctx = context ?: return
        runCatching {
            ctx.sendBroadcast(
                Intent(AABroadcastConst.ACTION_AA_INSTANCE_ID).apply {
                    setPackage(BuildConfig.APPLICATION_ID)
                    putExtra(AABroadcastConst.EXTRA_AA_INSTANCE_ID, id)
                }
            )
        }.onFailure { Log.w(TAG, "instance id broadcast failed", it) }
    }

    fun log(message: String) {
        if (!isEnabled()) return
        val line = synchronized(lock) {
            "${format.format(Date())} [$processName pid ${Process.myPid()}] $message"
        }
        Log.i(TAG, line)
        // 同时发给模块 App，App 内的日志查看器才能看到钩子事件；
        // 原始文件仍保留，远程 adb 掉线时可 adb pull。App 已死时系统无法冷启动，
        // 逐条广播只会刷 `Unable to launch`，所以这里做 2s 节流（文件仍逐条写）。
        val now = SystemClock.elapsedRealtime()
        if (now - lastBroadcastAt >= BROADCAST_MIN_INTERVAL_MS) {
            lastBroadcastAt = now
            context?.let { ctx ->
                runCatching {
                    ctx.sendBroadcast(
                        Intent(AABroadcastConst.ACTION_AUDIT).apply {
                            setPackage(BuildConfig.APPLICATION_ID)
                            putExtra(AABroadcastConst.EXTRA_AUDIT_LINE, line)
                        }
                    )
                }.onFailure { Log.w(TAG, "audit broadcast failed", it) }
            }
        }
        val target = file ?: return
        synchronized(lock) {
            runCatching { target.appendText(line + "\n") }
                .onFailure { Log.w(TAG, "audit append failed", it) }
        }
    }
}
