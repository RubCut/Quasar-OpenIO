# Microphone controller integration

Create one `RootMicrophoneBridge.create(applicationContext)` in the service. Call
`setEnabled(enabled, ownsDisplay, NativeInput.microphoneMuted())` for changes and
`apply(ownsDisplay, hardwareMuted)` after acquiring OpenIO, on switch events, and
in maintenance. Calls belong on the service worker. `setEnabled` returns false on
an apply error but preserves the requested checkbox in `quasar_settings`.

Call `release()` before returning display ownership to stock and on destruction.
A false return means route cleanup did not finish; do not report successful
handoff. Release preserves both the setting and a currently pressed hardware
mute. System mute ownership is journaled separately so a service restart can
remove its own mute after the physical switch is released. A pre-existing system
mute is preserved. Android 9 exposes a shared mute boolean, so another app setting
the same true value during our ownership cannot be distinguished.

Expose `status().enabled`, `active`, `hardwareMuted`, `systemMuted`, `muted`,
`state`, and `error`. `enabled` is a request; `active` requires backend READY.
Unknown switch state closes the route and mutes Android. Playback Visualizer is
independent. The controller does not use io AppOps or kill/restart io.

## Station build 921: blocked backend

Later ordinary-UID probes, actual policy/HAL analysis, and the read-only io
shared-ring experiment are recorded in
[the build 921 investigation](../../../../../../../../../docs/microphone-921-investigation.md).
They do not remove the backend block below.

The API, preference lifecycle, and hardware mute controller are implemented, but
the physical-to-virtual bridge is **not safe for this firmware**. `start()` refuses
Android 9 and earlier before running any route helper. It returns an error while
retaining the user's request. This is not a completed microphone passthrough.

During the coordinated live slot:

- Stock io PID22482 held Built-In Mic session153, PCM16/48 kHz/16 index channels.
  A second physical AudioRecord could not start.
- A standalone dynamic recorder mix delivered a synthetic signal to an ordinary
  MIC/mono/16 kHz AudioRecord: 32000 samples, RMS576.
- A subsequent physical UNPROCESSED probe read 96000 frames with built-in routing
  confirmed as device type15. Channels0–7 carried audio, channels8–15 were zero.
- A complete bridge reached READY and a mono client read 32000 muted samples.
  Client/route teardown then invalidated the physical capture and deadlocked
  AudioPolicy. Audioserver's TimeCheck aborted the process.
- Tombstone stack: `stopOutput → setDeviceConnectionStateInt → closeAllInputs →
  AudioFlinger::closeInputFinish → requestExitAndWait`. The helper did not invoke
  `AudioSystem.setDeviceConnectionState`; Android 9's recorder mix calls that
  internal path itself. Do not retry this route on the device.

Capture/route probes live in `MicrophoneBridgeMain` for diagnosis, not as proof of
production support. `createInput()` explicitly handles `SecurityException`:
root does not guarantee AudioService/AppOps will permit recording.

## Recovery record

Diagnostics and before/after snapshots are in `/tmp/opencode/openio-mic-slot` on
the host. No XML, firmware, volume, AppOps, or io process restart was performed.
The two stalled probe processes were terminated with SIGTERM.

Audioserver's automatic replacement ran in SELinux domain `init` and failed to
publish audio services. Audio services were recovered by starting audioserver
with its UID/groups in domain `audioserver`; the unusable init-managed instance
was stopped. The functioning replacement is PID25868, with HAL PID25286.
The parent then restored init supervision without a reboot. The pre-existing
KernelSU RAM copy of `/system/bin` is mounted `nosuid`, which suppresses the
SELinux transition when init executes the copied audioserver. The policy's
`init → audioserver` transition itself was present and was not changed.
A temporary bind of the original `/system` exposed the original executable;
its SHA256 matched the copied file. Only that executable was bind-mounted over
`/system/bin/audioserver` from its read-only original filesystem, preserving
the root setup and ADB wrappers. The temporary directory mount was removed.
The manually started process was terminated and init started audioserver
PID 28562 in domain `audioserver`, with the configured groups (including 3007)
and foreground cpuset/stune. Both audio Binder services registered successfully;
the audio HAL remained managed by init. This per-file mount is RAM-only and
disappears at reboot along with the existing root overlays. No firmware file,
SELinux policy, or global enforcement setting was changed.

io PID22482 subsequently recovered its original session153 when resumed in
stock. Controller `openio`, frozen state, settings, and volume16 were restored.
