package io.github.nitsuya.aa.display.util

import android.content.SharedPreferences
import com.github.kyuubiran.ezxhelper.utils.tryOrNull
import java.io.StringReader
import java.util.*

sealed class AADisplayConfig<T>(val key: String) {
    companion object {
        const val ConfigName = "aadisplay_config"
    }

    abstract fun get(config: SharedPreferences?): T

    object LauncherPackage: StringConfig("LauncherPackage", null)
    object HomePackage: StringConfig("HomePackage", null)
    // 投屏建立后额外打开的应用（可选）。留空则只显示车机桌面/launcher。
    object CarDisplayAppPackage: StringConfig("CarDisplayAppPackage", "")
    // Shizuku 后端 + AAP 路线时禁用 Android Auto，避免 AA 抢先占用车机的 RFCOMM/Wi-Fi。
    // 只禁用本模块禁用的状态；切回 Root、切回原版或关闭开关会自动恢复。
    object ShizukuDisableAa: BooleanConfig("ShizukuDisableAa", false)
    object AutoOpen: BooleanConfig("AutoOpen", true)
    object DisableWazeOnAa: BooleanConfig("DisableWazeOnAa", false)
    object DisableGoogleMapsOnAa: BooleanConfig("DisableGoogleMapsOnAa", false)
    object VirtualDisplayDpi: IntConfig("VirtualDisplayDpi", 0)
    object AndroidAutoDpi: IntConfig("AndroidAutoDpi", 0)
    object DelayDestroyTime: IntConfig("DelayDestroyTime", 180)
    object ScreenOffReplaceLockScreen: BooleanConfig("ScreenOffReplaceLockScreen", false)
    object CloseLauncherDashboard: BooleanConfig("CloseLauncherDashboard", true)
    object ForceRightAngle: BooleanConfig("ForceRightAngle", true)
    // true：隐藏车机端 Coolwalk 侧边栏/UI 控件，投屏按整块车机宽度全屏；
    //       控制方案交给手机上的悬浮窗（DisplayWindow）。
    // false：回到旧行为，在车机侧边栏重建 home/全屏/返回/语音助手图标。
    object HideAaUiControls: BooleanConfig("HideAaUiControls", true)
    // 投屏虚拟屏的输入法归属，见 [io.github.nitsuya.aa.display.ui.aa.AaVirtualDisplayAdapter.onConnected]
    // 0 = DISPLAY_IME_POLICY_LOCAL：键盘画在投屏那块 VirtualDisplay 上（挡掉车机半屏）
    // 1 = DISPLAY_IME_POLICY_FALLBACK_DISPLAY：键盘落到 default display，即手机主屏（默认，与 nitsuya 上游一致）
    // 2 = DISPLAY_IME_POLICY_HIDE：该屏不显示输入法
    object DisplayImePolicy: IntConfig("DisplayImePolicy", 1)
    // MIUI/HyperOS 护眼模式是 SF 层 colorTransformMatrix，只作用于 display 0 后由 SF
    // 广播到所有屏，投屏画面必然跟着变黄，且无 per-display 排除接口。
    // true：投屏期间临时关闭护眼总开关（screen_paper_mode_enabled），断开后按原值恢复；
    //       代价是抑制为全局的 —— 投屏期间手机自己的屏幕也暂时没有护眼效果。
    // 见 [io.github.nitsuya.aa.display.util.EyeCareSuspender]
    object SuspendEyeCareOnProjection: BooleanConfig("SuspendEyeCareOnProjection", true)
    // 竖屏应用（微信、bilibili 等）在投屏这块横屏 VirtualDisplay 上会被 WM 的
    // fixed-orientation letterbox 压成居中窄条，两侧留黑边；display 的
    // ignoreOrientationRequest 对虚拟屏无效（实测切换 true/false 边界不变），
    // 唯一生效的是把 activity 的 override orientation 去掉。
    // true：投屏屏上的 activity 一律按 SCREEN_ORIENTATION_UNSPECIFIED 解析，铺满整屏；
    //       代价是强制竖屏应用要以横屏布局运行，个别写死竖屏的应用可能显示异常。
    // 见 [io.github.nitsuya.aa.display.xposed.hook.AndroidHook.AppFullscreenOnProjection]
    object ForceAppFullscreenOnProjection: BooleanConfig("ForceAppFullscreenOnProjection", true)
    // Gboard 的键盘形态由持久化的 keyboard_mode_landscape 和 float_keyboard_in_* 决定，
    // 而设备形态取自机身（投屏时仍是 DEVICE_PHONE），投屏那块横屏 VirtualDisplay 因此
    // 直接命中“手机 + 横屏”这套键，键盘会以悬浮模式打开。
    // true：投屏期间把 Gboard 读到的悬浮形态改回普通形态（不写任何 Gboard 设置）；
    //       代价是投屏期间手机自己横屏也不会悬浮。
    // 见 [io.github.nitsuya.aa.display.xposed.hook.GboardImeHook]
    object FixGboardFloatingIme: BooleanConfig("FixGboardFloatingIme", true)
    // 默认走小爱语音助手，与 nitsuya 上游一致；支持 ${DisplayId} 占位符
    object VoiceAssistShell: StringConfig("VoiceAssistShell", "am start com.miui.voiceassist/com.xiaomi.voiceassistant.CTAAlertActivity")
    object CreateVirtualDisplayBefore: ArrayStringConfig("CreateVirtualDisplayBefore")
    object DestroyVirtualDisplayAfter: ArrayStringConfig("DestroyVirtualDisplayAfter")
    object ComGoogleAndroidGmsCarProps: PropertiesConfig("ComGoogleAndroidGmsCarProps")
    object ComGoogleAndroidProjectionGearheadProps: PropertiesConfig("ComGoogleAndroidProjectionGearheadProps")

