// 来源：AADisplay lagXkjy 分支（https://github.com/lagXkjy/AADisplay，@ 1886f69），
// GPL-3.0；底层协议来自 AARE（https://github.com/prototux/AARE，GPL-3.0-or-later，
// vendored 于 vendor/aare-aap）。本项目的 AAP 直连路线受其启发（其分支多数场景适用性更广）；
// 本仓库按 GPL-3.0 分发，改动见根目录 NOTICE-AAP.md。
// 无线 AAP 连接器。本分支去掉了依赖 system_server 私有扩展的
// preferCellularOverUnvalidatedWifi / armCarAccessoryWifi，仅保留纯 App 侧可用的流程。
package io.github.nitsuya.aa.display.aap.wireless

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.InetAddresses
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.ParcelUuid
import io.github.nitsuya.aa.display.aap.AapHeadUnitMemory
import io.github.nitsuya.aa.display.aap.AapInstance
import io.github.nitsuya.aa.display.aap.PermissionSupport
import io.github.nitsuya.aa.display.util.AADisplayConfig
import io.github.nitsuya.aa.display.util.SharedPreferencesAccess
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import net.prototux.aare.aap.AapLog
import net.prototux.aare.aap.SocketTransport
import net.prototux.aare.aap.Transport
import net.prototux.aare.aap.wireless.AA_WIRELESS_UUID
import net.prototux.aare.aap.wireless.JoinResult
import net.prototux.aare.aap.wireless.WifiCredentials
import net.prototux.aare.aap.wireless.WirelessBootstrap
import net.prototux.aare.aap.wireless.WirelessBootstrapException
import net.prototux.aare.aap.wireless.WirelessHandshake
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/** Wireless connection setup failed; [message] says at which step. */
class WirelessException(message: String, cause: Throwable? = null) : IOException(message, cause)

/** Runtime permissions the user has not granted (yet). Request [missing] and try again. */
class WirelessPermissionException(val missing: List<String>) :
    SecurityException("wireless Android Auto needs the permission(s): ${missing.joinToString { it.substringAfterLast('.') }}")

/**
 * Wireless Android Auto, phone side: Bluetooth RFCOMM to the head unit's Android Auto service,
 * the [WirelessBootstrap] exchange over it, joining the head unit's Wi-Fi, then a TCP connection
 * to its AAP server. The phone is the client at every step. The head unit must be bonded (paired)
 * and is usually already connected for calls (HFP) when this runs.
 */
@SuppressLint("MissingPermission") // every entry point calls requirePermissions()
class WirelessConnector(context: Context, private val log: AapLog, private val options: Options = Options()) {

    class Options(
        val rfcommAttempts: Int = 3,
        /** Joining the head unit's network, including the time the user takes to approve it. */
        val joinTimeoutMs: Long = 40_000,
        /** Gearhead: 10 s, 3 tries. The head unit's server may come up a bit after its Wi-Fi. */
        val tcpConnectTimeoutMs: Int = 10_000,
        val tcpAttempts: Int = 3,
        /** Pin the BSSID the head unit sent: lets Android skip the approval dialog next time. */
        val matchBssid: Boolean = true,
        val bootstrap: WirelessBootstrap.Options = WirelessBootstrap.Options(),
    )

    private val context = context.applicationContext
    private val adapter: BluetoothAdapter? = context.getSystemService(BluetoothManager::class.java)?.adapter

    /**
     * 单个车机的 WPP 握手调优。部分老车机（如 2016 款、WPP 1.0）在版本交换后
     * 不会主动发 WifiStartRequest，而是在等手机先问；AARE 对这种失败会置
     * `noStartRequest`。这里按设备逐级升级：先发手机侧 START_REQUEST，再尝试
     * 适配器握手顺序（去掉 serial/instanceId/phone ping）。
     */
    private data class BootstrapTuning(
        val stage: Int = 0,
        val phoneStartDelayMs: Long = 0L,
        val handshake: WirelessHandshake = WirelessHandshake.BUILT_IN,
    )

    private val tunings = java.util.concurrent.ConcurrentHashMap<String, BootstrapTuning>()

    /** The handshake used by the latest bootstrap; the AAP session echoes the HU version for ADAPTER. */
    @Volatile
    var lastHandshake: WirelessHandshake? = null
        private set

