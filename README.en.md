# AADisplay

[中文](README.md) | [English](README.en.md)

[![Fork](https://img.shields.io/badge/Fork-Nitsuya%2FAADisplay-blue?logo=github)](https://github.com/Nitsuya/AADisplay)
![Xposed Module](https://img.shields.io/badge/Xposed-Module-blue)
![Android SDK min 31](https://img.shields.io/badge/Android%20SDK-%3E%3D%2031-brightgreen?logo=android)
![Android SDK target 36](https://img.shields.io/badge/Android%20SDK-target%2036-brightgreen?logo=android)

AADisplay projects a phone virtual display onto the head unit. The head unit shows the projected
content full-screen, while control stays in a floating panel on the phone. It supports two mutually
exclusive routes: the **Legacy Android Auto route** (hooks Android Auto / gearhead) and the
**AAP direct route** (implements the AAP protocol without Android Auto).

If you only need a quick recommendation:

| Your situation | Recommendation |
|---|---|
| Android Auto is installed and you want the original Coolwalk experience | Use the **Legacy route** |
| You do not want to depend on Android Auto, or need any app to fill the head unit | Use **AAP direct** |
| You only want to validate on a DHU bench first | Both routes work; the test flow is kept locally by the maintainer and is not published with the repo |

## What it does

- Projects a phone virtual display to the head unit. Resolution, DPI and content bounds follow the
  negotiated values; there is no hard-coded resolution table.
- Shows a MIUI-style floating control panel on the phone: draggable, proportionally resizable,
  long-press to reset, touches outside the card pass through.
- Includes a recent-task panel; tap an icon to switch the head-unit foreground task.
- Forces portrait apps to full screen instead of a centered letterboxed strip.
- Can hide the head unit's built-in UI controls, reclaim the left rail, and request a canvas that
  spans the full head-unit width.
- Legacy route supports Coolwalk: auto-open, media placeholder, left-rail reclaim and reconnect
  resolution settling.
- AAP route supports USB, wireless (Bluetooth + head-unit hotspot), and local TCP debugging in
  debug builds.
- AAP supports H.264 / H.265 / VP9 / AV1, a maximum-resolution limit, and a MEDIA audio sink.

## The two projection routes

The route card on the main screen switches routes and shows the **effective state**
(Legacy projecting / AAP connected / not connected), not just the configured value.

| Item | Legacy Android Auto | AAP direct |
|---|---|---|
| Dependency | Android Auto (gearhead) installed | No Android Auto dependency |
| Connection | AA's own wireless / USB flow | Bluetooth ACL → WPP → head-unit hotspot → TCP; or USB / local debug |
| Display creation | gearhead + system_server hooks | Root backend: system_server creates the virtual display; the app only provides the GL surface |
| Best for | Keeping Coolwalk and original head-unit UI behavior | Avoiding AA, or a more direct full-screen projection |

**The routes are exclusive.** With AAP selected, the module rejects Android Auto's WPP/RFCOMM at the
gearhead wireless setup entry, leaving the head-unit hotspot and Bluetooth channel to AAP. Switching
back to Legacy restores the original behavior. Switching while projecting asks for confirmation and
then tears down the old route before starting the new one.

This isolation relies on an Android Auto 18.1 DexKit anchor (`Starting manager of type: %s`). If a
future AA major update makes the log show `AaWirelessSetupVetoHook ... not found` / `hook failed`, the
anchor has broken and needs re-adaptation. USB accessory preemption in the Legacy route is not yet
hard-isolated.

## Requirements

- Android 12 or later (SDK 31+).
- Root + LSPosed (or a compatible Xposed framework).
- Legacy route: Android Auto (`com.google.android.projection.gearhead`) installed.
- AAP route: Android Auto is not required; head units that validate the certificate chain need a
  usable CarService certificate.

## Installation and first use

1. Download and install the APK from [Releases](https://github.com/erxm/AADisplay/releases).
2. Enable the module in LSPosed for these scopes (**do not select the module itself as a scope**):
   - Android Auto (Legacy route only)
   - System Framework
3. Reboot. The module hooks `system_server`, so **every module update requires a reboot**.
4. Open AADisplay and configure as needed:
   - Main screen → route (Legacy / AAP);
   - Auto-open, default launch app, delayed teardown;
   - Advanced → Projection display: virtual-display DPI (both routes), Android Auto DPI
     (Legacy only), AAP video codec, AAP maximum resolution;
   - Advanced → AAP certificate: view, re-extract, import, download, keystore management.
5. Connect AA for the Legacy route. For AAP, tap Connect on the main screen, or let a car Bluetooth
   ACL start it automatically. The first AAP wireless connection may show the system
   “Connect to this device?” dialog once.

## Feature details

### Legacy route

- Projects any app to the head unit and fills the actual head-unit resolution.
- Hides built-in head-unit UI controls, reclaims the left rail, and requests a canvas spanning the
  full head-unit width.
- Forces portrait apps to full screen; suppresses eye-care mode and fixes the Gboard floating
  keyboard during projection.
- Optionally disables Waze / Google Maps projection to the head unit.
- Auto-open, default launch app, delayed teardown.

### AAP direct

- The phone acts as an AAP client and supports USB accessory, wireless, and debug local TCP.
- Video defaults to H.264 Baseline with Level 3.1 preferred; auto / H.265 / VP9 / AV1 are
  selectable. If the head unit does not advertise the selected codec, or the phone has no matching
  encoder, it falls back to H.264.
- Maximum resolution can be limited to auto / 800x480 / 1280x720 / 1920x1080.
- Certificates are extracted offline from the installed Android Auto APK and tagged by gearhead
  `versionCode`. After an AA upgrade, the next AAP session re-extracts automatically; if extraction
  fails, the previous certificate is kept.
- MEDIA audio: system_server captures the phone playback mix with `REMOTE_SUBMIX` and sends
  48 kHz stereo PCM to the head unit. GUIDANCE, microphone and phone-speaker muting are not yet
  implemented.
- When the car Bluetooth ACL connects, AAP starts automatically if `route=aap`, auto-connect is on,
  and permissions are granted. No need to open the app after a reboot.
- On the first detection of the car with phone Wi-Fi off, the module turns Wi-Fi on once via root.
  If you turn Wi-Fi off manually during that car connection, it will not be turned on automatically
  again until the car has been disconnected for more than 60 seconds (a new trip).
- Root keeper: checks `AapEgressService` every 30 seconds and starts it with root if missing. It only
  writes under `/data/adb` and never touches the system partition.

### On-device diagnostics

Remote adb may be dropped by the head-unit Wi-Fi, and logcat rotates. Important steps are written
on-device and can be viewed in the app:

- Settings → Diagnostic log → **Record route log** (off by default; enable when debugging)
- Settings → Diagnostic log → **View log** (refresh / copy / clear)

Files:

- App: `/sdcard/Android/data/io.github.nitsuya.aa.display/files/route-audit.log`
- gearhead hooks:
  `/sdcard/Android/data/com.google.android.projection.gearhead/files/aadisplay-route-audit-<process>.log`

After leaving the car, connect USB and `adb pull` the file; remote adb does not need to stay online.

## Documentation

| Document | Content |
|---|---|
| [CHANGELOG](CHANGELOG.en.md) / [中文](CHANGELOG.md) | Version history and current state |
| [NOTICE-AAP](NOTICE-AAP.en.md) / [中文](NOTICE-AAP.md) | Third-party code sources and licenses for the AAP route |
| [ARCHITECTURE](docs/ARCHITECTURE.en.md) / [中文](docs/ARCHITECTURE.md) | Coolwalk left-rail reclaim and reconnect resolution |
| [DEVELOPMENT_LOG](docs/DEVELOPMENT_LOG.en.md) / [中文](docs/DEVELOPMENT_LOG.md) | Internal development log (not release notes) |
| [docs/releases](docs/releases) | Historical release notes |

> Historical release notes are kept in their original Chinese as point-in-time records and are not
> translated with the main docs. For current version status, see CHANGELOG.

## Test environment

Current version: `0.24#18.1-e8` (versionCode `3036`).

| Item | Version |
|---|---|
| System | HyperOS `3.0.307.6` (Android 16) |
| Android Auto | `18.1.664444-release` |
| Xposed framework | LSPosed 2.2.0 |
| Head unit | DHU (Desktop Head Unit, 800x480 / 170dpi) |

Some items require a real head unit and cannot be covered by the DHU bench: wireless ACL/WPP/hotspot,
HFP, actual audio output, and certificate-chain validation. The test flow and bench limitations are
kept locally by the maintainer and are not published with the repo. A bench result can only be
reported as “bench pass, real car not verified”.

This release targets Android Auto 18.1. Other AA versions, devices and real head units have not been
fully validated. See [CHANGELOG](CHANGELOG.en.md) for item-by-item verification and
[docs/releases](docs/releases) for per-version notes.

## Known system limitations

These two are caused by system mechanisms, not module defects:

- **Eye-care mode** is a global color matrix in SurfaceFlinger. It applies to the primary display and
  is broadcast by SF to every display; there is no per-display exclusion API, so the projected image
  necessarily turns yellow. The module temporarily disables eye-care during projection and restores
  the original value on disconnect. The cost is that the phone screen also loses eye-care while
  projecting.
- **Gboard floating keyboard**: Gboard derives its keyboard form from persisted settings, while the
  device form is inferred from the physical phone (which is still a phone during projection). The
  landscape virtual display therefore matches the “phone + landscape” case and opens a floating
  keyboard. The module only corrects the value Gboard reads; it does not write Gboard settings. The
  cost is that a landscape phone also cannot show the floating keyboard during projection.

The AAP route has additional limitations:

- It has only been tested on DHU (TCP / localabstract). Real-car USB / wireless is not fully
  validated. Wireless requires the standard AA flow (the phone joins the head-unit hotspot, not
  Wi-Fi Direct/P2P); the first connection may show Android's “Connect to this device?” dialog.
- Use the original `desktop-head-unit.exe` with `800x480 / 170dpi`. The patched `800x533` build makes
  the window 53 px taller than the video and shows a green strip at the bottom; that is a DHU
  rendering issue, not the projection image.
- On some ROMs, `ListPreference` / `AlertDialog` list items and dialog buttons do not receive taps.
  This release moves codec / resolution / keyboard-position selection to standalone option pages and
  makes the certificate page use inline controls.
- After a hot APK install, system_server / gearhead still run the old code or resources. Hook changes
  require a phone reboot; reopening the app is not enough.

## Build

```bash
./gradlew :aa-display:assembleDebug
./gradlew :aa-display:assembleRelease
```

## Third-party code and license

The AAP route references [lagXkjy/AADisplay](https://github.com/lagXkjy/AADisplay),
[prototux/AARE](https://github.com/prototux/AARE), and
[opencardev/aasdk](https://github.com/opencardev/aasdk).
See [NOTICE-AAP](NOTICE-AAP.md) for the complete sources, versions, commits and license statements.

The repository as a whole is distributed under the root [LICENSE](LICENSE) (GPL-3.0).

## Acknowledgements

- Upstream: [Nitsuya/AADisplay](https://github.com/Nitsuya/AADisplay) →
  [Stashboy/AADisplay](https://github.com/Stashboy/AADisplay) → this repository.
- The Coolwalk facetbar / media placeholder chain comes from
  [lagXkjy/AADisplay](https://github.com/lagXkjy/AADisplay/tree/AADisplay-Split-Lite), branch
  `AADisplay-Split-Lite`, author **qiang**, imported by path-scoped cherry-picks that preserve the
  original author, commit time and SHA. See [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md).
  Head-unit-side touch takeover is intentionally not imported: this fork controls projection from
  the phone floating panel.
