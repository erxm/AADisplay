// 来源：AADisplay lagXkjy 分支（https://github.com/lagXkjy/AADisplay，
// @ 1886f69），GPL-3.0；底层协议来自 AARE（https://github.com/prototux/AARE，
// GPL-3.0-or-later）。本项目的 AAP 直连路线受其启发（其分支多数场景适用性更广）；
// 本仓库按 GPL-3.0 分发，改动见根目录 NOTICE-AAP.md。
// 车机 Wi-Fi 网络加入（WifiNetworkSpecifier，App 私有 local-only 网络）。
// 本分支 minSdk=31，已删掉 Android 8/9 的 joinLegacy 旧路径。
package io.github.nitsuya.aa.display.aap.wireless

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.MacAddress
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.net.wifi.WifiNetworkSpecifier
import net.prototux.aare.aap.AapLog
import net.prototux.aare.aap.wireless.JoinResult
import net.prototux.aare.aap.wireless.WifiCredentials
import net.prototux.aare.aap.wireless.WifiSecurity
import net.prototux.aare.aap.wireless.WppStatus
import java.net.Inet4Address
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * The head unit's Wi-Fi network for one session: joined with a [WifiNetworkSpecifier] request,
 * which gives an app-private, local-only network (no internet, never the default route) that
 * lasts as long as the request is registered. Sockets must be bound to [network].
 *
 * Android 10+ shows a system "connect to device" dialog for such a request, unless this app
 * already got approval for the same SSID *and* BSSID (hence passing the BSSID when known). The
 * request is only accepted from a foreground app (or, on newer versions, a foreground service).
 * On single-radio phones, joining drops the phone's normal Wi-Fi for the session.
 */