    // ---- AAP 路线（不依赖 Android Auto 的原生 AAP 通道）----
    // "legacy"：原版路线，hook gearhead 走 AA（默认，保持既有行为）；
    // "aap"   ：自研 AAP 协议栈直连车机/DHU，不经过 gearhead。
    object AapRoute: StringConfig("AapRoute", "legacy")
    // AAP 路线总开关：关掉后前台服务不自动连接 USB 车机，也不重连。
    object AapEnabled: BooleanConfig("AapEnabled", true)
    /**
     * WSEM hook → App 的内部触发 token。
     *
     * 本 ROM 的 BroadcastReceiver.getSentFromUid()/getSentFromPackage() 对广播返回
     * -1/null（2026-12-03 实测 shell/run-as 都一样），不能靠发送方 uid 校验。App 首次
     * 启动时生成随机值并写入 hook 可读配置；hook 发触发广播时带上，接收器比对。
     */
    object AapTriggerToken: StringConfig("AapTriggerToken", "")
    // TCP/localabstract 调试入口的监听端口（仅 debug 构建生效）。
    object AapTcpPort: IntConfig("AapTcpPort", 5277)
    // AAP 视频编码：h264（默认，Baseline）/ h265 / vp9 / av1 / auto。
    // 车机没有宣告所选编码、或手机没有对应编码器时，自动回退 H.264。
    object AapVideoCodec: StringConfig("AapVideoCodec", "h264")
    // AAP 最大分辨率：auto（跟随车机首选）/ 800x480 / 1280x720 / 1920x1080。
    // 车机配置按“不超过该值的最大分辨率”挑选。
    object AapMaxResolution: StringConfig("AapMaxResolution", "auto")
    // 自定义 AAP 编码宽高：两个都填正整数才生效，留空跟随车机宣告的配置。
    // AAP 协议的 VideoConfiguration 只有固定枚举，没有 800x533；需要和原版 AA
    // 的屏幕尺寸一致时，在这里覆盖实际编码尺寸。
    object AapVideoWidth: StringConfig("AapVideoWidth", "")
    object AapVideoHeight: StringConfig("AapVideoHeight", "")
    // AAP 帧率偏好：auto（跟随车机首选）/ 30 / 60。车机只宣告 30/60 两档。
    object AapVideoFps: StringConfig("AapVideoFps", "auto")
    // AAP 码率：auto（按分辨率估算）/ 2 / 4 / 6 / 8 / 12（Mbps）。
    object AapVideoBitrate: StringConfig("AapVideoBitrate", "auto")
    // H.264 profile：compat（Baseline，兼容优先）/ quality（High，画质优先）。
    object AapVideoProfile: StringConfig("AapVideoProfile", "compat")
    // I 帧间隔（秒）：1 / 2 / 5。
    object AapIFrameInterval: StringConfig("AapIFrameInterval", "1")
    // 根据 AARE 的拥塞/ack 统计自动下调/恢复码率（仅在码率=auto 时启用）。
    object AapAdaptiveBitrate: BooleanConfig("AapAdaptiveBitrate", true)
    // 编码器低延迟参数（KEY_LOW_LATENCY / OPERATING_RATE），部分机型不支持会自动回退。
    object AapLowLatencyEncode: BooleanConfig("AapLowLatencyEncode", false)
    // 车机给出的两个密度值：density（默认）/ real_density。
    object AapDensitySource: StringConfig("AapDensitySource", "density")
    // ---- AAP 媒体音频 ----
    // 媒体音频开关：关掉后不采集 REMOTE_SUBMIX，也不向车机发送 PCM。
    object AapAudioEnabled: BooleanConfig("AapAudioEnabled", true)
    // 音频包长（ms）：10 低延迟 / 20 默认 / 40 抗抖动。车机协商的采样率/声道不变。
    object AapAudioPacketMs: StringConfig("AapAudioPacketMs", "20")
    // 手机侧软件增益（dB）：-12 / -6 / 0 / +6。独立于车机音量。
    object AapAudioGainDb: StringConfig("AapAudioGainDb", "0")
    // 是否等车机下发音频焦点后再出声；关掉则通道就绪即发（个别车机不回 focus）。
    object AapAudioFocusGate: BooleanConfig("AapAudioFocusGate", true)
    // 无线 WPP 握手顺序：auto（先内置，失败再适配器）/ builtin / adapter。
    // 后装无线盒子通常需要 adapter（状态-only 版本响应 6.1、无 serial/phone_info/ping）。
    object AapWirelessHandshake: StringConfig("AapWirelessHandshake", "auto")
    // 用 root 临时把本 App 的 Wi-Fi network request 标记为已批准，跳过首次
    // "连接到此设备" 弹窗（AARE #254 的 Shizuku 方案，命令相同）。
    object AapRootWifiApproval: BooleanConfig("AapRootWifiApproval", true)
    // 车机蓝牙没有主动回连时，AAP 路线主动向已配对的无线车机发起 RFCOMM 连接。
    // 只针对确认过 AA UUID（或上次成功连接过）的设备，失败按 30s→5min 退避。
    object AapProbeBondedHeadUnit: BooleanConfig("AapProbeBondedHeadUnit", true)

