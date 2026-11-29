# Changelog（内部迭代记录）

> e5（versionCode 3019）到 e19（versionCode 3033）是开发过程中的内部构建，未打 tag、未发布。
> 正式发布版本为 v0.24#18.1-e6（versionCode 3034），在 e5 基础上补 AAP MEDIA 音频与日志收尾；
> 见 CHANGELOG.md 与 docs/releases/v0.24-18.1-e6.md。

## v0.24#18.1-e19 (2026-11-27)

### Fixed
- `RemoteConfigMirror` 推送远端配置时不再把值打进 logcat，只记录键名。配置里可能
  包含 root 命令、令牌等，logcat 对其他调试进程可见。
- 版本号：
  - `versionName`: `0.24#18.1-e19`
  - `versionCode`: `3033`

## v0.24#18.1-e18 (2026-11-27)

### Fixed
- `makeReadableForHooks` 在写完 chmod 后再延迟补两次（500ms / 2s）：`apply()` 与
  PreferenceManager 都是异步写盘，写完会重建 xml，可能把刚设好的 0644 冲回原权限。
- 日志改为输出 `before/after` 权限位，便于确认竞态是否真的发生。
- 版本号：
  - `versionName`: `0.24#18.1-e18`
  - `versionCode`: `3032`

## v0.24#18.1-e17 (2026-11-27)

### Changed
- `makeReadableForHooks` 增加一行只含权限位（不含配置内容）的 logcat 日志，
  方便在 release（不可 `run-as`）设备上确认配置文件的 chmod 是否生效。
- 版本号：
  - `versionName`: `0.24#18.1-e17`
  - `versionCode`: `3031`

## v0.24#18.1-e16 (2026-11-27)

### Fixed
- e15 用 `File.setWritable(true, true)` 在这台 ROM 上没有把配置文件的 0666 收成
  0644；改为 `Os.chmod(path, 0644)`，确保其他 App 只能读、不能写配置里的 root
  shell 命令字段。
- 版本号：
  - `versionName`: `0.24#18.1-e16`
  - `versionCode`: `3030`

## v0.24#18.1-e15 (2026-11-27)

### Security
- **修复配置文件 0666 导致的 root 命令注入面**：
  - `aadisplay_config.xml` 之前是 `-rw-rw-rw-`，且 app 数据目录/`shared_prefs`
    是 0711/0771，任何 App 可穿过目录改写配置；配置里的 `VoiceAssistShell`、
    `CreateVirtualDisplayBefore/After` 会被 root shell 执行，等于第三方可注入 root 命令。
  - `SharedPreferencesAccess` 改为 App 侧统一 `MODE_PRIVATE`；每次写入后
    `makeReadableForHooks` 只放宽为 **0644**（其他人只读，写权限只留 App 自己）。
- `ShellManagerService` 不再把用户配置的 shell 命令原文和 stdout/stderr 写进 logcat，
  只记录 phase/success/code，避免调试日志泄露命令输出。
- root keeper 的 PID 文件从 0644 收紧为 **0600**。
- 版本号：
  - `versionName`: `0.24#18.1-e15`
  - `versionCode`: `3029`

### Known remaining (not changed this round)
- `AaActivityService` 仍 exported（AA 系统需要）；第三方可以启动它，配合用户已配置的
  建屏/销毁命令会触发 root shell（命令本身已只读，不能再被第三方改写），属于 DoS/误触发面。
- `RouteAuditReceiver` exported 且本 ROM `sentFromUid=-1`，第三方可注入审计行（只影响日志）。
- `AapUsbAttachActivity` exported 且 debug 包接受 `aap_tcp_port`，debug 构建下可被第三方
  触发本地 AAP TCP；release 构建该入口关闭。

## v0.24#18.1-e14 (2026-11-27)

### Changed
- **底栏继续下移，对齐 HyperIsland 参考**：手势导航 ROM 的 insets 全为 0，
  e13 的 8dp 兜底仍偏高；按参考截图把兜底置 **0**，图标/文字贴到屏幕底部，
  底栏背景仍铺到底。
- 版本号：
  - `versionName`: `0.24#18.1-e14`
  - `versionCode`: `3028`

## v0.24#18.1-e13 (2026-11-27)

