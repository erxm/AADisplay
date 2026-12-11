package io.github.nitsuya.aa.display

import android.content.Context
import android.os.Process
import android.provider.Settings
import com.github.kyuubiran.ezxhelper.utils.tryOrNull
import com.google.android.material.color.DynamicColors
import com.topjohnwu.superuser.Shell
import io.github.nitsuya.aa.display.aap.AapAutoStartReceiver
import io.github.nitsuya.aa.display.aap.AapRootKeeper
import io.github.nitsuya.aa.display.aap.AapWifiAutoEnabler
import io.github.nitsuya.aa.display.util.AADisplayConfig
import io.github.nitsuya.aa.display.util.AppLanguage
import io.github.nitsuya.aa.display.util.RemoteConfigMirror
import io.github.nitsuya.aa.display.util.RouteAuditLog
import io.github.nitsuya.aa.display.util.SharedPreferencesAccess
import io.github.nitsuya.aa.display.xposed.CoreManager
import io.github.nitsuya.aa.display.xposed.CoreManagerService


val IsSystemEnv by lazy {
    Process.myUid() == 1000
}
val CoreApi by lazy {
    if(!IsSystemEnv) CoreManager
    else CoreManagerService.instance!!
}
lateinit var App : Application
class Application: android.app.Application() {
    init {
        App = this
        tryOrNull {
            Shell.setDefaultBuilder(Shell.Builder.create().setTimeout(30))
        }
    }

    override fun onCreate() {
        super.onCreate()
        // 设备内审计：不依赖 logcat / 远程 adb，下车后 USB 直接 pull。
        RouteAuditLog.install(this)
        // 旧框架路径：hook 侧用 XSharedPreferences 读这份本地 xml，需要 others 可读。
        SharedPreferencesAccess.makeReadableForHooks(this, AADisplayConfig.ConfigName)
        // 现代 API 路径：hook 侧读框架守护进程里的远端配置，本地改动在这里镜像过去。
        RemoteConfigMirror.install(this)
        // WSEM hook 触发 AAP 的内部 token；首次启动生成，hook 侧通过远端配置读取。
        ensureAapTriggerToken()
        // manifest receiver 是冷启动主路径；动态 receiver 只在进程活着时生效，
        // 但同时作为 OEM 拦 manifest 蓝牙广播时的诊断/兜底。
        AapAutoStartReceiver.registerDynamic(this)
        // 首次上车自动打开 Wi-Fi：只注册状态监听和恢复会话，不会在单纯启动 App 时开 Wi-Fi。
        AapWifiAutoEnabler.install(this)
        // AAP + root 常驻：App 一启动就确保 root keeper 存在；它也负责重启后拉起服务。
        AapRootKeeper.sync(this)
        // 语言初始化只影响 UI，放在连接链路之后并兜底：即使 AppCompat locale
        // 在个别 ROM 上失败，也不能打断蓝牙自启 receiver / root keeper 的部署。
        runCatching { AppLanguage.applyFromConfig(this) }
            .onFailure { RouteAuditLog.log("app language init failed", it) }
        DynamicColors.applyToActivitiesIfAvailable(this)
    }

    override fun attachBaseContext(base: Context?) {
        super.attachBaseContext(base)
    }

    /**
     * WSEM hook 触发 AAP 的内部 token。写进 hook 可读的配置文件并推送到远端配置；
     * hook 发触发广播时带上，接收器比对，避免依赖本 ROM 不可靠的 getSentFromUid。
     *
     * 用本 App 的 ANDROID_ID + 包名做稳定哈希，而不是随机 UUID：token 只在本机
     * 内部广播里使用，不参与蓝牙/AAP 证书/车机身份，但稳定值便于排查，也不会因为
     * 每次启动/重装产生新值。`v1-` 前缀同时用于迁移旧的随机 token。
     */
    private fun ensureAapTriggerToken() {
        val prefs = SharedPreferencesAccess.openForHooks(this, AADisplayConfig.ConfigName)
        val existing = AADisplayConfig.AapTriggerToken.get(prefs)
        if (!existing.isNullOrBlank() && existing.startsWith(TRIGGER_TOKEN_PREFIX)) return
        val token = stableTriggerToken()
        prefs.edit().putString(AADisplayConfig.AapTriggerToken.key, token).commit()
        SharedPreferencesAccess.makeReadableForHooks(this, AADisplayConfig.ConfigName)
        runCatching { RemoteConfigMirror.pushKeyNow(AADisplayConfig.AapTriggerToken.key) }
            .onFailure { RouteAuditLog.log("aap trigger token mirror failed", it) }
        RouteAuditLog.log("aap trigger token initialized (stable)")
    }

    private fun stableTriggerToken(): String {
        val androidId = runCatching {
            Settings.Secure.getString(contentResolver, Settings.Secure.ANDROID_ID)
        }.getOrNull().orEmpty()
        val raw = "${TRIGGER_TOKEN_PREFIX}|$packageName|$androidId"
        val digest = java.security.MessageDigest.getInstance("SHA-256")
            .digest(raw.toByteArray())
        return TRIGGER_TOKEN_PREFIX + digest.joinToString("") { "%02x".format(it) }
    }

    private companion object {
        const val TRIGGER_TOKEN_PREFIX = "v1-"
    }
}
