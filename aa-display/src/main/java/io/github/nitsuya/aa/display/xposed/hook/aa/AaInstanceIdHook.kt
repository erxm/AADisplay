package io.github.nitsuya.aa.display.xposed.hook.aa

import android.content.SharedPreferences
import com.github.kyuubiran.ezxhelper.utils.hookBefore
import io.github.nitsuya.aa.display.xposed.HookAuditLog
import io.github.nitsuya.aa.display.xposed.hook.AaHook
import io.github.nitsuya.aa.display.xposed.hook.HookTarget
import io.github.nitsuya.aa.display.xposed.log
import org.luckypray.dexkit.DexKitBridge
import java.lang.reflect.Method

/**
 * 抓取 Android Auto 自己的手机 instance_id。
 *
 * gearhead 的 WPP 会话构造函数（`kgt.c(long, Duration, int, ..., String, CarBluetoothData)`）
 * 从 GMS 收到一个 String，随后写入 `jqf.j`，最终成为 WPP
 * `WifiVersionResponse.device_serial` / `phone_info.device_id`。把它抓下来发给模块 App，
 * AAP 后续就用同一个 AA 身份，车机不会把模块当成一台新手机。
 *
 * 只在一次 legacy AA 无线连接时触发；hook 本身不影响 gearhead 行为。
 */
object AaInstanceIdHook : AaHook() {
    override val tagName: String = "AAD_AaInstanceIdHook"

    private const val MARKER = "Starting car connection for session %d (start time %s) of type %d"

    @Volatile
    private var method: Method? = null

    @Volatile
    private var lastSent: String? = null

    override fun isSupportProcess(processName: String): Boolean = true

    override fun loadDexClass(bridge: DexKitBridge, target: HookTarget) {
        val found = bridge.findMethod {
            matcher { usingStrings(MARKER) }
        }.mapNotNull { data ->
            runCatching { data.getMethodInstance(target.classLoader) }.getOrNull()
        }.firstOrNull { candidate ->
            candidate.parameterCount == 7 &&
                candidate.parameterTypes.any { it == String::class.java }
        } ?: run {
            HookAuditLog.log("AA instance-id anchor NOT FOUND")
            throw NoSuchMethodException("$tagName: car connection method not found")
        }
        method = found
        HookAuditLog.log(
            "AA instance-id anchor: ${found.declaringClass.name}#${found.name}" +
                "(${found.parameterTypes.joinToString { it.simpleName }})",
        )
    }

    override fun hook(config: SharedPreferences?, target: HookTarget) {
        val m = method ?: return
        m.isAccessible = true
        m.hookBefore { param ->
            // The method has exactly one String argument: GMS's phone instance id.
            val id = param.args.firstOrNull { it is String && it.isNotBlank() } as? String
                ?: return@hookBefore
            if (id == lastSent) return@hookBefore
            lastSent = id
            HookAuditLog.sendInstanceId(id)
            HookAuditLog.log("AA instance id captured (${id.take(8)}…)")
            log(tagName, "captured AA instance id (${id.take(8)}…)")
        }
    }
}
