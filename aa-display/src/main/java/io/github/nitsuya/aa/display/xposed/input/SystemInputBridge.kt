package io.github.nitsuya.aa.display.xposed.input

import android.view.Display
import android.view.InputEvent
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.MotionEvent
import android.util.Log
import com.github.kyuubiran.ezxhelper.utils.findAllMethods
import com.github.kyuubiran.ezxhelper.utils.hookBefore
import com.github.kyuubiran.ezxhelper.utils.loadClass
import io.github.nitsuya.aa.display.xposed.CoreManagerService
import io.github.nitsuya.aa.display.xposed.RouteGate
import java.util.Collections

/**
 * 接管车机/厂商层直接注入 Android 输入系统的按键。
 *
 * AAP 正常输入走 App 侧 `AapEgress` 的 input channel；但部分车机把旋钮/按键交给
 * 蓝牙/厂商服务后，由系统直接 `InputManagerService.injectInputEvent` 注入到手机
 * 前台应用（日志特征：`deviceId=-1`、`package=null`）。这类事件不会经过 AAD 的
 * AAP 转发，因此在这里按「AAP 路线 + 当前有 AAP 虚拟屏」拦截并转发到虚拟屏。
 *
 * 只拦截注入事件；物理键盘和 AAD 自己注入到虚拟屏的事件（displayId 已是 AAP 屏）
 * 都会继续走原路径。
 */
object SystemInputBridge {
    private const val TAG = "AAD_InputBridge"

    /**
     * 车机/厂商层注入到手机的按键映射。
     *
     * 12-08 实测：车机旋钮和六个动作最终只会到达两组注入 keycode：
     * 143 KEYCODE_NUM_LOCK、142 KEYCODE_SCROLL_LOCK，且按 143/142 交替出现；
     * `source`、`scanCode`、`deviceId` 都相同，系统输入层无法再区分「左旋/右旋/
     * 上/下/菜单/返回」。因此这里只映射能确定的两个旋钮方向，其余标准方向键
     * 原样转发；未知 keycode 只记录不拦截，留待车机侧提供更多信息。
     */
    private val keyMap = mapOf(
        KeyEvent.KEYCODE_NUM_LOCK to KeyEvent.KEYCODE_DPAD_LEFT,
        KeyEvent.KEYCODE_SCROLL_LOCK to KeyEvent.KEYCODE_DPAD_RIGHT,
        KeyEvent.KEYCODE_DPAD_UP to KeyEvent.KEYCODE_DPAD_UP,
        KeyEvent.KEYCODE_DPAD_DOWN to KeyEvent.KEYCODE_DPAD_DOWN,
        KeyEvent.KEYCODE_DPAD_LEFT to KeyEvent.KEYCODE_DPAD_LEFT,
        KeyEvent.KEYCODE_DPAD_RIGHT to KeyEvent.KEYCODE_DPAD_RIGHT,
        KeyEvent.KEYCODE_DPAD_CENTER to KeyEvent.KEYCODE_DPAD_CENTER,
        KeyEvent.KEYCODE_ENTER to KeyEvent.KEYCODE_ENTER,
        KeyEvent.KEYCODE_MENU to KeyEvent.KEYCODE_MENU,
        KeyEvent.KEYCODE_BACK to KeyEvent.KEYCODE_BACK,
    )

    private val capturedDown = Collections.synchronizedSet(HashSet<Int>())

    @Volatile
    private var installed = false

    /** 由 system_server 的 AndroidHook 调用。 */
    fun install() {
        if (installed) return
        val inputManagerService = runCatching {
            loadClass("com.android.server.input.InputManagerService")
        }.getOrNull()
        if (inputManagerService == null) {
            Log.w(TAG, "InputManagerService class not found; system input bridge disabled")
            return
        }
        val methods = runCatching {
            findAllMethods(inputManagerService) {
                name == "injectInputEvent" || name == "injectInputEventToTarget"
            }
        }.getOrDefault(emptyList())
        if (methods.isEmpty()) {
            Log.w(TAG, "InputManagerService.injectInputEvent not found; system input bridge disabled")
            return
        }
        methods.forEach { method ->
            val returnType = method.returnType
            method.hookBefore { param ->
                val event = param.args.getOrNull(0) as? InputEvent ?: return@hookBefore
                val captured = runCatching { intercept(event) }
                    .onFailure { Log.w(TAG, "intercept failed", it) }
                    .getOrDefault(false)
                if (captured) {
                    // injectInputEvent 返回 boolean，injectInputEventToTarget 返回 int
                    // （0 = INPUT_EVENT_INJECTION_SUCCEEDED）。跳过原方法，事件不再
                    // 发给手机前台。
                    param.result = when (returnType) {
                        Integer.TYPE -> 0
                        else -> true
                    }
                }
            }
        }
        installed = true
        Log.i(TAG, "installed ${methods.size} injectInputEvent hook(s)")
    }

