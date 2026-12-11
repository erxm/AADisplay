# AADisplay 架构：Coolwalk 左轨回收与重连分辨率

[中文](ARCHITECTURE.md) | [English](en/ARCHITECTURE.md)

> 原名 `COOLWALK_FACETBAR.md`。本文说明 Android Auto Coolwalk 左侧导航轨（FacetBar）
> 为什么会让投屏出现黑边，以及模块如何把它折叠、回收，并在重连后重新结算分辨率。

## 一分钟读懂

Android Auto 在 Coolwalk 模式下会在车机左侧保留一条竖向导航轨。投屏时这条轨会占掉
80–107 px 的宽度，导致画面左边出现黑条、右边出现空隙，或者重连后分辨率在“内容槽”和
“整块车机”之间来回跳。

AADisplay 的做法不是针对 800 / 1280 / 1920 写死表格，而是：

1. 从运行时观测出**整块车机宽度**、**内容槽宽度**和**导航轨观测宽度**；
2. 把导航轨的 VirtualDisplay、Surface、布局、compositor 窗口几何、投影配置等多条路径
   一起回收；
3. 由 gearhead 内的单一状态机把结果同步给 system_server，再按整块车机宽度重新申请画布。

你最终看到的效果是：左侧黑条消失，内容铺满车机；断线重连后不会串上一台车的分辨率。

### 读者指南

| 你是谁 | 建议阅读 |
|---|---|
| 只想了解现象和效果 | 上面的“一分钟读懂” + 第 1 节 |
| 要排查黑边 / 重连问题 | 第 3 节关键概念 + 第 10 节坑点 + 第 11 节日志 |
| 要改代码 | 全文，尤其是第 5、6、12 节 |

---

## 1. 问题背景

| 层 | AA 原生表现 | AADisplay 目标 |
|---|---|---|
| Compositor | 具名 `GhFacetBar` VirtualDisplay，宽约 80–107 px | **饿成 1×H**，合成器不再占槽 |
| Compositor 窗几何 | `{blX=rail, trX=fullHU}`，slot 宽 = full − rail | `blX→0`，`trX→fullHU` |
| Layout | `content_bounds = Rect(rail, 0, HU−rail, H)` | 扩成 `Rect(0, 0, fullHU, H)` |
| View | `gh_coolwalk_*facet*` 图标列 | GONE + 0 宽，兄弟内容 MATCH_PARENT |
| Profile | 分屏 VD 按 content slot 创建（如 720、1828） | 回收后按 **full HU** settle（800、1920…） |
| Presentation | `DrawingSpec` 宽 = content slot | 加宽到 full HU |
| 触控 | `x < rail` 命中 FacetBar VD | **不接管**；控制走手机端悬浮窗（Split-Lite 参考实现才有偷渡） |

各层不同步时会出现：**左侧黑条**、**右侧 gutter**、**软重连 content/full 来回跳**。

典型数值（均为运行时观测，**无硬编码分辨率表**）：

| HU 示例 | full HU | 轨宽（观测） | content slot | 黑条成因 |
|---|---|---|---|---|
| 800×480 | 800 | ~80 | 720 | blX=80 未归零 / profile 锁 720 |
| 1280×720 | 1280 | ~107 | 1173 | DrawingSpec 仍 1173 |
| 1920×1080 | 1920 | ~92–107 | 1828 | blX=92 未归零 / content_bounds 仍窄 |

## 2. 设计原则

- **只适配观测，不适配分辨率表**：不写死 800 / 1280 / 1920 的特判。
- **单一状态源**：gearhead 内所有 FacetBar 相关 hook 只通过
  `CoolwalkRailCoordinator.onEvent` 读写 `RailSnapshot`，再同步到 system_server；
  不在各模块私藏 HU 宽度。
- **多条路径都要打通**：View、Compositor VD、Surface、Projection 配置、窗口几何、
  Layout/Dimen、Profile、Presentation 任一条断裂都会留下黑边或黑屏。