    private fun tuningFor(address: String): BootstrapTuning {
        // Manual override (Wireless compatibility): Adapter for aftermarket boxes, Built-in for
        // strict OEM units. Auto keeps the per-device escalation.
        val configured = runCatching {
            AADisplayConfig.AapWirelessHandshake.get(
                SharedPreferencesAccess.openForHooks(context, AADisplayConfig.ConfigName),
            )
        }.getOrNull()
        return when (configured) {
            "adapter" -> BootstrapTuning(2, 3_000L, WirelessHandshake.ADAPTER)
            "builtin" -> BootstrapTuning(0, 0L, WirelessHandshake.BUILT_IN)
            else -> tunings[address] ?: BootstrapTuning()
        }
    }

    private fun bootstrapOptionsFor(address: String): WirelessBootstrap.Options {
        val tuning = tuningFor(address)
        lastHandshake = tuning.handshake
        // Strict receivers (Google's receiver library, some OEM head units) ignore the phone
        // unless the version response carries device_serial and phone_info.instance_id.
        val identity = AapInstance.id(context)
        return options.bootstrap.copy(
            deviceSerial = options.bootstrap.deviceSerial ?: identity,
            instanceId = options.bootstrap.instanceId ?: identity,
            deviceName = options.bootstrap.deviceName ?: AapInstance.deviceName(context),
            phoneStartDelayMs = tuning.phoneStartDelayMs,
            handshake = tuning.handshake,
        )
    }

    private fun noteBootstrapFailure(address: String, t: Throwable) {
        val failure = generateSequence(t) { it.cause }
            .filterIsInstance<WirelessBootstrapException>()
            .firstOrNull() ?: return
        if (!failure.noStartRequest) return
        val current = tuningFor(address)
        val next = when (current.stage) {
            0 -> BootstrapTuning(1, 3_000L, WirelessHandshake.BUILT_IN)
            1 -> BootstrapTuning(2, 3_000L, WirelessHandshake.ADAPTER)
            else -> return
        }
        tunings[address] = next
        log.w(
            "wireless: ${address} sent no WifiStartRequest; next attempt " +
                "stage=${next.stage} phoneStart=${next.phoneStartDelayMs}ms handshake=${next.handshake}",
        )
    }

    /**
     * 正在进行中的一次连接尝试。路线切回原版或服务销毁时，仅仅关闭已经建立的
     * session 不够：RFCOMM 连接/WPP 交换/WifiNetworkSpecifier join 还在后台线程里跑，
     * 会和 Android Auto 抢车机。abortInFlight() 让这些步骤立刻退出并释放资源。
     */
    @Volatile
    private var activeAttempt: Attempt? = null

    /**
     * Bonded head units offering wireless Android Auto that are already connected over Bluetooth.
     * For the case where the car was connected before AARE could react to the ACL-connect
     * broadcast (#56): we can't wait for an edge that already passed, so we look at the current
     * state. Uses the hidden isConnected(); if it can't be read, returns empty and the normal
     * ACL-connect path is unaffected.
     */
    @SuppressLint("MissingPermission")
    fun findConnectedHeadUnits(): List<BluetoothDevice> {
        requirePermissions(bluetoothPermissions())
        val adapter = adapter ?: return emptyList()
        if (!adapter.isEnabled) return emptyList()
        return adapter.bondedDevices.orEmpty().filter { isHeadUnit(it) && isConnected(it) }
    }

    /** Whether the phone currently has an ACL link to [device]. Hidden API, best-effort. */
    @SuppressLint("MissingPermission")
    fun isAclConnected(device: BluetoothDevice): Boolean = runCatching {
        BluetoothDevice::class.java.getMethod("isConnected").invoke(device) as Boolean
    }.getOrDefault(false)

    private fun isConnected(device: BluetoothDevice): Boolean = isAclConnected(device)

