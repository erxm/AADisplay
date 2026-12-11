# 开发日志（内部）

[中文](DEVELOPMENT_LOG.md) | [English](en/DEVELOPMENT_LOG.md)

> 这是**内部工程记录**，不是发布说明。它保留了已合并的
> `CHANGELOG-2026-11-15.md`、`CHANGELOG-dev.md` 和 `CHANGES_e7_to_e8.md` 的主要内容，
> 方便回溯“为什么这样改”。版本级事实以 [CHANGELOG](../CHANGELOG.md) 和
> [docs/releases](releases) 为准；本文件中的内部版本号可能没有对应的 tag 或 GitHub Release。

## 2026-11-15 — 稳定性审查与车机服务器入口

背景：对 `AADisplay-erxm1` 做整分支源码审查（约 +583/−217），随后用 DHU 做回归，
并补上车机服务器（5277）的 App 内启停入口。

### P0：system_server 稳定性

- **协程异常兜底**：`CoreManagerService` 原来用 `GlobalScope.launch`，建屏/销毁链路中的
  未捕获异常会逃到线程默认处理器，直接打死 system_server。改为带
  `CoroutineExceptionHandler` 的 `safeMainScope` / `safeIoScope`。
- **建屏/销毁生命周期**：状态字段 `@Volatile`；重复建屏请求排队；20 s 建屏超时；
  销毁单次执行、逐步 `runCatching`；`DelayDestroyTime + 30 s` 销毁看门狗。
- **客户端进程死亡兜底**：在 `IVirtualDisplayCreatedListener` binder 上挂 `DeathRecipient`，
  App 进程被杀后立即 teardown；实测 63 ms 内释放虚拟屏。
- **ServiceProxy**：拆 `InvocationTargetException`；`DeadObjectException` / `RemoteException`
  时清空 binder 缓存；失败按返回类型给安全默认值；`touch` 热路径不再逐条打日志。
- **配置读取**：`HookPreferences` 只在解析成功时置 `resolved=true`，失败后 2 s 退避重试。
- **系统进程 hook**：`AndroidHook` 的映射改 `ConcurrentHashMap`；`bindApplication` 按类型取
  `Configuration`；AMS / `systemReady` hook 包 `runCatching`。

### P1：悬浮窗与 UI

- `DisplayWindow` 使用默认屏 `WindowContext` 做尺寸/dp 换算；贴边、拖动、触摸统一用
  `WindowManager.currentWindowMetrics`。
- `removeView()` 是异步的，收尾改用 `removeViewImmediate()`；新增 `mAllDisplayWindows`
  注册表，teardown 时全量 `detachWindowsNow()`；`mWindowsDetached` 与 `mDestroyed` 分开，
  延迟销毁倒计时期间仍允许重连取消。
- 拖动位移用浮点累积，处理 `ACTION_CANCEL`，超过阈值才移动窗口。
- 镜像窗首次居中要等尺寸稳定两帧，最多 30 帧。
- 释放 `HardwareBuffer` / `SurfaceControl`；窗口尺寸读取失败时用 dp 兜底。
- 列表 / 视图 / Fragment 的空指针与越界保护；`AaUiHook` 多处 `findViewById` 加 `?.let`。
- DexKit 升级到 2.3.0，移除已失效的 `searchPackages = listOf("")`；Coolwalk 相关 hook 的
  空值与生命周期加固。

### 安全

- `ShellManagerService.onBind` 只允许 `SYSTEM_UID` 或模块自身 uid。
- 设置页的 root shell 开关放到 `runIO`，失败回主线程回滚 UI。
- 主界面 root 检查异步化；launcher 查询使用 shell 缓存，避免主线程阻塞。
- `Properties.load`、`RemoteConfigMirror` 安装状态、`EyeCareSuspender` 跨开机残留判断加固。

### 车机服务器入口

Android Auto 的车机服务器是 `DeveloperHeadUnitNetworkService`（`exported=false`，
跑在 `:projection`，监听 5277）。模块新增：