- **几何规则只在 `CoolwalkRailMath`**：system_server 的 `DisplayProfileSettle` 委托它，
  不复制第二套规则。

## 3. 关键概念

| 概念 | 含义 | 用途 |
|---|---|---|
| `fullHuWidthPx` | 车机整块画布宽度 | DrawingSpec 加宽目标、profile settle |
| `contentSlotWidthPx` | 扣掉左侧轨道后的内容宽度 | 计算 compositor inset；reclaim 后仍保留 |
| `touchRailWidthPx` | 导航轨的观测宽度 | 几何判定参考；**禁止**用于 profile settle |
| `layoutWidthPx` | 最近一次 LayoutInfo 宽度 | `ContentBoundsExpanded` 后可能升为 fullHu |

> `compositorLeftInsetPx` 只属于 Split-Lite 参考分支的“车机触控偷渡”；本 fork 不安装
> `AaCoolwalkHuTouchHook`，控制走手机端悬浮窗，因此当前路径不使用该量。

`contentSlotWidthPx` 生命周期：

- `LayoutInfo`：当 `width < fullHu` 时记下 content slot。
- `ContentBoundsExpanded`：`layoutWidthPx` 升为 fullHu，**`contentSlotWidthPx` 不变**。
- `FullBleed` 稳定（`fullBleedStableCount ≥ 3`）：`contentSlotWidthPx → 0`。
- `ReconnectStarted`：整表 `RailSnapshot` 重置。

### 物理常数与判定

定义于 `CoolwalkRailMath`：

| 常数 | 值 | 含义 |
|---|---|---|
| `absoluteFacetRailBand()` | 32..160 px | Coolwalk 竖轨物理宽度带 |
| `RAIL_MEASUREMENT_JITTER_PX` | 20 px（或与 touchRail/5 取大） | VD 上报轨宽与 compositor `blX` 的允许偏差 |
| 单轨上限 | `min(15% × fullHu, 160)` | 拒绝双轨缺口（720+80+80→880）误判为 full HU |

**不要**用 `fullHu × 5%` 作轨宽下限：1920 HU 会得到 96 px，真实 92 px 轨会被拒，
整条回收链会断。

```text
gap = fullHuWidthPx − reportedOrSlotWidth

isPlausibleRailGap(gap, fullHu, touchRail):
  gap ∈ 32..160
  且（|gap − touchRail| ≤ jitter  或  gap ≤ min(15%×fullHu, 160)）

isContentSlotVsFull(reportedW, fullW, touchRail):
  isPlausibleRailGap(fullW − reportedW, fullW, touchRail)

compositorLeftInsetPx(snapshot):
  若 FullBleed 已稳定 → 0
  否则 inset = fullHu − contentSlotWidthPx（fallback：layoutWidthPx 若仍窄于 full）
  仅当 isPlausibleRailGap(inset, fullHu, touchRail) 时返回 inset
```

几何合并（换车 / 软重连）：`pickConnectionFullHuWidth` + `isSameHuGeometry` 允许同一连接内
full 与 content slot 互相推断；**不同 HU 高度或非同轨 sibling 宽度拒绝合并**，防止换车污染。
`ReconnectStarted` 清空 `fullHu` / `contentSlot`。

## 4. 端到端链路

```
gearhead :projection                          gearhead :car
├─ CoolwalkFacetBarSurfaceHook  surface 宽钳制   ├─ AaCoolwalkLayoutHook       rail dimen → 0
├─ CoolwalkFacetChrome          视图折叠         ├─ AaCoolwalkCompositorHook   VD starve/expand
├─ AaCoolwalkLayoutHook         LayoutInfo       ├─ CoolwalkFacetChrome        视图折叠
├─ AaCoolwalkProjectionHook     content_bounds   ├─ CoolwalkProjectionBoundsHook  blX 归零
├─ AaCoolwalkCompositorHook     VD policy        └─ AaCoolwalkProjectionHook   content_bounds 镜像
├─ CoolwalkProjectionBoundsHook blX 扩展
└─ CoolwalkRailCoordinator ◄── RailEvent ──► (IPC) system_server
                                              ├─ CoolwalkRailStore (Settings.Global 镜像)
                                              └─ DisplayProfileSettle → profile lock

io.github.nitsuya.aa.display (AADisplay 进程)
└─ AaDisplayProcessHook → CoolwalkDrawingSpecWiden  (DrawingSpec / presentation 加宽)
```