### Changed
- **主界面底栏位置偏高**：手势导航 ROM 的 `navigationBars / mandatorySystemGestures`
  实测都是 0，`MainActivity` 用 24dp 兜底给 `bottomNav` 加 `paddingBottom`，把图标和
  文字整体抬高了 69px。兜底改为 **8dp**，底栏内容下移约 46px；底栏背景仍铺到底。
- 版本号：
  - `versionName`: `0.24#18.1-e13`
  - `versionCode`: `3027`

## v0.24#18.1-e12 (2026-11-27)

### Fixed
- **DHU 投屏正常，但手机端悬浮球/悬浮窗不出现**（AA legacy 实测）：
  - `CoreManagerService` 新建 `DisplayWindow` 后没有调用 `onResume()`，而
    `showController()`（唯一把控制器 addView 到手机的入口）只在 `onResume()` 里。
  - 首次 `onDisplayChanged` 往往发生在 `mDisplayWindow` 创建之前，此时还是 null，
    事件被丢掉；新窗口因此永远不会显示。
  - 修复：创建 `DisplayWindow` 后显式
    `safeMainScope.launch { w.onResume(profile.width, profile.height) }`。
  - 这是 system_server 侧代码，**必须重启**才加载；AAP Route B 走同一创建路径，
    一并修复。
- 版本号：
  - `versionName`: `0.24#18.1-e12`
  - `versionCode`: `3026`

## v0.24#18.1-e11 (2026-11-27)

### Fixed
- **e10 keeper 启动即退出**：keeper 脚本启动时的 ps 清理会把自己所在的
  pipeline shell 当成另一个 keeper 杀掉（e10 实机安装后 `ps` 里没有任何 keeper，
  审计只有 App 的 `root keeper start: ok=true`，没有 keeper 的 `keeper start`）。
  - 删除脚本启动时的 ps 清理；旧 keeper 统一由 App 的 root job 在启动新 keeper
    **之前**按精确 argv 杀掉，脚本只保留 PID 文件所有权判断。
  - 修复后 App 启动 → root job 清理 → 新 keeper 写入 PID → 日志可见。
- 版本号：
  - `versionName`: `0.24#18.1-e11`
  - `versionCode`: `3025`

## v0.24#18.1-e10 (2026-11-27)

### Fixed
- **e9 首次重启后的双 keeper**：e8 时代启动的 keeper 没有 PID 所有权退出逻辑，
  e9 App 启动又起了新 keeper，实测两个 `sh /data/adb/aadisplay/aap-keeper.sh` 并存。
  - root job 改为按 `ps -A -o PID,ARGS` 的精确 argv（`sh <keeper 路径>`）杀 keeper，
    不再依赖 `/proc/<pid>/cmdline` + `tr '\0' '\n'`（本机 toybox 转义行为不一致，
    正是 e9 的精确匹配失效原因）；root shell 自身 argv 不是该形式，不会自杀。
  - keeper 脚本启动时同样用 ps 精确匹配并排除自身 PID。
  - `stopNow` 在杀完 keeper 后再 stop 一次服务，避免旧 keeper 的在途 `am` 把刚停的
    服务重新拉起。
  - 新 keeper 启动前 `sleep 1`，给被杀的旧进程退出时间。
- 版本号：
  - `versionName`: `0.24#18.1-e10`
  - `versionCode`: `3024`

## v0.24#18.1-e9 (2026-11-27)

### Fixed / Changed（静态鲁棒性检查）
- **AAP 无线连接互斥与重试**：蓝牙 ACL 广播、服务启动、等待重试可能同时触发；
  用 `AtomicBoolean` 保证同一时刻只有一次 RFCOMM/WPP/热点握手。服务等待车机时
  每 30s 重新扫描已连接车机，解决“车机先连上、AAP 服务后启动”错过 ACL 边沿后
  只等下一次广播的问题。
- **路线切换窗口**：原版投屏热切 AAP 的 1.5s grace 现在也覆盖 root keeper 的部署，
  避免 keeper 在 WSEM 还没释放车机时抢先拉起 AAP 服务。
- **手动连接不被自动开关挡住**：主界面「连接」和 USB accessory 授权回调按
  `EXTRA_MANUAL` 手动会话发起；「自动连接」关闭时仍可为本次会话连接，重连也按
  手动会话处理。权限授权完成后补发的连接同样走手动会话；权限被拒时不再起服务空转。
