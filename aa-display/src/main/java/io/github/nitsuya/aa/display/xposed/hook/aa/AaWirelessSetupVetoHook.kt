package io.github.nitsuya.aa.display.xposed.hook.aa

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.core.content.ContextCompat
import com.github.kyuubiran.ezxhelper.init.InitFields
import com.github.kyuubiran.ezxhelper.utils.hookAfter
import com.github.kyuubiran.ezxhelper.utils.hookBefore
import io.github.nitsuya.aa.display.aap.AapConsts
import io.github.nitsuya.aa.display.util.AABroadcastConst
import io.github.nitsuya.aa.display.xposed.HookAuditLog
import io.github.nitsuya.aa.display.xposed.RouteGate
import io.github.nitsuya.aa.display.xposed.hook.AaHook
import io.github.nitsuya.aa.display.xposed.hook.HookTarget
import io.github.nitsuya.aa.display.xposed.log
import io.github.nitsuya.aa.display.xposed.logDebug
import org.luckypray.dexkit.DexKitBridge
import java.lang.ref.WeakReference
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method

/**
 * AAP 路线下的 Android Auto 无线 setup 硬门禁。
 *
 * 为什么必须在 WSEM（WirelessSetupExecutionManager）入口拦：
 * 无线 AA 的第一步是 gearhead 通过 RFCOMM 和车机做 WPP 握手，车机随后才会开 Wi-Fi AP。
 * 如果只是“不创建 AADisplay 虚拟屏”，AA 已经把车机 Wi-Fi 抢走了，AAP 的
 * RFCOMM/WPP/WifiNetworkSpecifier 就会和它打架——这正是 2026-11-27 实车连接
 * “选 AAP 实际走原版”的根因。
 *
 * AA 18.1 的锚点（`_gearhead-18.1.apk` 实测）：
 * `com.google.android.apps.auto.wireless.setup.service.impl.WirelessSetupSharedService`
 * 调用 `qaq.ac(BluetoothDevice, pxp): int`，方法内打印 `"Starting manager of type: %s"`。
 * 返回值约定：1=已启动，2=取消，3=已启动，0=被阻止（等待用户发起）。
 * route=aap 时在 hookBefore 里把结果置 0 并跳过原方法，WPP/RFCOMM 根本不会发生。
 */
object AaWirelessSetupVetoHook : AaHook() {
    override val tagName: String = "AAD_AaWirelessSetupVetoHook"

    private const val START_STRING = "Starting manager of type: %s"
    private const val STOP_STRING = "Attempting to stop."

    @Volatile
    private var startMethod: Method? = null

    /** 车机侧停止方法（无参、void）：`ae()`，内部日志 "Attempting to stop."。 */
    @Volatile
    private var stopMethod: Method? = null

    /** 当前正在跑无线 setup 的 WSEM 实例；切到 AAP 时用它的停止方法让出车机。 */
    @Volatile
    private var activeManager: WeakReference<Any>? = null

    @Volatile
    private var lastVetoLogUptimeMs = 0L

    @Volatile
    private var routeReceiverRegistered = false

    override fun isSupportProcess(processName: String): Boolean = true

    override fun loadDexClass(bridge: DexKitBridge, target: HookTarget) {
        val start = bridge.findMethod {
            matcher { usingStrings(START_STRING) }
        }.mapNotNull { data ->
            runCatching { data.getMethodInstance(target.classLoader) }.getOrNull()
        }.firstOrNull { method ->
            method.returnType == Int::class.javaPrimitiveType && method.parameterCount == 2
        } ?: run {
            HookAuditLog.log("WSEM anchor NOT FOUND ($START_STRING)")
            throw NoSuchMethodException("$tagName: wireless setup start not found ($START_STRING)")
        }

        val stop = bridge.findMethod {
            matcher { usingStrings(STOP_STRING) }
        }.mapNotNull { data ->
            runCatching { data.getMethodInstance(target.classLoader) }.getOrNull()
        }.firstOrNull { method ->
            method.parameterCount == 0 &&
                method.returnType == Void.TYPE &&
                method.declaringClass == start.declaringClass
        }

        startMethod = start
        stopMethod = stop
        val anchor = "start=${start.declaringClass.name}#${start.name}" +
            "(${start.parameterTypes.joinToString { it.name }}):${start.returnType.name} " +
            "stop=${stop?.let { "${it.declaringClass.name}#${it.name}" } ?: "not found"}"
        log(tagName, "wireless setup anchor: $anchor")
        HookAuditLog.log("WSEM anchor: $anchor")
    }

