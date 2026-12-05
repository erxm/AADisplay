package io.github.nitsuya.aa.display.xposed

import android.content.SharedPreferences
import io.github.nitsuya.aa.display.aap.AapConsts
import io.github.nitsuya.aa.display.util.AADisplayConfig
import java.util.concurrent.atomic.AtomicBoolean

/**
 * hook 进程侧的路线门禁。
 *
 * `AapRoute` 是唯一事实来源；[HookPreferences] 在现代 API 下是实时远端配置，
 * 所以这里每次事件都以实时值为准，不做安装期缓存。原版钩子与 AAP 服务必须共用
 * 这一个判据，否则会出现“配置选了 AAP、实际仍走原版”的分裂。
 *
 * 唯一的例外是**读不到配置**时：远端配置在进程刚启动的极短窗口内可能尚未就绪
 * （HookPreferences 有 2s 失败退避）。此时不能把已确认的 AAP 路线当成原版，
 * 否则 WSEM 硬门禁会瞬间失效、原版无线 setup 抢走车机；退回到本进程最后一次
 * 成功读到的路线，只有从未读到过才按原版处理（保持旧行为）。
 */
object RouteGate {
    @Volatile
    private var lastKnown: String? = null

    private fun readRoute(config: SharedPreferences?): String? = runCatching {
        config ?: return@runCatching null
        AADisplayConfig.AapRoute.get(config)
    }.getOrNull()?.trim()?.takeIf { it.isNotBlank() }

    private fun readFresh(): String? = readRoute(HookPreferences.get())

    /** 当前路线；实时读取，读不到时用本进程最后一次已知值，再退回原版。 */
    fun route(): String {
        val fresh = readFresh()
        if (fresh != null) {
            lastKnown = fresh
            return fresh
        }
        return lastKnown ?: AapConsts.ROUTE_LEGACY
    }

    /**
     * 等待路线就绪。进程刚启动时 [HookPreferences] 有 2 秒失败退避，如果 WSEM
     * 恰好在窗口内触发，[route] 会退回 legacy，导致 AAP 路线下原版无线 setup
     * 漏过门禁（2026-12-01 中午现象）。WSEM 在后台线程调用本方法，短暂等待
     * 配置就绪再决定；超时仍未知返回 null（调用方按原版处理）。
     */
    fun awaitKnown(timeoutMs: Long): String? {
        lastKnown?.let { return it }
        readFresh()?.let {
            lastKnown = it
            return it
        }
        val config = HookPreferences.waitFor(timeoutMs)
        readRoute(config)?.let {
            lastKnown = it
            return it
        }
        return lastKnown
    }

    private val preloadStarted = AtomicBoolean(false)

    /** 进程启动时后台预读一次，尽量在第一次 WSEM 调用前把路线缓存好。 */
    fun preload() {
        if (!preloadStarted.compareAndSet(false, true)) return
        Thread({
            awaitKnown(3_000L)
        }, "aad-route-preload").apply {
            isDaemon = true
            start()
        }
    }

    /** App 的路线切换广播到达时同步一次，避免广播后远端配置短暂读不到又退回旧值。 */
    fun remember(route: String?) {
        val normalized = route?.trim()?.takeIf { it.isNotBlank() } ?: return
        lastKnown = normalized
    }

    /** AAP 直连模式：原版路线必须让出车机传输通道。 */
    fun isAap(): Boolean = route() == AapConsts.ROUTE_AAP

    fun legacyAllowed(): Boolean = !isAap()
}
