# Development log (internal)

[中文](DEVELOPMENT_LOG.md) | [English](DEVELOPMENT_LOG.en.md)

> This is an **internal engineering log**, not release notes. It preserves the main content of the
> former `CHANGELOG-2026-11-15.md`, `CHANGELOG-dev.md` and `CHANGES_e7_to_e8.md` so the reasoning
> behind changes can be traced. For version-level facts, see [CHANGELOG](../CHANGELOG.en.md) and
> [docs/releases](releases); internal build numbers here may have no corresponding tag or GitHub
> Release.

## 2026-11-15 — Stability review and the head-unit server entry

Background: a full-branch source review of `AADisplay-erxm1` (about +583/−217), followed by a DHU
regression, and an in-app start/stop entry for the head-unit server (port 5277).

### P0: system_server stability

- **Coroutine exception safety**: `CoreManagerService` used `GlobalScope.launch`; an uncaught
  exception in the display create/destroy chain escaped to the thread default handler and killed
  system_server. Replaced with `safeMainScope` / `safeIoScope` carrying a
  `CoroutineExceptionHandler`.
- **Create/destroy lifecycle**: `@Volatile` state fields; duplicate create requests queued; 20 s
  create timeout; single-shot destroy with per-step `runCatching`; a
  `DelayDestroyTime + 30 s` destroy watchdog.
- **Client-process death cleanup**: a `DeathRecipient` on the
  `IVirtualDisplayCreatedListener` binder tears the display down immediately after the app process
  dies; measured at 63 ms.
- **ServiceProxy**: unwrap `InvocationTargetException`; clear the binder cache on
  `DeadObjectException` / `RemoteException`; return safe defaults by return type; stop logging every
  `touch` call on the hot path.
- **Config reads**: `HookPreferences` sets `resolved=true` only on success and retries after a 2 s
  backoff.
- **System-process hooks**: `AndroidHook` maps use `ConcurrentHashMap`; `bindApplication` picks
  `Configuration` by type; AMS / `systemReady` hooks wrapped in `runCatching`.

### P1: floating window and UI

- `DisplayWindow` uses a primary-display `WindowContext` for size/dp conversion; edge snapping,
  dragging and touch use `WindowManager.currentWindowMetrics`.
- `removeView()` is asynchronous; teardown uses `removeViewImmediate()`. A global
  `mAllDisplayWindows` registry detaches every window. `mWindowsDetached` and `mDestroyed` are
  separate, so a reconnect can cancel a pending delayed destroy.
- Drag deltas accumulate as floats; `ACTION_CANCEL` is handled; the window moves only after a
  threshold.
- First mirror centering waits for two stable frames (up to 30 frames).
- `HardwareBuffer` / `SurfaceControl` are released; window size read failures fall back to dp.
- Null/bounds protection in list/view/Fragment code; `AaUiHook` `findViewById` calls use `?.let`.
- DexKit upgraded to 2.3.0; removed the obsolete `searchPackages = listOf("")`; Coolwalk hooks
  hardened for nullability and lifecycle.

### Security

- `ShellManagerService.onBind` allows only `SYSTEM_UID` or the module's own uid.
- The root-shell settings switch runs on `runIO`, rolling back the UI on failure.
- Root checks on the main screen are asynchronous; launcher queries use a shell cache to avoid
  blocking the main thread.
- `Properties.load`, `RemoteConfigMirror` install state and `EyeCareSuspender` cross-boot detection
  were hardened.

### Head-unit server entry

Android Auto's head-unit server is `DeveloperHeadUnitNetworkService` (`exported=false`, runs in
`:projection`, listens on 5277). The module added:

- `HeadUnitServerBridge.kt`: registers a dynamic receiver in every gearhead process, starts/stops the
  service on an ordered broadcast, and calls `abortBroadcast()` so only one process handles it.
- `HeadUnitServerController.kt`: app-side ordered broadcast; root fallback after 2.5 s without a
  callback.
- UI: a “Head-unit server” category in Advanced settings.
- The root fallback must use `am start-foreground-service`; plain `am startservice` is rejected even
  for root with `Background start not allowed`.

### Verification summary

| Item | Result |
|---|---|
| 16 KB alignment | `zipalign -c -P 16` passes; `libdexkit.so` has `p_align=16384` |
| Coroutine exceptions | 0 uncaught exceptions in this logcat run |
| Display creation | `displayProfile locked: 800*480,170`; VD 800×480 @170 |
| Normal exit | VD released after the 60 s countdown; module windows at 0 |
| Process kill | VD released in 63 ms; app can create a new display after relaunch |
| Mirror centering | y=764 (previously 1165) |
| Head-unit server | Listens on 5277 via hook / reboot autostart / root fallback |
| Crashes | Empty crash buffer, no ANR |

### Known leftovers

- `IShellManager.createVirtualDisplayBefore` remains synchronous because the before-create script
  must finish first.
- `AaVirtualDisplayAdapter.onDestroy` still runs `removeTask` / `forceStopPackageAsUser` on the
  system_server main thread; move to IO later.
- `CoreManagerService.touch()` uses `runBlocking(Dispatchers.IO)`; measure the feel before changing.
- A hot APK install requires a reboot before system_server / gearhead load the new code or resources.

## 2026-11-27 — Route arbitration and AAP hardening (e5–e19)

An internal iteration: e5 (3019) through e19 (3033) were not tagged or released separately; formal
releases start at e6 (3034). See [CHANGELOG](../CHANGELOG.en.md) for version-level changes.

### Route arbitration