典型冷连时序：

1. `:projection` 收到 `LayoutInfo`，记录 full HU 与 content slot；
2. `:car` 创建 `GhFacetBar` VD（rail×H），策略把它改成 1×H；
3. `:projection` 把 surface 宽钳到 1，并折叠 facet 视图；
4. `content_bounds` 扩到 full HU，`blX → 0`，`trX → full`；
5. system_server 的 `DisplayProfileSettle` 按 full HU 锁定 profile；
6. AADisplay 进程把 DrawingSpec 加宽到 full HU。

软重连时 gearhead 进程可能仍存活：`AaCoolwalkProjectionHook` 检测 projection config
重新发布 → `ReconnectStarted`；无论是否 reset，都要重跑
`reclaimAllWindowGutters`、`scheduleEnsureFacetBar`、`starveSurvivingFacetBarVds`。

## 5. 六条回收路径

| 路径 | 入口 | 做什么 |
|---|---|---|
| View | `CoolwalkFacetChrome` | inflate / addView / ensure 时折叠 facet 列、回收 gutter |
| Compositor VD | `AaCoolwalkCompositorHook` + `CoolwalkCompositorPolicy` | FacetBar / 瘦长 VD → 1×H；内容 VD 缺口像单轨时扩到 full |
| Surface | `CoolwalkFacetBarSurfaceHook` | `:projection` 的 `onWindowSurfaceAvailable` 宽→1 |
| Projection 配置 | `AaCoolwalkProjectionHook` | `content_bounds` / `content_insets` / `pillar_width` → 0 |
| 窗口几何 | `CoolwalkProjectionBoundsHook` | `{blX,trX}` → full-bleed 窗几何 |
| Layout / Dimen | `AaCoolwalkLayoutHook` | `:projection` 强制 vertical rail；`:car` rail dimen → 0 |
| Profile | `DisplayProfileSettle` + `CoreManagerService` | 按 full HU settle；软重连后 450 ms 重试 |
| Presentation | `CoolwalkDrawingSpecWiden` | DrawingSpec content slot → full HU |

> “六条”是习惯叫法，实际还包括 Profile 与 Presentation；任一条断裂都可能留下黑边或黑屏。

## 6. 状态机

| Phase | 含义 |
|---|---|
| `Bootstrapping` | 冷连，尚无 LayoutInfo |
| `RailPresent` | 观测到活轨宽（VD / dimen） |
| `Reclaiming` | collapse / starve / 扩 content_bounds 进行中 |
| `FullBleed` | content_bounds 连续稳定全宽（阈值 3） |
| `ReconnectSettling` | 软重连；清空上一车 HU / contentSlot |

`RailWidthObserved` 不降级 `FullBleed` / `Reclaiming`，只更新 `touchRail`；
真软重连只走 `ReconnectStarted`。

`RailEvent` 的典型触发源：

| RailEvent | 触发源 |
|---|---|
| `LayoutInfo` | `AaCoolwalkLayoutHook` 构造后 |
| `RailWidthObserved` | VD 扫描、dimen、瘦长 VD |
| `FullHuObserved` | `rememberFullHuSize` |
| `FacetDisplayId` | FacetBar create / DisplayManager 扫描 |
| `ContentBoundsExpanded` | `applyExpandedContentBounds` |
| `FacetBarVdCreate` | `CoolwalkCompositorPolicy` |
| `ReconnectStarted` | projection config gap / `maybeBeginReconnectIfNeeded` |
| `GutterReclaim` | collapse、starve、surface-clamp、windowAttach |

