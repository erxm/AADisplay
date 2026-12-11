package io.github.nitsuya.aa.display.aap

import android.bluetooth.BluetoothA2dp
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothHeadset
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.ParcelUuid
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import io.github.nitsuya.aa.display.aap.wireless.WirelessConnector
import io.github.nitsuya.aa.display.util.AADisplayConfig
import io.github.nitsuya.aa.display.util.RouteAuditLog
import io.github.nitsuya.aa.display.util.SharedPreferencesAccess

/**
 * AAP 路线的车机蓝牙自启入口。
 *
 * `AapEgressService` 里的 `WirelessAutoStarter` 只能在工作中的服务进程里收 ACL 广播；
 * 手机重启/进程被清掉后，服务不会自己起来，于是车机连上时没人接 AAP，
 * Android Auto 就会把车机抢走。manifest 接收器补上这第一个边沿：
 * ACL_CONNECTED / ACTION_UUID 是少数仍会送到 manifest receiver 的隐式广播。
 *
 * 和 Android Auto 原版对齐，同时监听：
 * - HFP / A2DP CONNECTION_STATE_CHANGED：有的车机先起 HFP，ACL 广播可能晚到或被 OEM 吞掉；
 * - BluetoothAdapter.STATE_CHANGED：蓝牙打开时主动开始等车/探测已配对车机。
 * 这些广播由蓝牙栈（uid 1002）发送，不是 system uid；manifest 的 exported=false
 * 会把它们挡掉，所以 manifest receiver 必须是 exported=true（action 本身是受保护广播）。
 *
 * 另外在 [Application] 里注册同一套逻辑的动态接收器：
 * - App 进程活着时，即使 OEM 拦了 manifest 蓝牙广播，也还有一次机会；
 * - 审计日志会区分 manifest/dynamic 两种投递，方便定位。
 *
 * 只在 route=aap、自动连接开启、权限齐全时才启动前台服务；其他情况直接忽略。
 */
class AapAutoStartReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val uid = if (Build.VERSION.SDK_INT >= 34) sentFromUid else -1
        val pkg = if (Build.VERSION.SDK_INT >= 34) sentFromPackage else null
        handle(context, intent, source = "manifest", senderUid = uid, senderPackage = pkg)
    }

    companion object {
        private const val TAG = "AADisplay_AapAutoStart"
        private const val DUPLICATE_START_WINDOW_MS = 2_000L

        /** WSEM 触发是权威信号，但要压掉 manifest/dynamic 两个接收器各投递一次。 */
        private const val AA_TRIGGER_DEDUPE_MS = 1_500L

        @Volatile
        private var lastStartAt = 0L

        @Volatile
        private var lastAaTriggerAt = 0L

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
                        if (c != null && i != null) {
                            val uid = if (Build.VERSION.SDK_INT >= 34) sentFromUid else -1
                            val pkg = if (Build.VERSION.SDK_INT >= 34) sentFromPackage else null
                            handle(
                                c, i, source = "dynamic",
                                senderUid = uid, senderPackage = pkg,
                            )
                        }
                    }
                }
                val filter = IntentFilter().apply { ACTIONS.forEach(::addAction) }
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

        fun handle(
            context: Context,
            intent: Intent,
            source: String,
            senderUid: Int = -1,
            senderPackage: String? = null,
        ) {
            val action = intent.action ?: return
            if (action !in ACTIONS) return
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

            // WSEM 门禁拦住 AA 无线 setup 的瞬间，hook 会发这个内部广播；
            // 此时车机 AA RFCOMM 服务才真正就绪，直接用它拉起 AAP，避免 ACL
            // 太早重试/退避导致上车几分钟后才连上。
            if (action == AapConsts.ACTION_AA_SETUP_TRIGGER) {
                handleAaSetupTrigger(context, intent, source, senderUid, senderPackage)
                return
            }

            // 蓝牙刚打开：没有 device extra。拉起服务，让它扫描已配对车机并等待 ACL。
            if (action == BluetoothAdapter.ACTION_STATE_CHANGED) {
                val state = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, -1)
                RouteAuditLog.log("receiver[$source] adapter state=$state")
                if (state != BluetoothAdapter.STATE_ON) return
                startService(context, null, source)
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
                    if (!isKnownHeadUnit(context, device, source)) {
                        // 配对缓存里没有 AA 服务：主动查 SDP，结果会以 ACTION_UUID 回来。
                        querySdpOnce(device, source)
                        return
                    }
                    true
                }
                BluetoothDevice.ACTION_UUID -> {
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
                BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED,
                BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED -> {
                    // 原版 AA 也监听 HFP/A2DP：有的车机先起 profile，ACL 广播可能晚到。
                    val state = intent.getIntExtra(BluetoothProfile.EXTRA_STATE, -1)
                    RouteAuditLog.log("receiver[$source] profile state=$state")
                    if (state != BluetoothProfile.STATE_CONNECTED &&
                        state != BluetoothProfile.STATE_CONNECTING
                    ) {
                        return
                    }
                    // CONNECTING 时原版还要求 ACL 已连接，避免配对的耳机/手表误触发。
                    if (state == BluetoothProfile.STATE_CONNECTING && !isAclConnected(device)) {
                        RouteAuditLog.log("receiver[$source] ignored: profile connecting but ACL down")
                        return
                    }
                    if (!isKnownHeadUnit(context, device, source)) {
                        querySdpOnce(device, source)
                        return
                    }
                    true
                }
                else -> false
            }
            if (!headUnit) {
                RouteAuditLog.log("receiver[$source] ignored: not an AA head unit")
                return
            }
            AapHeadUnitMemory.remember(context, device.address)
            AapWifiAutoEnabler.onHeadUnitEvent(
                context,
                device.address,
                "receiver[$source]",
                newAcl = action == BluetoothDevice.ACTION_ACL_CONNECTED,
            )
            startService(context, device, source)
        }

        /** 已缓存 AA UUID，或之前成功连过（SDP 缓存可能被系统清掉）。 */
        private fun isKnownHeadUnit(
            context: Context,
            device: BluetoothDevice,
            source: String,
        ): Boolean {
            val byUuid = runCatching { WirelessConnector.isHeadUnit(device) }.getOrDefault(false)
            val remembered = AapHeadUnitMemory.address(context)
            val result = byUuid || device.address.equals(remembered, ignoreCase = true)
            RouteAuditLog.log(
                "receiver[$source] head unit check: aaUuid=$byUuid memory=$remembered " +
                    "device=${device.address} result=$result"
            )
            return result
        }

        /** 每个进程只对同一设备做一次 SDP，避免车机原生 HFP/A2DP 反复触发扫描。 */
        private fun querySdpOnce(device: BluetoothDevice, source: String) {
            if (!sdpQueried.add(device.address)) {
                RouteAuditLog.log("receiver[$source] SDP already requested for ${device.address}; skip")
                return
            }
            val requested = runCatching { device.fetchUuidsWithSdp() }.getOrDefault(false)
            RouteAuditLog.log(
                "receiver[$source] cached UUID has no AA; fetchUuidsWithSdp=$requested"
            )
        }

        /** 原版 AA 对 CONNECTING 状态会额外确认 ACL；隐藏 API 不可用时退回只处理 CONNECTED。 */
        private fun isAclConnected(device: BluetoothDevice): Boolean = runCatching {
            BluetoothDevice::class.java.getMethod("isConnected").invoke(device) as Boolean
        }.getOrDefault(false)

        /**
         * WSEM 门禁 hook 发来的触发：带车机地址，来源必须是 gearhead。
         *
         * 这里不要求 SDP 缓存里已经有 AA UUID —— 有些车机只有在 WSEM 开始时才
         * 打开 RFCOMM，缓存可能一直是空的。
         */
        private fun handleAaSetupTrigger(
            context: Context,
            intent: Intent,
            source: String,
            senderUid: Int,
            senderPackage: String?,
        ) {
            val expectedToken = runCatching {
                AADisplayConfig.AapTriggerToken.get(
                    SharedPreferencesAccess.openForHooks(context, AADisplayConfig.ConfigName)
                )
            }.getOrNull()?.takeIf { it.isNotBlank() }
            val providedToken = intent.getStringExtra(AapConsts.EXTRA_TRIGGER_TOKEN)
            val tokenOk = expectedToken != null &&
                providedToken != null &&
                expectedToken == providedToken
            val senderOk = isTrustedAaSetupSender(context, senderUid, senderPackage)
            if (!tokenOk && !senderOk) {
                RouteAuditLog.log(
                    "receiver[$source] AA setup trigger rejected: " +
                        "token=${if (providedToken == null) "missing" else "mismatch"} " +
                        "senderUid=$senderUid senderPkg=$senderPackage"
                )
                return
            }
            RouteAuditLog.log(
                "receiver[$source] AA setup trigger auth=${if (tokenOk) "token" else "sender"}"
            )
            val address = intent.getStringExtra(AapConsts.EXTRA_DEVICE_ADDRESS)
            if (address.isNullOrBlank()) {
                RouteAuditLog.log("receiver[$source] AA setup trigger ignored: no address")
                return
            }
            val device = runCatching {
                BluetoothAdapter.getDefaultAdapter()?.getRemoteDevice(address)
            }.getOrNull()
            if (device == null) {
                RouteAuditLog.log("receiver[$source] AA setup trigger ignored: bad address $address")
                return
            }
            if (device.bondState != BluetoothDevice.BOND_BONDED) {
                RouteAuditLog.log("receiver[$source] AA setup trigger ignored: ${device.address} not bonded")
                return
            }
            RouteAuditLog.log(
                "receiver[$source] AA setup trigger device=${device.address} " +
                    "name=${runCatching { device.name }.getOrNull()}"
            )
            AapHeadUnitMemory.remember(context, device.address)
            AapWifiAutoEnabler.onHeadUnitEvent(context, device.address, "aa-setup")
            startService(context, device, source = "aa-setup", force = true)
        }

        /** gearhead 的 WSEM hook 在 gearhead 进程里发广播；按发送方 uid/包名校验。 */
        private fun isTrustedAaSetupSender(
            context: Context,
            senderUid: Int,
            senderPackage: String?,
        ): Boolean {
            if (Build.VERSION.SDK_INT < 34) {
                RouteAuditLog.log("receiver[aa-setup] ignored: sender verification needs API 34")
                return false
            }
            val gearhead = "com.google.android.projection.gearhead"
            val gearheadUid = runCatching {
                context.packageManager.getPackageUid(gearhead, 0)
            }.getOrDefault(-1)
            return senderPackage == gearhead ||
                (gearheadUid != -1 && senderUid == gearheadUid)
        }

        private fun startService(
            context: Context,
            device: BluetoothDevice?,
            source: String,
            force: Boolean = false,
        ) {
            // manifest 与 dynamic 可能同时收到同一条广播；只允许其中一次真正拉起服务。
            val now = SystemClock.elapsedRealtime()
            if (force) {
                // WSEM 通常紧跟 ACL（<2s），必须绕过普通 ACL 的 2s 去重；
                // 但仍要压掉 manifest/dynamic 对同一次 WSEM 的重复投递。
                if (now - lastAaTriggerAt < AA_TRIGGER_DEDUPE_MS) {
                    RouteAuditLog.log(
                        "receiver[$source] duplicate AA trigger skipped (${now - lastAaTriggerAt}ms)"
                    )
                    return
                }
                lastAaTriggerAt = now
            } else if (now - lastStartAt < DUPLICATE_START_WINDOW_MS) {
                RouteAuditLog.log("receiver[$source] duplicate trigger skipped (${now - lastStartAt}ms)")
                return
            }
            lastStartAt = now

            val service = Intent(context, AapEgressService::class.java)
                .setAction(
                    if (force) AapConsts.ACTION_AA_SETUP_TRIGGER else AapConsts.ACTION_START_WIRELESS
                )
            if (device != null) {
                service.putExtra(BluetoothDevice.EXTRA_DEVICE, device)
                // 兜底：某些调用路径/调试命令只带地址字符串；服务端会用它重建 BluetoothDevice。
                service.putExtra(AapConsts.EXTRA_DEVICE_ADDRESS, device.address)
            }
            val result = runCatching { ContextCompat.startForegroundService(context, service) }
            RouteAuditLog.log(
                "receiver[$source] start AAP service device=${device?.address ?: "auto"} " +
                    "ok=${result.isSuccess} err=${result.exceptionOrNull()}"
            )
            result.onFailure { Log.w(TAG, "start AAP foreground service failed", it) }
            if (result.isSuccess) {
                // 新一次车机连接意味着 auto-connect 是用户当前意图；同步部署 keeper，
                // 万一服务随后被杀，不用等下一次 ACL 或重启。
                AapRootKeeper.sync(context)
            }
        }

        private val ACTIONS = listOf(
            BluetoothDevice.ACTION_ACL_CONNECTED,
            BluetoothDevice.ACTION_UUID,
            BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED,
            BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED,
            BluetoothAdapter.ACTION_STATE_CHANGED,
            AapConsts.ACTION_AA_SETUP_TRIGGER,
        )

        private val sdpQueried = java.util.Collections.synchronizedSet(HashSet<String>())
    }
}