- `AapRoute=aap` became a hard isolation: Android Auto's WPP/RFCOMM is rejected at gearhead's
  `WirelessSetupSharedService` → WSEM entry with `WIRELESS_SETUP_BLOCKED`, leaving the head-unit
  hotspot to AAP.
- The legacy display-create entry and Coolwalk AutoOpen read the route in real time; switching to
  AAP clears any legacy session through AIDL / signature broadcasts.
- `RouteGate` falls back to the last route read successfully in this process when the remote config
  is not ready; route-change broadcasts update the cache synchronously.
- The route is checked again after finding the head unit, before RFCOMM, and after USB accessory
  open.

### AAP auto-start and connection

- A manifest Bluetooth receiver listens for ACL / SDP UUID / HFP / A2DP / Bluetooth state and starts
  `AapEgressService` when `route=aap`, auto-connect is on and permissions are complete.
- Wireless handshake is mutually exclusive: an `AtomicBoolean` ensures only one RFCOMM/WPP/hotspot
  handshake at a time.
- While waiting for the car, connected head units are rescanned every 30 s; repeated failures slow
  down and then pause.
- Manual connections (main-screen Connect, USB accessory authorization callback) use
  `EXTRA_MANUAL` and are not blocked by the auto-connect switch.
- `WirelessConnector.abortInFlight()` cancels an in-flight RFCOMM / Wi-Fi join on stop or route
  switch.
- Android 16+ wireless permissions include `ACCESS_LOCAL_NETWORK`; without it, TCP after joining the
  head-unit hotspot can fail silently.

### Audit and keeper

- **On-device audit**: the app-side `route-audit.log` records Bluetooth receiver source, route, UUID,
  SDP, AAP service start result and every wireless step; gearhead hooks write a separate file.
- Route logging is off by default and can be viewed/refreshed/copied/cleared in the app. Hook audit
  broadcasts are throttled to one every 2 s to avoid `Unable to launch app ... for broadcast` when
  the app is dead.
- **Root keeper**: the app writes `/data/adb/aadisplay/aap-keeper.sh` and a boot script through root;
  the keeper checks `AapEgressService` every 30 s and starts it if missing. It writes only under
  `/data/adb` and never touches the system partition.
- Keeper fixes: match the exact argv via `ps -A -o PID,ARGS` and exclude the root shell; use PID-file
  ownership to decide whether an old keeper should exit; after killing the keeper, call stop once
  more so an in-flight `am` from the old keeper cannot restart the service.

### Security and permissions

- **Config file 0666 → 0644**: previously any app could traverse the directory and rewrite the
  config, whose `VoiceAssistShell` and `CreateVirtualDisplayBefore/After` values are executed by a
  root shell — a third-party root-command injection surface. The app now uses `MODE_PRIVATE` and
  relaxes the file to 0644 after writes.
- Shell command text, stdout/stderr and remote config values are no longer written to logcat; the
  keeper PID file is 0600.
- Only permissions actually defined by the system are requested; the empty
  `ACCESS_LOCAL_NETWORK` permission page is gone.
- Known, unchanged: `AaActivityService` remains exported (AA needs it); `RouteAuditReceiver` is
  exported and this ROM reports `sentFromUid=-1`, so third parties can inject audit lines (log only);
  the debug `AapUsbAttachActivity` can be triggered by third parties for local AAP TCP (closed in
  release).

### UI and stability

- On gesture-navigation ROMs the main-screen bottom bar sat too high: the inset fallback was reduced
  from 24 dp / 8 dp to 0 so icons and text sit at the bottom.
- DHU projection worked but the phone floating ball did not appear: `onResume()` was not called after
  display creation, and the first `onDisplayChanged` arrived before the window existed and was
  dropped. The window now calls `onResume` explicitly after creation.
- AAP keeps the foreground service alive when no car is present, preserving the process and dynamic
  Bluetooth receiver until an ACL arrives.

### Internal build map

| Internal build | versionCode | Key change |
|---|---:|---|
| e5 | 3019 | Route arbitration, AAP Bluetooth auto-start, effective-state route card |
| e6 | 3020 | On-device audit, dynamic Bluetooth receiver, pid/version record |
| e7 | 3021 | Diagnostic log switch and viewer |
| e8 | 3022 | Root keeper; keep the foreground service when no car is present |
| e9 | 3023 | Wireless mutex/retry, manual connect, RouteGate fallback, permissions |
| e10–e11 | 3024–3025 | Double keeper / keeper exiting at startup fixes |
| e12 | 3026 | Explicit `onResume` after display creation; floating ball restored |
| e13–e14 | 3027–3028 | Main-screen bottom bar at the bottom |
| e15–e16 | 3029–3030 | Config permission 0666 → 0644; log redaction |
| e17–e19 | 3031–3033 | chmod race and repeat writes; remote-config log redaction |

> e9–e19 were mainly static checks and build verification; real-car wireless AAP was not retested in
> that round.

## 2026-12-08 — e7 → e8

Version-level changes, verification status and follow-up fixes for e8 have been merged into
[CHANGELOG](../CHANGELOG.en.md) and the [release note](releases/v0.24-18.1-e8.md); they are not
repeated here. Key points:

- Chinese/English UI and the follow-system default;
- read-only AAP first-frame/focus diagnostics;
- post-e8 fixes: in-flight AAP connection abort and route tab labels.

## Maintenance conventions

- Version-level changes go into [CHANGELOG](../CHANGELOG.en.md); this file records only “why” and
  internal builds.
- Published release notes are not rewritten unless a factual error is found.
- Internal build numbers, device serials and personal paths do not belong in public docs.
