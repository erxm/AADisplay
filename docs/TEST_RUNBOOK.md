# AADisplay 标准测试流程

本文只描述 **Root/LSPosed 后端**的调试包测试流程。Shizuku 后端、release 包、
真实车机 USB/无线验证不在本文范围内。

配套脚本：[`scripts/aad-test.sh`](../scripts/aad-test.sh)。

## 0. 固定约束

测试前先确认以下约束，不要用“每次都找路径”的方式绕开：

- 使用 **debug 包**，保持同一个 `applicationId`、同一个签名，直接覆盖安装，
  不与 release 共存。
- 不擅自修改 `versionCode`、`versionName`、`applicationId`、签名，也不另起包名。
- 不修改手机的 dpi 和分辨率；不使用 `wm size` / `wm density` /
  `settings put *display_density_forced*`。
- 不修改系统分区。
- 不自动切换投屏路线，不自动打开 Android Auto 车机服务器，不启动 MainActivity、
  不停止模块 App。
- 不擅自读屏；需要 UI 操作时给测试人步骤。
- 每次重启后、连接 DHU 前，先提醒测试人完成需要手动准备的服务器/路线。

脚本只负责：找路径、等开机、覆盖安装、建端口转发、启动 DHU、抓日志、
打印状态。**路线、服务器、配置仍然手动。**

例外：`dhu-aap` 会启动 debug 专用的 `AapUsbAttachActivity` 来建立 AAP 会话，
这是 AAP DHU 测试入口；它不会改路线，也不会启动 MainActivity。

### 0.1 台架 / 实车标记

部分能力在 DHU 台架上无法完成，必须真实车机复测。日志和结论都必须带环境标记，
不能把“台架没报错”写成“实车通过”。

脚本用 `TEST_ENV` 区分：

```bash
TEST_ENV=bench bash scripts/aad-test.sh log-start generic no   # DHU/台架
TEST_ENV=real  TEST_NOTES="实车 car_bt_552d50" bash scripts/aad-test.sh log-start generic yes
```

`log-start` 会把这些字段写进日志头部：

```text
# test_env=bench
# scenario=generic
# real_device_required=yes
# route=aap
# dhu_resolution=800x480
# notes=none
# limitation=bench/DHU cannot verify real-car-only items
```

| 测试项 | DHU/台架 | 真实车机 | 说明 |
|---|---|---|---|
| Root 建屏、AAP 视频、编码、分辨率 | 可做 | 可复测 | 台架可验证出画与排版 |
| 触摸、悬浮窗、任务切换、销毁倒计时 | 可做 | 可复测 | 不需要车机硬件 |
| 原版 AA + DHU、Coolwalk、自动打开 | 可做 | 可复测 | 车机无线行为除外 |
| AAP 无线：ACL / WPP / 车机热点 / 重连 | **不可做** | **必须** | DHU 走 TCP/localabstract |
| HFP 主动连接、蓝牙自启、车机 Wi-Fi 弹窗 | **不可做** | **必须** | 依赖真实蓝牙/车机 |
| 车机实际音频输出、音量/焦点 | 部分 | **必须** | DHU 不能代表车机音频链路 |
| CarService 证书链校验 | **不可做** | **必须** | 需要校验证书链的车机 |
| 锁屏/Doze/亮屏状态下的投屏 | 可做 | 可复测 | 手机侧状态可在台架操作 |

结论记录规则：

- 台架做了、实车没做 → 写 **“台架通过，实车未验证”**；
- 台架做不了 → 写 **“台架未覆盖，需实车”**；
- 日志头部 `real_device_required=yes` 且 `test_env=bench` 时，不能把该项标为通过。

## 1. 固定路径

主线工作区：

```text
D:\Users\S15\Desktop\aadisplay\AADisplay-erxm1
```

常用对象：

| 对象 | 路径 / 值 |
|---|---|
| 包名 | `io.github.nitsuya.aa.display` |
| AAP 调试入口 | `io.github.nitsuya.aa.display/.aap.AapUsbAttachActivity` |
| debug APK | `aa-display/build/outputs/apk/debug/aa-display-*.apk` |
| DHU | `%LOCALAPPDATA%\Android\Sdk\extras\google\auto\desktop-head-unit.exe` |
| DHU 配置 | `C:\Users\<用户>\.android\headunit.ini` |
| AAP localabstract | `aadisplay_hu` |
| AAP 调试 TCP | `5278` |
| legacy 车机服务器 | `5277` |
| 默认宿主转发端口 | `15277` |

> Windows 主机端口 `5277` 可能落在系统保留段，绑定会报 `10013`。统一用
> `15277` 做宿主端口，再通过 DHU 的 `--adb=15277` 连接。

## 2. 脚本命令

在主线仓库根目录执行：

```bash
bash scripts/aad-test.sh doctor
bash scripts/aad-test.sh build
bash scripts/aad-test.sh install
bash scripts/aad-test.sh reboot
bash scripts/aad-test.sh wait-boot
bash scripts/aad-test.sh check
bash scripts/aad-test.sh dhu-aap
bash scripts/aad-test.sh dhu-legacy
bash scripts/aad-test.sh log-start
bash scripts/aad-test.sh log-stop
bash scripts/aad-test.sh status
bash scripts/aad-test.sh cleanup
```

多设备时：

```bash
SERIAL=912620310093 bash scripts/aad-test.sh doctor
```

DHU 不在默认位置时：

```bash
DHU_EXE="D:/Tools/desktop-head-unit.exe" bash scripts/aad-test.sh dhu-aap
```

Gradle 代理不是默认值：

