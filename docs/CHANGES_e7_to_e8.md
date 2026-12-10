# e7 → e8 改动总结

## 范围与状态

- **基线**：GitHub `origin/main` 的 `0.24#18.1-e7` / `3035`，提交 `1f0b516`。
- **当前 e8**：本地主线工作区，`0.24#18.1-e8` / `3036`。
- **注意**：e8 目前**尚未提交、尚未推送**；GitHub 上的最新版本仍是 e7。
- 本文按代码事实整理，不把未验证的项目写成已通过。

e8 的改动集中在三块：

| 类别 | 是否影响投屏行为 | 说明 |
|---|---|---|
| 中文 / English 界面 | 否 | 只影响 App UI，不进入 hook、日志格式和 AAP/AA 协议 |
| AAP 视频首帧可观测性 | 否 | 只增加 route-audit / logcat 诊断，不改变重连与编码逻辑 |
| 文档与测试脚本 | 否 | 标准测试流程、台架/实车标记、路径发现 |

## 1. 中文 / English 界面

### 新增

- `values-en/strings.xml`：完整英文界面字符串。
- `values-en/arrays.xml`：英文选项数组（键盘位置、编码、分辨率、音频、无线握手等）。
- `AppLanguage` 工具类：
  - `zh` / `en` 两种语言；
  - 使用 AppCompat per-app locale；
  - Android 13+ 走系统 `LocaleManager`，低版本由 AppCompat 持久化。
- 配置键 `AppLanguage`（默认 `system`，跟随系统；系统不是中文/英文时回落中文），写入 `aadisplay_config.xml`。
- 设置 → **通用** → **语言**，选项为「跟随系统 / 中文 / English」。
- `Application.onCreate()` 启动时应用已保存语言。

### 文案本地化

以下硬编码文案改为资源：

- AAP 证书页：来源、私钥状态、切换失败、导入/下载/提取完成提示、PEM 读取错误。
- 证书身份默认名称「未命名身份」。
- 广播事件提示。
- AapIdentity 证书异常文案。

### 边界

- 语言只影响模块 App 的 Activity / Preference。
- 不改变 hook 进程、route-audit 格式、AAP / Android Auto 协议。
- 语言切换会重建当前 Activity；正在运行的 AAP 会话不受影响。

## 2. AAP 视频首帧可观测性

`AapEgress` 增加只读诊断日志，写入设备内 route-audit（需在设置 → 诊断日志打开
「记录路线日志」），同时写 logcat：

- `video channel selected:` 视频 codec / 配置选择；
- `video start #` 车机选中的视频配置；
- `video focus projected=` 车机视频焦点；
- `video key frame requested` 关键帧请求；
- `video pipeline start:` UI/内容区/编码尺寸/码率；
- `display ready:` AAP 虚拟屏就绪；
- `video encoder started:` 编码器启动；
- `video codec config sent` codec config 发送；
- `video first encoded frame` 首个编码帧；
- `video first-frame check #1/#2`：连接后 10s、30s 各检查一次；
- `WARN video:` 编码器 0 帧、车机未给视频焦点、车机已给焦点但无编码帧。

用途：区分“编码器没出帧”和“编码器出了帧但车机没拿到 / 没给视频焦点”。
不改变重连、视频重建、编码参数或投屏行为。

## 3. 版本与文档

- `versionName`：`0.24#18.1-e7` → `0.24#18.1-e8`
- `versionCode`：`3035` → `3036`
- `applicationId` / 签名：未修改
- 新增：
  - [v0.24-18.1-e8.md](releases/v0.24-18.1-e8.md)
  - [TEST_RUNBOOK.md](TEST_RUNBOOK.md)
  - `scripts/aad-test.sh`
- `CHANGELOG.md`、`README.md` 同步 e8 信息。
- `.gitignore` 忽略 `_test-logs/`。

## 4. 文件清单

### 运行时代码

- `aa-display/src/main/java/io/github/nitsuya/aa/display/util/AppLanguage.kt`
- `aa-display/src/main/java/io/github/nitsuya/aa/display/Application.kt`
- `aa-display/src/main/java/io/github/nitsuya/aa/display/util/AADisplayConfig.kt`
- `aa-display/src/main/java/io/github/nitsuya/aa/display/aap/AapEgress.kt`
- `aa-display/src/main/java/io/github/nitsuya/aa/display/aap/AapCertActivity.kt`
- `aa-display/src/main/java/io/github/nitsuya/aa/display/aap/AapIdentity.kt`
- `aa-display/src/main/java/io/github/nitsuya/aa/display/ui/setting/ChoiceActivity.kt`
- `aa-display/src/main/java/io/github/nitsuya/aa/display/ui/setting/SettingsActivity.kt`
- `aa-display/src/main/java/io/github/nitsuya/aa/display/xposed/CoreBroadcastReceiver.kt`

### 资源

- `aa-display/src/main/res/values-en/strings.xml`
- `aa-display/src/main/res/values-en/arrays.xml`
- `aa-display/src/main/res/values/strings.xml`
- `aa-display/src/main/res/values/arrays.xml`
- `aa-display/src/main/res/xml/pref_settings.xml`
- `aa-display/src/main/AndroidManifest.xml`
- `aa-display/build.gradle.kts`

### 文档与工具

- `docs/releases/v0.24-18.1-e8.md`
- `docs/TEST_RUNBOOK.md`
- `docs/CHANGES_e7_to_e8.md`（本文）
- `scripts/aad-test.sh`

## 5. 验证状态

| 项目 | 状态 |
|---|---|
| e8 debug 构建 | 通过 |
| `values` / `values-en` 字符串名对应 | 通过 |
| `values` / `values-en` 数组名对应 | 通过 |
| APK versionCode / versionName | `3036` / `0.24#18.1-e8` |
| 中文 / English 切换实机走查 | **未验证** |
| AAP 首帧诊断日志实机 | **未验证** |
| e8 提交 / 推送 GitHub | **未执行** |

## 6. 升级与回滚注意

- 更新 APK 后，system_server 侧钩子仍需重启手机才生效。
- UI 语言切换不需要重启手机，但会重建当前 Activity。
- 改动包括 UI 资源、AAP 诊断日志和版本号，不涉及 `applicationId`、签名、配置键的破坏性变更。
- 回滚到 e7 时，删除新增的 `values-en` 不影响中文默认行为；`AppLanguage` 键可保留，
   e7 不会读取。