- `HeadUnitServerBridge.kt`：在 gearhead 每个进程注册动态广播，收到有序广播后启动/停止服务，
  成功后 `abortBroadcast()`，避免每个进程都执行一次。
- `HeadUnitServerController.kt`：App 侧发有序广播；2.5 s 无回调时用 root 兜底。
- UI：高级设置页新增「车机服务器」分类。
- root 兜底必须用 `am start-foreground-service`；普通 `am startservice` 即使 root 也会被
  `Background start not allowed` 拒绝。

### 验证摘要

| 项目 | 结果 |
|---|---|
| 16 KB 对齐 | `zipalign -c -P 16` 通过；`libdexkit.so` 的 `p_align=16384` |
| 协程异常 | 本轮 logcat 未捕获异常 = 0 |
| 建屏 | `displayProfile locked: 800*480,170`，VD 800×480 @170 |
| 正常退出 | 60 s 倒计时后释放 VD，模块悬浮窗归零 |
| 进程被杀 | 63 ms 内释放 VD；App 重新拉起后可重新建屏 |
| 镜像窗居中 | y=764（修复前 1165） |
| 车机服务器 | hook / 重启自动拉起 / root 兜底三种场景均监听 5277 |
| 崩溃 | crash buffer 为空，无 ANR |

### 已知遗留

- `IShellManager.createVirtualDisplayBefore` 仍同步，因为 before-create 脚本必须先执行完。
- `AaVirtualDisplayAdapter.onDestroy` 的 `removeTask` / `forceStopPackageAsUser` 仍在
  system_server 主线程，后续可挪到 IO。
- `CoreManagerService.touch()` 使用 `runBlocking(Dispatchers.IO)`，需实测手感后再改。
- 热装 APK 后必须重启，system_server / gearhead 才会加载新代码与资源。

## 2026-11-27 — 路线仲裁与 AAP 加固（e5–e19）

这是一轮内部迭代，e5（3019）到 e19（3033）未单独打 tag 或发布；正式发布从 e6（3034）开始。
完整版本变化见 [CHANGELOG](../CHANGELOG.md)。

### 路线仲裁

- `AapRoute=aap` 变成硬隔离：在 gearhead 的 `WirelessSetupSharedService` → WSEM 入口拦截
  Android Auto 的 WPP/RFCOMM，返回 `WIRELESS_SETUP_BLOCKED`，车机热点留给 AAP。
- `CoreManagerService` 的 legacy 建屏入口与 Coolwalk AutoOpen 都实时读路线；
  切到 AAP 时通过 AIDL / 签名广播清理仍在运行的原版会话。
- `RouteGate` 在远端配置未就绪时回退本进程最后一次成功读到的路线；
  路线切换广播会同步缓存。
- 无线找到车机后、RFCOMM 之前以及 USB accessory 打开之后都再检查一次路线。

### AAP 自启与连接

- manifest 蓝牙接收器监听 ACL / SDP UUID / HFP / A2DP / 蓝牙开关；
  `route=aap` + 自动连接 + 权限齐全时拉起 `AapEgressService`。
- 无线握手互斥：`AtomicBoolean` 保证同一时刻只有一次 RFCOMM/WPP/热点握手。
- 等待车机时每 30 s 重新扫描已连接车机；连续失败后逐步放慢并暂停。
- 手动连接（主界面「连接」、USB accessory 授权回调）使用 `EXTRA_MANUAL`，
  不受「自动连接」开关影响。
- `WirelessConnector.abortInFlight()` 在停止/切回原版时中止在途 RFCOMM/Wi-Fi join。
- Android 16+ 的无线权限集合纳入 `ACCESS_LOCAL_NETWORK`，否则加入车机热点后的 TCP
  可能静默失败。

### 审计与 keeper

- **设备内审计**：App 侧 `route-audit.log` 记录蓝牙 receiver 来源、路线、UUID、SDP、
  AAP 服务启动结果、无线连接每一步；gearhead 钩子写入独立文件。
