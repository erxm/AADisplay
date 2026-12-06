package io.github.nitsuya.aa.display.shizuku

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.IBinder
import io.github.nitsuya.aa.display.BuildConfig
import io.github.nitsuya.aa.display.clearShizukuCoreBackend
import io.github.nitsuya.aa.display.installShizukuCoreBackend
import io.github.nitsuya.aa.display.util.RouteAuditLog
import io.github.nitsuya.aa.display.xposed.ICoreManager
import rikka.shizuku.Shizuku

/**
 * Shizuku 状态与授权入口。
 *
 * 注意：Shizuku 的权限是它自己定义的运行时权限，不是平台危险权限；
 * 授权必须通过 [Shizuku.requestPermission] 让 Shizuku 管理器弹出确认框。
 */
object ShizukuSupport {
    const val REQUEST_CODE = 0x5A1

    private var appContext: Context? = null

    private val binderReceivedListener = Shizuku.OnBinderReceivedListener {
        // Application.onCreate 可能早于 Shizuku provider 拿到 binder；
        // 这里等 binder 真正到达后再启动 UserService。
        android.util.Log.i("AAD_ShizukuSupport", "binder received; starting backend")
        appContext?.let { ShizukuCoreBootstrap.maybeStart(it) }
    }

    private val binderDeadListener = Shizuku.OnBinderDeadListener {
        ShizukuCoreBootstrap.onBinderDead()
    }

    fun install(context: Context) {
        val app = context.applicationContext
        appContext = app
        android.util.Log.i(
            "AAD_ShizukuSupport",
            "install running=${isRunning()} granted=${isGranted()} preV11=${runCatching { Shizuku.isPreV11() }.getOrDefault(true)}",
        )
        runCatching { Shizuku.addBinderReceivedListenerSticky(binderReceivedListener) }
            .onFailure {
                android.util.Log.w("AAD_ShizukuSupport", "binder listener install failed", it)
                RouteAuditLog.log("shizuku binder listener install failed", it)
            }
        runCatching { Shizuku.addBinderDeadListener(binderDeadListener) }
    }

    fun isRunning(): Boolean = runCatching { Shizuku.pingBinder() }.getOrDefault(false)

    fun isGranted(): Boolean = runCatching {
        isRunning() &&
            !Shizuku.isPreV11() &&
            Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
    }.getOrDefault(false)

    /** Shizuku 服务的权限身份：0=root，2000=shell(ADB)，其它为异常。 */
    fun uid(): Int = runCatching { Shizuku.getUid() }.getOrDefault(-1)

    fun statusText(): String = when {
        !isRunning() -> "Shizuku 未运行；先启动 Shizuku（非 root 用 ADB/无线调试）"
        !isGranted() -> "Shizuku 已运行，未授权；点击请求 shell 权限"
        uid() == 0 -> "已授权（Shizuku=root，uid 0）"
        uid() == 2000 -> "已授权（Shizuku=shell，uid 2000，非 root）"
        else -> "已授权（uid=${uid()}）"
    }

    /** @return false 表示 Shizuku 未运行，无法发起请求。 */
    fun requestPermission(): Boolean {
        if (!isRunning()) return false
        return runCatching {
            Shizuku.requestPermission(REQUEST_CODE)
            true
        }.onFailure {
            RouteAuditLog.log("shizuku request permission failed", it)
        }.getOrDefault(false)
    }

    fun addPermissionListener(listener: Shizuku.OnRequestPermissionResultListener) {
        runCatching { Shizuku.addRequestPermissionResultListener(listener) }
    }

    fun removePermissionListener(listener: Shizuku.OnRequestPermissionResultListener) {
        runCatching { Shizuku.removeRequestPermissionResultListener(listener) }
    }
}

/**
 * 绑定 Shizuku UserService 的最小客户端。
 *
 * UserService 进程以 shell/root 身份运行，本模块后续的建屏、输入、任务操作都在那里。
 * 现在只拿它做身份自检，确认“非 root 授权 + UserService 绑定”这条链路可用。
 */
