# Stock Binder with OpenIO LED ownership

`com.yandex.io.sdk` normally remains scheduled while the native guard suppresses
its LED writers. Explicit Stop/Start is available with either selected controller
and in every rendering mode. Stop uses SIGKILL on verified SDK PIDs; a detached
root watchdog checks for replacement processes every 100 ms. Start releases the
watchdog under the same operation lock before starting
`com.yandex.devices.io.service.common.YandexIoBindableService` with action
`ru.yandex.quasar.io.sdk.START_QUASAR_DAEMONS`.

The process action drains OpenIO display writes, waits for its AudioRecord to
close, and releases the native memory guard before changing SDK lifetime. The
HAL route remains installed. With OpenIO selected and Stop requested, a healthy
process watchdog protects display ownership; with SDK started, ownership requires
the native renderer guard. SDK Start waits up to ten seconds for renderer
initialization before OpenIO resumes drawing. Failed handoff is reported through
`controller_error`.

No package disable or ActivityManager force-stop is used. The saved
`sdk_stop_requested` preference is separate from the selected display controller.
`sdk.stop_requested` and `sdk.stop_watchdog_running` report that request and its
guard; `sdk.running`/`sdk.pids` report actual process observations. `sdk.frozen`
retains its older meaning: a process in Linux STOP state. An absent SDK is not
reported as frozen. The process action is `/api/sdk/process` with `action=stop`
or `action=start`.

The root executable `sdk_display_guard.c` suppresses the two hardware draw
methods by replacing aligned, eight-byte vtable entries with the address of an
existing void return instruction. It does not change executable code, the APK,
firmware, audio policy, microphone permissions, volume, or media state.

## Firmware whitelist

Only the following arm64 library layout is supported. Any mismatch fails before
writing memory; there is no fallback to SIGSTOP.

| Check | Value |
| --- | --- |
| Observed Android build | `5000000921` |
| APK | `/system/priv-app/ServicesIosdk/ServicesIosdk.apk` |
| Embedded ELF file offset | `0x1488000` |
| ELF | `libquasar_daemons.so`, AArch64, little endian |
| GNU build-id | `7bb6015ed106c6ecfa5de36b77aab7079fa5607f` |
| Screen vtable entry → original method | `0x489de90` → `0x455582c` |
| Ring vtable entry → original method | `0x48a16f8` → `0x458f628` |
| Existing replacement RET | `0x455e300`, bytes `c0 03 5f d6` |

The helper derives ASLR base from `/proc/PID/maps`, checks the process's full
command line, the in-memory ELF build-id, both 16-byte method prologues and both
original relocated pointers. Restore accepts only the expected original or
replacement pointer. Backup data cannot select arbitrary offsets or values.

## Build and Kotlin contract

Compile this independent executable using the NDK arm64 API 28 compiler and
package it as `app/src/main/assets/root/sdk-display-guard`:

```sh
"$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin/aarch64-linux-android28-clang" \
  -std=c11 -O2 -Wall -Wextra -Werror \
  app/src/main/cpp/sdk_display_guard.c \
  -o app/src/main/assets/root/sdk-display-guard
```

No JNI/CMake linkage is required. RootManager installs the executable by rename,
so a running guard's executable is never truncated.

* `acquireSdkDisplay(ownerPid): ActionResult` validates both slots, persists and
  fsyncs the complete original-pointer backup, forks a detached root guard,
  suppresses both slots, then sends SIGCONT to that verified SDK PID. Ready is
  returned after 100ms for a draw already in progress to finish. That interval is
  a practical bound established by the short draw methods, not a formal renderer
  synchronization barrier. Keep OpenIO writes disabled until acquire succeeds.
* `sdkDisplayState(): SdkDisplayState` exposes `running`, `pids`, `stopped`,
  `suppressed`, `guardRunning`, and `message`. Suppression requires both replaced
  entries, a live guard, and matching owner and SDK identities. It does not hide
  STOP as renderer suppression.
* `releaseSdkDisplay(): ActionResult` verifies and restores both original
  pointers and removes the active backup. **Drain and close OpenIO's writer
  before calling it.** After successful restore, or if no backup exists, it
  resumes the single verified SDK process with SIGCONT, including a legacy STOP
  state. This resume needs no supported renderer version when no backup exists;
  malformed/partial backups fail and are retained. It does not stop or kill
  either process.
* `hasSdkDisplayLoss()` and `displayLossReason()` read `cache/sdk-display-lost`.
  On automatic service restart, preserve controller=`stock` if this marker exists.
* `clearSdkDisplayLoss()` is only for an explicit API selection of
  controller=`openio`. Acquire and release never clear the marker.

