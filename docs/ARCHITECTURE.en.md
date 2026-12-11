# AADisplay architecture: Coolwalk left-rail reclaim and reconnect resolution

[中文](ARCHITECTURE.md) | [English](ARCHITECTURE.en.md)

> Formerly `COOLWALK_FACETBAR.md`. This document explains why the Android Auto Coolwalk left
> navigation rail (FacetBar) causes black bars during projection, how the module collapses and
> reclaims it, and how resolution is settled again after a reconnect.

## The one-minute version

In Coolwalk mode Android Auto keeps a vertical navigation rail on the left side of the head unit.
During projection that rail occupies 80–107 px, which produces a black bar on the left, a gutter on
the right, or a resolution that jumps between “content slot” and “full head unit” after a reconnect.

AADisplay does not special-case 800 / 1280 / 1920. Instead it:

1. observes the **full head-unit width**, **content-slot width** and **observed rail width** at runtime;
2. reclaims the rail through several paths at once — VirtualDisplay, surface, layout, compositor
   window geometry, projection config, and more;
3. lets a single state machine in gearhead report the result to system_server, which requests a new
   canvas at the full head-unit width.

The visible result is that the left black bar disappears, content fills the head unit, and a
reconnect does not inherit the previous car's geometry.

### Reader guide

| You are… | Read |
|---|---|
| Interested in the symptom and the effect | “The one-minute version” + section 1 |
| Debugging black bars / reconnect issues | Section 3 key concepts + section 10 pitfalls + section 11 logs |
| Changing the code | The whole document, especially sections 5, 6 and 12 |

---

## 1. Background

| Layer | Native AA behavior | AADisplay target |
|---|---|---|
| Compositor | Named `GhFacetBar` VirtualDisplay, about 80–107 px wide | **Starve to 1×H**, so the compositor no longer reserves a slot |
| Compositor window geometry | `{blX=rail, trX=fullHU}`, slot width = full − rail | `blX→0`, `trX→fullHU` |
| Layout | `content_bounds = Rect(rail, 0, HU−rail, H)` | Expand to `Rect(0, 0, fullHU, H)` |
| View | `gh_coolwalk_*facet*` icon column | GONE + zero width; sibling content MATCH_PARENT |
| Profile | Split VD created at the content slot (e.g. 720, 1828) | Settle at **full HU** after reclaim (800, 1920…) |
| Presentation | `DrawingSpec` width = content slot | Widen to full HU |
| Touch | `x < rail` hits the FacetBar VD | **Not taken over**; control stays in the phone floating panel (the Split-Lite reference branch has a steal implementation) |

When the layers disagree you get: **left black bar**, **right gutter**, and **content/full
resolution jumping on soft reconnect**.

Typical values (all runtime observations; **no hard-coded resolution table**):

| HU example | full HU | rail width (observed) | content slot | Cause of the black bar |
|---|---|---|---|---|
| 800×480 | 800 | ~80 | 720 | blX=80 not zeroed / profile locked at 720 |
| 1280×720 | 1280 | ~107 | 1173 | DrawingSpec still 1173 |
| 1920×1080 | 1920 | ~92–107 | 1828 | blX=92 not zeroed / content_bounds still narrow |

## 2. Design principles

- **Adapt to observations, not resolution tables**: no hard-coded 800 / 1280 / 1920 branches.
- **Single source of state**: every FacetBar-related hook in gearhead reads/writes `RailSnapshot`
  only through `CoolwalkRailCoordinator.onEvent`, then reports to system_server. No module keeps a
  private copy of the head-unit width.
- **Every path must work**: View, Compositor VD, Surface, projection config, window geometry,
  Layout/Dimen, Profile and Presentation. Any broken path leaves a black bar or a black screen.
- **Geometry rules live only in `CoolwalkRailMath`**: system_server's `DisplayProfileSettle`
  delegates to it rather than implementing a second rule set.

## 3. Key concepts

| Concept | Meaning | Used for |
|---|---|---|
| `fullHuWidthPx` | Full head-unit canvas width | DrawingSpec widening target, profile settle |
| `contentSlotWidthPx` | Content width after subtracting the left rail | Computing the compositor inset; retained after reclaim |
| `touchRailWidthPx` | Observed rail width | Geometry reference; **never** for profile settle |
| `layoutWidthPx` | Most recent LayoutInfo width | May rise to fullHu after `ContentBoundsExpanded` |

> `compositorLeftInsetPx` belongs only to the Split-Lite reference branch's head-unit touch steal.
> This fork does not install `AaCoolwalkHuTouchHook`, control stays in the phone floating panel, and
> the current paths do not use that value.

`contentSlotWidthPx` lifetime:

- `LayoutInfo`: record the content slot when `width < fullHu`.
- `ContentBoundsExpanded`: `layoutWidthPx` rises to fullHu, **`contentSlotWidthPx` stays unchanged**.
- Stable `FullBleed` (`fullBleedStableCount ≥ 3`): `contentSlotWidthPx → 0`.
- `ReconnectStarted`: reset the whole `RailSnapshot`.

### Physical constants and predicates

Defined in `CoolwalkRailMath`:

| Constant | Value | Meaning |
|---|---|---|
| `absoluteFacetRailBand()` | 32..160 px | Physical Coolwalk vertical-rail width band |
| `RAIL_MEASUREMENT_JITTER_PX` | 20 px (or touchRail/5, whichever is larger) | Allowed difference between the VD-reported rail and the compositor `blX` |
| Single-rail upper bound | `min(15% × fullHu, 160)` | Rejects a double-rail gap (720+80+80→880) being mistaken for full HU |

**Do not** use `fullHu × 5%` as the lower bound: on a 1920 HU it gives 96 px and rejects a real
92 px rail, breaking the whole reclaim chain.

```text
gap = fullHuWidthPx − reportedOrSlotWidth

isPlausibleRailGap(gap, fullHu, touchRail):
  gap ∈ 32..160
  and (|gap − touchRail| ≤ jitter  or  gap ≤ min(15%×fullHu, 160))

isContentSlotVsFull(reportedW, fullW, touchRail):
  isPlausibleRailGap(fullW − reportedW, fullW, touchRail)

compositorLeftInsetPx(snapshot):
  if FullBleed is stable → 0
  else inset = fullHu − contentSlotWidthPx (fallback: layoutWidthPx if still narrower than full)
  return inset only when isPlausibleRailGap(inset, fullHu, touchRail)
```

Geometry merging (car change / soft reconnect): `pickConnectionFullHuWidth` +
`isSameHuGeometry` allow full and content slot to be inferred from each other within one connection;
**different HU heights or non-sibling widths are never merged**, preventing cross-car contamination.
`ReconnectStarted` clears `fullHu` / `contentSlot`.

## 4. End-to-end chain

```
gearhead :projection                          gearhead :car
├─ CoolwalkFacetBarSurfaceHook  surface clamp   ├─ AaCoolwalkLayoutHook       rail dimen → 0
├─ CoolwalkFacetChrome          view collapse   ├─ AaCoolwalkCompositorHook   VD starve/expand
├─ AaCoolwalkLayoutHook         LayoutInfo      ├─ CoolwalkFacetChrome        view collapse
├─ AaCoolwalkProjectionHook     content_bounds  ├─ CoolwalkProjectionBoundsHook  blX → 0
├─ AaCoolwalkCompositorHook     VD policy       └─ AaCoolwalkProjectionHook   content_bounds mirror
├─ CoolwalkProjectionBoundsHook blX expansion
└─ CoolwalkRailCoordinator ◄── RailEvent ──► (IPC) system_server
                                              ├─ CoolwalkRailStore (Settings.Global mirror)
                                              └─ DisplayProfileSettle → profile lock

io.github.nitsuya.aa.display (AADisplay process)
└─ AaDisplayProcessHook → CoolwalkDrawingSpecWiden  (DrawingSpec / presentation widening)
```

Typical cold-connect sequence:

1. `:projection` receives `LayoutInfo` and records full HU and content slot;
2. `:car` creates the `GhFacetBar` VD (rail×H); the policy changes it to 1×H;
3. `:projection` clamps the surface width to 1 and collapses the facet view;
4. `content_bounds` expands to full HU, `blX → 0`, `trX → full`;
5. system_server's `DisplayProfileSettle` locks the profile at full HU;
6. the AADisplay process widens the DrawingSpec to full HU.

On a soft reconnect the gearhead process may still be alive:
`AaCoolwalkProjectionHook` detects projection-config republication → `ReconnectStarted`. Whether or
not it resets, the code must rerun `reclaimAllWindowGutters`, `scheduleEnsureFacetBar`, and
`starveSurvivingFacetBarVds`.

## 5. The reclaim paths

| Path | Entry point | What it does |
|---|---|---|
| View | `CoolwalkFacetChrome` | Collapses the facet column and reclaims gutters on inflate / addView / ensure |
| Compositor VD | `AaCoolwalkCompositorHook` + `CoolwalkCompositorPolicy` | FacetBar / thin VD → 1×H; expands content VD when the gap looks like a single rail |
| Surface | `CoolwalkFacetBarSurfaceHook` | `:projection` `onWindowSurfaceAvailable` width → 1 |
| Projection config | `AaCoolwalkProjectionHook` | `content_bounds` / `content_insets` / `pillar_width` → 0 |
| Window geometry | `CoolwalkProjectionBoundsHook` | `{blX,trX}` → full-bleed window geometry |
| Layout / Dimen | `AaCoolwalkLayoutHook` | `:projection` forces vertical rail; `:car` rail dimen → 0 |
| Profile | `DisplayProfileSettle` + `CoreManagerService` | Settles at full HU; retries 450 ms after a soft reconnect |
| Presentation | `CoolwalkDrawingSpecWiden` | DrawingSpec content slot → full HU |

