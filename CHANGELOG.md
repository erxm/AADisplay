# Changelog

[中文](CHANGELOG.md) | [English](docs/en/CHANGELOG.md)

本文件记录**版本级变化**。逐版本发布说明在 [docs/releases](docs/releases)；
内部开发过程、未发布构建和调试细节在 [DEVELOPMENT_LOG](docs/DEVELOPMENT_LOG.md)。

版本号格式：`0.24#18.1-e8` / `3036`，分别对应 `versionName` / `versionCode`。
`#18.1` 表示主要适配的 Android Auto 版本，`e8` 是模块迭代号。

---

## 0.24#18.1-e8 — 2026-12-08 / 3036

完整说明：[docs/releases/v0.24-18.1-e8.md](docs/releases/v0.24-18.1-e8.md)。

状态：**当前版本**。debug 包已装机；中英文切换和 AAP 首帧日志的完整实机走查仍未完成。

### 新增

- **中文 / English 界面**：新增 `values-en` 字符串与选项数组；设置 → 通用 → 语言默认
  跟随系统（系统不是中文/英文时回落中文），也可手动选择中文或 English。语言只影响
  App UI，不影响 hook、日志、AAP/AA 协议。
- **AAP 视频首帧可观测性**：把视频焦点、codec、编码器启动、首帧、关键帧、显示就绪写入
  设备内 route-audit；连接后 10 s / 30 s 各检查一次首帧与焦点。只增加诊断，不改变重连、
  重建或编码逻辑。

### 新增（e8 发布后主线合入，未单独升版本）

- **AAP 首次上车自动打开 Wi-Fi**：已知车机蓝牙接入时，如果手机 Wi-Fi 关闭，用 root
  自动打开一次；用户在本趟车上手动关闭 Wi-Fi 后，本次连接期间不再自动打开。
  车机蓝牙断开超过 60 秒后才视为新的一趟。

### 修复（e8 发布后主线合入，未单独升版本）

- **AAP 重连忽略新 ACL**：旧 RFCOMM 尝试仍在途时，新 ACL/WSEM 事件会被忽略，表现为车机
  连上后几分钟才建立会话。现在新事件会中止旧尝试并排队，旧尝试结束后立即用新设备重连。
- **主页路线选项卡文字显示不全**：中文改为「原版 AA」/「AAP 直连」，英文改为
  「Legacy AA」/「AAP direct」。
- **语言默认值**：从固定中文改为跟随系统；系统既不是中文也不是英文时显示中文。

### 验证

- debug 构建通过；`values` / `values-en` 字符串名与数组名完全对应。
- 设备已安装 e8；中英文长文本换行、AAP 首帧诊断仍需完整实机走查。

---

## 0.24#18.1-e7 — 2026-12-04 / 3035

完整说明：[docs/releases/v0.24-18.1-e7.md](docs/releases/v0.24-18.1-e7.md)。

### 主要变化

- **AAP 画面**：可自定义手机端画面大小；视频分辨率跟随车机；有安全边距时自动留边。
- **AAP 连接**：按 Android Auto 的连接时机立即开始连接，减少弹窗；无线连接方式更接近 AA。
- **连接稳定性**：车机不在时重试逐步放慢并暂停；停止 AAP 或切回原版时自动撤销 Wi-Fi 授权；
  修复刚开机时偶尔放过 Android Auto 连接的问题。
- **AAP 音频**：可开关和调节；关闭时不再向车机申请音频焦点。
- **操作体验**：触摸和悬浮窗拖动更稳定。

### 使用提醒

- 手机 Wi-Fi 需保持开启。
- 第一次连接或重连如果还弹“连接到此设备”，请观察一次。
- 涉及系统连接的改动需要重启手机后生效。

---

## 0.24#18.1-e6 — 2026-11-29 / 3034

完整说明：[docs/releases/v0.24-18.1-e6.md](docs/releases/v0.24-18.1-e6.md)。

