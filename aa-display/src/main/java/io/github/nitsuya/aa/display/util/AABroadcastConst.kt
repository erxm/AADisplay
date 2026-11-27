package io.github.nitsuya.aa.display.util

interface AABroadcastConst {
    companion object {
        val ACTION_SCREEN_CONTROL = "aa.display.action.SCREEN_CONTROL"
        val ACTION_STEERING_WHEEL_CONTROL = "aa.display.action.STEERING_WHEEL_CONTROL"
        val EXTRA_ACTION = "aa.display.extra.ACTION"
        val EXTRA_TYPE = "aa.display.extra.TYPE"

        /** AaActivityService 已把投屏画面显示出来（Coolwalk 自动打开的去抖依据）。 */
        val ACTION_AA_DISPLAY_SHOWN = "aa.display.action.AA_DISPLAY_SHOWN"

        /** Coolwalk 侧边栏空间已回收，投屏可按整块车机宽度重新布局。 */
        val ACTION_COOLWALK_FULL_BLEED = "aa.display.action.COOLWALK_FULL_BLEED"

        /**
         * 模块 App → gearhead 主进程：投屏路线刚切换。
         * 接收方注册时要求 [PERMISSION_ROUTE_CONTROL]（signature 级），只有本模块签名的
         * 应用能发；用于让原版无线 setup 立刻让出车机通道。
         */
        val ACTION_ROUTE_CHANGED = "aa.display.action.ROUTE_CHANGED"
        val EXTRA_ROUTE = "aa.display.extra.ROUTE"
        val PERMISSION_ROUTE_CONTROL = "io.github.nitsuya.aa.display.permission.ROUTE_CONTROL"

        /**
         * gearhead 钩子 → 模块 App：把设备内审计行同步到 App 的 route-audit.log，
         * 让 App 内的日志查看器能看到 WSEM veto / stop 等钩子事件。
         * 接收器校验发送方 UID（gearhead 或 system）。
         */
        val ACTION_AUDIT = "aa.display.action.ROUTE_AUDIT"
        val EXTRA_AUDIT_LINE = "aa.display.extra.AUDIT_LINE"
    }
}