> “Six paths” is the customary name; Profile and Presentation are also part of the chain. Any broken
> link can leave a black bar or a black screen.

## 6. State machine

| Phase | Meaning |
|---|---|
| `Bootstrapping` | Cold connect, no LayoutInfo yet |
| `RailPresent` | A live rail width has been observed (VD / dimen) |
| `Reclaiming` | Collapse / starve / content_bounds expansion in progress |
| `FullBleed` | content_bounds stable at full width (threshold 3) |
| `ReconnectSettling` | Soft reconnect; previous car's HU / contentSlot cleared |

`RailWidthObserved` does not downgrade `FullBleed` / `Reclaiming`; it only updates `touchRail`.
A real soft reconnect goes only through `ReconnectStarted`.

Typical `RailEvent` sources:

| RailEvent | Source |
|---|---|
| `LayoutInfo` | After `AaCoolwalkLayoutHook` constructs it |
| `RailWidthObserved` | VD scan, dimen, thin VD |
| `FullHuObserved` | `rememberFullHuSize` |
| `FacetDisplayId` | FacetBar create / DisplayManager scan |
| `ContentBoundsExpanded` | `applyExpandedContentBounds` |
| `FacetBarVdCreate` | `CoolwalkCompositorPolicy` |
| `ReconnectStarted` | projection config gap / `maybeBeginReconnectIfNeeded` |
| `GutterReclaim` | collapse, starve, surface-clamp, windowAttach |

## 7. Module map

| Class | Path | Responsibility |
|---|---|---|
| `CoolwalkRailCoordinator` | `xposed/hook/aa/coolwalk/` | Single state machine in gearhead; `onEvent` → `RailSnapshot` + `RailAction` |
| `CoolwalkRailTypes` | same | `RailPhase`, `RailSnapshot`, `RailEvent`, `RailAction` |
| `CoolwalkRailMath` | same | Pure geometry: content-slot predicate, inset, content_bounds expansion, HU merging |
| `CoolwalkCompositorPolicy` | same | VD: FacetBar→1×H, content VD expand, Dashboard→1×1 |
| `AaCoolwalkCompositorHook` | same | Hooks `createVirtualDisplay` / `VirtualDisplay.resize` |
| `CoolwalkFacetBarSurfaceHook` | same | Clamps the surface width on `:projection` |
| `CoolwalkProjectionBoundsHook` | same | Compositor `{blX,trX}` → full-bleed window geometry |
| `CoolwalkFacetChrome` | same | inflate / windowAttach / ensure: collapse facet, reclaim gutters |
| `AaCoolwalkProjectionHook` | same | content_bounds rewrite; soft-reconnect reclaim orchestration |
| `AaCoolwalkLayoutHook` | same | LayoutInfo vertical rail; `:car` rail dimen → 0 |
| `CoolwalkDrawingSpecWiden` | same | DrawingSpec content slot → full HU |
| `CoolwalkHookEnv` | same | Shared state, resource ids, ensure timers |
| `CoolwalkRailStore` | `util/` | Settings.Global + `serverSnapshot` |
| `DisplayProfileSettle` | `util/` | Single settle in system_server (geometry delegated to `CoolwalkRailMath`) |
| `CoreManagerService` | `xposed/` | `resolveDisplayProfile`, `reportCoolwalkRailSnapshot`, 450 ms retry |

## 8. Cross-process IPC

| Method | Direction | Fields |
|---|---|---|
| `reportCoolwalkRailSnapshot(phase, touchRail, fullHu, facetId)` | gearhead → SS | 4×int |
| `getCoolwalkRailSnapshot()` | any → SS | `int[4]` |
| `getCoolwalkReconnectEpochMs()` | any → SS | soft-reconnect epoch |
| `notifyCoolwalkFullBleed()` | SS → AADisplay | broadcast |

`contentSlotWidthPx` is a **gearhead-process-local** `RailSnapshot` field and is not sent over IPC;
`:car` computes the inset locally.

Settings.Global keys (do not rename):

