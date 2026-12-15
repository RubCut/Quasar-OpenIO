#!/usr/bin/env python3
"""Offline host regressions and API28 ARM32 HAL/effect build; no device access."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import shutil
import struct
import subprocess
import sys

ROOT = Path(__file__).resolve().parent
REPO = ROOT.parents[2]
ASSETS = REPO / "app/src/main/assets/microphone"
COMMON = ["-std=c11", "-O2", "-Wall", "-Wextra", "-Werror", "-fvisibility=hidden", "-pthread"]
SAN = ["-g", "-fsanitize=address,undefined", "-fno-omit-frame-pointer"]
SHARED = ["-shared", "-fPIC", "-Wl,--build-id=sha1"]
LINK = ["-Wl,-z,relro,-z,now,-z,noexecstack,--no-undefined"]


def facts(path):
    data = path.read_bytes()
    assert data[:4] == b"\x7fELF" and data[5:7] == b"\x01\x01"
    cls = data[4]
    if cls == 1:
        offset = struct.unpack_from("<I", data, 28)[0]
        width, count = struct.unpack_from("<HH", data, 42)
    else:
        assert cls == 2
        offset = struct.unpack_from("<Q", data, 32)[0]
        width, count = struct.unpack_from("<HH", data, 54)
    build_id = None
    for index in range(count):
        if cls == 1:
            kind, start, _, _, size = struct.unpack_from("<5I", data, offset + index * width)
        else:
            kind, _, start, _, _, size = struct.unpack_from("<IIQQQQ", data, offset + index * width)
        if kind != 4:
            continue
        end = start + size
        while start + 12 <= end:
            names, desc, kind = struct.unpack_from("<III", data, start)
            at = start + 12 + ((names + 3) & ~3)
            if kind == 3 and data[start + 12:start + 12 + names] == b"GNU\0":
                build_id = data[at:at + desc].hex()
            start = at + ((desc + 3) & ~3)
    assert build_id
    return dict(size=len(data), elf_class=cls, machine=struct.unpack_from("<H", data, 18)[0],
                sha256=hashlib.sha256(data).hexdigest(), build_id=build_id)


def declaration(label, identity):
    return (f'static const struct identity {label} = {{ {identity["size"]}u, '
            f'{identity["elf_class"]}, {identity["machine"]}, "{identity["sha256"]}", '
            f'"{identity["build_id"]}" }};\n')


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--ndk", type=Path, default=os.environ.get("ANDROID_NDK_HOME"))
    parser.add_argument("--output", type=Path, default=ROOT / "build")
    parser.add_argument("--package", action="store_true", help="update APK assets after all checks pass")
    args = parser.parse_args()
    if args.ndk is None:
        parser.error("set ANDROID_NDK_HOME or pass --ndk with the Android NDK directory")
    ndk = args.ndk.resolve() / "toolchains/llvm/prebuilt/linux-x86_64/bin"
    cc = ndk / "armv7a-linux-androideabi28-clang"
    assert cc.is_file(), cc
    out = args.output.resolve()
    out.mkdir(parents=True, exist_ok=True)
    commands, checks = [], []

    def run(command, cwd=out):
        command = list(map(str, command))
        commands.append(command)
        result = subprocess.run(command, cwd=cwd, text=True, stdout=subprocess.PIPE,
                                stderr=subprocess.STDOUT, timeout=60,
                                env={**os.environ, "ASAN_OPTIONS": "detect_leaks=1:abort_on_error=1",
                                     "UBSAN_OPTIONS": "halt_on_error=1:print_stacktrace=1"})
        if result.returncode:
            print(result.stdout, file=sys.stderr)
            result.check_returncode()
        return result.stdout

    stock = facts(ASSETS / "audio.primary.stock.so")
    assert stock["sha256"] == "d874950ff7b626d3c0785c19a458e15727f2797df2110ffce09836d66a024b48"
    assert stock["build_id"] == "51bff188345e5725bbc6933f9b89e2e3"
    effect_stock = facts(ASSETS / "libyandexvqe.stock.so")
    assert effect_stock["sha256"] == "f9b71b6ff3ef47a75a659ccedda0c215be821846779cf7052220e2e29c9cd2e3"
    assert effect_stock["build_id"] == "d15a42c34246e37c199b3f70c8e3460f"
    primary = ROOT / "primary"
    fixtures = out / "build"
    fixtures.mkdir(exist_ok=True)
    shutil.copyfile(ASSETS / "audio.primary.stock.so", fixtures / "audio.primary.stock.so")
    host = ["clang", *COMMON, *SAN, "-I", primary]
    run([*host, *SHARED, primary / "effect_mock_dependency.c", "-o", fixtures / "effect.dependency.so"])
    for name, define in [("good", []), ("stock", ["-DNO_CAPABILITY"]),
                         ("badapi", ["-DBAD_API"]), ("foreign", ["-DDEPENDENCY_CAPABILITY"])]:
        extra = ["-Wl,--no-as-needed", fixtures / "effect.dependency.so"] if name == "foreign" else []
        run([*host, *SHARED, *define, primary / "effect_mock.c", *extra,
             "-o", fixtures / f"effect.{name}.so"])
        run([sys.executable, ROOT / "effect_manifest.py", "--host-test", "--effect",
             fixtures / f"effect.{name}.so", "--output", fixtures / f"effect.{name}.identity"])
    sources = [primary / f"{name}.c" for name in ("proxy", "tap", "lease", "effect_gate", "interpose", "sha256")]
    run([*host, "-DHOST_TEST", *sources, primary / "sourceframes.c", primary / "hostchecks.c",
         "-ldl", "-lm", "-o", out / "primary_hostchecks"])
    checks.extend(run([out / "primary_hostchecks"]).strip().splitlines())
    run([cc, *COMMON, "-c", primary / "abi_layout_test.c", "-o", out / "abi_layout_test.o"])
    primary_artifact = out / "audio.primary.proxy.so"
    run([cc, *COMMON, "-fPIC", "-shared", *LINK, "-Wl,--build-id=sha1",
         "-Wl,-soname,audio.primary.amlogic.so", f"-Wl,--version-script={primary / 'exports.map'}",
         *sources, "-ldl", "-o", primary_artifact])

    effect = ROOT / "effect"
    effect_out = out / "effect"
    effect_out.mkdir(exist_ok=True)
    host = ["clang", *COMMON, *SAN, "-I", effect, "-I", effect_out]
    for source, name, define in [("mock_stock", "stock.good", []), ("mock_stock", "stock.badabi", ["-DBAD_ABI"]),
                                 ("mock_primary", "primary.good", []),
                                 ("mock_primary", "primary.nosymbol", ["-DNO_GATE_SYMBOL"])]:
        run([*host, *SHARED, *define, effect / f"{source}.c", "-o", effect_out / f"{name}.so"])
    stock_host, primary_host = facts(effect_out / "stock.good.so"), facts(effect_out / "primary.good.so")
    effect_sources = [effect / f"{name}.c" for name in ("proxy", "loader", "identity")]

    def host_policy(original=stock_host, gate=primary_host):
        (effect_out / "host_policy.h").write_text(
            f'#define STOCK_PATH "{effect_out}/stock.so"\n#define PRIMARY_PATH "{effect_out}/primary.so"\n'
            '#define GATE_TRUSTED 1\n#define STOCK_LOAD_NAME "openio-vqe-stock-921.so"\n' +
            declaration("stock_expected", original) + declaration("gate_expected", gate))

    for name, original, gate in [("host", stock_host, primary_host),
                                 ("nosymbol", stock_host, facts(effect_out / "primary.nosymbol.so")),
                                 ("badabi", facts(effect_out / "stock.badabi.so"), primary_host),
                                 ("wrongid", {**stock_host, "build_id": "00" * 20}, primary_host),
                                 ("wronggate", stock_host, {**primary_host, "sha256": "00" * 32})]:
        host_policy(original, gate)
        run([*host, "-DHOST_TEST", *SHARED, *effect_sources, "-ldl", "-o", effect_out / f"proxy.{name}.so"])
    host_policy()
    run([*host, effect / "hostchecks.c", effect / "identity.c", "-ldl", "-o", effect_out / "hostchecks"])
    run([*host, effect / "capabilitychecks.c", "-ldl", "-o", effect_out / "capabilitychecks"])
    for label, proxy, scenario, original, gate in [
        ("normal", "host", "normal", "good", "good"),
        ("primary absent", "host", "notloaded", "good", "good"),
        ("wrong primary", "host", "fallback", "good", "nosymbol"),
        ("missing capability", "nosymbol", "fallback", "good", "nosymbol"),
        ("missing stock", "host", "initfail", None, "good"),
        ("wrong stock SHA", "host", "initfail", "corrupt", "good"),
        ("truncated stock", "host", "initfail", "truncated", "good"),
        ("wrong stock build ID", "wrongid", "initfail", "good", "good"),
        ("invalid stock AELI", "badabi", "initfail", "badabi", "good")]:
        target = effect_out / "stock.so"
        target.unlink(missing_ok=True)
        if original is not None:
            data = bytearray((effect_out / f"stock.{original if original == 'badabi' else 'good'}.so").read_bytes())
            if original == "corrupt": data[-1] ^= 1
            if original == "truncated": del data[-1]
            target.write_bytes(data)
        shutil.copyfile(effect_out / f"primary.{gate}.so", effect_out / "primary.so")
        checks.extend(f"{label}: {line}" for line in run(
            [effect_out / "hostchecks", effect_out / f"proxy.{proxy}.so", scenario]).strip().splitlines())
    for proxy, scenario, gate in [("host", "normal", "good"), ("host", "notloaded", "good"),
                                   ("wronggate", "unavailable", "good"), ("nosymbol", "unavailable", "nosymbol")]:
        (effect_out / "stock.so").unlink(missing_ok=True)
        shutil.copyfile(effect_out / f"primary.{gate}.so", effect_out / "primary.so")
        checks.extend(run([effect_out / "capabilitychecks", effect_out / f"proxy.{proxy}.so", scenario,
                           effect_out / "stock.good.so"]).strip().splitlines())
    (effect_out / "runtime_policy.h").write_text(
        '/* Generated pins for this exact primary artifact. */\n'
        '#define STOCK_PATH "/data/vendor/openio-mic-trial/libyandexvqe.stock.so"\n'
        '#define PRIMARY_PATH "/vendor/lib/hw/audio.primary.amlogic.so"\n'
        '#define STOCK_LOAD_NAME "openio-vqe-stock-921.so"\n#define GATE_TRUSTED 1\n' +
        declaration("stock_expected", effect_stock) + declaration("gate_expected", facts(primary_artifact)))
    effect_artifact = out / "libyandexvqe.proxy.so"
    run([cc, *COMMON, "-I", effect, "-I", effect_out, *SHARED, *LINK, "-Wl,-soname,libyandexvqe.so",
         *effect_sources, "-ldl", "-o", effect_artifact])
    run([sys.executable, ROOT / "effect_manifest.py", "--effect", effect_artifact,
         "--output", out / "effect.identity"])
    for artifact, symbols in [(primary_artifact, {"HMI", "openio_mic_is_virtual_input"}),
                              (effect_artifact, {"AELI", "openio_mic_effect_can_isolate_v1"})]:
        identity = facts(artifact)
        assert identity["elf_class"] == 1 and identity["machine"] == 40
        exports = run([ndk / "llvm-nm", "--dynamic", "--defined-only", artifact])
        assert {line.split()[-1] for line in exports.splitlines()} == symbols
        elf = run([ndk / "llvm-readelf", "-l", "-d", artifact])
        assert "GNU_RELRO" in elf and "RWE" not in elf
        needed = {line.split("Shared library: [")[1].split("]")[0]
                  for line in elf.splitlines() if "Shared library: [" in line}
        assert needed == {"libc.so", "libdl.so"}, needed
    report = dict(primary=facts(primary_artifact), effect=facts(effect_artifact), checks=checks, commands=commands)
    (out / "build-manifest.json").write_text(json.dumps(report, indent=2) + "\n")
    if args.package:
        for name in ("audio.primary.proxy.so", "libyandexvqe.proxy.so", "effect.identity"):
            shutil.copyfile(out / name, ASSETS / name)
        bundle = json.loads((ASSETS / "bundle.json").read_text())
        bundle.update(primary=report["primary"], effect=report["effect"])
        bundle["files"] = {p.name: hashlib.sha256(p.read_bytes()).hexdigest()
                           for p in sorted(ASSETS.iterdir()) if p.name not in ("bundle.json", "staged.sha256")}
        bundle["controller_sha256"] = bundle["files"]["control.sh"]
        (ASSETS / "bundle.json").write_text(json.dumps(bundle, indent=2) + "\n")
        (ASSETS / "staged.sha256").write_text("".join(
            f"{hashlib.sha256(p.read_bytes()).hexdigest()}  {p.name}\n"
            for p in sorted(ASSETS.iterdir()) if p.name != "staged.sha256"))
    print("\n".join(checks))
    print(f"PASS ARM32 pair, pinned effect identity, exports and ELF checks: {out}")


if __name__ == "__main__":
    main()
