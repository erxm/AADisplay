package io.github.nitsuya.aa.display.ui.window

import android.view.MotionEvent
import android.view.SurfaceControl
import io.github.nitsuya.aa.display.model.RecentTask

/**
 * DisplayWindow 需要的宿主能力。
 *
 * 原版路线由 system_server 里的 AaVirtualDisplayAdapter 实现；
 * Shizuku 路线由 App 进程的代理实现，把输入/镜像/任务操作转发给 UserService。
 * 这样 DisplayWindow 的布局、拖动、镜像触摸逻辑可以原样复用。
 */
interface PhoneWindowHost {
    val displayId: Int
    val densityDpi: Int

    fun onPressKey(keyCode: Int)

    fun startLauncher()

    fun moveSecondTaskToFront()

    fun onTouch(event: MotionEvent)

    fun addMirror(surfaceControl: SurfaceControl)

    fun removeMirror(surfaceControl: SurfaceControl)

    fun getRecentTaskForWindow(withSnapshot: Boolean): RecentTask
}