## 7. 模块地图

| 类 | 路径 | 职责 |
|---|---|---|
| `CoolwalkRailCoordinator` | `xposed/hook/aa/coolwalk/` | gearhead 单一状态机；`onEvent` → `RailSnapshot` + `RailAction` |
| `CoolwalkRailTypes` | 同上 | `RailPhase`、`RailSnapshot`、`RailEvent`、`RailAction` |
| `CoolwalkRailMath` | 同上 | 纯几何：content slot 判定、inset、content_bounds 展开、HU 合并 |
| `CoolwalkCompositorPolicy` | 同上 | VD：FacetBar→1×H、内容 VD 扩满、Dashboard→1×1 |
| `AaCoolwalkCompositorHook` | 同上 | hook `createVirtualDisplay` / `VirtualDisplay.resize` |
| `CoolwalkFacetBarSurfaceHook` | 同上 | `:projection` 侧 surface 宽钳制 |
| `CoolwalkProjectionBoundsHook` | 同上 | compositor `{blX,trX}` → full-bleed 窗几何 |
| `CoolwalkFacetChrome` | 同上 | inflate / windowAttach / ensure：折叠 facet、gutter reclaim |
| `AaCoolwalkProjectionHook` | 同上 | `content_bounds` 改写；软重连 reclaim 编排 |
| `AaCoolwalkLayoutHook` | 同上 | LayoutInfo 强制 vertical rail；`:car` rail dimen 归零 |
| `CoolwalkDrawingSpecWiden` | 同上 | `DrawingSpec` content slot → full HU |
| `CoolwalkHookEnv` | 同上 | 共享状态、资源 id、ensure 定时器 |
| `CoolwalkRailStore` | `util/` | Settings.Global + `serverSnapshot` |
| `DisplayProfileSettle` | `util/` | system_server 单一 settle（几何委托 `CoolwalkRailMath`） |
| `CoreManagerService` | `xposed/` | `resolveDisplayProfile`、`reportCoolwalkRailSnapshot`、450 ms 重试 |

## 8. 跨进程 IPC

| 方法 | 方向 | 字段 |
|---|---|---|
| `reportCoolwalkRailSnapshot(phase, touchRail, fullHu, facetId)` | gearhead → SS | 4×int |
| `getCoolwalkRailSnapshot()` | 任意 → SS | `int[4]` |
| `getCoolwalkReconnectEpochMs()` | 任意 → SS | 软重连 epoch |
| `notifyCoolwalkFullBleed()` | SS → AADisplay | 广播 |

`contentSlotWidthPx` **仅 gearhead 进程内**的 `RailSnapshot` 字段，不跨 IPC；
`:car` 本地计算 inset。

Settings.Global 键（不要改 key 名）：

| Key | 含义 |
|---|---|
| `aadisplay_cw_rail_phase` | `RailPhase.code` |
| `aadisplay_cw_rail_touch_w` | `touchRailWidthPx` |
| `aadisplay_cw_rail_full_w` | `fullHuWidthPx` |
| `aadisplay_cw_rail_facet_id` | FacetBar displayId |
| `aadisplay_cw_session_full_w` / `_touch_w` | 冷连 full-bleed 会话缓存 |
| `aadisplay_cw_reconnect_uptime_ms` | 软重连 epoch |

真值合并顺序：`CoolwalkRailStore.serverSnapshot` → Settings.Global → IPC snapshot；
对端 `ReconnectSettling` 时本地对齐 reset；不同 HU 几何不合并。

## 9. 车机侧触控（本 fork 未启用）

本 fork 刻意不接管车机侧触控：`AaUiHook.hookCoolwalk` 在 `:car` 中**不安装**
`AaCoolwalkHuTouchHook`，控制方案是手机端悬浮小窗。因此：

