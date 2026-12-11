# Changelog

[中文](CHANGELOG.md) | [English](CHANGELOG.en.md)

This file records **version-level changes**. Per-version release notes live in
[docs/releases](docs/releases); internal development history, unreleased builds and debugging details
live in [DEVELOPMENT_LOG](docs/DEVELOPMENT_LOG.md).

Version format: `0.24#18.1-e8` / `3036`, corresponding to `versionName` / `versionCode`.
`#18.1` is the targeted Android Auto major version; `e8` is the module iteration.

---

## 0.24#18.1-e8 — 2026-12-08 / 3036

Full notes: [docs/releases/v0.24-18.1-e8.md](docs/releases/v0.24-18.1-e8.md).

Status: **current release**. The debug build is installed; full on-device verification of the
Chinese/English switch and the AAP first-frame diagnostics is still pending.

### Added

- **Chinese / English UI**: new `values-en` strings and option arrays. Settings → General → Language
  follows the system by default (falls back to Chinese when the system is neither Chinese nor
  English), or can be set manually. Language affects only the app UI, not hooks, logs, or the AAP/AA
  protocols.
- **AAP video first-frame observability**: video focus, codec, encoder start, first frame, key frame
  and display readiness are written to the on-device route audit. First frame and focus are checked
  at 10 s and 30 s. Diagnostics only; reconnect, rebuild and encoding logic are unchanged.

### Added (merged after the e8 release, without a version bump)

- **AAP first-connection Wi-Fi enable**: when a known head unit connects over Bluetooth and phone
  Wi-Fi is off, turn Wi-Fi on once via root. If the user turns Wi-Fi off manually during that trip,
  it is not enabled automatically again for the rest of the connection. A disconnect longer than
  60 seconds starts a new trip.

### Fixes (merged after the e8 release, without a version bump)

- **AAP reconnect ignored a new ACL**: while an old RFCOMM attempt was still in flight, new ACL/WSEM
  events were ignored, so a session could take minutes to establish. New events now abort the old
  attempt and queue; when it finishes, the new device is used immediately.
- **Clipped route tab labels**: Chinese now uses “原版 AA” / “AAP 直连”; English uses
  “Legacy AA” / “AAP direct”.
- **Default language**: changed from fixed Chinese to follow-system, with Chinese fallback when the
  system is neither Chinese nor English.

### Verification

- Debug build passes; `values` / `values-en` string and array names match exactly.
- e8 is installed on the device; English long-text wrapping and AAP first-frame diagnostics still
  need full on-device verification.

---

## 0.24#18.1-e7 — 2026-12-04 / 3035

Full notes: [docs/releases/v0.24-18.1-e7.md](docs/releases/v0.24-18.1-e7.md).

### Highlights

- **AAP video**: configurable phone-side canvas size; video resolution follows the head unit;
  automatic margins when safe-area insets are present.
- **AAP connection**: starts at the same moment as Android Auto, reducing dialogs; wireless
  connection is closer to AA behavior.
- **Connection stability**: retries slow down and pause when the car is absent; Wi-Fi approval is
  revoked when AAP stops or the route switches back; fixed an occasional early-boot case where AA
  connection was allowed through.
- **AAP audio**: can be toggled and adjusted; when off, no audio focus is requested from the car.
- **Interaction**: touch and floating-panel dragging are more stable.

### Notes

- Keep phone Wi-Fi enabled.
- If “Connect to this device?” still appears on first connection or reconnect, observe it once.
- Changes involving system connections require a phone reboot.

---

## 0.24#18.1-e6 — 2026-11-29 / 3034

Full notes: [docs/releases/v0.24-18.1-e6.md](docs/releases/v0.24-18.1-e6.md).

- **AAP MEDIA audio**: system_server captures the phone playback mix with `REMOTE_SUBMIX`; the app
  pulls it over AIDL and sends 20 ms PCM packets to the head unit. GUIDANCE, microphone and
  phone-speaker muting are not included.
- Route audit logging is off by default; enable it under Diagnostic log when debugging. Hot Binder
  paths no longer log every method name.
- AAP audio logs are debug-only; release builds stay quiet.
- README and code comments now describe the current Root-backend system_server AAP virtual-display
  path instead of “Route B”.

**Known limitation**: AAP audio supports only the head-unit MEDIA sink; real-car wireless AAP still
needs retesting.

---

## 0.24#18.1-e5 — 2026-11-29 / 3033

Full notes: [docs/releases/v0.24-18.1-e5.md](docs/releases/v0.24-18.1-e5.md).

The first formal release combining route arbitration with AAP direct projection.

### Added

- **Route arbitration**: WSEM wireless setup veto, real-time RouteGate, and tear-down-before-start
  when switching routes.
- **AAP Bluetooth auto-start**: listens for ACL / SDP UUID / HFP / A2DP / Bluetooth state; no need to
  open the app after a reboot.
- **AAP wireless hardening**: system_server proactively brings up HFP to raise the ACL; root
  auto-approves the head-unit Wi-Fi request, skipping the first “Connect to this device?” dialog.
- **Locked / Doze projection**: the AAP virtual display is now created by the Root-backend
  system_server, preserving
  `ALWAYS_UNLOCKED` / `TRUSTED` / `OWN_DISPLAY_GROUP`.
- AAP root keeper, on-device audit, reconnect, manual connection and in-flight cancellation.
- Shared display creation/teardown shell, VirtualDisplayDpi and direct head-unit app launch for both
  routes.
- AA 18.1: removed the mandatory-app checks for Google apps / Maps / TTS (FRX status forced READY).
- AARE AAP stack upgraded to `v1.6.0`, with complete protobuf definitions.

