package io.github.nitsuya.aa.display.aap

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.Manifest
import android.app.Service
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.hardware.usb.UsbAccessory
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import io.github.nitsuya.aa.display.BuildConfig
import io.github.nitsuya.aa.display.R
import io.github.nitsuya.aa.display.ui.main.MainActivity
import io.github.nitsuya.aa.display.aap.wireless.WifiApproval
import io.github.nitsuya.aa.display.aap.wireless.WirelessAutoStarter
import io.github.nitsuya.aa.display.aap.wireless.WirelessConnector
import io.github.nitsuya.aa.display.aap.wireless.WirelessPermissionException
import io.github.nitsuya.aa.display.util.AADisplayConfig
import io.github.nitsuya.aa.display.util.RouteAuditLog
import io.github.nitsuya.aa.display.util.SharedPreferencesAccess
import net.prototux.aare.aap.AapLog
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 持有 AAP 连接的前台服务。
 *
 * 连接期间要一直跑编码器和虚拟屏，进程被杀整条链路就断，所以用前台服务挂住。
 */
class AapEgressService : Service() {

    companion object {
        private const val TAG = AapConsts.TAG
        private const val CHANNEL_ID = "aap_egress"
        private const val NOTIFICATION_ID = 4101
        /** 等车机重试间隔：先密后疏，避免长时间空等时每 30 秒都去连蓝牙。 */
        private val WIRELESS_WAIT_DELAYS = longArrayOf(30_000L, 60_000L, 120_000L, 300_000L)
        /**
         * 连续失败多少轮后暂停自动重试。之后由新的 ACL（AapAutoStartReceiver）或用户
         * 手动连接重新开始；避免车机不在时每 5 分钟无限 RFCOMM + 系统 Wi-Fi 弹窗。
         */
        private const val MAX_WIRELESS_WAIT_FAILURES = 4
        /** localabstract 域监听名（抄 AARE 的 aare_hu）：`adb forward tcp:5277 localabstract:aadisplay_hu`。 */
        private const val LOCAL_LISTENER = "aadisplay_hu"

        /**
         * 启动 AAP 出口。
         *
         * @param manual 用户点「连接」发起的会话：即使「自动连接」开关关闭也允许本次连接；
         *   自动连接/keeper/USB 回调传 false，受总开关约束。
         */
        fun start(context: Context, manual: Boolean = false) {
            // 路线闸门：原版路线（hook gearhead）不需要 AAP 通道，插上车机时不要抢连接。
            if (route(context) != AapConsts.ROUTE_AAP) {
                Log.i(TAG, "当前路线为原版（依赖 Android Auto），AAP 通道不启动")
                return
            }
            // 用户主动发起连接时清掉上一次的 H.264 回退标记，重新按设置里的编码尝试。
            AapEgress.resetCodecFallback()
            val intent = Intent(context, AapEgressService::class.java)
                .putExtra(AapConsts.EXTRA_MANUAL, manual)
            runCatching { context.startForegroundService(intent) }
                .onFailure { first ->
                    // Android 12+ 后台启动前台服务可能被拒；退到 startService 也失败时
                    // 不能再把异常抛给 UI 线程（点「连接」会直接崩）。
                    RouteAuditLog.log("startForegroundService failed; trying startService", first)
                    runCatching { context.startService(intent) }
                        .onFailure { RouteAuditLog.log("startService failed", it) }
                }
        }

        /** 当前投屏路线；读不到配置时回退原版路线（保持既有行为不变）。 */
        fun route(context: Context): String = runCatching {
            AADisplayConfig.AapRoute.get(
                SharedPreferencesAccess.openForHooks(context, AADisplayConfig.ConfigName),
            )
        }.getOrNull()?.takeIf { it.isNotBlank() } ?: AapConsts.ROUTE_LEGACY

        /** 无线 AAP 需要的最小权限集；App UI 与蓝牙自启接收器共用。 */
        val WIRELESS_PERMISSIONS: List<String> = buildList {
            add(Manifest.permission.BLUETOOTH_CONNECT)
            add(Manifest.permission.NEARBY_WIFI_DEVICES)
            add(Manifest.permission.ACCESS_WIFI_STATE)
            add(Manifest.permission.ACCESS_NETWORK_STATE)
            // Android 16+ 本地网络权限；AARE 明确要求，缺失时到车机热点的 TCP 会静默失败。
            if (Build.VERSION.SDK_INT >= 36) add("android.permission.ACCESS_LOCAL_NETWORK")
        }

        fun missingWirelessPermissions(context: Context): List<String> =
            WIRELESS_PERMISSIONS.filter {
                PermissionSupport.isDefined(context, it) &&
                    context.checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED
            }

        fun autoConnectEnabled(context: Context): Boolean = runCatching {
            AADisplayConfig.AapEnabled.get(
                SharedPreferencesAccess.openForHooks(context, AADisplayConfig.ConfigName),
            )
        }.getOrDefault(true)

        fun stop(context: Context) {
            runCatching { context.stopService(Intent(context, AapEgressService::class.java)) }
        }

        /**
         * 服务进程是否活着（包括“等待车机”阶段）。等待时没有 AAP 会话，
         * [AapEgress.isRunning] 为 false，但用户仍应能从 UI 停止这个前台服务。
         */
        @Volatile
        var isForegroundActive: Boolean = false
            private set

        internal fun markForegroundActive(active: Boolean) {
            isForegroundActive = active
        }

        /** 找一台 Google/Android Auto 形态的 accessory（AAP 车机在 USB 上就长这样）。 */
        fun findAapAccessory(usbManager: UsbManager): UsbAccessory? =
            usbManager.accessoryList?.firstOrNull { acc ->
                acc.manufacturer?.contains("Google", ignoreCase = true) == true &&
                    (acc.model?.contains("Android Auto", ignoreCase = true) == true ||
                        acc.model?.contains("AndroidAuto", ignoreCase = true) == true)
            } ?: usbManager.accessoryList?.firstOrNull()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private enum class Mode { USB, TCP, WIRELESS }

    private val handler = Handler(Looper.getMainLooper())

    @Volatile
    private var mode = Mode.USB

    /** 本次服务实例是用户手动连接（不受 AapEnabled 总开关限制）。 */
    @Volatile
    private var manualSession = false

    /** 无线 AAP 复用 AARE 的日志接口（前缀与有线的 AapEgress 分开，便于过滤）。 */
    private val wirelessLog = object : AapLog {
        override fun d(msg: String) {
            // WPP frame trace: logcat only, not the on-device audit file.
            Log.d(TAG, msg)
        }
        override fun i(msg: String) {
            Log.i(TAG, msg)
            RouteAuditLog.log("wireless: $msg")
        }
        override fun w(msg: String, t: Throwable?) {
            Log.w(TAG, msg, t)
            RouteAuditLog.log("wireless W: $msg${t?.let { " (${it.javaClass.simpleName}: ${it.message})" } ?: ""}")
        }
        override fun e(msg: String, t: Throwable?) {
            Log.e(TAG, msg, t)
            RouteAuditLog.log("wireless E: $msg${t?.let { " (${it.javaClass.simpleName}: ${it.message})" } ?: ""}")
        }
    }
    private var wirelessConnector: WirelessConnector? = null
    private var wirelessStarter: WirelessAutoStarter? = null

    /** 同一时刻只允许一次无线握手：蓝牙 ACL 广播、服务启动、30s 重试可能同时到达。 */
    private val wirelessConnecting = AtomicBoolean(false)

    /**
     * 等车机期间的有界重试。车机可能在服务起来之前就连上了（开机/解锁竞态），
     * 错过 ACL 边沿后不能只等下一次广播；每 30s 重新扫一遍已连接车机。
     * 只在 route=aap 且（自动连接或手动会话）时排队，服务销毁时由
     * handler.removeCallbacksAndMessages 清掉。
     */
    private val wirelessWaitRetry = Runnable {
        if (route() == AapConsts.ROUTE_AAP && autoOrManual()) {
            wirelessConnector?.let { connectWireless(it) }
        }
    }

    @Volatile
    private var tcpPort = AapConsts.DEFAULT_TCP_PORT
    // [B3] TCP 监听的 ServerSocket 落字段：原实现包在局部变量里，onDestroy 关不掉，
    // 服务销毁后 accept 线程还挂在端口上；bind 失败也要 stopSelf 收尾。
    private var tcpServer: ServerSocket? = null
    // localabstract 监听（与 tcpServer 同生命周期管理）。
    private var localServer: android.net.LocalServerSocket? = null

    /** 连续失败次数，用来算重连退避；会话就绪时清零。 */
    @Volatile
    private var reconnectAttempt = 0

    @Volatile
    private var reconnectScheduled = false

    /** 等车重试次数：用于把 30s 固定轮询拉成 30s→5min 的退避，避免一直空耗蓝牙。 */
    @Volatile
    private var wirelessWaitAttempt = 0

    /** 连续失败轮数；到上限后暂停自动重试，等新的 ACL/手动连接。 */
    @Volatile
    private var wirelessWaitFailures = 0

    /**
     * WSEM 触发到达时已有 RFCOMM 尝试在途：记下车机，等该尝试的 finally 结束后
     * 立即用它重连，而不是被 `wirelessConnecting` 互斥吞掉或落回 30s 退避。
     */
    @Volatile
    private var pendingAaSetupDevice: BluetoothDevice? = null

    /** onDestroy 之后不要再从 in-flight 的 finally 里拉起新尝试。 */
    @Volatile
    private var shuttingDown = false

    override fun onCreate() {
        super.onCreate()
        shuttingDown = false
        RouteAuditLog.install(this)
        RouteAuditLog.log("service onCreate")
        // 前台通知失败（权限/系统限制）不能让服务带着“必须 startForeground”的要求
        // 空转后被系统杀掉；记录后主动收尾，root keeper 下一轮会再试。
        runCatching { startAsForeground() }.onFailure {
            RouteAuditLog.log("service startAsForeground failed", it)
            stopSelf()
            return
        }
        markForegroundActive(true)
        AapEgress.onSessionClosed = { reason -> onSessionClosed(reason) }
        AapEgress.onSessionRunning = {
            reconnectAttempt = 0
            wirelessWaitAttempt = 0
            wirelessWaitFailures = 0
            pendingAaSetupDevice = null
            handler.removeCallbacks(wirelessWaitRetry)
        }
        registerWirelessStarter()
        if (route() == AapConsts.ROUTE_AAP) {
            // 会话级 root Wi-Fi 批准：提前写入，避免每次请求前才设置时
            // Wi-Fi 线程读不到新值又弹“连接到此设备”。
            WifiApproval.beginSession()
            Thread({ WifiApproval.approveSession(this) }, "aad-wifi-approve").start()
        }
    }

    /**
     * 车机蓝牙一上来就自动连：无线 AAP 的第一步是手机通过 RFCOMM 找到车机
     * 的 Android Auto 服务。缺 BLUETOOTH_CONNECT 时只记日志，不影响 USB 路线。
     */
    private fun registerWirelessStarter() {
        if (wirelessStarter != null) return
        val enabled = aapEnabled()
        val currentRoute = route()
        if ((!enabled && !manualSession) || currentRoute != AapConsts.ROUTE_AAP) {
            RouteAuditLog.log("wireless starter skipped: enabled=$enabled manual=$manualSession route=$currentRoute")
            return
        }
        val connector = wirelessConnector
            ?: WirelessConnector(this, wirelessLog).also { wirelessConnector = it }
        wirelessStarter = WirelessAutoStarter(this, wirelessLog) { device ->
            // 回调在广播线程上：实际连接会做 RFCOMM/Wi-Fi 握手，必须丢到后台。
            connectWireless(connector, device)
        }.also {
            try {
                it.register()
                RouteAuditLog.log("wireless starter registered")
            } catch (e: WirelessPermissionException) {
                Log.i(TAG, "无线 AAP 未启用：缺少 ${e.missing.joinToString()}")
                RouteAuditLog.log("wireless starter register failed: missing ${e.missing.joinToString()}")
                wirelessStarter = null
            }
        }
    }

    /**
     * 无线连接：蓝牙已连上的车机优先，否则让连接器自己找。
     *
     * [fromAaSetup] = true 表示这是 WSEM 门禁在 AA 无线 setup 被拦下的瞬间发来的
     * 权威触发：如果已有尝试在途，不直接丢弃，而是排队等当前尝试结束后立即重连；
     * 同时取消退避，保证车机刚就绪时不会因为旧的重试节奏再等几十秒。
     */
    private fun connectWireless(
        connector: WirelessConnector,
        device: android.bluetooth.BluetoothDevice? = null,
        fromAaSetup: Boolean = false,
    ) {
        if (AapEgress.isRunning) {
            RouteAuditLog.log("wireless connect ignored: AAP already running")
            handler.removeCallbacks(wirelessWaitRetry)
            pendingAaSetupDevice = null
            return
        }
        if (!wirelessConnecting.compareAndSet(false, true)) {
            if (device != null) {
                // 新的 ACL / WSEM 触发代表车机重新出现。旧尝试可能还挂在已经断开的
                // ACL 上，不能只打一行 ignored 让新 ACL 白等；排队并在旧线程 finally
                // 里立刻重试，同时中止旧 socket，避免继续占着车机。
                pendingAaSetupDevice = device
                handler.removeCallbacks(wirelessWaitRetry)
                RouteAuditLog.log(
                    "wireless trigger queued behind in-flight attempt: ${device.address} " +
                        "fromAaSetup=$fromAaSetup; aborting in-flight"
                )
                runCatching { connector.abortInFlight() }
                    .onFailure { RouteAuditLog.log("wireless abort in-flight failed", it) }
                // 极小概率旧线程已经走到 finally 之后才设置 pending；补一次延迟检查，
                // 确保新 ACL 不会被丢掉。重复启动由 wirelessConnecting CAS 拦掉。
                handler.postDelayed({
                    if (pendingAaSetupDevice === device && !wirelessConnecting.get()) {
                        pendingAaSetupDevice = null
                        connectWireless(connector, device, fromAaSetup = fromAaSetup)
                    }
                }, 200L)
            } else {
                RouteAuditLog.log("wireless connect ignored: attempt already in flight")
            }
            return
        }
        // 用户在排队/重试后可能已经切回原版；别在旧路线上再发起 RFCOMM/WPP。
        if (route() != AapConsts.ROUTE_AAP || !autoOrManual()) {
            wirelessConnecting.set(false)
            pendingAaSetupDevice = null
            handler.removeCallbacks(wirelessWaitRetry)
            RouteAuditLog.log("wireless connect skipped: route/auto changed")
            return
        }
        handler.removeCallbacks(wirelessWaitRetry)
        // 新的 ACL / 手动连接 / WSEM 触发意味着车机重新出现：给自动重试一次完整机会。
        if (device != null) {
            wirelessWaitAttempt = 0
            wirelessWaitFailures = 0
        }
        RouteAuditLog.log(
            "wireless connect begin device=${device?.address ?: "auto"}" +
                if (fromAaSetup) " trigger=aa-setup" else ""
        )
        mode = Mode.WIRELESS
        try {
            Thread({
                try {
                    var targetPresent = device != null
                    val target = device ?: connector.findConnectedHeadUnits().firstOrNull()
                        ?.also { targetPresent = true }
                        ?: if (probeBondedHeadUnit()) {
                            connector.bondedHeadUnits().firstOrNull().also { bonded ->
                                if (bonded != null) {
                                    targetPresent = connector.isAclConnected(bonded)
                                    RouteAuditLog.log(
                                        "wireless probing bonded head unit ${bonded.address} " +
                                            "acl=$targetPresent"
                                    )
                                }
                            }
                        } else {
                            null
                        }
                    if (target == null) {
                        Log.i(TAG, "没有已连接且支持无线 Android Auto 的蓝牙设备")
                        RouteAuditLog.log("wireless connect: no connected or bonded AA head unit")
                        // AAP + 自动连接：前台服务不退出，保持进程和动态蓝牙接收器，
                        // 等车机 ACL 一上来就连接。root keeper 会负责在服务被杀后重启。
                        if (route() == AapConsts.ROUTE_AAP && autoOrManual() && !hasUsbAccessory()) {
                            scheduleWirelessWaitRetry()
                            return@Thread
                        }
                        if (!hasUsbAccessory()) stopSelf()
                        return@Thread
                    }
                    RouteAuditLog.log("wireless connect target=${target.address} name=${runCatching { target.name }.getOrNull()}")
                    // 找到车机到真正握手之间还有窗口：路线已切回原版就直接放弃，
                    // 连 RFCOMM 都不要发起，避免和 AA 抢车机。
                    if (route() != AapConsts.ROUTE_AAP || !autoOrManual()) {
                        RouteAuditLog.log("wireless handshake skipped: route/auto changed")
                        return@Thread
                    }
                    // 首次上车：Wi-Fi 关着时先用 root 打开一次；用户本会话手动关过后不再打开。
                    // 只有确认车机当前在场（ACL 已连）时才操作，避免对“仅已配对”的
                    // bonded probe 在车主不在车边时误开 Wi-Fi。
                    if (targetPresent) {
                        AapWifiAutoEnabler.onHeadUnitEvent(this, target.address, "connect")
                        AapWifiAutoEnabler.ensureEnabledBlocking(this, target.address, 8_000L)
                    } else {
                        RouteAuditLog.log("wifi-auto: skip; target ACL not connected")
                    }
                    // 与 Android Auto 及 behead/AACS/aa-proxy-rs 一致：手机只做 RFCOMM 客户端。
                    // 不再主动 BluetoothHeadset.connect()：那会产生 HFP CONNECTION_STATE_CHANGED，
                    // 冷启动 gearhead :shared/:car（实测 +0.2s），并可能被 Tasker 拉成 AA LaunchPad。
                    // ACL 由车机侧发起（部分车机会 poke 手机的 HFP/HSP），或在 RFCOMM connect 时翻页。
                    val transport = connector.connectBlocking(target)
                    // 握手期间 App 可能已经切回原版路线（或关掉 AAP 出口）。
                    // 此时不能把刚拿到的车机连接交给 AAP 会话，否则两条路线又会打架。
                    if (route() != AapConsts.ROUTE_AAP || !autoOrManual()) {
                        Log.i(TAG, "路线在无线握手期间切换，丢弃 AAP 连接")
                        RouteAuditLog.log("wireless transport discarded: route changed")
                        runCatching { transport.close() }
                        if (!hasUsbAccessory()) stopSelf()
                        return@Thread
                    }
                    RouteAuditLog.log("wireless transport connected; starting AapEgress")
                    // 已拿到车机连接：WSEM 排队的那次触发不需要再跑。
                    pendingAaSetupDevice = null
                    AapHeadUnitMemory.remember(this, target.address)
                    handler.removeCallbacks(wirelessWaitRetry)
                    AapEgress.start(
                        this,
                        transport,
                        echoHeadUnitVersion = connector.lastHandshake ==
                            net.prototux.aare.aap.wireless.WirelessHandshake.ADAPTER,
                    )
                } catch (e: WirelessPermissionException) {
                    Log.w(TAG, "无线 AAP 缺少权限：${e.missing.joinToString()}")
                    RouteAuditLog.log("wireless connect permission failed: missing ${e.missing.joinToString()}")
                    if (route() == AapConsts.ROUTE_AAP && autoOrManual()) {
                        RouteAuditLog.log("wireless permission failed; service stays foreground; retry in 30s")
                        scheduleWirelessWaitRetry()
                    } else if (!hasUsbAccessory()) {
                        stopSelf()
                    }
                } catch (e: Throwable) {
                    Log.e(TAG, "无线 AAP 连接失败", e)
                    RouteAuditLog.log("wireless connect failed", e)
                    if (route() == AapConsts.ROUTE_AAP && autoOrManual()) {
                        RouteAuditLog.log("wireless failed; service stays; retry in 30s")
                        scheduleWirelessWaitRetry()
                    } else if (!hasUsbAccessory()) {
                        stopSelf()
                    }
                } finally {
                    wirelessConnecting.set(false)
                    // WSEM 触发在本次尝试期间到达：现在立刻用它重连，不落在退避里。
                    val pending = pendingAaSetupDevice
                    if (pending != null &&
                        !shuttingDown &&
                        route() == AapConsts.ROUTE_AAP &&
                        autoOrManual() &&
                        !AapEgress.isRunning
                    ) {
                        pendingAaSetupDevice = null
                        RouteAuditLog.log(
                            "wireless resume queued AA setup trigger: ${pending.address}"
                        )
                        connectWireless(connector, pending, fromAaSetup = true)
                    }
                }
            }, "aap-wireless-connect").start()
        } catch (t: Throwable) {
            // Thread.start() 失败（极少见）时别把互斥位永久占住。
            wirelessConnecting.set(false)
            RouteAuditLog.log("wireless connect thread start failed", t)
        }
    }

    /** 主线程排队下一次等车重试；重复调用会先清掉旧的，保持只有一个。 */
    private fun scheduleWirelessWaitRetry() {
        handler.removeCallbacks(wirelessWaitRetry)
        if (wirelessWaitFailures >= MAX_WIRELESS_WAIT_FAILURES) {
            RouteAuditLog.log(
                "wireless paused after $wirelessWaitFailures failed rounds; " +
                    "wait for next ACL or manual connect",
            )
            return
        }
        wirelessWaitFailures++
        val delay = WIRELESS_WAIT_DELAYS[wirelessWaitAttempt.coerceAtMost(WIRELESS_WAIT_DELAYS.lastIndex)]
        wirelessWaitAttempt = (wirelessWaitAttempt + 1).coerceAtMost(WIRELESS_WAIT_DELAYS.lastIndex)
        RouteAuditLog.log(
            "wireless waiting for car; retry in ${delay / 1000}s " +
                "($wirelessWaitFailures/$MAX_WIRELESS_WAIT_FAILURES)",
        )
        handler.postDelayed(wirelessWaitRetry, delay)
    }

    /**
     * 是否主动连已配对但未连接的车机（默认开；失败走 [scheduleWirelessWaitRetry] 退避）。
     * 主动探测只做 RFCOMM（与 AA/behead/AACS 一致），不再经 HFP 拉起 ACL。
     */
    private fun probeBondedHeadUnit(): Boolean = runCatching {
        AADisplayConfig.AapProbeBondedHeadUnit.get(
            SharedPreferencesAccess.openForHooks(this, AADisplayConfig.ConfigName),
        )
    }.getOrDefault(true)

    private fun hasUsbAccessory(): Boolean = runCatching {
        findAapAccessory(getSystemService(UsbManager::class.java)) != null
    }.getOrDefault(false)

    private fun aapEnabled(): Boolean = runCatching {
        AADisplayConfig.AapEnabled.get(
            SharedPreferencesAccess.openForHooks(this, AADisplayConfig.ConfigName),
        )
    }.getOrDefault(true)

    /** 自动连接开关关闭时，用户手动发起的那次会话仍允许连接。 */
    private fun autoOrManual(): Boolean = aapEnabled() || manualSession

    private fun route(): String = route(this)

    /**
     * 会话断了就退避重连：1s、2s、4s……最多 30s，靠前台服务把进程留住。
     * 用户在设置里关掉 AAP 出口时不重连，直接收服务。
     */
    private fun onSessionClosed(reason: String) {
        // TCP 调试入口不受路线闸门限制（与 onStartCommand 的 ACTION_START_TCP 语义一致），
        // 否则在原版路线下调试会话一断就 stopSelf、永远无法重连（2026-11-22 实测复现）。
        if (mode != Mode.TCP && (!autoOrManual() || route() != AapConsts.ROUTE_AAP)) {
            Log.i(TAG, "AAP 出口已关闭或已切到原版路线，不重连（$reason）")
            stopSelf()
            return
        }
        // 监听套接字在服务生命周期内常驻（accept 循环），重连时不需要重新 bind：
        // 关掉再开会让 localabstract 在旧 accept 线程退出前一直报“被占用”。
        scheduleReconnect()
    }

    /** 关闭还在等待连接的监听套接字；accept 线程会以 SocketException 退出。 */
    @Synchronized
    private fun closeListeners() {
        runCatching { tcpServer?.close() }
            .onFailure { Log.w(TAG, "close tcp listener failed: ${it.message}") }
        tcpServer = null
        runCatching { localServer?.close() }
            .onFailure { Log.w(TAG, "close local listener failed: ${it.message}") }
        localServer = null
    }

    private fun scheduleReconnect() {
        if (reconnectScheduled) return
        reconnectScheduled = true
        val delayMs = (1_000L shl reconnectAttempt.coerceAtMost(5)).coerceAtMost(30_000L)
        reconnectAttempt = (reconnectAttempt + 1).coerceAtMost(6)
        Log.i(TAG, "AAP 断线，${delayMs}ms 后重连（第 $reconnectAttempt 次）")
        handler.postDelayed({
            reconnectScheduled = false
            if (AapEgress.isRunning) return@postDelayed
            when (mode) {
                Mode.TCP -> {
                    listenTcp(tcpPort)
                    listenLocal()
                }
                Mode.USB -> connect()
                Mode.WIRELESS -> {
                    val connector = wirelessConnector
                        ?: WirelessConnector(this, wirelessLog).also { wirelessConnector = it }
                    connectWireless(connector)
                }
            }
        }, delayMs)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        RouteAuditLog.install(this)
        RouteAuditLog.log("service onStartCommand action=${intent?.action} startId=$startId route=${route()} auto=${aapEnabled()}")
        when (intent?.action) {
            AapConsts.ACTION_STOP -> {
                // 停止时不仅断已有 session，还要取消可能正在跑的 RFCOMM/WPP/Wi-Fi join，
                // 并清掉等车重试，避免刚停就又被 am 拉起来。
                shuttingDown = true
                pendingAaSetupDevice = null
                handler.removeCallbacks(wirelessWaitRetry)
                runCatching { wirelessConnector?.abortInFlight() }
                AapEgress.stop()
                stopSelf()
                return START_NOT_STICKY
            }
            // TCP 是 debug 构建的调试入口，不受路线闸门限制（方便在原版路线上临时验证 AAP）。
            AapConsts.ACTION_START_TCP -> {
                listenTcp(intent.getIntExtra(AapConsts.EXTRA_TCP_PORT, AapConsts.DEFAULT_TCP_PORT))
                listenLocal()
                return START_NOT_STICKY
            }
            AapConsts.ACTION_START_WIRELESS,
            AapConsts.ACTION_AA_SETUP_TRIGGER -> {
                // ACTION_START_WIRELESS 来自蓝牙自启/root keeper；ACTION_AA_SETUP_TRIGGER
                // 来自 WSEM 门禁 hook，都是自动路径。
                val fromAaSetup = intent.action == AapConsts.ACTION_AA_SETUP_TRIGGER
                manualSession = false
                if (route() != AapConsts.ROUTE_AAP) {
                    Log.i(TAG, "当前路线为原版，忽略无线 AAP 请求")
                    stopSelf()
                    return START_NOT_STICKY
                }
                if (!aapEnabled()) {
                    Log.i(TAG, "自动连接已关闭，忽略无线 AAP 请求")
                    stopSelf()
                    return START_NOT_STICKY
                }
                // 蓝牙自启/keeper/WSEM 直接发这个 action，不走 [start]；这里补一次编码回退复位，
                // 否则上次会话回退到 H.264 后会一直固定，用户改编码也不生效。
                AapEgress.resetCodecFallback()
                registerWirelessStarter()
                val connector = wirelessConnector
                    ?: WirelessConnector(this, wirelessLog).also { wirelessConnector = it }
                // 蓝牙 ACL 广播可能比服务启动早：接收器把车机对象一起带进来，省一次 SDP 查询。
                val parcelableDevice = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra<BluetoothDevice>(BluetoothDevice.EXTRA_DEVICE)
                }
                // 兜底：跨进程触发/调试命令可能只带地址字符串。
                val device = parcelableDevice ?: intent
                    .getStringExtra(AapConsts.EXTRA_DEVICE_ADDRESS)
                    ?.takeIf { it.isNotBlank() }
                    ?.let { address ->
                        runCatching {
                            BluetoothAdapter.getDefaultAdapter()?.getRemoteDevice(address)
                        }.getOrNull()
                    }
                if (fromAaSetup) {
                    RouteAuditLog.log(
                        "AA setup trigger action: device=${device?.address ?: "null"} " +
                            "inflight=${wirelessConnecting.get()}"
                    )
                }
                if (device != null) {
                    // WSEM/keeper 触发时接收器可能没跑过；这里补一次会话开始。
                    AapWifiAutoEnabler.onHeadUnitEvent(
                        this,
                        device.address,
                        "service:${intent.action}",
                    )
                }
                connectWireless(connector, device, fromAaSetup = fromAaSetup)
                return START_STICKY
            }
            else -> {
                // 「连接」按钮带 EXTRA_MANUAL：自动连接关闭时也要为本次会话连接。
                manualSession = intent?.getBooleanExtra(AapConsts.EXTRA_MANUAL, false) == true
                if (manualSession) {
                    wirelessWaitAttempt = 0
                    wirelessWaitFailures = 0
                }
                // USB 正常路径受路线闸门限制：原版路线由 gearhead 自己处理投影。
                if (route() != AapConsts.ROUTE_AAP) {
                    Log.i(TAG, "当前路线为原版，忽略 USB 直连请求")
                    stopSelf()
                    return START_NOT_STICKY
                }
                // 授权对话框关闭后再次 start 时 onCreate 不会再跑；这里补一次注册，
                // 让刚拿到的 BLUETOOTH_CONNECT 能生效到“蓝牙连上就自动连”。
                registerWirelessStarter()
                connect()
            }
        }
        return START_STICKY
    }