    // 设备内路线审计日志（App 与 gearhead 钩子共用）。默认关，排查 AAP 自启/连接时再打开。
    object RouteAudit: BooleanConfig("RouteAudit", false)

    // AAP 路线 root 常驻守护：用 root 保持前台服务并在重启后拉起（写入 /data/adb/service.d）。
    object AapRootKeepAlive: BooleanConfig("AapRootKeepAlive", true)


    abstract class StringConfig(key: String, private val defValue: String? = null): AADisplayConfig<String?>(key){
        override fun get(config: SharedPreferences?): String? = config?.getString(key, defValue)?.trim()?.let {
            it.ifBlank { defValue }
        } ?: defValue
    }
    abstract class BooleanConfig(key: String, private val defValue: Boolean = false): AADisplayConfig<Boolean>(key){
        override fun get(config: SharedPreferences?): Boolean = config?.getBoolean(key, defValue) ?: defValue
    }
    abstract class IntConfig(key: String, private val defValue: Int = 0): AADisplayConfig<Int>(key){
        private val defValueStr = defValue.toString()
        override fun get(config: SharedPreferences?): Int = tryOrNull { config?.getString(key, defValueStr)?.toInt() } ?: defValue
    }
    abstract class ArrayStringConfig(key: String): AADisplayConfig<Array<String>>(key){
        override fun get(config: SharedPreferences?): Array<String>{
            return config?.getString(key, null)?.let {
                it.split("\n")
                    .map(String::trim)
                    .filter(String::isNotBlank)
                    .toTypedArray()
            } ?: emptyArray()
        }
    }
    abstract class PropertiesConfig(key: String): AADisplayConfig<Properties?>(key){
        override fun get(config: SharedPreferences?): Properties?{
            return config?.getString(key, null)?.let {
                // 用户输入的畸形转义（如 "\u12"）会让 Properties.load 抛
                // IllegalArgumentException；失败时退回“未配置”，不能中断 props hook。
                runCatching {
                    Properties().apply {
                        load(StringReader(it))
                    }
                }.getOrNull()
            } ?: null
        }
    }

}