| Key | Meaning |
|---|---|
| `aadisplay_cw_rail_phase` | `RailPhase.code` |
| `aadisplay_cw_rail_touch_w` | `touchRailWidthPx` |
| `aadisplay_cw_rail_full_w` | `fullHuWidthPx` |
| `aadisplay_cw_rail_facet_id` | FacetBar displayId |
| `aadisplay_cw_session_full_w` / `_touch_w` | Cold-connect full-bleed session cache |
| `aadisplay_cw_reconnect_uptime_ms` | Soft-reconnect epoch |

Truth merge order: `CoolwalkRailStore.serverSnapshot` → Settings.Global → IPC snapshot. When the
peer is `ReconnectSettling`, the local state resets to match; different HU geometries are never
merged.

## 9. Head-unit touch (not enabled in this fork)

This fork deliberately does not take over head-unit touch. `AaUiHook.hookCoolwalk` does **not**
install `AaCoolwalkHuTouchHook` in `:car`; control stays in the phone floating panel. Therefore:

- `touchRailWidthPx` is only a geometry observation, not a HU touch hit test;
- there is no `compositorLeftInsetPx` coordinate conversion;
- the Split-Lite reference branch's `CarActivityManagerService` touch steal, peel routing and
  `SplitLockedPeelController` do not run in this repository.

If head-unit touch is ever introduced, evaluate it as a separate feature and do not mix it into
left-rail reclaim changes.

## 10. Key pitfalls

| Pitfall | Conclusion |
|---|---|
| Stopping the poll on tag | GhostActivity may never inflate the facet; scan every window root on ensure/attach/collapse/starve |
| Resizing the presentation VD in gearhead | Causes a black screen; only change `CoolwalkDrawingSpecWiden`, not the same-named VD in gearhead |
| FacetBar at 1 px but content_bounds still HU−rail | `:car` must zero rail dimen + starve VD; `:projection` must expand content_bounds + blX |
| Using touchRail for profile | Causes a right gutter; profile only looks at the live FacetBar VD strip width |
| Settling to full before reclaim is proven | A split VD expanded to full while presentation is still the content slot → letterbox/black screen |
| Cross-car HU contamination | `ReconnectStarted` + `isSameHuGeometry` refuse to merge |
| Double-rail gap (720+80+80) | `isPlausibleRailGap`'s 15% / 160 px upper bound |
| Mistaking a thin primary screen for FacetBar | Never use `DEFAULT_DISPLAY`; prefer the named FacetBar + CarDisplayId whitelist |
| 5% rail lower bound on a 1920 HU | A real 92 px rail is rejected and the whole chain breaks; use the 32..160 absolute band |
| Losing the content slot after layoutWidthPx rises | Keep using `contentSlotWidthPx` for the inset until FullBleed clears it |

## 11. Logs and regression

| Tag | Fields of interest |
|---|---|
| `AAD_CoolwalkRail` | `phase=`, `full=`, `touchRail=`, `event=` |
| `AADisplay_CoreManagerService` | `displayProfile locked/relocked(settle\|rail-settle)`, `CoolwalkRail snapshot` |
| `AADisplay_AaUiHook` | `starve FacetBar`, `content_bounds expanded`, `expand projection bounds blX`, `collapse facet rail` |
| `AAD_AaDisplayVD` | `DrawingSpec ctor widen` / `instance widen` |

> Logs such as `HU rail → touchAaDisplay` belong to the Split-Lite touch-steal reference and are not
> produced by this fork.

```bash
adb logcat -s AAD_CoolwalkRail AADisplay_CoreManagerService AADisplay_AaUiHook AAD_AaDisplayVD
```

Resolution regression checklist:

1. After `GhFacetBar` becomes 1×H, profile = full HU; no left black bar / right gutter.
2. Native head-unit touch (not taken over by the module) still works; if touch steal is ever
   enabled, verify the peel strip again.
3. Cold-connect once at 800×480, 1280×720 and 1920×1080; a soft reconnect must not inherit the
   previous car's geometry.
4. Logs show `DrawingSpec … → fullHu`, not stuck at the content slot.

## 12. Change constraints

- **Do not change** the Settings keys or the 4×int wire format of
  `reportCoolwalkRailSnapshot`; `contentSlot` is intentionally local.
- **Do not** resize the `AaDisplayActivity` VD in gearhead.
- This fork does not install `AaCoolwalkHuTouchHook`; do not introduce head-unit touch steal just to
  fix a black bar.
- Profile changes only in `DisplayProfileSettle` + `CoreManagerService.resolveDisplayProfile`.
- **New geometry rules go only into `CoolwalkRailMath`**; `DisplayProfileSettle` delegates and does
  not duplicate `railPxRange`.
- New FacetBar hooks report through `CoolwalkRailCoordinator.onEvent`.
- For a resolution bug, first check whether **fullHu / contentSlot / touchRail / inset** are all
  present; only then add resolution branches.