    override fun hook(config: SharedPreferences?, target: HookTarget) {
        val method = startMethod ?: return
        method.isAccessible = true
        method.hookBefore { param ->
            if (!RouteGate.isAap()) {
                // 原版路线：记下当前会话，切到 AAP 时才能主动停止。
                activeManager = WeakReference(param.thisObject)
                return@hookBefore
            }
            // 返回值 0 = WIRELESS_SETUP_BLOCKED_AWAITING_USER_INITIATED_START。
            param.result = 0
            // 车机可能反复重试；限流，避免刷爆 log 和 Binder 日志。
            val now = SystemClock.uptimeMillis()
            if (now - lastVetoLogUptimeMs >= 5_000L) {
                lastVetoLogUptimeMs = now
                val device = param.args.getOrNull(0)
                log(tagName, "vetoed AA wireless setup (AapRoute=aap): device=$device")
                HookAuditLog.log("WSEM VETO device=$device result=0")
            }
        }
        method.hookAfter { param ->
            // 竞态兜底：hookBefore 读到 legacy 后、原方法执行完之前用户切到了 AAP。
            // 这种情况下 setup 已经真的启动了，必须立刻用 AA 自己的停止路径让出车机。
            if (RouteGate.isAap() && (param.result as? Int) == 1) {
                activeManager = WeakReference(param.thisObject)
                stopActiveManager()
            }
        }
        HookAuditLog.log("hook installed (start=${method.declaringClass.name}#${method.name})")
        registerRouteReceiver()
    }

    /**
     * App 切到 AAP 时，让已经开始的 AA 无线 setup 立刻停下（AA 自己的停止路径，
     * 内部会关 RFCOMM/WPP 并释放车机 Wi-Fi）。
     */
    private fun stopActiveManager() {
        val manager = activeManager?.get() ?: run {
            HookAuditLog.log("stop requested: no active WSEM instance")
            return
        }
        val method = stopMethod ?: run {
            log(tagName, "route=aap but stop method missing; active AA session may keep the car")
            HookAuditLog.log("stop requested: stop method missing")
            return
        }
        activeManager = null
        method.isAccessible = true
        // WSEM 的状态机在 gearhead 自己的 handler 线程上，主线程调用会被它内部的线程断言拒绝。
        Handler(Looper.getMainLooper()).post {
            runCatching { method.invoke(manager) }
                .onSuccess {
                    log(tagName, "stopped active AA wireless setup for route switch")
                    HookAuditLog.log("stop active WSEM: ok")
                }
                .onFailure { t ->
                    val cause = (t as? InvocationTargetException)?.targetException ?: t
                    if (cause is IllegalStateException &&
                        cause.message?.contains("already stopped", ignoreCase = true) == true
                    ) {
                        // 这是旧会话已经自然结束时的正常路径；不值得一条 E + 堆栈。
                        logDebug(tagName, "stop active WSEM ignored: already stopped")
                        HookAuditLog.log("stop active WSEM: already stopped")
                    } else {
                        log(tagName, "stop active AA wireless setup failed", cause)
                        HookAuditLog.log(
                            "stop active WSEM failed: ${cause.javaClass.simpleName}: ${cause.message}"
                        )
                    }
                }
        }
    }

    private fun registerRouteReceiver() {
        if (routeReceiverRegistered) return
        val ctx: Context = runCatching { InitFields.appContext }.getOrNull() ?: return
        runCatching {
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(context: Context?, intent: Intent?) {
                    if (intent?.action != AABroadcastConst.ACTION_ROUTE_CHANGED) return
                    val route = intent.getStringExtra(AABroadcastConst.EXTRA_ROUTE)
                    // 先同步门禁缓存：广播和远端配置镜像可能不同步，别让接下来的
                    // WSEM 调用读到旧路线。legacy 也要记，切回原版后门禁必须立刻放行。
                    RouteGate.remember(route)
                    HookAuditLog.log("route broadcast received: $route")
                    if (route != AapConsts.ROUTE_AAP) return
                    stopActiveManager()
                }
            }
            ContextCompat.registerReceiver(
                ctx,
                receiver,
                IntentFilter(AABroadcastConst.ACTION_ROUTE_CHANGED),
                AABroadcastConst.PERMISSION_ROUTE_CONTROL,
                null,
                ContextCompat.RECEIVER_EXPORTED,
            )
            routeReceiverRegistered = true
            log(tagName, "route receiver registered (pid=${android.os.Process.myPid()})")
            HookAuditLog.log("route receiver registered")
        }.onFailure {
            log(tagName, "route receiver register failed", it)
            HookAuditLog.log("route receiver register failed: ${it.javaClass.simpleName}: ${it.message}")
        }
    }
}