    /**
     * Bonded head units we may proactively connect to: devices whose cached SDP lists Android
     * Auto wireless, plus the last unit that actually worked (some stacks drop the cached UUID
     * after a while). Used when the car does not start the Bluetooth connection itself.
     */
    @SuppressLint("MissingPermission")
    fun bondedHeadUnits(): List<BluetoothDevice> {
        requirePermissions(bluetoothPermissions())
        val adapter = adapter ?: return emptyList()
        if (!adapter.isEnabled) return emptyList()
        val known = AapHeadUnitMemory.address(context)
        val bonded = adapter.bondedDevices.orEmpty()
            .filter { it.bondState == BluetoothDevice.BOND_BONDED }
        // Known unit first: its UUID cache is the one most likely to have aged out.
        return bonded.sortedByDescending { it.address.equals(known, ignoreCase = true) }
            .filter { isHeadUnit(it) || (known != null && it.address.equals(known, ignoreCase = true)) }
    }

    /**
     * Connects to [device] and returns the AAP byte pipe. Cancelling the coroutine aborts the
     * attempt and releases everything it set up. Must run while the app is in the foreground (an
     * activity or a foreground service): Android refuses Wi-Fi requests from background apps.
     */
    suspend fun connect(device: BluetoothDevice): Transport {
        val attempt = Attempt(device)
        activeAttempt = attempt
        try {
            val result = CompletableDeferred<Transport>()
            thread(name = "aa-wireless-connect", isDaemon = true) {
                try {
                    result.complete(attempt.run())
                } catch (t: Throwable) {
                    result.completeExceptionally(t)
                }
            }
            try {
                return result.await()
            } catch (e: CancellationException) {
                attempt.abort()
                throw e
            }
        } finally {
            if (activeAttempt === attempt) activeAttempt = null
        }
    }

    /** Blocking variant of [connect], for callers that already have a worker thread. */
    fun connectBlocking(device: BluetoothDevice): Transport {
        val attempt = Attempt(device)
        activeAttempt = attempt
        try {
            return attempt.run()
        } finally {
            if (activeAttempt === attempt) activeAttempt = null
        }
    }

    /**
     * 取消正在进行的连接。幂等；没有在途尝试时什么都不做。
     * 调用方：服务停止、路线切回原版。
     */
    fun abortInFlight() {
        activeAttempt?.abort()
    }

    /** Permissions [connect] needs on this Android version; the UI can request the missing ones. */
    fun requiredPermissions(): List<String> = bluetoothPermissions() + wifiPermissions()

    // ---- one connection attempt ----