- **UI 可停止等待状态**：`AapEgressService.isForegroundActive` 暴露服务存活状态；
  等待车机时状态显示「等待车机」，停止按钮可用（以前只有会话建立后才可用）。
- **路线门禁读不到远端配置时**：`RouteGate` 回退本进程最后一次成功读到的路线，
  避免 gearhead 刚启动、远端配置尚未就绪的窗口里 WSEM 硬门禁退回原版。
  路线切换广播会同步缓存（`RouteGate.remember`）。
- **握手前后路线复核**：无线找到车机后、RFCOMM 之前以及 USB accessory 打开之后
  都再检查一次 `route/auto`；切回原版立即丢弃，不再和 AA 抢车机。
- **权限**：无线权限集合在 Android 16+ 纳入 `ACCESS_LOCAL_NETWORK`（缺失会让到
  车机热点的 TCP 静默失败）。
- **hook 审计广播节流**：App 已死时每条广播都会产生
  `Unable to launch app ... for broadcast`；现在文件仍逐条写，广播最多 2s 一条；
  配置开关读取缓存 1s，减少 Binder。
- **审计接收器**：单行上限 2048 字符，空行直接丢弃，避免被刷爆日志文件。
- **服务启动异常**：`startForegroundService` 失败退 `startService` 也失败时不再把
  异常抛到 UI 线程；`startAsForeground` 失败会在 `onCreate` 记录并收尾，
  keeper 下一轮再试。
- **root keeper**：
  - root 操作放入单线程 executor，Application/路线开关/设置页并发 sync 不会互相覆盖。
  - 脚本原子替换（`.new` + `mv`），不再写到正在运行的旧脚本。
  - 只在 `/data/adb/service.d` 存在时写开机脚本；不存在时在审计日志记录。
  - PID 回收只用 cmdline 第二字段精确匹配脚本绝对路径，避免 pid 复用误杀或
    root shell 命令串含脚本名时自杀；keeper 自身用 pid 文件所有权判断是否退出。
  - App 卸载后 keeper 检测到包名消失会删除 `/data/adb` 下的 keeper/开机脚本/pid；
    开机脚本发现 keeper 缺失也会自删。
  - 资产脚本读取时把 CRLF 归一为 LF；新增 `.gitattributes` 强制 `*.sh` 用 LF。
- 版本号：
  - `versionName`: `0.24#18.1-e9`
  - `versionCode`: `3023`

> 本轮为静态检查与构建验证；真实车机无线 AAP 连接尚未实机复测。

## v0.24#18.1-e8 (2026-11-27)

### Added
- **AAP Root 常驻守护**（设置 → 诊断日志 →「Root 常驻守护」，默认开）：
  - App 通过 root 写 `/data/adb/aadisplay/aap-keeper.sh` 和
    `/data/adb/service.d/aadisplay-aap-keeper.sh`（不碰系统分区）。
  - keeper 每 30 秒确认 `AapEgressService` 存活，不在就用 root
    `am start-foreground-service` 拉起；读取 route / AapEnabled /
    AapRootKeepAlive，切回原版或关闭开关后自行退出。
  - 重启后 keeper 在 /data 可读前等待，解锁后自动拉起 AAP 服务。
  - 设计原因：HyperOS 实测会拦后台广播冷启动 App（日志
    `Unable to launch app ... for broadcast`），manifest 蓝牙接收器在 App
    已死/被冻结时不可靠；root keeper 不依赖 App 先被唤醒。
- AAP 前台服务在「route=aap + 自动连接」且暂无车机时**不再 stopSelf**，
  保持进程和动态蓝牙接收器，等车机 ACL。

### Changed
- 版本号：
  - `versionName`: `0.24#18.1-e8`
  - `versionCode`: `3022`

## v0.24#18.1-e7 (2026-11-27)

### Added
- 设置 →「诊断日志」：
  - **记录路线日志** 开关（默认开，App 与 gearhead 钩子共用；关闭后停止写入）。
  - **查看日志** 页面：App 内直接查看/刷新/复制/清空 `route-audit.log`，
    gearhead 钩子事件通过广播同步进同一份日志；原始钩子文件仍保留。
