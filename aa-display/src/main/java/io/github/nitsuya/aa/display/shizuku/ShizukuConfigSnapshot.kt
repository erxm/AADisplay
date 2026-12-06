package io.github.nitsuya.aa.display.shizuku

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import io.github.nitsuya.aa.display.util.AADisplayConfig
import io.github.nitsuya.aa.display.util.RouteAuditLog
import io.github.nitsuya.aa.display.util.SharedPreferencesAccess
import org.json.JSONObject
import java.io.File

/**
 * App -> Shizuku UserService 的配置快照。
 *
 * UserService 以 shell 身份运行，读不到 App 私有 SharedPreferences。这里把
 * UserService 真正需要的少量键写到 App 的外部 files 目录（shell 可读），
 * UserService 每次建屏时重新读取，避免额外维护 AIDL 配置接口。
 */
object ShizukuConfigSnapshot {
    const val FILE_NAME = "aad-shizuku-config.json"

    fun file(context: Context): File? =
        context.getExternalFilesDir(null)?.let { File(it, FILE_NAME) }

    fun write(context: Context) {
        val appContext = context.applicationContext
        val prefs = SharedPreferencesAccess.openForHooks(appContext, AADisplayConfig.ConfigName)
        val launcherConfigured = AADisplayConfig.LauncherPackage.get(prefs).orEmpty()
        val homeConfigured = AADisplayConfig.HomePackage.get(prefs).orEmpty()
        val carAppConfigured = AADisplayConfig.CarDisplayAppPackage.get(prefs).orEmpty()

        val launcherComponent = firstComponent(appContext, launcherConfigured, homeConfigured)
            ?: defaultHomeComponent(appContext)
        val carAppComponent = resolveComponent(appContext, carAppConfigured)
            ?.takeIf { it != launcherComponent }

        val json = JSONObject().apply {
            put("launcherComponent", launcherComponent.orEmpty())
            put("carAppComponent", carAppComponent.orEmpty())
            put("imePolicy", AADisplayConfig.DisplayImePolicy.get(prefs))
            put("packageName", appContext.packageName)
        }
        runCatching {
            file(appContext)?.writeText(json.toString())
            RouteAuditLog.log("shizuku config snapshot: $json")
        }.onFailure {
            RouteAuditLog.log("shizuku config snapshot failed", it)
        }
    }

    fun read(packageName: String): JSONObject? = runCatching {
        val file = fileForPackage(packageName)
        if (!file.exists()) return@runCatching null
        JSONObject(file.readText())
    }.getOrNull()

    fun readForService(context: Context): JSONObject? {
        // Shell 进程里 getExternalFilesDir 可能不可用，优先直接读 /sdcard 路径。
        val byPath = fileForPackage(context.packageName)
        if (byPath.exists()) return read(context.packageName)
        return file(context)?.takeIf { it.exists() }?.let { runCatching { JSONObject(it.readText()) }.getOrNull() }
    }

    private fun fileForPackage(packageName: String): File =
        File("/sdcard/Android/data/$packageName/files/$FILE_NAME")

    private fun firstComponent(context: Context, vararg packages: String): String? {
        for (pkg in packages) {
            resolveComponent(context, pkg)?.let { return it }
        }
        return null
    }

    private fun resolveComponent(context: Context, requested: String): String? {
        val value = requested.trim()
        if (value.isEmpty()) return null
        if (value.contains("/")) return value
        return runCatching {
            context.packageManager.getLaunchIntentForPackage(value)?.component?.flattenToShortString()
        }.getOrNull()
    }

    private fun defaultHomeComponent(context: Context): String? {
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
        return runCatching {
            val info = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
                context.packageManager.resolveActivity(
                    intent,
                    PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_DEFAULT_ONLY.toLong()),
                )
            } else {
                @Suppress("DEPRECATION")
                context.packageManager.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY)
            } ?: return@runCatching null
            val pkg = info.activityInfo?.packageName ?: return@runCatching null
            val cls = info.activityInfo?.name ?: return@runCatching null
            ComponentName(pkg, cls).flattenToShortString()
        }.getOrNull()
    }
}
