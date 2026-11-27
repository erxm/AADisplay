package io.github.nitsuya.aa.display.aap

import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.ParcelUuid
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import io.github.nitsuya.aa.display.aap.wireless.WirelessConnector
import io.github.nitsuya.aa.display.util.RouteAuditLog

/**
 * AAP 路线的车机蓝牙自启入口。
 *
 * `AapEgressService` 里的 `WirelessAutoStarter` 只能在工作中的服务进程里收 ACL 广播；
 * 手机重启/进程被清掉后，服务不会自己起来，于是车机连上时没人接 AAP，
 * Android Auto 就会把车机抢走。manifest 接收器补上这第一个边沿：
 * ACL_CONNECTED / ACTION_UUID 是少数仍会送到 manifest receiver 的隐式广播。
 *
 * 另外在 [Application] 里注册同一套逻辑的动态接收器：
 * - App 进程活着时，即使 OEM 拦了 manifest 蓝牙广播，也还有一次机会；
 * - 审计日志会区分 manifest/dynamic 两种投递，方便定位。
 *
 * 只在 route=aap、自动连接开启、权限齐全时才启动前台服务；其他情况直接忽略。
 */
class AapAutoStartReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        handle(context, intent, source = "manifest")
    }

    companion object {
        private const val TAG = "AADisplay_AapAutoStart"
        private const val DUPLICATE_START_WINDOW_MS = 2_000L

        @Volatile
        private var lastStartAt = 0L

        @Volatile
        private var dynamicRegistered = false

        /** App 进程内的兜底/诊断接收器；只在进程活着时有效。 */
        @Synchronized
        fun registerDynamic(context: Context) {
            if (dynamicRegistered) return
            runCatching {
                val appContext = context.applicationContext
                val receiver = object : BroadcastReceiver() {
                    override fun onReceive(c: Context?, i: Intent?) {
                        if (c != null && i != null) handle(c, i, source = "dynamic")
                    }
                }
                val filter = IntentFilter(BluetoothDevice.ACTION_ACL_CONNECTED).apply {
                    addAction(BluetoothDevice.ACTION_UUID)
                }
                ContextCompat.registerReceiver(
                    appContext,
                    receiver,
                    filter,
                    ContextCompat.RECEIVER_EXPORTED,
                )
                dynamicRegistered = true
                Log.i(TAG, "dynamic BT receiver registered")
            }.onFailure { Log.w(TAG, "dynamic BT receiver register failed", it) }
        }

        fun handle(context: Context, intent: Intent, source: String) {
            val action = intent.action ?: return
            if (action != BluetoothDevice.ACTION_ACL_CONNECTED && action != BluetoothDevice.ACTION_UUID) {
                return
            }
            RouteAuditLog.install(context)
            RouteAuditLog.log("receiver[$source] action=$action")

            val route = AapEgressService.route(context)
            val auto = AapEgressService.autoConnectEnabled(context)
            val missing = AapEgressService.missingWirelessPermissions(context)
            RouteAuditLog.log("receiver[$source] route=$route auto=$auto missing=$missing")
            if (route != AapConsts.ROUTE_AAP) {
                RouteAuditLog.log("receiver[$source] ignored: route != aap")
                return
            }
            if (!auto) {
                RouteAuditLog.log("receiver[$source] ignored: auto connect disabled")
                return
            }
            if (missing.isNotEmpty()) {
                RouteAuditLog.log("receiver[$source] ignored: missing ${missing.joinToString { it.substringAfterLast('.') }}")
                return
            }

            val device = IntentCompat.getParcelableExtra(
                intent,
                BluetoothDevice.EXTRA_DEVICE,
                BluetoothDevice::class.java,
            )
            if (device == null) {
                RouteAuditLog.log("receiver[$source] ignored: no BluetoothDevice extra")
                return
            }
            val name = runCatching { device.name }.getOrNull()
            val cachedUuids = runCatching { device.uuids?.map { it.uuid.toString() } }.getOrNull()
            RouteAuditLog.log(
                "receiver[$source] device=${device.address} name=$name bond=${device.bondState} uuids=$cachedUuids"
            )

            val headUnit = when (action) {
                BluetoothDevice.ACTION_ACL_CONNECTED -> {
                    val cached = runCatching { WirelessConnector.isHeadUnit(device) }.getOrDefault(false)
                    if (!cached) {
                        // 配对缓存里没有 AA 服务：主动查 SDP，结果会以 ACTION_UUID 回来。
                        val requested = runCatching { device.fetchUuidsWithSdp() }.getOrDefault(false)
                        RouteAuditLog.log("receiver[$source] cached UUID has no AA; fetchUuidsWithSdp=$requested")
                        return
                    }
                    true
                }
                else -> {
                    val uuids = IntentCompat.getParcelableArrayExtra(
                        intent,
                        BluetoothDevice.EXTRA_UUID,
                        ParcelUuid::class.java,
                    )?.filterIsInstance<ParcelUuid>()?.toTypedArray()
                    val matched = runCatching {
                        WirelessConnector.hasAaUuid(uuids) || WirelessConnector.isHeadUnit(device)
                    }.getOrDefault(false)
                    RouteAuditLog.log(
                        "receiver[$source] ACTION_UUID uuids=${uuids?.map { it.uuid }} matched=$matched"
                    )
                    matched
                }
            }
            if (!headUnit) {
                RouteAuditLog.log("receiver[$source] ignored: not an AA head unit")
                return
            }

            // manifest 与 dynamic 可能同时收到同一条广播；只允许其中一次真正拉起服务。
            val now = SystemClock.elapsedRealtime()
            if (now - lastStartAt < DUPLICATE_START_WINDOW_MS) {
                RouteAuditLog.log("receiver[$source] duplicate trigger skipped (${now - lastStartAt}ms)")
                return
            }
            lastStartAt = now

            val service = Intent(context, AapEgressService::class.java)
                .setAction(AapConsts.ACTION_START_WIRELESS)
                .putExtra(BluetoothDevice.EXTRA_DEVICE, device)
            val result = runCatching { ContextCompat.startForegroundService(context, service) }
            RouteAuditLog.log(
                "receiver[$source] start AAP service ok=${result.isSuccess} err=${result.exceptionOrNull()}"
            )
            result.onFailure { Log.w(TAG, "start AAP foreground service failed", it) }
            if (result.isSuccess) {
                // 新一次车机连接意味着 auto-connect 是用户当前意图；同步部署 keeper，
                // 万一服务随后被杀，不用等下一次 ACL 或重启。
                AapRootKeeper.sync(context)
            }
        }
    }
}