    private fun intercept(event: InputEvent): Boolean {
        val keyEvent = event as? KeyEvent
        val motionEvent = event as? MotionEvent
        if (keyEvent == null && motionEvent == null) return false
        if (!RouteGate.isAap()) return false
        val aapDisplayId = CoreManagerService.getDisplayId()
        if (aapDisplayId == Display.INVALID_DISPLAY) return false
        if (event.displayIdSafe() == aapDisplayId) return false

        return when (event) {
            is KeyEvent -> interceptKey(event)
            is MotionEvent -> {
                // 车机也可能把方向/确认键以 MotionEvent 形式注入（不是滚轮）。
                // 先记录原始动作，便于确认是否还有另一条输入通道。
                if (event.deviceId == KeyCharacterMap.VIRTUAL_KEYBOARD) {
                    Log.i(
                        TAG,
                        "injected motion action=${event.actionMasked} axisV=${event.getAxisValue(MotionEvent.AXIS_VSCROLL)} " +
                            "display=${event.displayIdSafe()} source=${event.source}",
                    )
                }
                interceptScroll(event, aapDisplayId)
            }
            else -> false
        }
    }

    private fun interceptKey(event: KeyEvent): Boolean {
        // 只接管注入事件；物理键盘的 deviceId 是真实输入设备。
        if (event.deviceId != KeyCharacterMap.VIRTUAL_KEYBOARD) return false

        val mapped = keyMap[event.keyCode]
        if (event.action == KeyEvent.ACTION_DOWN) {
            Log.i(
                TAG,
                "injected key ${KeyEvent.keyCodeToString(event.keyCode)} code=${event.keyCode} " +
                    "mapped=${mapped?.let { KeyEvent.keyCodeToString(it) } ?: "none"} " +
                    "display=${event.displayIdSafe()} source=${event.source} " +
                    "scanCode=${event.scanCode} meta=${event.metaState} flags=${event.flags} " +
                    "repeat=${event.repeatCount}",
            )
        }
        if (mapped == null) return false

        when (event.action) {
            KeyEvent.ACTION_DOWN -> {
                if (CoreManagerService.injectKeyToActiveDisplay(mapped)) {
                    capturedDown.add(event.keyCode)
                    return true
                }
                return false
            }
            KeyEvent.ACTION_UP -> return capturedDown.remove(event.keyCode)
            else -> return false
        }
    }

    private fun interceptScroll(event: MotionEvent, aapDisplayId: Int): Boolean {
        if (event.deviceId != KeyCharacterMap.VIRTUAL_KEYBOARD) return false
        if (event.actionMasked != MotionEvent.ACTION_SCROLL) return false
        val delta = event.getAxisValue(MotionEvent.AXIS_VSCROLL)
        if (delta == 0f) return false
        val keyCode = if (delta > 0) KeyEvent.KEYCODE_DPAD_DOWN else KeyEvent.KEYCODE_DPAD_UP
        Log.i(TAG, "injected scroll delta=$delta -> ${KeyEvent.keyCodeToString(keyCode)} display=$aapDisplayId")
        return CoreManagerService.injectKeyToActiveDisplay(keyCode)
    }

    private fun InputEvent.displayIdSafe(): Int = runCatching {
        javaClass.getMethod("getDisplayId").invoke(this) as Int
    }.getOrElse {
        runCatching {
            InputEvent::class.java
                .getDeclaredMethod("getDisplayId")
                .apply { isAccessible = true }
                .invoke(this) as Int
        }.getOrDefault(Display.INVALID_DISPLAY)
    }
}