- 路线日志默认关闭；App 内可查看/刷新/复制/清空。hook 审计广播最多 2 s 一条，
  避免 App 已死时每条广播都触发 `Unable to launch app ... for broadcast`。
- **Root keeper**：App 通过 root 写 `/data/adb/aadisplay/aap-keeper.sh` 和开机脚本；
  keeper 每 30 s 检查 `AapEgressService`，不在就拉起；只写 `/data/adb`，不碰系统分区。
- keeper 修复：用 `ps -A -o PID,ARGS` 的精确 argv 匹配，排除 root shell 自身；
  新旧 keeper 用 PID 文件所有权判断；`stopNow` 杀完 keeper 后再 stop 一次服务，
  避免旧 keeper 的在途 `am` 把服务重新拉起。

### 安全与权限

- **配置文件 0666 → 0644**：此前任意 App 可穿过目录改写配置，而配置里的
  `VoiceAssistShell`、`CreateVirtualDisplayBefore/After` 会被 root shell 执行，
  等于第三方可注入 root 命令。现在 App 侧统一 `MODE_PRIVATE`，写入后只放宽为 0644。
- shell 命令原文、stdout/stderr 和远端配置值不再写入 logcat；keeper PID 文件 0600。
- 只申请系统实际定义了的权限，不再弹 `ACCESS_LOCAL_NETWORK` 空权限页。
- 已知未改：`AaActivityService` 仍 exported（AA 需要）；`RouteAuditReceiver` exported
  且本 ROM `sentFromUid=-1`，第三方可注入审计行（只影响日志）；debug 包的
  `AapUsbAttachActivity` 可被第三方触发本地 AAP TCP（release 关闭）。

### UI 与稳定性

- 主界面底栏在手势导航 ROM 上偏高：按 insets 实测把兜底从 24 dp / 8 dp 收敛到 0，
  图标和文字贴底。
- DHU 投屏正常但手机悬浮球不出现：建屏后没有调用 `onResume()`，且首次
  `onDisplayChanged` 发生在窗口创建之前被丢掉。现在创建后显式 `onResume`。
- AAP 前台服务在暂时没有车机时不 `stopSelf`，保持进程和动态蓝牙接收器，等车机 ACL。

### 版本映射（内部构建）

| 内部版本 | versionCode | 关键变化 |
|---|---:|---|
| e5 | 3019 | 路线仲裁、AAP 蓝牙自启、路线卡片实际状态 |
| e6 | 3020 | 设备内审计、动态蓝牙接收器、pid/版本记录 |
| e7 | 3021 | 诊断日志开关与查看页 |
| e8 | 3022 | Root keeper、无车机时保持前台服务 |
| e9 | 3023 | 无线互斥/重试、手动连接、RouteGate 回退、权限 |
| e10–e11 | 3024–3025 | 双 keeper / keeper 启动即退出修复 |
| e12 | 3026 | 建屏后显式 `onResume`，悬浮球恢复 |
| e13–e14 | 3027–3028 | 主界面底栏贴底 |
| e15–e16 | 3029–3030 | 配置权限 0666 → 0644、日志脱敏 |
| e17–e19 | 3031–3033 | chmod 竞态与重复补写、远端配置日志脱敏 |

> e9–e19 以静态检查和构建验证为主；真实车机无线 AAP 连接未在当轮实机复测。

## 2026-12-08 — e7 → e8

e8 的版本级变化、验证状态和后续修复已经并入 [CHANGELOG](../CHANGELOG.md) 与
[发布说明](releases/v0.24-18.1-e8.md)，这里不再重复。要点：

- 中英文界面与“跟随系统”默认值；
- AAP 视频首帧/焦点只读诊断；
- e8 发布后合入的 AAP 在途连接中止与路线选项卡文字修复。

## 维护约定

- 新增版本级变化写入 [CHANGELOG](../CHANGELOG.md)；本文件只记录“为什么这样改”和内部构建。
- 已发布版本的发布说明不改写，除非发现事实错误。
- 内部版本号、设备序列号、个人路径不要写进公开文档。
