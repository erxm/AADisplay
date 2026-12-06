package io.github.nitsuya.aa.display

import io.github.nitsuya.aa.display.shizuku.ShizukuSupport
import io.github.nitsuya.aa.display.xposed.CoreManager

/** 当前进程可用的特权后端。 */
enum class PrivilegeBackend {
    /** 模块自身的 system_server 进程（uid 1000）。 */
    SYSTEM,

    /** LSPosed 模块已激活，CoreManager 走 system_server binder（Root 基线路径）。 */
    ROOT,

    /** 模块不可用，但 Shizuku 已运行并授权，特权操作在 UserService(shell uid) 里执行。 */
    SHIZUKU,

    /** 两种后端都没有。 */
    NONE,
}

/**
 * 特权后端判定。
 *
 * 规则（用户要求）：模块/root 可用时永远优先走 system_server 原路径；
 * 只有模块不可用且 Shizuku 已运行并授权时才选择 Shizuku UserService。
 * 这样 root 设备不会因为装了 Shizuku 而改变任何投屏行为。
 */
object PrivilegeState {
    @Volatile
    private var cached: PrivilegeBackend? = null

    /** 模块（system_server 后端）的构建时间；0 表示模块未激活/未连接。 */
    fun moduleBuildTime(): Long = runCatching { CoreManager.getBuildTime() }.getOrDefault(0L)

    fun moduleActive(): Boolean = moduleBuildTime() != 0L

    /** 一次性取得“后端 + 模块构建时间”，避免界面重复探测。 */
    data class Snapshot(val backend: PrivilegeBackend, val moduleBuildTime: Long)

    fun snapshot(): Snapshot {
        if (IsSystemEnv) {
            return Snapshot(PrivilegeBackend.SYSTEM, BuildConfig.BUILD_TIME)
        }
        val buildTime = moduleBuildTime()
        val backend = when {
            buildTime != 0L -> PrivilegeBackend.ROOT
            ShizukuSupport.isRunning() && ShizukuSupport.isGranted() -> PrivilegeBackend.SHIZUKU
            else -> PrivilegeBackend.NONE
        }
        cached = backend
        return Snapshot(backend, buildTime)
    }

    fun current(): PrivilegeBackend = cached ?: snapshot().backend

    fun isRoot(): Boolean = current() == PrivilegeBackend.ROOT

    fun isShizuku(): Boolean = current() == PrivilegeBackend.SHIZUKU

    /** Shizuku 启动/授权状态或模块激活状态变化后重新判定。 */
    fun invalidate() {
        cached = null
    }
}
