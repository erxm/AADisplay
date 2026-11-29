# vendored AARE `aap` module

Source from [prototux/AARE](https://github.com/prototux/AARE) (GPL-3.0-or-later).
Pinned to upstream tag `v1.6.0`.

Synced from [lagXkjy/AADisplay](https://github.com/lagXkjy/AADisplay)
`AADisplay-Split-Lite-Carplay` @ `3f96511` (`vendor/aare-aap`), which carries the
field overlays listed below on top of v1.6.0.
Protobuf definitions credit aasdk (see `NOTICE.md`).

AADisplay uses this library as the phone-side Android Auto Projection (AAP) protocol
stack so VirtualDisplay can reach the car **without** hooking `gearhead`.

Build note: this repo compiles the protobuf classes as a separate `:aare-proto`
module (`vendor/aare-aap/proto`) so the generated Java classes exist before Kotlin
compilation. Upstream/lag keep them in a single Gradle module.

Local overlays (kept across syncs):
- `AapSession`: USB stale-tail drain (`drainStale` / `versionTimeoutDefer` /
  `scheduleVersionCheck` / `reachedHandshake`), audio write-queue stall log +
  `oldestQueueWaitMs`, slow ping-ack diagnostic, Android CFS thread-priority boost.
- `FrameIo`: stale-tail discard side of the USB drain (logged through `AapLog`).
- `Cryptor`: TLS nonce diagnostics (replay / NONCE-GAP / desync classification).
- `MediaChannels`: `VideoChannel.onVideoFocusMode` +
  `PROJECTED_NO_INPUT_FOCUS` → re-request full `PROJECTED`.
- `MediaChannels`: `MediaSinkChannel.canSend()` time gate — a full ack window
  un-acked for `ackStallMs` promotes to ackless.
- `MediaChannels`: `sendData` / `AudioChannel.sendPcm` carry the session's
  `onDropped` hook (write-queue drop-to-live un-acks the window on the way out).
- `AapSession` `ServiceChannel.sessionAttached`: safe `AudioChannel.config` read
  before the session attaches the channel returned by service discovery.
