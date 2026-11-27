package io.github.nitsuya.aa.display.aap

import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.ParcelUuid
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import io.github.nitsuya.aa.display.aap.wireless.WirelessConnector

/**
 * AAP 路线的车机蓝牙自启入口。
 *
 * `AapEgressService` 里的 `WirelessAutoStarter` 只能在工作中的服务进程里收 ACL 广播；
 * 手机重启/进程被清掉后，服务不会自己起来，于是车机连上时没人接 AAP，
 * Android Auto 就会把车机抢走。manifest 接收器补上这第一个边沿：
 * ACL_CONNECTED / ACTION_UUID 是少数仍会送到 manifest receiver 的隐式广播。
 *
 * 只在 route=aap、自动连接开启、权限齐全时才启动前台服务；其他情况直接忽略。
 */
class AapAutoStartReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action
        if (action != BluetoothDevice.ACTION_ACL_CONNECTED && action != BluetoothDevice.ACTION_UUID) {
            return
        }
        if (AapEgressService.route(context) != AapConsts.ROUTE_AAP) return
        if (!AapEgressService.autoConnectEnabled(context)) return

        val missing = AapEgressService.missingWirelessPermissions(context)
        if (missing.isNotEmpty()) {
            Log.i(TAG, "skip AAP auto start; missing ${missing.joinToString { it.substringAfterLast('.') }}")
            return
        }

        val device = IntentCompat.getParcelableExtra(
            intent,
            BluetoothDevice.EXTRA_DEVICE,
            BluetoothDevice::class.java,
        ) ?: return

        val headUnit = when (action) {
            BluetoothDevice.ACTION_ACL_CONNECTED -> {
                if (WirelessConnector.isHeadUnit(device)) {
                    true
                } else {
                    // 配对时缓存的 SDP 可能没有 AA 服务（新配对/系统清过缓存）：
                    // 主动查一次，结果会以 ACTION_UUID 回来，再走下面的分支。
                    Log.i(TAG, "cached UUID has no AA service; fetching SDP for ${device.address}")
                    runCatching { device.fetchUuidsWithSdp() }
                    return
                }
            }
            else -> {
                val uuids = IntentCompat.getParcelableArrayExtra(
                    intent,
                    BluetoothDevice.EXTRA_UUID,
                    ParcelUuid::class.java,
                )?.filterIsInstance<ParcelUuid>()?.toTypedArray()
                WirelessConnector.hasAaUuid(uuids) || WirelessConnector.isHeadUnit(device)
            }
        }
        if (!headUnit) return

        Log.i(TAG, "car bluetooth connected on AAP route: ${device.address}; starting AAP service")
        val service = Intent(context, AapEgressService::class.java)
            .setAction(AapConsts.ACTION_START_WIRELESS)
            .putExtra(BluetoothDevice.EXTRA_DEVICE, device)
        runCatching { ContextCompat.startForegroundService(context, service) }
            .onFailure { Log.w(TAG, "start AAP foreground service failed", it) }
    }

    private companion object {
        const val TAG = "AADisplay_AapAutoStart"
    }
}
