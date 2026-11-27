package io.github.nitsuya.aa.display.xposed

import io.github.nitsuya.aa.display.aap.AapConsts
import io.github.nitsuya.aa.display.util.AADisplayConfig

/**
 * hook 进程侧的路线门禁。
 *
 * `AapRoute` 是唯一事实来源；[HookPreferences] 在现代 API 下是实时远端配置，
 * 所以这里每次事件都重新读，不做安装期缓存。原版钩子与 AAP 服务必须共用这一个判据，
 * 否则会出现“配置选了 AAP、实际仍走原版”的分裂。
 */
object RouteGate {
    /** 当前路线；读不到配置时按原版处理（保持旧行为）。 */
    fun route(): String = runCatching {
        val config = HookPreferences.get() ?: return@runCatching AapConsts.ROUTE_LEGACY
        AADisplayConfig.AapRoute.get(config)
    }.getOrDefault(AapConsts.ROUTE_LEGACY).orEmpty().let { route ->
        if (route.isBlank()) AapConsts.ROUTE_LEGACY else route
    }

    /** AAP 直连模式：原版路线必须让出车机传输通道。 */
    fun isAap(): Boolean = route() == AapConsts.ROUTE_AAP

    fun legacyAllowed(): Boolean = !isAap()
}