    /**
     * 调试入口：在 localhost 上等 DHU 连进来，连上就把 socket 交给 AAP 会话。
     *
     * 手机侧主动开口（TLS ClientHello + VersionRequest），DHU 是等着的服务端，两边角色正好对上。
     */
    private fun listenTcp(port: Int) {
        if (!BuildConfig.DEBUG) {
            Log.w(TAG, "TCP 调试入口只在 debug 构建里可用")
            stopSelf()
            return
        }
        mode = Mode.TCP
        tcpPort = port
        if (AapEgress.isRunning) return
        // 同一时刻只保留一个 accept 线程：重复 ACTION_START_TCP 再 bind 会 EADDRINUSE，
        // 失败后若退回 ::1，adb forward 连 127.0.0.1 反而彻底连不上。
        if (tcpServer != null) {
            Log.i(TAG, "TCP 监听已在运行，忽略重复请求")
            return
        }
        Thread({
            val server = ServerSocket()
            tcpServer = server
            try {
                server.reuseAddress = true
                // 固定绑 IPv4 回环：getLoopbackAddress() 在本机会给出 ::1，
                // 而 `adb forward tcp:5277 tcp:5278` 是连 127.0.0.1，IPv4/IPv6 不互通，
                // DHU 会一直卡在握手前（表现是 host 侧 connected、手机侧没有 accept）。
                // 绑定失败就是失败：IPv6 回环对 adb forward 没有意义，不要自欺欺人地退回。
                server.bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), port))
                Log.i(TAG, "AAP 调试监听 ${server.localSocketAddress}，等待 DHU")
                // 常驻 accept：会话断开后 DHU 可能自动重连，服务端不必反复 bind
                // （Windows 侧端口/TIME_WAIT、localabstract 的“被占用”都由此避免）。
                while (true) {
                    val socket = server.accept()
                    Log.i(TAG, "DHU 已连接：${socket.remoteSocketAddress}")
                    if (AapEgress.isRunning) {
                        Log.i(TAG, "已有 AAP 会话，关闭多余连接")
                        runCatching { socket.close() }
                    } else {
                        AapEgress.start(this, AapTcpTransport(socket))
                    }
                }
            } catch (t: Throwable) {
                Log.e(TAG, "AAP TCP 监听失败", t)
                // [B3] 绑定/接受失败不能留一个空转的前台服务。
                if (AapEgress.isRunning.not()) stopSelf()
            } finally {
                if (tcpServer === server) tcpServer = null
            }
        }, "aap-tcp-accept").start()
    }

    /**
     * 调试入口（localabstract 域，抄 AARE 的 aare_hu）：
     * `adb forward tcp:5277 localabstract:aadisplay_hu` 后 DHU 连 localhost:5277。
     * Windows 侧 TCP 端口可能被 Hyper-V/WinNAT 动态保留（bind 报 10013），
     * 域 socket 只在手机侧，转发端口号随便挑，绕开保留段。
     */
    private fun listenLocal() {
        if (!BuildConfig.DEBUG) return
        if (AapEgress.isRunning) return
        if (localServer != null) {
            Log.i(TAG, "localabstract 监听已在运行，忽略重复请求")
            return
        }
        Thread({
            val server = runCatching { android.net.LocalServerSocket(LOCAL_LISTENER) }.getOrNull()
            if (server == null) {
                Log.w(TAG, "localabstract:$LOCAL_LISTENER 监听失败（可能被占用）")
                return@Thread
            }
            localServer = server
            try {
                Log.i(TAG, "AAP 调试监听 localabstract:$LOCAL_LISTENER，等待 DHU")
                // 常驻 accept：断开重连时沿用同一个 LocalServerSocket。
                while (true) {
                    val socket = server.accept()
                    Log.i(TAG, "DHU 已连接（localabstract）")
                    if (AapEgress.isRunning) {
                        // TCP 与 localabstract 双监听时后到的连接直接关掉，别抢已建立的会话。
                        runCatching { socket.close() }
                    } else {
                        AapEgress.start(this, AapLocalSocketTransport(socket))
                    }
                }
            } catch (t: Throwable) {
                Log.w(TAG, "localabstract 监听结束：${t.message}")
            } finally {
                runCatching { server.close() }
                if (localServer === server) localServer = null
            }
        }, "aap-local-accept").start()
    }

    override fun onDestroy() {
        RouteAuditLog.log("service onDestroy")
        shuttingDown = true
        pendingAaSetupDevice = null
        markForegroundActive(false)
        AapEgress.onSessionClosed = null
        AapEgress.onSessionRunning = null
        runCatching { wirelessStarter?.unregister() }
        wirelessStarter = null
        // 服务被停掉（含路线切回原版）时，后台连接线程可能还在 RFCOMM/Wi-Fi join 里。
        runCatching { wirelessConnector?.abortInFlight() }
        wirelessConnector = null
        handler.removeCallbacksAndMessages(null)
        reconnectScheduled = false
        // [B3] 关掉还挂着的监听（accept 线程会以 SocketException 退出，幂等无害）。
        closeListeners()
        AapEgress.stop()
        // 会话结束：撤销 root Wi-Fi 批准（root 命令会阻塞，放后台）。
        Thread({ WifiApproval.releaseSession(this) }, "aad-wifi-release").start()
        super.onDestroy()
    }

    private fun connect() {
        mode = Mode.USB
        if (AapEgress.isRunning) return
        if (!autoOrManual()) {
            Log.i(TAG, "AAP 出口已关闭，不自动连接 USB 车机")
            stopSelf()
            return
        }
        // 抽 CarService 证书要扫 gearhead 的 dex，放主线程可能卡住/ANR。
        Thread({
            doConnect()
        }, "aap-usb-connect").start()
    }

    private fun doConnect() {
        // [B2] 跑在独立线程上，任何未捕获异常会直接打死整个进程；包起来并 stopSelf 收尾。
        runCatching {
            val usbManager = getSystemService(UsbManager::class.java)
            val accessory = findAapAccessory(usbManager)
            if (accessory == null) {
                // 没插 USB：车机可能是无线 AA，转到蓝牙发现/连接流程。
                Log.w(TAG, "没有找到 Android Auto accessory，尝试无线 AAP")
                val connector = wirelessConnector
                    ?: WirelessConnector(this, wirelessLog).also { wirelessConnector = it }
                connectWireless(connector)
                return
            }
            if (!usbManager.hasPermission(accessory)) {
                // 正常路径由 AapUsbAttachActivity 申请权限；这里没有权限就退出，避免反复起服务。
                Log.w(TAG, "accessory 没有授权，等待用户确认")
                stopSelf()
                return
            }
            val transport = runCatching { AapUsbTransport(usbManager, accessory) }
                .onFailure { Log.e(TAG, "打开 accessory 失败", it) }
                .getOrNull() ?: run { stopSelf(); return }
            // 打开 accessory 也可能是慢操作；期间切回原版就别再启动 AAP 会话。
            if (route() != AapConsts.ROUTE_AAP || !aapEnabled()) {
                Log.i(TAG, "路线在打开 USB accessory 期间切换，丢弃连接")
                RouteAuditLog.log("usb transport discarded: route/auto changed")
                runCatching { transport.close() }
                stopSelf()
                return
            }
            AapEgress.start(this, transport)
        }.onFailure {
            Log.e(TAG, "USB 连接流程异常", it)
            stopSelf()
        }
    }

    private fun startAsForeground() {
        RouteAuditLog.log("service startAsForeground")
        val manager = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID, getString(R.string.aap_notification_channel),
                NotificationManager.IMPORTANCE_LOW,
            )
            manager.createNotificationChannel(channel)
        }
        // 点通知回到主界面时必须复用已有任务栈：否则每次点击都会压入一个新的
        // MainActivity，按 Back 只会逐个退回主界面，看起来像“回不到桌面”。
        val pending = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP
            },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val notification: Notification = Notification.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.aap_notification_title))
            .setContentText(getString(R.string.aap_notification_text))
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentIntent(pending)
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            // AAP 是连接车机的持续性会话，优先 connectedDevice（不受 Android 15 的
            // dataSync 每日 6 小时限制）。缺少蓝牙/USB 授权时该系统类型会被拒绝，
            // 再退回 dataSync，保证 USB 授权前也能先挂住前台服务。
            try {
                startForeground(
                    NOTIFICATION_ID, notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE,
                )
                RouteAuditLog.log("service foreground started type=connectedDevice")
            } catch (e: SecurityException) {
                Log.w(TAG, "connectedDevice FGS 不可用，退回 dataSync", e)
                RouteAuditLog.log("service connectedDevice FGS failed; fallback dataSync", e)
                startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
                RouteAuditLog.log("service foreground started type=dataSync")
            }
        } else {
            startForeground(NOTIFICATION_ID, notification)
            RouteAuditLog.log("service foreground started (legacy)")
        }
    }
}