    private inner class Attempt(private val device: BluetoothDevice) {
        private val aborted = AtomicBoolean(false)
        @Volatile private var rfcomm: BluetoothSocket? = null
        @Volatile private var bootstrap: WirelessBootstrap? = null
        @Volatile private var network: HeadUnitNetwork? = null
        @Volatile private var tcp: Socket? = null
        @Volatile private var transport: Transport? = null

        fun run(): Transport {
            requirePermissions(requiredPermissions())
            val adapter = adapter ?: throw WirelessException("this phone has no Bluetooth")
            if (!adapter.isEnabled) throw WirelessException("Bluetooth is turned off")
            // A secure RFCOMM connect to an unbonded device starts pairing, and the session trusts the head
            // unit's certificate on first use because the user bonded it. BONDING: the user is pairing it now.
            if (device.bondState == BluetoothDevice.BOND_NONE) {
                throw WirelessException("${device.address} is not paired: pair the head unit in Bluetooth settings first")
            }
            try {
                val socket = openRfcomm(adapter)
                val net = HeadUnitNetwork(context, log, options.joinTimeoutMs, options.matchBssid).also { network = it }
                val (ip, port) = bootstrap(socket, net)
                val headUnitNetwork = net.network ?: throw WirelessException("lost the head unit's network")
                val tcpSocket = connectTcp(headUnitNetwork, ip, port)
                val name = "wifi \"${net.ssid}\" $ip:$port (${runCatching { device.name }.getOrNull() ?: device.address})"
                val t = WirelessTransport(SocketTransport(tcpSocket, name), ::abort)
                transport = t
                // A dead Wi-Fi link otherwise only shows up as a TCP timeout much later.
                net.onLost = { t.close() }
                if (aborted.get()) throw WirelessException("cancelled")
                log.i(
                    "wireless: connected, $name " +
                        "(tuning stage=${tuningFor(device.address).stage})",
                )
                return t
            } catch (e: Throwable) {
                // Only an outside abort turns the worker's socket errors into "cancelled": read it before marking.
                val wasAborted = aborted.getAndSet(true)
                // Not abort(): if it already ran, it missed what this thread opened after it (between a
                // checkNotAborted() and the field write), and every such path ends here.
                releaseAll()
                noteBootstrapFailure(device.address, e)
                if (wasAborted && e !is WirelessException) throw WirelessException("cancelled", e)
                throw e
            }
        }

        /** Stops the attempt and releases everything it opened. Idempotent. */
        fun abort() {
            if (aborted.compareAndSet(false, true)) releaseAll()
        }

        /**
         * Releases TCP, RFCOMM and the network request (last, so a blocked join() wakes up).
         * Safe to call more than once: every close is idempotent.
         */
        private fun releaseAll() {
            transport?.let { runCatching { it.close() } }
            tcp?.let { runCatching { it.close() } }
            bootstrap?.close()
            rfcomm?.let { runCatching { it.close() } }
            network?.release()
        }

        private fun openRfcomm(adapter: BluetoothAdapter): BluetoothSocket {
            // An ongoing discovery slows connections down a lot. Needs BLUETOOTH_SCAN on 12+.
            try {
                adapter.cancelDiscovery()
            } catch (e: SecurityException) {
                log.d("wireless: cannot cancel discovery: $e")
            }
            var last: IOException? = null
            for (attempt in 1..options.rfcommAttempts) {
                checkNotAborted()
                // Secure (authenticated, encrypted) like Gearhead; the device must be bonded. The
                // UUID is resolved over SDP by connect().
                val socket = device.createRfcommSocketToServiceRecord(AA_UUID)
                rfcomm = socket
                try {
                    socket.connect()
                    log.i("wireless: RFCOMM connected to ${device.address}")
                    return socket
                } catch (e: IOException) {
                    last = e
                    runCatching { socket.close() }
                    log.w("wireless: RFCOMM attempt $attempt/${options.rfcommAttempts} to ${device.address} failed: ${e.message}")
                    if (attempt < options.rfcommAttempts) Thread.sleep(1_000L * attempt)
                }
            }
            throw WirelessException("cannot reach the Android Auto service of ${device.address} over Bluetooth " +
                "(is wireless Android Auto enabled on the head unit? re-pairing can help)", last)
        }

        /** Runs the RFCOMM exchange on its own thread, which then keeps the link for the session. */
        private fun bootstrap(socket: BluetoothSocket, net: HeadUnitNetwork): Pair<String, Int> {
            val ready = CompletableFuture<Pair<String, Int>>()
            val tuning = tuningFor(device.address)
            log.i(
                "wireless: WPP tuning stage=${tuning.stage} " +
                    "phoneStart=${tuning.phoneStartDelayMs}ms handshake=${tuning.handshake}",
            )
            val b = WirelessBootstrap(socket.inputStream, socket.outputStream, object : WirelessBootstrap.Listener {
                override fun connectWifi(credentials: WifiCredentials): JoinResult {
                    // 只走 App 侧的 WifiNetworkSpecifier 请求（local-only 网络，不做默认路由）；
                    // 不写系统 Wi-Fi 配置，避免改动用户的网络设置。
                    return net.join(credentials)
                }
                override fun onReady(ip: String, port: Int) {
                    ready.complete(ip to port)
                }
            }, log, bootstrapOptionsFor(device.address))
            bootstrap = b
            thread(name = "aa-wireless-rfcomm", isDaemon = true) {
                try {
                    b.run()
                    // Some head units (the dongle) hang up once they have our answers; the session goes on.
                    log.i("wireless: Bluetooth bootstrap link ended")
                } catch (e: Throwable) {
                    ready.completeExceptionally(e)
                }
                if (!ready.isDone) ready.completeExceptionally(WirelessException("bootstrap ended without result"))
            }
            return try {
                // The bootstrap bounds itself (message timeouts + join timeout); this is a backstop.
                ready.get(options.joinTimeoutMs + 3 * options.bootstrap.messageTimeoutMs, TimeUnit.MILLISECONDS)
            } catch (e: ExecutionException) {
                val cause = e.cause ?: e
                throw if (cause is IOException) cause else WirelessException(cause.message ?: "wireless bootstrap failed", cause)
            } catch (e: TimeoutException) {
                throw WirelessException("wireless bootstrap took too long", e)
            }
        }

        private fun connectTcp(network: Network, ip: String, port: Int): Socket {
            // Literal addresses need no DNS; resolve anything else on the head unit's network.
            val address = runCatching {
                InetAddresses.parseNumericAddress(ip)
            }.getOrElse { network.getByName(ip) }
            var last: IOException? = null
            for (attempt in 1..options.tcpAttempts) {
                checkNotAborted()
                // Bound to the head unit's network: it is not the default network (no internet).
                val socket = network.socketFactory.createSocket()
                tcp = socket
                try {
                    socket.connect(InetSocketAddress(address, port), options.tcpConnectTimeoutMs)
                    return socket
                } catch (e: IOException) {
                    last = e
                    runCatching { socket.close() }
                    log.w("wireless: TCP attempt $attempt/${options.tcpAttempts} to $ip:$port failed: ${e.message}")
                    if (attempt < options.tcpAttempts) Thread.sleep(1_000)
                }
            }
            throw WirelessException("cannot connect to the head unit's Android Auto server at $ip:$port", last)
        }

        private fun checkNotAborted() {
            if (aborted.get()) throw WirelessException("cancelled")
        }
    }

