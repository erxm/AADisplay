package io.github.nitsuya.aa.display.util

import android.content.Context
import android.content.SharedPreferences
import android.os.Process
import android.util.Log
import io.github.nitsuya.aa.display.BuildConfig
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * App 侧路线审计日志。
 *
 * 为什么需要它：车机连上时远程 adb 经常被车机 Wi-Fi 挤掉，logcat 也会在几十分钟内
 * 轮转掉。把自动连接的关键步骤直接写到外部 files 目录，下车后 USB 一拉就能看到
 * “receiver 有没有收到 / UUID 是什么 / 服务有没有起来 / 无线连接失败在哪一步”。
 *
 * 路径（adb pull）：
 * `/sdcard/Android/data/io.github.nitsuya.aa.display/files/route-audit.log`
 */
object RouteAuditLog {
    private const val TAG = "AAD_RouteAudit"
    private const val FILE_NAME = "route-audit.log"
    private const val MAX_BYTES = 512 * 1024L

    @Volatile
    private var file: File? = null

    @Volatile
    private var prefs: SharedPreferences? = null

    private val lock = Any()
    private val format = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US)

    @Synchronized
    fun install(context: Context, source: String = "app") {
        val appContext = context.applicationContext
        if (prefs == null) {
            prefs = SharedPreferencesAccess.openForHooks(appContext, AADisplayConfig.ConfigName)
        }
        if (file != null) return
        val dir = appContext.getExternalFilesDir(null) ?: appContext.filesDir
        val target = File(dir, FILE_NAME)
        if (target.exists() && target.length() > MAX_BYTES) {
            runCatching { target.renameTo(File(dir, "$FILE_NAME.old")) }
        }
        file = target
        log("----- $source process start pid=${Process.myPid()} version=${BuildConfig.VERSION_NAME} -----")
    }

    /** 设置里的「记录路线日志」开关；默认关，排查时再打开。 */
    fun isEnabled(): Boolean = runCatching {
        AADisplayConfig.RouteAudit.get(prefs)
    }.getOrDefault(false)

    fun filePath(): String? = file?.absolutePath

    fun readLog(): String = file?.let { target ->
        runCatching { if (target.exists()) target.readText() else "" }.getOrDefault("")
    } ?: ""

    fun clear(): Boolean = file?.let { target ->
        runCatching { target.writeText("") }.isSuccess
    } ?: false

    fun log(message: String) {
        if (!isEnabled()) return
        val line = synchronized(lock) {
            "${format.format(Date())} [pid ${Process.myPid()}] $message"
        }
        Log.i(TAG, line)
        val target = file ?: return
        synchronized(lock) {
            runCatching { target.appendText(line + "\n") }
                .onFailure { Log.w(TAG, "audit append failed", it) }
        }
    }

    fun log(message: String, t: Throwable) {
        log("$message: ${t.javaClass.simpleName}: ${t.message}")
        Log.w(TAG, message, t)
    }
}
