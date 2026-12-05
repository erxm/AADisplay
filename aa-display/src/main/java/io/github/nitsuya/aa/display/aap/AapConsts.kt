package io.github.nitsuya.aa.display.aap

/**
 * AAP 出口（本地自用分支）用到的常量。
 *
 * 这套通道的目的是把“车机画面”从 Google gearhead 的私有通道换成 AARE 的开源 AAP 实现：
 * 手机侧仍然是本模块创建虚拟屏喂内容，只是把编码后的 H.264 直接说给车机听。
 */
object AapConsts {
    const val TAG = "AADisplay_Aap"

    /** 证书与私钥落盘目录（相对 filesDir）。 */
    const val IDENTITY_DIR = "aap"

    /** 车机侧会记住手机证书；自签证书必须跨会话稳定，否则每次连接都要重新配对。 */
    const val CERT_FILE = "phone.crt"
    const val KEY_FILE = "phone.key"

    /** 投屏路线（AADisplayConfig.AapRoute）：aap = 自研 AAP 通道；legacy = 原版（hook gearhead）。 */
    const val ROUTE_AAP = "aap"
    const val ROUTE_LEGACY = "legacy"

    /** 调试用：adb 广播拉起/停止 AAP 出口（不对外暴露能力，只用于本地验证）。 */
    const val ACTION_START = "io.github.nitsuya.aa.display.local.aap.action.START"
    const val ACTION_STOP = "io.github.nitsuya.aa.display.local.aap.action.STOP"

    /**
     * 调试用：起一个本地 TCP 监听，等 Desktop Head Unit 连进来（DHU 连上后等手机先说话，
     * 与本模块作为 AAP 客户端的角色一致）。仅在 debug 构建里可用。
     */
    const val ACTION_START_TCP = "io.github.nitsuya.aa.display.local.aap.action.START_TCP"
    /** 无线 AAP：蓝牙发现车机后自动连接（或在设置里手动触发）。 */
    const val ACTION_START_WIRELESS = "io.github.nitsuya.aa.display.local.aap.action.START_WIRELESS"

    /**
     * 内部触发：gearhead 的 WSEM 门禁拦住 AA 无线 setup 的瞬间，由 hook 发给
     * [AapAutoStartReceiver]，再转成同名的前台服务 action 拉起 AAP 连接。
     *
     * 为什么需要它：只有 WSEM 开始的那一刻，车机的 AA RFCOMM 服务才真正就绪；
     * 单靠 ACL/SDP 触发会反复太早重试，失败后退避，表现为上车几分钟才连上。
     */
    const val ACTION_AA_SETUP_TRIGGER = "io.github.nitsuya.aa.display.local.aap.action.AA_SETUP_TRIGGER"
    /** 触发广播携带的车机地址（String，避免跨进程 BluetoothDevice 类加载问题）。 */
    const val EXTRA_DEVICE_ADDRESS = "aa_setup_device_address"
    /** 触发广播携带的内部 token；接收器与配置里的 AapTriggerToken 比对。 */
    const val EXTRA_TRIGGER_TOKEN = "aa_setup_trigger_token"

    const val EXTRA_TCP_PORT = "aap_tcp_port"
    /** 手动连接：用户点「连接」时即使「自动连接」开关关闭，也要为本次会话连接。 */
    const val EXTRA_MANUAL = "aap_manual_connect"
    const val DEFAULT_TCP_PORT = 5278

    /** 车机给的视频配置缺失/未知 codec 枚举时的兜底尺寸（正常 AAP 车机都有枚举）。 */
    const val FALLBACK_WIDTH = 800
    const val FALLBACK_HEIGHT = 480
    const val FALLBACK_DPI = 170
    const val FALLBACK_FPS = 30
}