- `touchRailWidthPx` 只作为几何观测，不用于 HU 触控 hit 测试；
- 没有 `compositorLeftInsetPx` 的坐标换算；
- Split-Lite 参考分支的 `CarActivityManagerService` 触控偷渡、peel 路由、
  `SplitLockedPeelController` 等代码不在本仓库运行。

如果未来要引入车机触控，请作为独立功能评估，不要把它和左轨回收混在一起修改。

## 10. 关键坑点

| 坑 | 结论 |
|---|---|
| 打 tag 就停 poll | GhostActivity 可能从未 inflate facet；每次 ensure/attach/collapse/starve 都要扫全部窗口根 |
| gearhead resize presentation VD | 会黑屏；只改 `CoolwalkDrawingSpecWiden`，不改 gearhead 同名 VD 尺寸 |
| FacetBar 1px 但 content_bounds 仍 HU−rail | `:car` 必须 zero rail dimen + VD starve；`:projection` 扩 content_bounds + blX |
| touchRail 误用于 profile | 会出现右侧 gutter；profile 只看 live FacetBar VD 条带宽 |
| reclaim 未证明就 settle 到 full | presentation 仍是 content slot 时分屏 VD 扩 full → letterbox/黑屏 |
| 跨车 HU 污染 | `ReconnectStarted` + `isSameHuGeometry` 拒绝合并 |
| 双轨缺口（720+80+80） | `isPlausibleRailGap` 的 15% / 160 px 上限 |
| 瘦长主屏误当 FacetBar | 禁止 `DEFAULT_DISPLAY`；优先具名 FacetBar + CarDisplayId 白名单 |
| 1920 HU 用 5% 轨宽下限 | 92 px 真实轨会被拒，整条链断裂；用 32..160 绝对带 |
| layoutWidthPx 晋升后丢失 content slot | 靠 `contentSlotWidthPx` 继续算 inset，直到 FullBleed 稳定清零 |

## 11. 日志与回归

| 标签 | 关注字段 |
|---|---|
| `AAD_CoolwalkRail` | `phase=`、`full=`、`touchRail=`、`event=` |
| `AADisplay_CoreManagerService` | `displayProfile locked/relocked(settle\|rail-settle)`、`CoolwalkRail snapshot` |
| `AADisplay_AaUiHook` | `starve FacetBar`、`content_bounds expanded`、`expand projection bounds blX`、`collapse facet rail` |
| `AAD_AaDisplayVD` | `DrawingSpec ctor widen` / `instance widen` |

> `HU rail → touchAaDisplay` 这类日志属于 Split-Lite 的触控偷渡参考；本 fork 不产生。

```bash
adb logcat -s AAD_CoolwalkRail AADisplay_CoreManagerService AADisplay_AaUiHook AAD_AaDisplayVD
```

换分辨率回归清单：

1. `GhFacetBar` 1×H 后 profile = full HU；无左黑条 / 右 gutter。
2. 车机侧原生触控（不由模块接管）仍可用；如未来启用偷渡，再验证 peel 条。
3. 800×480、1280×720、1920×1080 各冷连一次；软重连不串上一车 geometry。
4. 日志可见 `DrawingSpec … → fullHu`，不是卡在 content slot。

## 12. 改动约束

- **不要改** Settings key、`reportCoolwalkRailSnapshot` 的 4×int wire 格式；
  `contentSlot` 目前故意只在本地。
- **不要在 gearhead** resize `AaDisplayActivity` VD。
- 本 fork 不安装 `AaCoolwalkHuTouchHook`；不要为了黑边问题引入车机触控偷渡。
- profile 只在 `DisplayProfileSettle` + `CoreManagerService.resolveDisplayProfile`。
- **新的几何规则只进 `CoolwalkRailMath`**；`DisplayProfileSettle` 委托，不复制 `railPxRange`。
- 新 FacetBar hook 经 `CoolwalkRailCoordinator.onEvent` 上报。
- 分辨率相关 bug：先查 **fullHu / contentSlot / touchRail / inset** 四条观测是否到位，
  再加分辨率分支。
