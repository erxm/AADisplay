package io.github.nitsuya.aa.display.aap

import android.bluetooth.BluetoothManager
import android.content.Context
import android.os.Build
import java.util.UUID

/**
 * 稳定的手机身份，供 WPP 和 AAP 会话共用。
 *
 * WPP 的 WifiVersionResponse 必须带 device_serial 和 phone_info.instance_id：
 * 后装车机/Google receiver 库在缺少 instance_id 时会忽略手机除 ping/version 外的
 * 所有消息，永远不发 WifiStartRequest（AARE #137 / #139）。AAP 会话的
 * PhoneDescription 也用同一个 id，保持和官方手机一致。
 */
object AapInstance {
    private const val PREFS = "aap_instance"
    private const val KEY_ID = "instance_id"

    /** gearhead 钩子抓到的 AA 自己的 instance_id（优先级高于本地 UUID）。 */
    private const val KEY_AA_ID = "aa_instance_id"

    @Volatile
    private var cached: String? = null

    fun id(context: Context): String {
        cached?.let { return it }
        synchronized(this) {
            cached?.let { return it }
            val prefs = context.applicationContext
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            // 车机已经把 AA 记成这台手机时，用 AA 的 ID 继续，避免被当成新设备。
            val value = prefs.getString(KEY_AA_ID, null)?.takeIf { it.isNotBlank() }
                ?: prefs.getString(KEY_ID, null)?.takeIf { it.isNotBlank() }
                ?: UUID.randomUUID().toString().also {
                    prefs.edit().putString(KEY_ID, it).apply()
                }
            cached = value
            return value
        }
    }

    /** RouteAuditReceiver 收到 gearhead 钩子的 AA instance_id 后调用。 */
    fun onAaInstanceIdCaptured(context: Context, id: String) {
        val value = id.trim().takeIf { it.isNotBlank() } ?: return
        context.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_AA_ID, value)
            .apply()
        cached = value
    }

    /** 蓝牙名优先（车机会显示它），读不到时退回机型。 */
    fun deviceName(context: Context): String = runCatching {
        context.getSystemService(BluetoothManager::class.java)?.adapter?.name
    }.getOrNull()?.takeIf { it.isNotBlank() } ?: Build.MODEL
}