    /** The TCP transport plus what keeps it alive: closing it also drops the RFCOMM link and the network request. */
    private class WirelessTransport(private val tcp: SocketTransport, private val release: () -> Unit) : Transport {
        override val name: String get() = tcp.name
        override val input: InputStream get() = tcp.input
        override val output: OutputStream get() = tcp.output
        private val closed = AtomicBoolean(false)

        override fun close() {
            if (!closed.compareAndSet(false, true)) return
            tcp.close()
            release()
        }
    }

    // ---- permissions ----

    private fun bluetoothPermissions(): List<String> =
        // Before Android 12 the Bluetooth permissions are install-time ones.
        listOf(Manifest.permission.BLUETOOTH_CONNECT)

    private fun wifiPermissions(): List<String> = buildList {
        add(Manifest.permission.CHANGE_NETWORK_STATE)
        // HeadUnitNetwork reads WifiManager.isWifiEnabled() before requesting the network.
        add(Manifest.permission.ACCESS_WIFI_STATE)
        add(Manifest.permission.CHANGE_WIFI_STATE)
        // registerNetworkCallback / getLinkProperties.
        add(Manifest.permission.ACCESS_NETWORK_STATE)
        // Wi-Fi network requests involve scans: location before Android 13, "nearby devices" since.
        add(Manifest.permission.NEARBY_WIFI_DEVICES)
        // Android 17 drops traffic to local addresses (the head unit's AAP server) without it.
        // Android 16+ local-network permission (string may be absent on older compile SDKs).
        if (Build.VERSION.SDK_INT >= 36) add("android.permission.ACCESS_LOCAL_NETWORK")
    }

    private fun requirePermissions(permissions: List<String>) {
        // 未在系统里定义的权限（本机 HyperOS 的 ACCESS_LOCAL_NETWORK）永远拿不到，
        // 不能因为它把无线 AAP 整条链路拦死。
        val missing = permissions.filter {
            PermissionSupport.isDefined(context, it) && !granted(it)
        }
        if (missing.isNotEmpty()) throw WirelessPermissionException(missing)
    }

    private fun granted(permission: String) = context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    companion object {
        val AA_UUID: UUID = UUID.fromString(AA_WIRELESS_UUID)
        /** Some Android versions report 128-bit SDP UUIDs byte-reversed; Gearhead accepts both. */
        private val AA_UUID_REVERSED: UUID = UUID.fromString("669a0c20-0008-f4bd-e611-cb52007ae14d")

        /** Whether [device]'s cached SDP services include Android Auto wireless. Needs BLUETOOTH_CONNECT. */
        @SuppressLint("MissingPermission")
        fun isHeadUnit(device: BluetoothDevice): Boolean = hasAaUuid(device.uuids)

        internal fun hasAaUuid(uuids: Array<out ParcelUuid>?): Boolean =
            uuids.orEmpty().any { it.uuid == AA_UUID || it.uuid == AA_UUID_REVERSED }
    }
}
