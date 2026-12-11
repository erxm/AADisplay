# AADisplay

[中文](README.md) | [English](docs/en/README.md)

[![Fork](https://img.shields.io/badge/Fork-Nitsuya%2FAADisplay-blue?logo=github)](https://github.com/Nitsuya/AADisplay)
![Xposed Module](https://img.shields.io/badge/Xposed-Module-blue)
![Android SDK min 31](https://img.shields.io/badge/Android%20SDK-%3E%3D%2031-brightgreen?logo=android)
![Android SDK target 36](https://img.shields.io/badge/Android%20SDK-target%2036-brightgreen?logo=android)

AADisplay 把手机上的虚拟屏投到车机，车机整屏显示投屏内容，控制留在手机端的悬浮小窗上。
它支持两条互斥的路线：**原版 Android Auto 路线**（hook Android Auto / gearhead）和
**AAP 直连路线**（不依赖 Android Auto，直接实现 AAP 协议）。

如果你只需要一个判断：

| 你的情况 | 建议 |
|---|---|
| 已安装 Android Auto，想保留原版 Coolwalk 体验 | 用**原版路线** |
| 不想依赖 Android Auto，或需要把任意应用铺满车机 | 用**AAP 直连** |
| 只想先用 DHU 台架验证 | 两条路线都支持；测试流程由维护者在本地保存，不随仓库发布 |

## 能做什么

- 把手机上的一块虚拟屏投到车机；车机分辨率、DPI 与内容区按实际协商结果适配，不写死分辨率表。
- 手机端显示 MIUI 小窗形态的控制面板：可拖动、等比缩放、长按复位，卡片外触摸穿透。
- 小窗内有多任务面板，点击图标可切换车机前台任务。
- 竖屏应用在车机上强制全屏，不被 letterbox 压成居中窄条。
- 投屏期间可隐藏车机自带 UI 控件、回收左侧导航轨，并按整块车机宽度重新申请画布。
- 原版路线支持 Coolwalk：自动打开、媒体占位屏、左轨回收与软重连分辨率结算。
- AAP 路线支持 USB、无线（蓝牙 + 车机热点）和 debug 构建下的本地 TCP 调试。
- AAP 支持 H.264 / H.265 / VP9 / AV1、最大分辨率限制和 MEDIA 音频出口。

## 两条投屏路线

主界面的「投屏路线」卡片可直接切换，并显示**实际生效状态**（原版投屏中 / AAP 已连接 /
未连接），不只是配置值。

| 项目 | 原版 Android Auto | AAP 直连 |
|---|---|---|
| 依赖 | 已安装 Android Auto（gearhead） | 不依赖 Android Auto |
| 连接方式 | AA 自己的无线 / USB 流程 | 蓝牙 ACL → WPP → 车机热点 → TCP；或 USB / 本地调试 |
| 建屏 | gearhead + system_server 钩子 | Root 后端由 system_server 创建虚拟屏，App 只提供 GL surface |
| 适合 | 想保留 Coolwalk、原版车机 UI 行为 | 不想安装 AA，或需要更直接的整屏投屏 |

**路线是独占的**：选择 AAP 后，模块会在 gearhead 的无线 setup 入口拒绝 Android Auto 的
WPP/RFCOMM，车机热点和蓝牙通道留给 AAP；切回原版后恢复原行为。正在投屏时切换路线会先
确认，确认后先清理旧路线再启动新路线。

该隔离依赖 AA 18.1 的 DexKit 锚点（`Starting manager of type: %s`）。AA 大版本升级后
若日志出现 `AaWirelessSetupVetoHook ... not found` / `hook failed`，说明锚点失效，需要重新适配；
USB 场景的原版 accessory 抢占暂未硬隔离。

## 运行要求

- Android 12 及以上（SDK 31+）。
- Root + LSPosed（或兼容的 Xposed 框架）。
- 原版路线：安装 Android Auto（`com.google.android.projection.gearhead`）。
- AAP 路线：不需要安装 Android Auto；校验证书链的车机需要可用的 CarService 证书。

## 安装与首次使用

1. 从 [Releases](https://github.com/erxm/AADisplay/releases) 下载 APK 并安装。
2. 在 LSPosed 中为以下作用域启用模块（**模块自身不要勾选为作用域**）：
   - Android Auto（仅原版路线需要）
   - 系统框架（System Framework）
3. 重启设备。模块 hook 了 `system_server`，**每次更新模块后都必须重启才能生效**。
4. 打开 AADisplay，按需要完成：
   - 主界面「投屏路线」选择原版 / AAP；
   - 「自动打开」、默认启动应用、延迟销毁时间；
   - 高级设置 →「投屏显示」：虚拟屏 DPI（两条路线通用）、Android Auto DPI（仅原版）、
     AAP 视频编码、AAP 最大分辨率；
   - 高级设置 →「AAP 证书」：查看、重抽、导入、下载、密钥库管理。
5. 原版路线连接 AA；AAP 路线可在主界面点「连接」，或依赖车机 ACL 自动拉起。
   首次使用 AAP 无线连接时，可能需要确认一次系统的“连接到此设备”弹窗。

## 功能细节

### 原版路线

- 任意应用投到车机屏幕，按车机实际分辨率铺满。
- 隐藏车机自带 UI 控件，回收左侧导航轨，按整块车机宽度重新申请投屏画布。
- 竖屏应用强制全屏；投屏期间抑制护眼模式、修正 Gboard 悬浮键盘。
- 可选禁用 Waze / Google 地图的车机投屏。
- 自动打开、默认启动应用、延迟销毁时间。

### AAP 直连

- 手机作为 AAP 客户端，支持 USB accessory、无线和 debug 本地 TCP。
- 视频编码默认 H.264 Baseline，优先 Level 3.1；可选自动 / H.265 / VP9 / AV1。
  车机未宣告所选编码或本机无对应编码器时回退 H.264。
- 最大分辨率可限制在 auto / 800x480 / 1280x720 / 1920x1080。
- 证书默认从本机已安装的 Android Auto APK 离线提取，并按 gearhead `versionCode` 打标签；
  AA 升级后下一次 AAP 会话会自动重抽，抽取失败时保留旧证书。
- MEDIA 音频：system_server 用 `REMOTE_SUBMIX` 采集手机播放混音，按 48 kHz stereo PCM
  发给车机；GUIDANCE / 麦克风 / 手机扬声器静音暂未实现。
- 车机蓝牙 ACL 连上时，按 `route=aap` + 「自动连接」+ 权限自动拉起 AAP 前台服务，
  重启后不需要先打开 App。
- 首次检测到车机且手机 Wi-Fi 关闭时，会用 root 自动打开一次 Wi-Fi；如果用户在本趟车上
  手动关闭 Wi-Fi，本次车机连接期间不再自动打开（断开超过 60 秒后重新上车才重新计算）。
- Root 常驻守护：每 30 秒检查 `AapEgressService`，不在就用 root 拉起；只写 `/data/adb`，
  不碰系统分区。

### 设备内诊断

车机连接时远程 adb 可能被车机 Wi-Fi 挤掉，logcat 也会轮转。关键步骤会写到设备内，
可在 App 内直接查看：

- 设置 →「诊断日志」→ **记录路线日志**（默认关，排查时打开）
- 设置 →「诊断日志」→ **查看日志**（刷新 / 复制 / 清空）

文件位置：

- App：`/sdcard/Android/data/io.github.nitsuya.aa.display/files/route-audit.log`
- gearhead hook：
  `/sdcard/Android/data/com.google.android.projection.gearhead/files/aadisplay-route-audit-<process>.log`

下车后 USB 连上直接 `adb pull` 即可，不需要远程 adb 一直在线。

## 文档

| 文档 | 内容 |
|---|---|
| [CHANGELOG](CHANGELOG.md) / [English](docs/en/CHANGELOG.md) | 版本变化与当前状态 |
| [NOTICE-AAP](NOTICE-AAP.md) / [English](docs/en/NOTICE-AAP.md) | AAP 路线的第三方代码来源与许可 |
| [ARCHITECTURE](docs/ARCHITECTURE.md) / [English](docs/en/ARCHITECTURE.md) | Coolwalk 左轨回收与重连分辨率（架构说明） |
| [DEVELOPMENT_LOG](docs/DEVELOPMENT_LOG.md) / [English](docs/en/DEVELOPMENT_LOG.md) | 内部开发记录（非发布说明） |
| [docs/releases](docs/releases) | 历史版本的发布说明 |

> 历史发布说明保留中文原文，作为当时的记录，不随主文档翻译；当前版本状态以 CHANGELOG 为准。

## 测试环境

当前版本 `0.24#18.1-e8`（versionCode `3036`）。

| 项目 | 版本 |
|---|---|
| 系统 | HyperOS `3.0.307.6`（Android 16） |
| Android Auto | `18.1.664444-release` |
| Xposed 框架 | LSPosed 2.2.0 |
| 车机端 | DHU（Desktop Head Unit，800x480 / 170dpi） |

部分项目依赖真实车机，DHU 台架无法完成（无线 ACL/WPP/热点、HFP、实际音频、证书链校验）。
测试流程和台架限制由维护者在本地保存，不随仓库发布；台架结果只能写“台架通过，实车未验证”。

本版面向 Android Auto 18.1；其他 AA 版本、机型与真实车机未做完整验证。
逐项验证记录见 [CHANGELOG](CHANGELOG.md)，各版本更新说明见 [docs/releases](docs/releases)。

## 已知的系统限制

以下两点由系统机制导致，不是模块缺陷：

- **护眼模式**是 SurfaceFlinger 层的全局色彩矩阵，只作用于主屏后由 SF 广播到所有屏，
  没有 per-display 排除接口，投屏画面必然跟着变黄。模块默认在投屏期间临时关闭护眼、
  断开后按原值恢复；代价是投屏期间手机屏幕也暂时没有护眼效果。
- **Gboard 悬浮键盘**：Gboard 的键盘形态取自持久化设置，而设备形态按机身判断
  （投屏时仍是手机），投屏那块横屏虚拟屏因此命中「手机 + 横屏」这套键，键盘以悬浮形态打开。
  模块默认只修正 Gboard 读到的值，不写入 Gboard 设置；代价是投屏期间手机横屏也不会悬浮。

AAP 路线另外还有：

- 目前只在 DHU（TCP / localabstract）上实测，真实车机的 USB / 无线尚未完整验证；
  无线要求车机走标准 AA 无线流程（手机加入车机热点，不是 Wi-Fi Direct/P2P），
  首次连接可能弹出 Android 的“连接到此设备”确认框。
- 使用的 DHU 请用原版 `desktop-head-unit.exe` + `800x480 / 170dpi`。`800x533` 补丁版
  窗口比视频多 53px，底部会出现绿条，这是 DHU 自身渲染问题，不是投屏画面。
- 部分 ROM 上 `ListPreference` / `AlertDialog` 的列表项与对话框按钮收不到点击；
  本版本已把编码 / 分辨率 / 键盘位置改为独立选项页，证书页改为页内控件。
- 热装 APK 后，system_server / gearhead 仍在使用旧代码或旧资源；涉及 hook 的改动
  必须重启手机，仅重开 App 不够。

## 编译

```bash
./gradlew :aa-display:assembleDebug
./gradlew :aa-display:assembleRelease
```

## 第三方与许可

AAP 路线参考了 [lagXkjy/AADisplay](https://github.com/lagXkjy/AADisplay)、
[prototux/AARE](https://github.com/prototux/AARE) 和
[opencardev/aasdk](https://github.com/opencardev/aasdk)。
完整来源、版本、提交和许可声明见 [NOTICE-AAP](NOTICE-AAP.md)。

本仓库整体按根目录 [LICENSE](LICENSE)（GPL-3.0）分发。

## 致谢

- 上游：[Nitsuya/AADisplay](https://github.com/Nitsuya/AADisplay) →
  [Stashboy/AADisplay](https://github.com/Stashboy/AADisplay) → 本仓库。
- Coolwalk facetbar / 媒体占位屏链路来自
  [lagXkjy/AADisplay](https://github.com/lagXkjy/AADisplay/tree/AADisplay-Split-Lite)
  的 `AADisplay-Split-Lite` 分支，作者 **qiang**，按路径 cherry-pick 引入，
  每个提交保留原作者、原提交时间与原始 SHA；架构说明见
  [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md)。
  其中车机侧触控接管刻意未引入 —— 本 fork 的控制方案是手机端悬浮小窗。
