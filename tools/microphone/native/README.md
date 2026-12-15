# Build-921 microphone HAL and effect sources

These sources rebuild the ARM32 HAL/effect pair in
`app/src/main/assets/microphone`. They support the inspected firmware
`5000000921` only. The stock primary and effect bytes are pinned by SHA256 and
GNU build ID; the tinyalsa mapping has its own pinned build ID.

```sh
python3 tools/microphone/native/build.py --ndk "$ANDROID_NDK_HOME"
# Update packaged libraries, effect.identity, bundle.json and staged.sha256:
python3 tools/microphone/native/build.py --ndk "$ANDROID_NDK_HOME" --package
```

Clang and the Android NDK are required. All checks run on the host with
ASan/UBSan; target binaries are linked and inspected but never executed.
Outputs and the command/check manifest go to the ignored `native/build/`
directory. The script does not contact a device or install an APK.

The primary taps channel zero from the one stock PCM16/index16/48 kHz input.
An authorized mono client receives 48 kHz or FIR-decimated 16 kHz PCM through
a separate virtual input. The effect proxy isolates that virtual input from
the stock VQE while forwarding stock effects unchanged. Its embedded identity
must match the newly built primary; the external `effect.identity` then pins
the effect without a circular binary dependency.

The restored baseline rebuilt byte-for-byte against the previous assets:

* Primary SHA256: `115c11764287e20a21e0dd489053524b85037bd105661ea12ba75e45ef19fe49`.
* Effect SHA256: `34c01644215e3137df021adfda97309f3379b40536247e0da6389215e81b6215`.

The repeat-recording regression keeps physical capture and same-generation
lease renewals running across three pauses longer than five seconds. The
baseline returns silence on the next virtual read. The correction observes
the lease on physical reads too, preserving strict rejection after an observed
revoke or expiry. `lease.c` itself retains the original admission rules.

The HAL also tracks the exact virtual I/O and patch handles issued during one
device lifetime. Android can send a patch operation after a stream closes. The
sorted histories grow on demand under the administration lock and are freed
on device close. No history lookup or allocation runs on the PCM read path.
The host regression opens 512 mono streams in non-monotonic order and creates
and releases 1,536 patches. It verifies that late operations remain isolated
and an intervening stock handle still reaches the vendor HAL.
