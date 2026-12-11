# AAP route: third-party code sources and licenses

[中文](../../NOTICE-AAP.md) | [English](NOTICE-AAP.md)

This file explains which third-party code the AADisplay **AAP direct route** uses, the version/commit
of each source, what was changed, and which content is downloaded at runtime rather than shipped in
the repository.

In one sentence: the overall AAP approach and wireless connection implementation mainly come from
[lagXkjy/AADisplay](https://github.com/lagXkjy/AADisplay); the protocol stack is based on
[prototux/AARE](https://github.com/prototux/AARE); the protobuf definitions come from
[opencardev/aasdk](https://github.com/opencardev/aasdk). All three are GPL-3.0-family licenses.
The repository as a whole is distributed under the root [LICENSE](../../LICENSE) (GPL-3.0).

> **Applicability note**: in most cases the [lagXkjy branch](https://github.com/lagXkjy/AADisplay)
> is more complete and more broadly applicable (audio, HUD, wireless auto-discovery, etc.). This
> fork targets the case of “keep the Legacy Android Auto route unchanged and add AAP with minimal
> changes”. If you do not need coexistence with the Legacy route, prefer the lagXkjy branch.

## 1. lagXkjy/AADisplay

| Item | Content |
|---|---|
| Repository | https://github.com/lagXkjy/AADisplay |
| Commit | `1886f69e262a6cb0281231f3b5529fa8ceadad42` |
| License | GPL-3.0 |
| Local path | `aa-display/src/main/java/io/github/nitsuya/aa/display/aap/wireless/` |
| Relation | Its wireless WPP/RFCOMM flow is based on AARE's `wireless/*` |

**Designs referenced**:

- A separate AAP direct projection route alongside the existing gearhead route;
- The phone acts as an AAP client, performs the WPP handshake over Bluetooth RFCOMM, joins the
  head-unit hotspot, and establishes a TCP session;
- The organization of USB accessory, wireless and local debug transports;
- Listening for Bluetooth ACL changes to discover and connect the head unit automatically.

**Ported files** (source headers are retained; all GPL-3.0):

| File | Changes in this fork |
|---|---|
| `WirelessConnector.kt` | Removed `preferCellularOverUnvalidatedWifi()` / `armCarAccessoryWifi()`, which depend on system_server private extensions; kept the app-side RFCOMM → WPP → Wi-Fi → TCP flow |
| `HeadUnitNetwork.kt` | Removed the Android 8/9 `joinLegacy` path unused by minSdk 31; kept joining the head-unit hotspot with `WifiNetworkSpecifier` |
| `WirelessAutoStarter.kt` | Used as-is (Bluetooth ACL / SDP head-unit discovery) |

> This implementation treats the phone as a regular Wi-Fi client joining the head-unit hotspot; it
> does not use Wi-Fi Direct/P2P.

## 2. Protocol stack: `vendor/aare-aap`

| Item | Content |
|---|---|
| Project | AARE (Android Auto Reverse Engineering) |
| Repository | https://github.com/prototux/AARE |
| Module | `aap` (phone-side AAP protocol stack) |
| Version | Upstream tag `v1.6.0`; synced from lagXkjy/AADisplay `AADisplay-Split-Lite-Carplay` @ `3f96511`, vendored at `vendor/aare-aap` |
| License | GPL-3.0-or-later (`vendor/aare-aap/LICENSE`) |
| Notes | `vendor/aare-aap/NOTICE.md`, `vendor/aare-aap/README.md` |

Covers TLS and framing (`AapSession`, `FrameIo`, `Cryptor`), channel negotiation (`channels/*`),
video and input channels, wireless WPP (`wireless/WirelessBootstrap`, `wireless/Wpp`), and protobuf
definitions.

### Protobuf definitions (`aap_protobuf`)

| Item | Content |
|---|---|
| Project | aasdk |
| Repository | https://github.com/opencardev/aasdk |
| Path | `protobuf/` |
| Copyright | Copyright (C) 2018 f1x.studio (Michal Szwaj) and the OpenCarDev community |
| License | GPL-3.0-or-later |
| Notes | See `vendor/aare-aap/NOTICE.md` |

Build integration: the root `settings.gradle.kts` includes `:aare-aap` / `:aare-proto`;
`aa-display/build.gradle.kts` depends on `project(":aare-aap")` and excludes `**/*.proto` sources
from packaging (compiled output only).

## 3. Reference implementations from the same project (not copied line by line)

The AAP display creation/takeover flow (`ICoreManager.onCreateAapDisplay` /
`onExternalDisplayAttached`, `CoreManagerService.launchDisplayAttach()`,
`AaVirtualDisplayAdapter.mExternalOwned`) references ideas from other branches of this project and
was incrementally rewritten for the current code structure:

- The behavior of the original `onCreateDisplay` / `onDestroyDisplay` is unchanged;
- No `setPhoneWindowEnabled`, app-side window ownership or HUD overlay logic that would change the
  Legacy route was introduced;
- The phone floating panel reuses the existing `DisplayWindow`.

### AAP media audio

`SystemAudioCapture.kt`, `PcmRing.kt`, `AudioTapFormats.kt` under
`aa-display/src/main/java/io/github/nitsuya/aa/display/xposed/audio/`, plus
`aa-display/src/main/java/io/github/nitsuya/aa/display/media/pcm/AudioPullRing.kt` and
`aa-display/src/main/java/io/github/nitsuya/aa/display/aap/AapAudioEgress.kt` reference
lagXkjy/AADisplay's AAP / CarPlay audio output (system_server capture ring + app-side drop-to-live
ring + 20 ms PCM packets), trimmed to this module's MEDIA-only scope. GUIDANCE, microphone and
phone-speaker muting are not included.

## 4. Certificate data downloaded at runtime (not code)

| Item | Content |
|---|---|
| Repository | https://github.com/iscle/android-auto-certificates |
| Purpose | Optional “AAP certificate management → download from online repository” feature |
| How it is used | **Not bundled**; only when the user taps the button, `certificate.pem`, `private-key.pem` and `metadata.json` under `latest` are fetched via jsDelivr / raw.githubusercontent |
| Validation | X.509 parsing, RSA CRT private key, certificate/key modulus match, issuer must be `Google Automotive Link` |

This is only a certificate **data** download entry (same source as AARE's “Download certificate”);
no code is copied. Copyright and distribution terms of the certificate material belong to the
repository authors and original sources. Offline, the module can use local AA extraction or local
import instead.

## 5. External code not used

This fork does not use hudcast or any other source with undeclared licensing. The iscle repository is
only the optional certificate data source above and contains no code. The sources and licenses of
existing dependencies such as `aauto.aar`, DexKit and libxposed are described in their respective
upstream repositories and were not changed here.
