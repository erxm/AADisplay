package io.github.nitsuya.aa.display.aap

import android.content.Context
import android.os.PowerManager

/**
 * AAP 投屏期间的屏幕电源策略。
 *
 * 默认实现与 Root 基线完全一致：App 进程持 SCREEN_BRIGHT|ACQUIRE_CAUSES_WAKEUP。
 * Shizuku 后端没有 system_server 宿主，MIUI 会把 App 的亮屏锁标成 DISABLED；
 * 该后端在启动时用自己的实现替换默认策略，root/module 路径永远不会走到 Shizuku 实现。
 */
object AapProjectionPower {
    fun interface Policy {
        /** @return 会话结束时由调用方释放的锁；null 表示当前后端不持锁。 */
        fun acquire(context: Context): PowerManager.WakeLock?
    }

    private val defaultPolicy = Policy { context ->
        val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
        val lock = pm.newWakeLock(
            PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP,
            "AADisplay:aapProjection",
        )
        lock.setReferenceCounted(false)
        lock.acquire()
        lock
    }

    @Volatile
    private var policy: Policy = defaultPolicy

    fun acquire(context: Context): PowerManager.WakeLock? = policy.acquire(context)

    /** 仅 Shizuku 后端使用；传 null 恢复默认的 Root 基线行为。 */
    fun setPolicy(newPolicy: Policy?) {
        policy = newPolicy ?: defaultPolicy
    }
}