- **新增 AAP 媒体音频（MEDIA）**：system_server 用 `REMOTE_SUBMIX` 采集手机播放混音，
  App 通过 AIDL 拉取后按 20 ms PCM 包发给车机；GUIDANCE / 麦克风 / 手机静音未包含。
- 路线审计日志默认关闭，排查时在「诊断日志」打开；Binder 热路径不再逐条打印方法名。
- AAP 音频日志只在 debug 构建输出；release 构建保持安静。
- README 与代码注释更新为当前 Root 后端由 system_server 建 AAP 虚拟屏的路径，不再称 Route B。

**已知限制**：AAP 音频只支持车机 MEDIA sink；真实车机无线 AAP 连接仍需复测。

---

## 0.24#18.1-e5 — 2026-11-29 / 3033

完整说明：[docs/releases/v0.24-18.1-e5.md](docs/releases/v0.24-18.1-e5.md)。

第一个把「投屏路线仲裁 + AAP 直连」作为正式版本发布的 e5 大版本。

### 新增

- **投屏路线仲裁**：WSEM 无线 setup 门禁、RouteGate 实时路线、切路线先拆旧再启新。
- **AAP 蓝牙自启**：监听 ACL / SDP UUID / HFP / A2DP / 蓝牙开关，重启后不必先打开 App。
- **AAP 无线补强**：system_server 主动发起 HFP 拉起 ACL；root 自动批准车机 Wi-Fi 请求，
  跳过首次“连接到此设备”弹窗。
- **锁屏 / Doze 出画**：AAP 虚拟屏改由 Root 后端 system_server 创建，保留
  `ALWAYS_UNLOCKED` / `TRUSTED` / `OWN_DISPLAY_GROUP`。
- AAP root keeper、设备内审计、断线重连、手动连接与在途连接取消。
- 两条路线一致的建屏/销毁 shell、VirtualDisplayDpi、车机显示应用直接启动。
- AA 18.1：去掉 Google 应用 / Maps / TTS 的强制安装检查（FRX 状态强制 READY）。
- AARE AAP 协议栈升级到 `v1.6.0`，补齐 protobuf 定义。

### 修复 / 调整

- 配置文件 0644、shell 命令/输出与远端配置值脱敏、keeper PID 0600。
- 只请求系统实际定义了的权限，不再弹 `ACCESS_LOCAL_NETWORK` 空权限页。
- `DisplayWindow` 建屏后显式 `onResume`；底栏贴底。
- 主界面重做：Miuix 主页 + 底部导航，路线卡片显示实际生效状态。
- 设置项按业务重新分组：Waze / Google 地图投屏开关移到「投屏选项」；
  AAP 证书与 Root 常驻守护合并为「AAP 路线」。

**已知限制**：AAP 音频尚未实现；真实车机无线 AAP 连接仍需复测。

---

## 0.24#18.1-e4 — 2026-11-26 / 3018

完整说明：[docs/releases/v0.24-18.1-e4.md](docs/releases/v0.24-18.1-e4.md)。
基线：`89d03f2`（tag `v0.24#17.8-e3`）。

### 新增

- **AAP 直连路线**：不经过 gearhead，直接实现 AAP 客户端。支持 USB accessory、
  无线（蓝牙 RFCOMM → WPP → 车机热点 → TCP）与 debug 构建下的 TCP/localabstract 调试。
- **显示接管**：AAP 路线由模块 App 创建虚拟屏，system_server 通过
  `ICoreManager.onExternalDisplayAttached` 接管任务托管、输入注入、镜像与手机端悬浮窗。
- 新增 `AapRoute`（默认 `legacy`）、`AapEnabled`、`AapTcpPort` 配置项。
- [NOTICE-AAP.md](NOTICE-AAP.md)：声明 AARE / aasdk / lagXkjy 的代码来源、提交与改动，
  以及可选的证书数据源（仅运行时下载，不包含在仓库内）。

### 修复 / 调整