```bash
PROXY_HOST=127.0.0.1 PROXY_PORT=7890 bash scripts/aad-test.sh build
```

## 3. 首次准备

```bash
bash scripts/aad-test.sh doctor
```

确认输出包含：

- 设备序列号、`device` 状态；
- 主线仓库路径；
- debug APK；
- DHU 可执行文件与 `headunit.ini` 分辨率；
- 当前 `AapRoute`；
- `powershell: ok`。

`doctor` 只读，不安装、不重启、不改配置。

## 4. 构建、安装、重启

```bash
bash scripts/aad-test.sh build
bash scripts/aad-test.sh install
bash scripts/aad-test.sh reboot
bash scripts/aad-test.sh wait-boot
```

要求：

- `install` 必须显示 `Success`；
- 重启后必须等 `boot_completed=1`；
- system_server 钩子每次模块更新或重启后才重新加载。

重启完成后立即检查：

```bash
bash scripts/aad-test.sh check
```

必须看到：

```text
system_server hook 安装日志
```

没有看到钩子安装记录时，先确认 LSPosed 作用域包含「系统框架」，再重启。

## 5. 选择路线与服务器

### 5.1 原版 Android Auto 路线

1. 测试人手动打开 **Android Auto 车机服务器**（App 高级设置页按钮）。
2. 确认设备已有 `5277` 监听：

```bash
adb -s 912620310093 shell "netstat -an | grep ':5277 '"
```

3. 启动 legacy DHU：

```bash
bash scripts/aad-test.sh dhu-legacy
```

脚本会检查 `5277`，缺失时直接停止并提示手动打开服务器。

### 5.2 AAP 直连路线

1. 测试人在 **AAD 主界面**把路线切到 **AAP**；不要在脚本里改。
2. 确认：

```bash
adb -s 912620310093 shell "run-as io.github.nitsuya.aa.display grep AapRoute shared_prefs/aadisplay_config.xml"
```

期望：

```xml
<string name="AapRoute">aap</string>
```

3. 启动 AAP DHU：

```bash
bash scripts/aad-test.sh dhu-aap
```

脚本会：

- `adb forward tcp:15277 localabstract:aadisplay_hu`
- 启动 debug 调试入口，TCP 端口 `5278`
- 检查 `aadisplay_hu` 监听
- 启动 DHU（`--adb=15277`）

**AAP 路线不依赖 5277 车机服务器。** 如果脚本提示 `AapRoute` 不是 `aap`，
先回 App 切路线，不要用调试入口绕过路线门禁。

## 6. DHU 连接检查

DHU 启动后先在手机侧看：

```bash
bash scripts/aad-test.sh status
```

期望：

- `AapRoute` 与当前路线一致；
- `forward` 有 `tcp:15277 -> ...`；
- `desktop-head-unit` 进程存在；
- `dumpsys activity services` 中 `AapEgressService` 为前台。

AAP 建屏日志：

```bash
adb -s 912620310093 logcat -s CoreManagerService AAD_AapEgress
```

重点：

```text
onCreateAapDisplay request: ...
displayProfile locked: ...
```

有这两行且 DHU 有画面，才算 AAP 会话建立。

## 7. 清理

```bash
bash scripts/aad-test.sh cleanup
```

脚本会：

- 停止日志采集；
- 移除 `tcp:15277` 的 adb forward；
- 关闭 `desktop-head-unit` 进程。

脚本**不会**停止模块 App，也不会改路线，避免影响下一次判断。

需要彻底断开 AAP 时，由测试人在 App 主界面点「停止」，不要用 `force-stop`
绕过模块自己的收尾流程。

## 8. 一次完整测试记录模板

```text
日期：
设备：
TEST_ENV：bench / real
real_device_required：yes / no
APK：aa-display-0.24-18.1-e8.apk（debug）
安装：Success / 失败
重启：boot_completed=1
钩子安装记录：有 / 无
路线：legacy / aap
DHU：800x480 / 800x533
连接：成功 / 失败
画面：正常 / 黑屏 / 绿条
台架结论：通过 / 部分通过 / 阻塞
实车结论：通过 / 未验证 / 阻塞
待确认：
```

## 9. 常见问题

| 现象 | 处理 |
|---|---|
| `adb devices` 无设备 | 解锁手机并确认 USB 调试；多设备时设置 `SERIAL` |
| `doctor` 找不到 DHU | 设置 `DHU_EXE`；默认查找 `%LOCALAPPDATA%\Android\Sdk\extras\google\auto` |
| DHU 启动但无画面 | 先 `status` 查 forward 和 AAP 服务；再看 `onCreateAapDisplay` 日志 |
| 5277 绑定失败 / `10013` | 用 `15277` 作为宿主端口，DHU 加 `--adb=15277` |
| `dhu-aap` 提示路线不是 aap | 回 App 主界面切到 AAP，不要绕过脚本检查 |
| `800x533` 底部绿条 | DHU 补丁版窗口比视频多 53px，属于 DHU 渲染问题，不是投屏画面 |

## 10. 脚本不做的重复劳动清单

已由脚本自动化：

- 找设备、拒绝多设备歧义；
- 找最新 debug APK；
- 找 DHU 与 `headunit.ini`；
- 等开机；
- `adb forward` / 移除；
- 启动 DHU（PowerShell 新控制台）；
- 清 logcat、后台采集、停止采集；
- 打印版本、路线、服务、forward、DHU 进程状态。

仍须人工完成：

- 切换投屏路线；
- 打开 Android Auto 车机服务器；
- 在 App 内输入配置；
- 判断画面是否正常；
- 决定是否重启/清理数据。
