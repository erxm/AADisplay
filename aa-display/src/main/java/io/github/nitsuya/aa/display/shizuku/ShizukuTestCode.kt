package io.github.nitsuya.aa.display.shizuku

/**
 * Shizuku UserService 的扩展动作。
 *
 * 这些能力不属于原版 [io.github.nitsuya.aa.display.xposed.ICoreManager] 的公共契约
 * （AIDL 保持 Root 基线原样），通过已有的 `testCode(String)` 通道下发，避免为 Shizuku
 * 单独扩接口、也避免 root 路径感知这些字段。
 */
object ShizukuTestCode {
    private const val OVERLAY = "overlay"
    private const val BATTERY = "battery"
    private const val ALLOW = "allow"

    const val AA = "aa"
    const val DISABLE = "disable"
    const val ENABLE = "enable"

    fun overlayAllow(packageName: String): String = "$OVERLAY:$ALLOW:$packageName"

    fun batteryAllow(packageName: String): String = "$BATTERY:$ALLOW:$packageName"

    fun aaDisable(): String = "$AA:$DISABLE"

    fun aaEnable(): String = "$AA:$ENABLE"

    /** @return 解析后的 (动作, 参数)；无法识别时返回 null。 */
    fun parse(action: String): Pair<String, String>? {
        val parts = action.split(':', limit = 3)
        if (parts.size == 2 && parts[0] == AA) {
            return when (parts[1]) {
                DISABLE, ENABLE -> AA to parts[1]
                else -> null
            }
        }
        if (parts.size != 3) return null
        val command = when (parts[0]) {
            OVERLAY, BATTERY -> parts[0]
            else -> return null
        }
        if (parts[1] != ALLOW) return null
        val pkg = parts[2].trim()
        if (pkg.isEmpty()) return null
        return command to pkg
    }
}