For takeover with SDK running, require
`result.ok && state.suppressed && !state.stopped`. With Stop requested, require
the verified stop watchdog instead of native renderer suppression.
Replace legacy freeze maintenance with this ownership check. The old
`freezeSdk`, `unfreezeSdk`, and shell-only `watchSdkOwner` methods remain for
compatibility and must not be used in the new ownership path. In particular,
do not start the old guard: it cannot restore vtable entries.

## Guard and SDK respawn

The process watchdog is packaged as `root/standalone-controller.sh`; its root-only
state directory is `/data/local/tmp/openio-sdk-watchdog`. Every SDK signal
checks its exact command line and `/proc` start time. Release and replacement
owner acquisition fence old watchers with owner/guard PID+start-time records
under the operation lock, so an old watcher cannot signal after Start.

On owner death, the watchdog stops the named OpenIO capture process, waits for
the independent microphone controller to restore the route, clears its records
and starts the stock service. This recovery remains subject to device validation;
the host regressions cover signal identity, PID reuse, SDK revival and release
fencing. The persisted Stop request is adopted by the next OpenIO service.

The root-only `cache/sdk-display` directory contains the flock lock and a
72-byte backup recording SDK/owner/guard PIDs, their `/proc` start times, the
library base, and both original pointers. Every restore revalidates the process,
mapping, library build-id and whitelisted pointer values. A recycled PID is never
written to or signaled.

The detached guard checks owner and SDK identity every 50ms. If OpenIO dies,
it restores both pointers. If the original SDK dies while OpenIO survives,
the guard first fsyncs `cache/sdk-display-lost` with a reason and assigns the
marker to the recorded app UID, then rechecks owner PID/start time and SIGKILLs
only that owner. Closing OpenIO's descriptors prevents persistent contention
with the replacement SDK. The detection window is 50ms plus scheduling delay;
there is no atomic notification before the new stock process starts rendering.
If marker persistence fails, the guard retries rather than causing a restart
loop without the marker. A microphone operation that intentionally restarts SDK
must first release display ownership; ordinary release never kills OpenIO.

The guard ignores HUP/TERM/INT so a root-shell exit cannot restore stock output
while OpenIO still writes. Use explicit release after closing the writer.
The guard itself being SIGKILLed is outside the crash-recovery guarantee; a
subsequent status check reports ownership lost and service must close its writer.

## Verified on the device

On 2026-12-14 both process actions succeeded with OpenIO selected. Start
released the stop watchdog and the running SDK acquired native display
protection. During GeminiStation's early return and five-minute expiry tests
the guarded SDK PID stayed stable within each run. OpenIO kept both writers
closed until Gemini finished. See the [device measurements](display-intents.md).

The process action reports SDK and display state. **Microphone input was
silent after Start** even before a display lease. AudioFlinger showed the
SDK's index16 track in standby with zero active clients. Repeated physical
open attempts failed with `EBUSY`. Returning to Stop restored the physical
producer and three independent Gemini mono recordings delivered nonzero PCM.
See the [microphone investigation](microphone-921-investigation.md).

The original Stop request and watchdog were restored. A replacement SDK PID
can appear briefly before the watchdog removes it. Boot ID and audio service
PIDs stayed unchanged. The process switches ran with playback stopped.
Switching during Cast playback, the stock controller, owner death and the
physical mute switch still need separate device tests.

The following results describe the earlier native renderer guard:

The reversible test used SDK PID 22482 with OpenIO 0.3.0:

1. Saved full API status and switched to stock, then verified OpenIO held no
   framebuffer descriptors for fb4/fb5.
2. Verified the exact library build/prologues/pointers, acquired suppression,
   exported the original-pointer backup, and verified both slots were replaced.
   All sampled SDK threads were scheduled (none in STOP); the launcher Binder
   snapshot had no pending outgoing transaction.
3. Explicit release restored both original slots. A second acquisition using a
   disposable process as owner followed by its SIGKILL verified automatic guard
   restoration of both pointers. The real OpenIO process was not killed.
4. The outer `finally` restored original pointers, controller=`openio`, and the
   original STOP state. Capture/output and volume status matched the baseline.

The integrated 0.4.0 APK was subsequently installed with stock selected. Render
and general preferences, volume 16 and the existing sound detector configuration
were preserved. Explicit OpenIO selection guarded both outputs with SDK PID 27757
running and `frozen=false`.

With this ownership active, the foreground `com.yandex.tv.home` launcher received
DPAD_CENTER on its SmartTube card. SmartTube PlaybackActivity became foreground
in 1.39s; no `am start` was used for the target. The existing paused player was
returned to the foreground. The rotary test also compared the real screen preview
with frame 80 of the stock 500-frame volume GIF at 16% volume and full brightness.

The SDK-respawn marker and owner-kill branch were reviewed but were not exercised
by terminating the live SDK.
