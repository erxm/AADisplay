package io.github.nitsuya.aa.display.aap

import android.content.Context

/**
 * 记住上一次确认过的无线 Android Auto 车机。
 *
 * 有些车机/盒子不会主动回连手机，车机蓝牙在系统里一直处于“已配对但未连接”，
 * 模块只有等 ACL_CONNECTED 才能启动。记住地址后，AAP 路线可以主动通过
 * RFCOMM 找它（见 WirelessConnector.bondedHeadUnits），不必用户每次去
 * 蓝牙设置里点一下。地址只在确认过 AA UUID 的车机上写入。
 */
object AapHeadUnitMemory {
    private const val PREFS = "aap_head_unit"
    private const val KEY_ADDRESS = "address"

    @Volatile
    private var cached: String? = null

    fun address(context: Context): String? {
        cached?.let { return it }
        synchronized(this) {
            cached?.let { return it }
            val value = context.applicationContext
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getString(KEY_ADDRESS, null)
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
            cached = value
            return value
        }
    }

    fun remember(context: Context, address: String) {
        val value = address.trim()
        if (value.isEmpty() || value.equals(cached, ignoreCase = true)) return
        context.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_ADDRESS, value)
            .apply()
        cached = value
    }
}
