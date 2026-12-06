# Shizuku 免 root 支持（实验）

> 状态：实验性功能，**未发布 release**，不创建 tag。Root + LSPosed 仍是首选后端；
> 模块可用时永远走 Root，Shizuku 不参与。

## 目标与范围

- 没有 LSPosed/root、但已安装 Shizuku 的设备，可以用 AAP 直连路线投屏。
- **仅支持 AAP 路线**。Shizuku 模式下原版 AA 路线不可用（主界面按钮禁用）。
- 原版路线、system_server 建屏、WSEM 门禁、root keeper 等仍属于 Root 路径，
  Shizuku 代码不会替代或修改它们。

## 后端选择

`PrivilegeState` 的规则：

- 模块/system_server 可用 → `ROOT`，`CoreApi` = `CoreManager`
- 否则 Shizuku 运行且已授权 → `SHIZUKU`，`CoreApi` = `ShizukuCoreManager`
- 都没有 → `NONE`

Shizuku 相关代码集中在 `shizuku/` 包：

- `ShizukuCoreService`：UserService，以 shell(uid 2000) 建 VirtualDisplay、启动应用、
  注入输入、镜像、任务操作、REMOTE_SUBMIX 音频、屏幕常亮/解锁。
- `ShizukuCoreManager`：App 侧代理，转发 `ICoreManager` 调用，并在建屏回调里创建
  手机端悬浮窗。
- `ShizukuPhoneWindows`：App 进程内的 `DisplayWindow`；输入/镜像/任务通过
  `PhoneWindowHost` 转发给 UserService。
- `ShizukuAaDisabler`：可选的“Shizuku 模式挂起 Android Auto”。
- AIDL 保持 e7 原样，扩展能力通过已有的 `testCode(String)` 通道下发。

## 使用前提

- Shizuku 13.x，**非 root 模式**（ADB/shell uid 2000）。
- 安装 debug APK；在 Shizuku 管理器中授予 AADisplay 权限。
- 投屏路线选择 **AAP 直连**。

启动 Shizuku（ADB 模式）的参考命令：

```bash
adb shell /data/app/<...>/moe.shizuku.privileged.api-.../lib/arm64/libshizuku.so
```

路径随安装位置和 ABI 变化，也可以直接使用 Shizuku 管理器给出的 ADB 启动命令。
ADB 模式的 Shizuku 在重启后不会自动运行，需要重新执行启动命令。

## 已验证

在 Android 17 设备、AA 17.8、Shizuku shell(uid 2000) + DHU 上验证：

- AAP 建屏、H.264 视频、MEDIA 音频
- 手机端悬浮窗、镜像、输入、最近任务
- 电源键熄屏/亮屏（由 Shizuku 服务保持亮屏/唤醒）
- 断开 DHU：移除任务、释放虚拟屏、恢复屏幕设置
- 60 秒内重连
- “投屏后打开”指定应用：直接启动，不先显示车机桌面；失败回退车机桌面
- 可选的 Android Auto 挂起（MIUI 禁止 shell 执行 `disable-user`，`pm suspend` 可用）

## 已知限制

- Shizuku ADB 模式重启后需手动启动；启动前 AAP 自动连接会失败。
- 无线 AAP 自动连接尚未完成：
  - `WifiApproval` 仍只走 root；shell 下无法预先批准 `WifiNetworkSpecifier`
  - 没有模块的 WSEM 闸门/`AA_SETUP_TRIGGER`，AA 可能先抢车机
    （可打开“Shizuku 模式禁用 Android Auto”规避）
  - 非 root 没有 keeper 保活
  - UserService bind 与首次建屏存在竞态；建屏失败当前没有自动重试
- 原版 AA 路线在 Shizuku 模式下不可用。
- Android 17 公共虚拟屏上 `setShouldShowWithInsecureKeyguard` 会被系统拒绝，
  `setShouldShowSystemDecors` 不存在；代码已捕获，仅影响系统装饰策略。

## 安全与恢复

- Android Auto 挂起只在“Shizuku 后端 + AAP 路线 + 开关打开”时执行；
  关闭开关、切回原版、模块/Root 恢复时自动 `pm unsuspend`。
- 只恢复本模块挂起的状态；用户自己禁用 AA 的情况不接管。
- 所有 shell 操作都在 Shizuku UserService(shell) 内执行，不走 root。
- 如果模块/Root 已恢复但 AA 仍处于 suspended，App 启动时会用 root 兜底恢复一次。

## 发布策略

本分支为实验性提交，不创建 GitHub Release / tag；安装请自行构建 debug APK。