- **Android Auto 18.1**：`LayoutInfo` 构造器新增参数导致 hooks 全部失效；改为形状无关匹配。
- 协程未捕获异常可能打死 system_server；建屏/销毁增加超时、看门狗与客户端死亡兜底。
- 旧会话的 60 s 销毁倒计时会拆掉之后建立的新会话。
- 悬浮球在某些路线下被按车机 170 dpi inflate，尺寸缩到 59 px；改用默认屏密度后恢复。
- 重连时重复 bind TCP/localabstract 监听导致 `EADDRINUSE`；改为常驻 accept 循环。
- 投屏收尾可能 force-stop gearhead；已加入保护名单。
- `IVirtualDisplayCreatedListener.onAvailableDisplay` 改为 `oneway`。
- 主界面按 Back 无法回到桌面：`MainActivity` 改为 `singleTask`，通知 Intent 补
  `NEW_TASK | CLEAR_TOP | SINGLE_TOP`。

### 通用性

- 证书从已安装的 AA APK 离线提取，按 gearhead `versionCode` 打标签；AA 升级后
  下一次 AAP 会话自动重抽，抽取失败时保留旧证书。
- AAP 前台服务类型改为 `connectedDevice`，缺少蓝牙/USB 授权时退回 `dataSync`。
- AAP 视频设置合入「投屏显示」：编码与最大分辨率；车机未宣告或本机不支持时回退 H.264。
- 「虚拟屏 DPI」改为两条路线通用，「Android Auto DPI」仍仅原版路线生效。
- 新增 AAP 证书管理界面：状态查看、重抽、APK/PEM 导入、在线下载、密钥库管理。
- 本 ROM 上 `ListPreference` / `AlertDialog` 点击异常：编码 / 分辨率 / 键盘位置改为
  独立选项页，证书页改为页内控件 + 二次确认。

---

## 历史版本

更早版本的完整说明保存在 `docs/releases/`；下表只保留一句话摘要。

| 版本 | versionCode | 摘要 | 发布说明 |
|---|---:|---|---|
| `0.24#17.2-e2` | 3016 | 迁移到 libxposed 现代 API；Compose 约束守卫；竖屏应用全屏修复 | [v0.24-17.2-e2](docs/releases/v0.24-17.2-e2.md) |
| `0.24#17.2-e1` / `0.24` | 3012 | Coolwalk 全屏链路、手机小窗多任务面板、护眼/Gboard 修正 | [v0.24.0](docs/releases/v0.24.0.md) |
| `0.23#17.2-r5` | 3011 | 用 AA `TextureView` surface 直接建屏，修复 17.2 黑屏 | [v0.23.6](docs/releases/v0.23.6.md) |
| `0.23#16.8-r1` | 3006 | Maps / Waze 独立开关；hook 兼容性加固 | [v0.23.4](docs/releases/v0.23.4.md) |
| `0.23.3` | — | 智能侧栏控制流；本地 IME 策略 | [v0.23.3](docs/releases/v0.23.3.md) |
| `0.23.2` | — | release 签名回退；断开时不强制回桌面 | [v0.23.2](docs/releases/v0.23.2.md) |
| `0.23.1` | — | 侧栏 Back、PiP 清理、API 兼容性修复 | [v0.23.1](docs/releases/v0.23.1.md) |
| `0.23.0` | — | TaskView 尺寸锁定、Android Auto 16.6 兼容 | [v0.23.0](docs/releases/v0.23.0.md) |

---

## 当前验证状态

| 项目 | 状态 |
|---|---|
| Root / LSPosed 后端 | 实机运行 |
| 原版 AA + DHU | 实机验证 |
| AAP + DHU（USB/TCP） | 实机验证 |
| AAP 真实车机无线连接 | 台架未覆盖，需实车 |
| 中英文切换 | 代码与资源完成，实机走查未完成 |
| AAP 视频首帧诊断 | 代码完成，实机走查未完成 |
| AA 18.3 | 仅静态对照，未升级设备 |

内部开发过程见 [docs/DEVELOPMENT_LOG.md](docs/DEVELOPMENT_LOG.md)。
