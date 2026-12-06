package io.github.nitsuya.aa.display

import android.content.Context
import android.os.Process
import android.provider.Settings
import com.github.kyuubiran.ezxhelper.utils.tryOrNull
import com.google.android.material.color.DynamicColors
import com.topjohnwu.superuser.Shell
import io.github.nitsuya.aa.display.aap.AapAutoStartReceiver
import io.github.nitsuya.aa.display.aap.AapRootKeeper
import io.github.nitsuya.aa.display.shizuku.ShizukuAaDisabler
import io.github.nitsuya.aa.display.shizuku.ShizukuCoreBootstrap
import io.github.nitsuya.aa.display.shizuku.ShizukuSupport
import io.github.nitsuya.aa.display.util.AADisplayConfig
import io.github.nitsuya.aa.display.util.RemoteConfigMirror
import io.github.nitsuya.aa.display.util.RouteAuditLog
import io.github.nitsuya.aa.display.util.SharedPreferencesAccess
import io.github.nitsuya.aa.display.xposed.CoreManager
import io.github.nitsuya.aa.display.xposed.CoreManagerService
import io.github.nitsuya.aa.display.xposed.ICoreManager


val IsSystemEnv by lazy {
    Process.myUid() == 1000
}

/**
 * 特权后端入口。
 *
 * - system_server(uid 1000)：直接用自己的 CoreManagerService；
 * - 模块已激活：CoreManager（走 system_server binder，Root 基线路径）；
 * - 模块不可用但 Shizuku 已授权：ShizukuCoreManager（UserService）。
 *
 * Shizuku 的绑定是异步的，所以这里用可替换的 [activeBackend]，不用 lazy 固化。
 * 模块/root 永远优先：只有 [installShizukuCoreBackend] 确认模块确实不可用后才会接管。
 */
val CoreApi: ICoreManager
    get() {
        if (IsSystemEnv) return CoreManagerService.instance!!
        return activeBackend ?: CoreManager
    }

@Volatile
private var activeBackend: ICoreManager? = null

/**
 * 仅在模块/root 后端确实不可用时才接受 Shizuku 后端。
 *
 * Application 启动早期 BridgeService 可能还没注册，直接判定会把 root 设备误判成
 * “无模块”。这里短暂重试几次，仍拿不到模块构建时间才允许切换到 Shizuku。
 */
internal fun installShizukuCoreBackend(backend: ICoreManager) {
    if (activeBackend === backend) return
    repeat(5) {
        if (PrivilegeState.moduleActive()) {
            activeBackend = null
            return
        }
        Thread.sleep(150L)
    }
    PrivilegeState.invalidate()
    if (PrivilegeState.current() == PrivilegeBackend.ROOT) {
        activeBackend = null
        return
    }
    activeBackend = backend
    PrivilegeState.invalidate()
}

internal fun clearShizukuCoreBackend() {
    activeBackend = null
    PrivilegeState.invalidate()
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
        // AAP + root 常驻：App 一启动就确保 root keeper 存在；它也负责重启后拉起服务。
        AapRootKeeper.sync(this)
        // Shizuku 模式可能禁用了 AA；启动时同步一次，Root 可用时用 root 兜底恢复。
        ShizukuAaDisabler.sync(this)
        // 模块/root 可用时完全不用 Shizuku：root 路线的建屏/锁屏行为必须与 Root 基线一致。
        if (!PrivilegeState.isRoot()) {
            // AAP + Shizuku：无 LSPosed/root 时，特权后端跑在 UserService（shell uid）。
            // Provider 的 binder 可能晚于 Application.onCreate 才就绪，先注册监听再尝试。
            ShizukuSupport.install(this)
            ShizukuCoreBootstrap.maybeStart(this)
        }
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