object ShizukuCoreClient {
    private const val TAG = "AAD_ShizukuCore"

    private val lock = Any()
    private var args: Shizuku.UserServiceArgs? = null
    private var connection: ServiceConnection? = null

    @Volatile
    var service: ICoreManager? = null
        private set

    @Volatile
    var lastError: String? = null
        private set

    /** 绑定成功/失败都会回调；[ICoreManager] 为 null 表示当前没有可用后端。 */
    fun bindCore(context: Context, onResult: (ICoreManager?) -> Unit) {
        if (!ShizukuSupport.isGranted()) {
            onResult(null)
            return
        }
        synchronized(lock) {
            service?.let {
                installShizukuCoreBackend(ShizukuCoreManager)
                onResult(it)
                return
            }
            if (connection != null) {
                // 正在绑定：走当前连接的 onServiceConnected 回调。
                pendingCallbacks += onResult
                return
            }
            val appContext = context.applicationContext
            val component = ComponentName(appContext.packageName, ShizukuCoreService::class.java.name)
            val userServiceArgs = Shizuku.UserServiceArgs(component)
                .processNameSuffix("shizuku")
                .debuggable(BuildConfig.DEBUG)
                // 每次构建强制换服务版本，避免复用旧 APK 里已经加载的 UserService 进程。
                .version(BuildConfig.BUILD_TIME.toInt())
            val conn = object : ServiceConnection {
                override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
                    val svc = binder?.let { ICoreManager.Stub.asInterface(it) }
                    service = svc
                    lastError = if (svc == null) "binder=null" else null
                    if (svc != null) installShizukuCoreBackend(ShizukuCoreManager) else clearShizukuCoreBackend()
                    val message = svc?.let { describe(it) } ?: "UserService 连接为空"
                    RouteAuditLog.log("shizuku user service connected: $message")
                    val callbacks = synchronized(lock) {
                        pendingCallbacks.toList().also { pendingCallbacks.clear() }
                    }
                    (callbacks + onResult).forEach { cb -> runCatching { cb(svc) } }
                }

                override fun onServiceDisconnected(name: ComponentName?) {
                    service = null
                    lastError = "disconnected"
                    clearShizukuCoreBackend()
                    ShizukuPhoneWindows.deactivate()
                    RouteAuditLog.log("shizuku user service disconnected")
                }
            }
            args = userServiceArgs
            connection = conn
            pendingCallbacks += onResult
            runCatching { Shizuku.bindUserService(userServiceArgs, conn) }
                .onFailure {
                    lastError = "${it.javaClass.simpleName}: ${it.message}"
                    RouteAuditLog.log("shizuku bind user service failed", it)
                    val callbacks = synchronized(lock) {
                        pendingCallbacks.toList().also { pendingCallbacks.clear() }
                    }
                    callbacks.forEach { cb -> runCatching { cb(null) } }
                }
        }
    }

    /** 设置页用：绑定并返回可读状态。 */
    fun ensureBound(context: Context, onResult: (String) -> Unit) {
        bindCore(context) { svc ->
            onResult(svc?.let { describe(it) } ?: "UserService 不可用：${lastError ?: "未授权/未连接"}")
        }
    }

    fun unbind() {
        synchronized(lock) {
            val a = args
            val c = connection
            if (a != null && c != null) {
                runCatching { Shizuku.unbindUserService(a, c, true) }
            }
            args = null
            connection = null
            service = null
            clearShizukuCoreBackend()
        }
    }

    fun describe(svc: ICoreManager): String = runCatching {
        "shizuku-core uid=${svc.uid} version=${svc.versionName} build=${svc.buildTime}"
    }.getOrElse { "UserService 调用失败：${it.javaClass.simpleName}: ${it.message}" }

    private val pendingCallbacks = mutableListOf<(ICoreManager?) -> Unit>()
}
