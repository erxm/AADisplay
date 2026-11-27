package io.github.nitsuya.aa.display.util

import android.content.Context
import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper
import android.system.Os
import android.util.Log
import java.io.File

object SharedPreferencesAccess {
    private const val HookPreferencesReadyVersionKey = "__AADisplayHookPreferencesReadyVersion"
    private const val TAG = "AADisplayPrefs"
    private const val READABLE_MODE = 420 // 0644

    // PreferenceManager / SharedPreferences.apply() 是异步写盘；写完可能重建文件、
    // 把刚设好的权限冲回 0600/0666。写完补两次 chmod 兜底这种竞态。
    private val retryHandler by lazy { Handler(Looper.getMainLooper()) }

    fun openForHooks(context: Context, name: String): SharedPreferences {
        // App 自己读写一律 MODE_PRIVATE；对 hook 的可读权限由 [makeReadableForHooks]
        // 在每次写入后显式放宽为 0644（只读），不再使用 WORLD_READABLE 创建 0666 文件。
        return context.getSharedPreferences(name, Context.MODE_PRIVATE)
    }

    /**
     * PreferenceManager 只接受一个 mode 常量，且在内部 getSharedPreferences 时才抛
     * SecurityException（LSPosed 未激活时 MODE_WORLD_READABLE 在 N+ 上不被允许），
     * 无法就地 catch。这里先探测一次，把可用的 mode 交给 PreferenceManager。
     */
    fun resolveModeForHooks(context: Context, name: String): Int {
        // PreferenceManager 也走私有模式；写完后由本类补一次 0644，legacy XSharedPreferences 仍可读。
        return Context.MODE_PRIVATE
    }

    fun makeReadableForHooks(context: Context, name: String): Boolean {
        val ok = commitMarkerAndRelax(context, name)
        val app = context.applicationContext
        retryHandler.postDelayed({ relaxPermissions(app, name, verbose = false) }, 500)
        retryHandler.postDelayed({ relaxPermissions(app, name, verbose = false) }, 2000)
        return ok
    }

    private fun commitMarkerAndRelax(context: Context, name: String): Boolean {
        return try {
            val prefs = context.getSharedPreferences(name, Context.MODE_PRIVATE)
            val committed = prefs.edit()
                .putInt(HookPreferencesReadyVersionKey, 1)
                .commit()
            committed && relaxPermissions(context, name, verbose = true)
        } catch (_: SecurityException) {
            relaxPermissions(context, name, verbose = true)
        }
    }

    private fun relaxPermissions(context: Context, name: String, verbose: Boolean): Boolean {
        val dataDir = File(context.applicationInfo.dataDir)
        val prefsDir = File(dataDir, "shared_prefs")
        val prefsFile = File(prefsDir, "$name.xml")

        var ok = ensureExecutable(dataDir)
        if (prefsDir.exists()) {
            ok = ensureExecutable(prefsDir) && ok
        }
        if (!prefsFile.exists()) {
            if (verbose) Log.i(TAG, "makeReadable name=$name missing (no file yet)")
            return ok
        }

        val before = currentMode(prefsFile)
        // 其他人只读，写权限只留给 App 自己。配置文件里有会被 root shell 执行的命令
        // 字段，0666 会让能穿过 dataDir/shared_prefs 的第三方 App 注入命令。
        // File.setWritable(true, true) 在部分固件上不生效，直接 chmod。
        ok = runCatching { Os.chmod(prefsFile.absolutePath, READABLE_MODE) }.isSuccess && ok
        val after = currentMode(prefsFile)
        if (verbose || !ok || before != "644" || after != "644") {
            // 只输出权限位，不含配置内容。
            Log.i(TAG, "makeReadable name=$name ok=$ok before=$before after=$after")
        }
        return ok
    }

    private fun currentMode(file: File): String {
        return runCatching {
            Integer.toOctalString((Os.stat(file.absolutePath).st_mode and 0x1FF).toInt())
        }.getOrDefault("stat-failed")
    }

    private fun ensureExecutable(file: File): Boolean {
        return file.exists() && (file.setExecutable(true, false) || file.canExecute())
    }
}