### Fixed / changed

- Config file 0644; shell commands/output and remote config values redacted; keeper PID file 0600.
- Request only permissions actually defined by the system; no more empty `ACCESS_LOCAL_NETWORK`
  permission page.
- `DisplayWindow` calls `onResume` explicitly after creation; bottom bar sits at the bottom.
- Main UI rebuilt with Miuix home + bottom navigation; route card shows the effective state.
- Settings regrouped: Waze / Google Maps toggles moved to Projection options; AAP certificate and
  root keeper merged into the AAP route category.

**Known limitations**: AAP audio not yet implemented; real-car wireless AAP still needs retesting.

---

## 0.24#18.1-e4 — 2026-11-26 / 3018

Full notes: [docs/releases/v0.24-18.1-e4.md](docs/releases/v0.24-18.1-e4.md).
Baseline: `89d03f2` (tag `v0.24#17.8-e3`).

### Added

- **AAP direct route**: implements an AAP client without gearhead. Supports USB accessory, wireless
  (Bluetooth RFCOMM → WPP → head-unit hotspot → TCP) and TCP/localabstract debugging in debug builds.
- **Display takeover**: in the AAP route the app creates the virtual display; system_server takes
  over task hosting, input injection, mirroring and the phone floating panel through
  `ICoreManager.onExternalDisplayAttached`.
- New config keys `AapRoute` (default `legacy`), `AapEnabled`, `AapTcpPort`.
- [NOTICE-AAP.md](NOTICE-AAP.md): AARE / aasdk / lagXkjy sources, commits and modifications, plus
  the optional certificate data source (downloaded at runtime only, not bundled).

### Fixed / changed

- **Android Auto 18.1**: the new `LayoutInfo` constructor argument broke all hooks; the matcher is
  now shape-independent.
- Uncaught coroutine exceptions could kill system_server; display create/destroy now has timeouts,
  watchdogs and client-death cleanup.
- A stale 60 s teardown timer from an old session could tear down a newer session.
- The floating ball could be inflated at the head-unit 170 dpi and shrink to 59 px; it now uses the
  default-display density.
- Reconnect could rebind the TCP/localabstract listener and hit `EADDRINUSE`; now a persistent accept
  loop.
- Teardown could force-stop gearhead; gearhead is now protected.
- `IVirtualDisplayCreatedListener.onAvailableDisplay` is now `oneway`.
- Back from the main screen did not return to the launcher: `MainActivity` is now `singleTask`, and
  notification intents add `NEW_TASK | CLEAR_TOP | SINGLE_TOP`.

### General

- Certificates are extracted offline from the installed AA APK and tagged by gearhead `versionCode`;
  the next AAP session re-extracts after an AA upgrade, and keeps the old certificate on failure.
- AAP foreground service type is `connectedDevice`, falling back to `dataSync` when Bluetooth/USB
  permission is missing.
- AAP video settings moved into Projection display: codec and maximum resolution; falls back to
  H.264 when the car does not advertise it or the phone lacks the encoder.
- Virtual-display DPI now applies to both routes; Android Auto DPI remains Legacy-only.
- Added the AAP certificate UI: status, re-extract, APK/PEM import, online download, keystore
  management.
- On this ROM, `ListPreference` / `AlertDialog` taps were unreliable: codec / resolution / keyboard
  position moved to standalone option pages; the certificate page uses inline controls with
  confirmation.

---

## Historical versions

Full notes for older versions live in `docs/releases/`; the table below keeps one-line summaries.

| Version | versionCode | Summary | Release notes |
|---|---:|---|---|
| `0.24#17.2-e2` | 3016 | Migrated to modern libxposed API; Compose constraint guard; portrait full-screen fix | [v0.24-17.2-e2](docs/releases/v0.24-17.2-e2.md) |
| `0.24#17.2-e1` / `0.24` | 3012 | Coolwalk full-screen chain; phone floating task panel; eye-care/Gboard fixes | [v0.24.0](docs/releases/v0.24.0.md) |
| `0.23#17.2-r5` | 3011 | Create the display directly with the AA `TextureView` surface; fixes 17.2 blank screen | [v0.23.6](docs/releases/v0.23.6.md) |
| `0.23#16.8-r1` | 3006 | Independent Maps / Waze toggles; hook compatibility hardening | [v0.23.4](docs/releases/v0.23.4.md) |
| `0.23.3` | — | Smart sidebar control flow; local IME policy | [v0.23.3](docs/releases/v0.23.3.md) |
| `0.23.2` | — | Release-signing fallback; no forced return to launcher on disconnect | [v0.23.2](docs/releases/v0.23.2.md) |
| `0.23.1` | — | Sidebar Back, PiP cleanup, API compatibility fixes | [v0.23.1](docs/releases/v0.23.1.md) |
| `0.23.0` | — | TaskView size lock; Android Auto 16.6 compatibility | [v0.23.0](docs/releases/v0.23.0.md) |

---

## Current verification status

| Item | Status |
|---|---|
| Root / LSPosed backend | Running on device |
| Legacy AA + DHU | Verified on device |
| AAP + DHU (USB/TCP) | Verified on device |
| AAP real-car wireless | Not covered by bench; requires real car |
| Chinese/English switch | Code and resources complete; on-device walkthrough pending |
| AAP first-frame diagnostics | Code complete; on-device walkthrough pending |
| AA 18.3 | Static comparison only; device not upgraded |

See [docs/DEVELOPMENT_LOG.md](docs/DEVELOPMENT_LOG.md) for internal development history.