- 日志页面顶部显示文件路径与日志开关状态。

### Changed
- 版本号：
  - `versionName`: `0.24#18.1-e7`
  - `versionCode`: `3021`

## v0.24#18.1-e6 (2026-11-27)

### Added
- **设备内审计日志**，不依赖远程 adb / logcat 轮转：
  - App 侧：`/sdcard/Android/data/io.github.nitsuya.aa.display/files/route-audit.log`
    记录蓝牙 receiver 投递来源、路线/自动连接/权限、设备 UUID、SDP 查询、
    AAP 服务启动结果、无线连接每一步。
  - gearhead 钩子侧：
    `/sdcard/Android/data/com.google.android.projection.gearhead/files/aadisplay-route-audit-<process>.log`
    记录 WSEM anchor、veto（返回值 0）、路线广播、停止旧会话结果。
- App 进程内注册动态蓝牙接收器：manifest 投递被 OEM 拦截时的诊断/兜底，
  并与 manifest receiver 做 2 秒去重。
- App 进程每次启动时记录 pid/版本，便于对齐时间线。

### Changed
- 版本号：
  - `versionName`: `0.24#18.1-e6`
  - `versionCode`: `3020`

### Fixed
- 切到 AAP 时对已经自然结束的旧 WSEM 调 stop 不再打印 `E` + 堆栈，
  只在审计日志/meta 日志记录 `already stopped`。

## v0.24#18.1-e5 (2026-11-27)

### Added
- **投屏路线仲裁**：`AapRoute=aap` 现在是硬隔离，而不是只给 AAP 服务看的开关。
  - 在 gearhead 的无线 setup 入口（`WirelessSetupSharedService` → WSEM）拦截
    Android Auto 的 WPP/RFCOMM，返回 `WIRELESS_SETUP_BLOCKED`，车机热点留给 AAP。
  - `CoreManagerService` 的 legacy 建屏入口与 Coolwalk AutoOpen 都实时读路线；
    原版漏网路径也不会再建 AADisplay 虚拟屏。
  - 切到 AAP 时通过 AIDL/签名广播清理仍在运行的原版会话（system_server 立即拆屏，
    gearhead 用 AA 自己的停止路径释放 RFCOMM/WPP/Wi-Fi）。
- **AAP 蓝牙自启**：新增 manifest 蓝牙接收器，车机 ACL 连上时在
  `route=aap` + 自动连接 + 权限齐全的条件下拉起 `AapEgressService`；重启后不需要
  先打开 App。
- 主界面路线卡片显示**实际生效状态**（原版投屏中 / AAP 已连接 / 未连接），
  不再只显示配置值。
- 正在投屏时切换路线会先弹窗确认；确认后先拆旧路线再启新路线（原版→AAP 留
  1.5s 让 AA 释放车机）。
- 主页新增「车机显示应用」：投屏建立后自动打开任意已选应用（留空只显示桌面）。
- 延迟销毁时间支持自定义秒数（10–86400），输入框旁可直接应用。

### Changed
- 版本号：
  - `versionName`: `0.24#18.1-e5`
  - `versionCode`: `3019`
- AAP 路线说明补充「会拦截 Android Auto 的无线连接」。

### Fixed
- **选 AAP 实际仍走原版**：原版钩子不读 `AapRoute`，且 AAP 服务没有自启，
  车机连上时被 Android Auto 接管。现在由路线门禁 + 蓝牙自启共同保证。
- 路线切回原版时只关闭已建立的 AAP 会话，正在进行的 RFCOMM/WPP/Wi-Fi join
  仍会在后台抢车机；现在 `WirelessConnector.abortInFlight()` 会中止并释放。
- 自定义延迟输入框被输入法遮挡：IME 弹出时页面收缩并自动滚到输入框。
- 「投屏首选应用」不再显示系统默认桌面名称。

### Known limitations
- AA 的无线 setup 门禁使用 DexKit 字符串锚点（`Starting manager of type: %s`）。
  AA 大版本升级后若锚点失效，AAP 模式可能无法阻止原版抢占；日志会打印
  `AaWirelessSetupVetoHook ... not found`/`hook failed`，需要重新适配。
- USB 场景的原版 accessory 抢占暂未硬隔离，当前优先保证无线车机。

