package io.github.nitsuya.aa.display.xposed

import android.content.Context
import android.os.Process
import android.util.Log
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

    private val lock = Any()
    private val format = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US)

    @Synchronized
    fun install(context: Context, process: String) {
        if (file != null) return
        processName = process
        val dir = context.getExternalFilesDir(null) ?: run {
            Log.w(TAG, "no external files dir for $process; audit disabled")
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

    fun log(message: String) {
        val line = synchronized(lock) {
            "${format.format(Date())} [$processName pid ${Process.myPid()}] $message"
        }
        Log.i(TAG, line)
        val target = file ?: return
        synchronized(lock) {
            runCatching { target.appendText(line + "\n") }
                .onFailure { Log.w(TAG, "audit append failed", it) }
        }
    }
}
