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

## Station build 921: HAL backend

Earlier ordinary-UID probes, actual policy/HAL analysis, and the read-only io
shared-ring experiment are recorded in
[the build 921 investigation](../../../../../../../../../docs/microphone-921-investigation.md).
The final reviewed HAL/effect pair is bundled in `app/src/main/assets/microphone`.

`RootMicrophoneBridge` installs the reviewed bundle into a fresh, root-owned
stage, runs the reversible init-context controller, and starts the stock audio
services with the proxy files bound only for the lifetime of OpenIO ownership.
The single stock physical read is copied by the primary proxy into a synthetic
input. Android still decides whether a caller may record: the proxy does not
inspect UIDs and does not replace `RECORD_AUDIO` or AppOps.

The source gate is default-closed. OpenIO starts a root-owned lease writer whose
published lease expires within 5 seconds, renews it while the route is healthy,
and revokes it before rollback. Once the route is active, its watchdog lease is
5 seconds and is refreshed about once per second; the longer setup window only
covers the bounded audio-service transition, while the source remains closed.
Hardware mute, Android system mute, stale/unknown switch state, missing
heartbeat, or a failed lease check close the source; a dead OpenIO process
causes the watchdog to restore stock audio without a reboot.

The isolated Android `AudioRecord` client starts only after the route reports
active, not merely because passthrough was requested. On disable or a switch
to the stock controller, OpenIO waits for the client to report stopped (or its process to die)
before rolling back the HAL route. A timed-out stop remains pending, so a second
client cannot be opened over it and route rollback is retried only after closure.
Temporary screen and ring leases keep the OpenIO controller and microphone route active.

With the process-stop request active, this client owns the physical
PCM16/index16/48 kHz producer; channel zero is decimated for HTTP/IPC while
the HAL tap feeds a separate mono recorder. With SDK running, OpenIO opens
its mono48 client only on PCM demand. SDK Start waits for capture teardown
before releasing the stop watchdog and starting the stock service. Stop/Start
keeps the HAL route installed to avoid an audio-service restart.

On build 921, a preferred Built-In Mic request at mono/16 kHz is redirected
by vendor policy to Remote Voice. A successful preference call alone cannot
prove routing. Use the default route and verify Built-In Mic after start;
calling `setPreferredDevice()` reopens the vendor stream incompatibly.
Record at 48 kHz and convert
continuously to the mono/16 kHz HTTP/IPC format. Check the actual route before
publishing samples and while reading; a remote fallback must fail visibly.
The app also checks the root route before accepting each IPC chunk. If the
controller loses the proxy route, it drops incoming PCM and stops the ordinary
client; a cached successful apply cannot authorize recording from stock HAL.

Native sources and offline ASan/UBSan/build instructions are in
`tools/microphone/native/README.md`. The new pair observes source lease renewals
on physical reads between virtual sessions. Its repeated-open regression
passes across three pauses longer than the five-second cached expiry; the
previous binary fails. Both corrected libraries are installed. With SDK Stop,
three separate Gemini mono recordings before, during and after a display lease
each captured 24,000 samples with nonzero signal. The gaps exceeded five seconds.
With SDK Start, the SDK held the physical input in standby even before the lease,
and the mono client received silence. Stop restored the signal. See
[device measurements](../../../../../../../../../docs/microphone-921-investigation.md).

Historical diagnostics during the coordinated live slot:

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

The old `MicrophoneBridgeMain` remains only as a diagnostic class and is not used
by the production backend. `RootMicrophoneBridge` does not create a second
physical capture, dynamic recorder mix, remote-input route, or UID-specific
exception. `RECORD_AUDIO` and AppOps remain enforced by Android for every client.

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

The same missing mount prerequisite was reproduced during the APK root-fix
trial on 2026-12-12. A working Binder baseline does not guarantee that a later
init restart can execute audioserver in its own domain. Check the effective
executable mount and both managed process domains before activating a route;
never restart audio through the `nosuid` overlay. Recovery restored the original
read-only file bind and init supervision, without partition writes or reboot.

io PID22482 subsequently recovered its original session153 when resumed in
stock. Controller `openio`, frozen state, settings, and volume16 were restored.
