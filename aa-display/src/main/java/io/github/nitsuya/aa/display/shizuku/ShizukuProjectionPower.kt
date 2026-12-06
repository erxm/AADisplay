package io.github.nitsuya.aa.display.shizuku

import android.content.Context
import android.os.PowerManager
import io.github.nitsuya.aa.display.aap.AapProjectionPower

/**
 * Shizuku 后端的投屏电源策略。
 *
 * App 进程的 SCREEN_BRIGHT wake lock 会被 MIUI PowerKeeper 标成 DISABLED；
 * 持有这种“被禁用但仍存在”的亮屏锁会让熄屏后的唤醒卡死。这里只保 CPU，
 * 亮屏/唤醒由 UserService 以 shell 身份执行（见 ShizukuCoreService）；安全锁屏无法绕过。
 */
object ShizukuProjectionPower : AapProjectionPower.Policy {
    override fun acquire(context: Context): PowerManager.WakeLock? {
        val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
        val lock = pm.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            "AADisplay:aapProjectionCpu",
        )
        lock.setReferenceCounted(false)
        lock.acquire()
        return lock
    }
}
