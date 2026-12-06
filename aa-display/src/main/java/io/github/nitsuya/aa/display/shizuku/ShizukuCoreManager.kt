package io.github.nitsuya.aa.display.shizuku

import android.view.Display
import android.view.MotionEvent
import android.view.Surface
import android.view.SurfaceControl
import io.github.nitsuya.aa.display.App
import io.github.nitsuya.aa.display.model.RecentTask
import io.github.nitsuya.aa.display.util.RouteAuditLog
import io.github.nitsuya.aa.display.xposed.ICoreManager
import io.github.nitsuya.aa.display.xposed.IVirtualDisplayCreatedListener

/**
 * Shizuku 独立后端。
 *
 * 只在模块/root 不可用、Shizuku 已授权时由 [io.github.nitsuya.aa.display.CoreApi] 返回。
 * 所有特权操作转发给 UserService；手机端悬浮窗由 [ShizukuPhoneWindows] 在 App 进程创建。
 *
 * 原版 CoreManager（system_server binder）与这里没有任何共享状态，root 路线不会
 * 创建/调用这个对象，因此不会污染 Root 基线的建屏、锁屏与音频行为。
 */
object ShizukuCoreManager : ICoreManager {
    private const val TAG = "AAD_ShizukuCoreManager"

    private fun svc(): ICoreManager? = ShizukuCoreClient.service

    private inline fun call(name: String, block: (ICoreManager) -> Unit) {
        val remote = svc()
        if (remote == null) {
            android.util.Log.w(TAG, "$name skipped: UserService unavailable")
            return
        }
        runCatching { block(remote) }
            .onFailure { RouteAuditLog.log("shizuku core $name failed", it) }
    }

    override fun asBinder() = svc()?.asBinder()

    // ---- version / identity ----

    override fun getVersionName(): String? = svc()?.versionName

    override fun getVersionCode(): Int = svc()?.versionCode ?: 0

    override fun getUid(): Int = svc()?.uid ?: -1

    override fun getBuildTime(): Long = svc()?.buildTime ?: 0L

    // ---- 建屏 ----

    override fun onCreateDisplay(
        with: Int,
        height: Int,
        densityDpi: Int,
        surface: Surface?,
        listener: IVirtualDisplayCreatedListener,
    ) {
        // Shizuku 后端不支持原版 gearhead 路线；UserService 会回一个无效 display。
        call("onCreateDisplay") { it.onCreateDisplay(with, height, densityDpi, surface, listener) }
    }

    override fun onCreateAapDisplay(
        width: Int,
        height: Int,
        densityDpi: Int,
        surface: Surface?,
        listener: IVirtualDisplayCreatedListener,
    ) {
        val remote = svc()
        if (remote == null) {
            runCatching { listener.onAvailableDisplay(Display.INVALID_DISPLAY, false) }
            return
        }
        // 建屏回调由 UserService 返回 displayId；App 进程拿不到 system_server 的
        // DisplayWindow，所以在这里转交手机端悬浮窗。
        val wrapped = object : IVirtualDisplayCreatedListener.Stub() {
            override fun onAvailableDisplay(displayId: Int, create: Boolean) {
                runCatching { listener.onAvailableDisplay(displayId, create) }
                if (displayId != Display.INVALID_DISPLAY) {
                    ShizukuPhoneWindows.onDisplayReady(App, displayId, width, height, densityDpi)
                }
            }
        }
        runCatching { remote.onCreateAapDisplay(width, height, densityDpi, surface, wrapped) }
            .onFailure {
                RouteAuditLog.log("shizuku core onCreateAapDisplay failed", it)
                runCatching { listener.onAvailableDisplay(Display.INVALID_DISPLAY, false) }
            }
    }

    override fun onExternalDisplayAttached(
        displayId: Int,
        width: Int,
        height: Int,
        densityDpi: Int,
        listener: IVirtualDisplayCreatedListener,
    ) {
        call("onExternalDisplayAttached") {
            it.onExternalDisplayAttached(displayId, width, height, densityDpi, listener)
        }
    }

    override fun setDisplaySurface(surface: Surface?) {
        call("setDisplaySurface") { it.setDisplaySurface(surface) }
    }

    override fun onDestroyDisplay() {
        call("onDestroyDisplay") { it.onDestroyDisplay() }
        ShizukuPhoneWindows.onSessionEnd()
    }

    // ---- 启动应用 ----

    override fun startLauncher() = call("startLauncher") { it.startLauncher() }

    override fun startActivity(packageName: String, userId: Int) =
        call("startActivity") { it.startActivity(packageName, userId) }

    override fun startTaskId(taskId: Int, packageName: String, userId: Int) =
        call("startTaskId") { it.startTaskId(taskId, packageName, userId) }

    // ---- 任务 ----

    override fun moveTaskId(taskId: Int, isVirtualDisplay: Boolean) =
        call("moveTaskId") { it.moveTaskId(taskId, isVirtualDisplay) }

    override fun moveTaskToFront(taskId: Int) =
        call("moveTaskToFront") { it.moveTaskToFront(taskId) }

    override fun moveSecondTaskToFront() =
        call("moveSecondTaskToFront") { it.moveSecondTaskToFront() }

    override fun removeTask(taskId: Int) = call("removeTask") { it.removeTask(taskId) }

    // ---- 输入 ----

    override fun pressKey(action: Int) = call("pressKey") { it.pressKey(action) }

    override fun touch(motionEvent: MotionEvent) = call("touch") { it.touch(motionEvent) }

    override fun toggleDisplayPower() = call("toggleDisplayPower") { it.toggleDisplayPower() }

    override fun displayPower(displayPower: Boolean) =
        call("displayPower") { it.displayPower(displayPower) }

    // ---- 镜像 ----

    override fun addMirror(surfaceControl: SurfaceControl) =
        call("addMirror") { it.addMirror(surfaceControl) }

    override fun removeMirror(surfaceControl: SurfaceControl) =
        call("removeMirror") { it.removeMirror(surfaceControl) }

    // ---- 最近任务 ----

    override fun getRecentTask(): RecentTask =
        runCatching { svc()?.recentTask }.getOrNull() ?: RecentTask(emptyList(), emptyList())

    // ---- 杂项 ----

    override fun testCode(action: String) = call("testCode") { it.testCode(action) }

    override fun toast(msg: String) = call("toast") { it.toast(msg) }

    override fun printLog(tag: String, msg: String) = call("printLog") { it.printLog(tag, msg) }

    override fun reportCoolwalkRailSnapshot(
        phase: Int,
        touchRailWidthPx: Int,
        fullHuWidthPx: Int,
        facetDisplayId: Int,
    ) = Unit

    override fun getCoolwalkRailSnapshot(): IntArray =
        intArrayOf(0, 0, 0, Display.INVALID_DISPLAY)

    override fun getCoolwalkReconnectEpochMs(): Long = 0L

    override fun notifyCoolwalkFullBleed() = Unit

    override fun notifyRouteChanged(route: String) =
        call("notifyRouteChanged") { it.notifyRouteChanged(route) }

    override fun connectBluetoothProfiles(address: String): Boolean = false

    // ---- AAP 音频 ----

    override fun setAapAudioEnabled(enabled: Boolean) =
        call("setAapAudioEnabled") { it.setAapAudioEnabled(enabled) }

    override fun pullAapAudio(maxBytes: Int): ByteArray =
        runCatching { svc()?.pullAapAudio(maxBytes) }.getOrNull() ?: ByteArray(0)

    override fun isAapAudioArmed(): Boolean =
        runCatching { svc()?.isAapAudioArmed }.getOrNull() ?: false
}