@SuppressLint("MissingPermission") // checked by WirelessConnector before use
internal class HeadUnitNetwork(
    context: Context,
    private val log: AapLog,
    /** How long the request may take, user approval included. */
    private val timeoutMs: Long,
    private val matchBssid: Boolean = true,
) {
    private val context = context.applicationContext
    private val connectivity = context.getSystemService(ConnectivityManager::class.java)
    private val wifi = context.getSystemService(WifiManager::class.java)

    /** The joined network; null until [join] succeeded. */
    @Volatile var network: Network? = null
        private set
    @Volatile var ssid: String? = null
        private set
    /** Called (on a ConnectivityManager thread) when the joined network goes away. */
    @Volatile var onLost: (() -> Unit)? = null

    private var callback: ConnectivityManager.NetworkCallback? = null
    @Volatile private var pending: CompletableFuture<JoinResult>? = null
    @Volatile private var released = false

    /** Throttle for [logRssi]; the AP's RSSI moves in small steps Android may report in bursts. */
    @Volatile private var lastRssiLogMs = 0L

    /**
     * Diagnostics only: surface the signal level on the head unit's AP so a gradual Wi-Fi
     * degradation (distance, channel scan, interference) is visible in logcat before the
     * link drops and kills the AAP session.
     */
    private fun logRssi(caps: NetworkCapabilities, ssid: String) {
        val rssi = (caps.transportInfo as? WifiInfo)?.rssi ?: return
        // RSSI_UNKNOWN is gone from the API 36 SDK; real AP readings are roughly -130..0.
        if (rssi <= -127 || rssi > 0) return
        val now = System.currentTimeMillis()
        if (now - lastRssiLogMs < 10_000) return
        lastRssiLogMs = now
        val level = when {
            rssi >= -60 -> "strong"
            rssi >= -70 -> "fair"
            rssi >= -80 -> "weak"
            else -> "very weak"
        }
        log.i("wireless: \"$ssid\" rssi=${rssi}dBm ($level)")
    }

    /** Blocks until the phone has an IPv4 address on the head unit's network, or fails. */
    fun join(credentials: WifiCredentials): JoinResult {
        if (released) return JoinResult.Failed(WppStatus.WIFI_NETWORK_UNAVAILABLE, "cancelled")
        if (wifi?.isWifiEnabled != true) {
            // Apps cannot turn Wi-Fi on since Android 10; the head unit shows its own hint for this status.
            return JoinResult.Failed(WppStatus.PHONE_WIFI_DISABLED, "Wi-Fi is turned off on the phone")
        }
        ssid = credentials.ssid
        findExisting(credentials)?.let { return it }

        // 扫描缓存里已经看不到车机 AP 时直接失败：此时发 WifiNetworkSpecifier
        // 只会在系统里弹一次“连接到此设备”，随后仍然连不上（中午日志里每轮都弹）。
        if (visibleInScan(credentials) == false) {
            log.i("wireless: \"${credentials.ssid}\" not in scan results; skip network request")
            return JoinResult.Failed(
                WppStatus.WIFI_NETWORK_UNAVAILABLE,
                "network \"${credentials.ssid}\" not in scan results",
            )
        }

        val specifier = try {
            specifier(credentials)
        } catch (e: IllegalArgumentException) {
            return JoinResult.Failed(WppStatus.WIFI_INCORRECT_CREDENTIALS, "unusable credentials: ${e.message}")
        }
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .setNetworkSpecifier(specifier)
            .build()
        val result = CompletableFuture<JoinResult>()
        pending = result
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(n: Network) {
                log.i("wireless: \"${credentials.ssid}\" available as $n")
                network = n
                connectivity.getLinkProperties(n)?.let { if (ipv4(it) != null) result.complete(joined(it)) }
            }

            // onAvailable can come before DHCP results are visible; wait for an IPv4 address.
            override fun onLinkPropertiesChanged(n: Network, lp: LinkProperties) {
                if (n == network && ipv4(lp) != null) result.complete(joined(lp))
            }

            // Disconnection forensics: RSSI trend on the head unit's AP while the session is up.
            override fun onCapabilitiesChanged(n: Network, caps: NetworkCapabilities) {
                if (n == network) logRssi(caps, credentials.ssid)
            }

            // Not found within the timeout, or the user declined the dialog.
            override fun onUnavailable() {
                result.complete(JoinResult.Failed(WppStatus.WIFI_NETWORK_UNAVAILABLE,
                    "network \"${credentials.ssid}\" not found, or the connection request was declined"))
            }

            override fun onLost(n: Network) {
                if (n != network) return
                log.w("wireless: lost the head unit's network \"${credentials.ssid}\"")
                if (!result.isDone) {
                    network = null
                } else {
                    onLost?.invoke()
                }
            }
        }
        callback = cb
        log.i("wireless: requesting network \"${credentials.ssid}\" (${credentials.security}); Android may ask the user to approve")
        // AAP 会话期间保持批准（服务启动时已设置一次，这里再刷新确认）；不要在请求结束后
        // 立刻撤销：本 ROM 的批准字段跨线程无同步，逐请求切换会让下一次请求读到旧值又弹框。
        val approved = WifiApproval.approve(context)
        if (approved) log.i("wireless: request pre-approved through root, dialog should be skipped")
        connectivity.requestNetwork(request, cb, timeoutMs.toInt())
        if (released) { // raced with release()
            runCatching { connectivity.unregisterNetworkCallback(cb) }
            return JoinResult.Failed(WppStatus.WIFI_NETWORK_UNAVAILABLE, "cancelled")
        }
        return try {
            result.get(timeoutMs + 5_000, TimeUnit.MILLISECONDS)
        } catch (_: TimeoutException) {
            JoinResult.Failed(WppStatus.WIFI_NETWORK_UNAVAILABLE, "no address on \"${credentials.ssid}\" after ${timeoutMs / 1000} s")
        }
    }

    /** Drops the network request (Android then disconnects from the head unit). Idempotent. */
    fun release() {
        released = true
        pending?.complete(JoinResult.Failed(WppStatus.WIFI_NETWORK_UNAVAILABLE, "cancelled"))
        callback?.let { runCatching { connectivity.unregisterNetworkCallback(it) } }
        callback = null
        network = null
    }

    private fun specifier(c: WifiCredentials): WifiNetworkSpecifier {
        val builder = WifiNetworkSpecifier.Builder().setSsid(c.ssid)
        val bssid = c.bssid
        if (matchBssid && bssid != null) builder.setBssid(MacAddress.fromString(bssid))
        when (c.security) {
            WifiSecurity.OPEN -> {}
            // A transition-mode (WPA2/WPA3) access point accepts a WPA2 PSK, also from phones without SAE.
            WifiSecurity.WPA2_PERSONAL, WifiSecurity.WPA2_WPA3_PERSONAL -> builder.setWpa2Passphrase(c.password)
            WifiSecurity.WPA3_PERSONAL -> builder.setWpa3Passphrase(c.password)
            WifiSecurity.UNSUPPORTED -> throw IllegalArgumentException("security mode ${c.securityMode} is not supported")
        }
        return builder.build()
    }

    /**
     * If the phone already is on that SSID (a saved network, or a previous session's request still
     * up), a specifier request could make Android tear that connection down and rebuild it; use
     * the existing network instead. Reading SSIDs needs the location permission; without it we
     * just make the request. When the head unit gave a BSSID the network must match it too, so a
     * look-alike access point with the same SSID is never reused.
     */
    /**
     * 车机 AP 是否在系统扫描缓存里。null = 无法判断（没有缓存、权限/定位关闭），
     * 此时交给系统正常请求；只有明确“有缓存但没有这个 SSID/BSSID”才提前失败。
     */
    private fun visibleInScan(c: WifiCredentials): Boolean? {
        val manager = wifi ?: return null
        val results = runCatching { manager.scanResults }.getOrNull() ?: return null
        if (results.isEmpty()) return null
        val wantBssid = if (matchBssid) c.bssid else null
        return results.any { r ->
            r.SSID == c.ssid &&
                (wantBssid == null || r.BSSID.equals(wantBssid, ignoreCase = true))
        }
    }

    private fun findExisting(c: WifiCredentials): JoinResult? {
        val ssid = c.ssid
        val wantBssid = if (matchBssid) c.bssid else null
        if (context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) return null
        val found = CompletableFuture<Network>()
        val listen = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        val cb =
            // Since Android 12 the SSID is only in the capabilities' WifiInfo, and only with this flag.
            object : ConnectivityManager.NetworkCallback(ConnectivityManager.NetworkCallback.FLAG_INCLUDE_LOCATION_INFO) {
                override fun onCapabilitiesChanged(n: Network, caps: NetworkCapabilities) {
                    val info = caps.transportInfo as? WifiInfo ?: return
                    if (unquote(info.ssid) == ssid && bssidMatches(info.bssid, wantBssid)) {
                        if (!found.isDone) found.complete(n)
                        // Same reuse path as join(): keep the RSSI trend visible.
                        logRssi(caps, ssid)
                    }
                }
                override fun onLost(n: Network) = onExistingLost(n, found)
            }
        connectivity.registerNetworkCallback(listen, cb)
        // Callbacks for networks that are already up arrive right after registration.
        val n = runCatching { found.get(EXISTING_LOOKUP_MS, TimeUnit.MILLISECONDS) }.getOrNull()
        val lp = n?.let { connectivity.getLinkProperties(it) }
        if (n == null || lp == null || ipv4(lp) == null || released) {
            runCatching { connectivity.unregisterNetworkCallback(cb) }
            return null
        }
        // Keep the listen callback for the session: it reports when that network goes away.
        log.i("wireless: already connected to \"$ssid\", using that network")
        network = n
        callback = cb
        return joined(lp)
    }

    private fun onExistingLost(n: Network, found: CompletableFuture<Network>) {
        if (n != network || !found.isDone) return
        log.w("wireless: lost the head unit's network \"$ssid\"")
        onLost?.invoke()
    }

    private fun joined(lp: LinkProperties): JoinResult.Joined {
        val gateway = lp.routes.firstOrNull { it.isDefaultRoute && it.gateway is Inet4Address }?.gateway
            ?: lp.dhcpServerAddress
        return JoinResult.Joined(localAddress = ipv4(lp)?.hostAddress, gateway = gateway?.hostAddress)
    }

    private fun ipv4(lp: LinkProperties) = lp.linkAddresses.map { it.address }.firstOrNull { it is Inet4Address }

    /** No BSSID wanted matches anything; otherwise the phone must know the current one and it must be equal. */
    private fun bssidMatches(actual: String?, wanted: String?) =
        wanted == null || actual.equals(wanted, ignoreCase = true)

    private fun unquote(s: String?) = s?.removeSurrounding("\"")

    private companion object {
        const val EXISTING_LOOKUP_MS = 700L
    }
}
