#!/usr/bin/env bash
# Read-only checks: does not change modes, volume, autostart or firmware.
set -euo pipefail
SERIAL="${ADB_SERIAL:-${1:-}}"
if [ -z "$SERIAL" ]; then
    mapfile -t DEVICES < <(adb devices | awk 'NR > 1 && $2 == "device" {print $1}')
    if [ "${#DEVICES[@]}" -ne 1 ]; then
        echo "Set ADB_SERIAL to your Station." >&2
        exit 1
    fi
    SERIAL="${DEVICES[0]}"
fi
adb_s() { adb -s "$SERIAL" "$@"; }
adb_s get-state
adb_s shell 'su -c id' | grep 'uid=0(root)'
adb_s shell 'pm path quasar.rubcut.openio' | grep '^package:'
PORT="$(adb_s forward tcp:0 tcp:8080)"
trap 'adb_s forward --remove "tcp:$PORT" >/dev/null 2>&1 || true' EXIT
VERIFY_BASE="http://127.0.0.1:$PORT" python3 - <<'PY'
import json
import os
import urllib.request

base = os.environ['VERIFY_BASE']
def raw(path):
    with urllib.request.urlopen(base + path, timeout=8) as response:
        return response.read()

s = json.loads(raw('/api/status'))
assert s['ok'] and s['root'], 'OpenIO needs root permission in KernelSU'
stock = s['controller'] == 'stock'
if stock:
    assert not s['display']['started'] and not s['input']['started']
    assert not s['takeover'] and not s['sdk']['frozen']
    assert not s['sdk']['display_suppressed']
    assert not s['audio']['capture'], 'stock io must own the hardware'
else:
    external = s['display'].get('external', {})
    if external.get('active'):
        assert external['suspended'] and not s['display']['started'], s['display']
        assert external['outputs'] == ['screen', 'ring'] and external['timeout_ms'] == 300000
    else:
        assert s['display']['started'], s['display']
    assert s['input']['started'], s['input']
    assert s['takeover'] and not s['sdk']['frozen'], 'display ownership is not guarded'
    if s['sdk'].get('stop_requested'):
        assert s['sdk']['stop_watchdog_running'], 'SDK stop watchdog is unavailable'
    else:
        assert s['sdk']['display_suppressed'] and s['sdk']['guard_running'], 'stock renderer is not guarded'
        assert s['sdk']['running'], 'stock system services must keep running unless explicitly stopped'
assert s['auto']['detection'] in ('media', 'sound')
assert 100 <= s['auto']['silence_ms'] <= 60000
assert 100 <= s['auto']['start_ms'] <= 60000
assert s['mic']['muted'] in (True, False), 'hardware microphone switch is unavailable'
assert s['mic']['passthrough'] == s['general']['mic_passthrough']
if s['mic']['active']:
    assert not stock and s['mic']['passthrough'], 'microphone route has no owner'
if stock:
    assert not s['mic']['active'], 'stock io must receive a closed microphone route'
assert 0 <= s['audio']['volume_level'] <= s['audio']['volume_max']
assert s['audio']['volume_max'] > 0
assert 0 <= s['audio']['volume'] <= 1
assert 0 <= s['render']['screen_brightness'] <= 100
assert 0 <= s['render']['ring_brightness'] <= 100
expected_ring = {'clock': s['render']['clock_ring_enabled'], 'oscilloscope': s['render']['visualizer_ring_enabled'], 'off': False}
if s['mode_effective'] in expected_ring:
    assert s['render']['ring_enabled'] == expected_ring[s['mode_effective']]
assert len(raw('/api/frame.rgb')) == 1200
assert len(raw('/api/ring.rgb')) == 72
assert raw('/api/frame.bmp').startswith(b'BM')
sound_auto = s['auto']['enabled'] and s['auto']['detection'] == 'sound'
if not stock and s['general']['master'] and (s['mode_effective'] == 'oscilloscope' or sound_auto):
    if s['bluetooth']['audio_output'] and s['audio']['playback_state'] != 'playing':
        assert s['audio']['capture_pending'] or s['audio']['capture']
    else:
        assert s['audio']['capture'], s['audio']['input_error']
else:
    assert not s['audio']['capture'], 'capture should be closed when unused'
html = raw('/').decode()
js = raw('/app.js').decode()
css = raw('/style.css').decode()
for control in ['clockSize', 'sensitivity', 'volume', 'clockRingEnabled', 'visualizerRingEnabled', 'screenBrightness', 'ringBrightness', 'volumeFeedback', 'autoDetection', 'silenceSeconds', 'startSeconds', 'micPassthrough', 'microphoneState', 'displayLeaseAcquire', 'displayLeaseRelease', 'displayLeaseState']:
    assert f'id="{control}"' in html, control
assert '/api/volume' in js and '/api/mode' in js
assert '/api/controller' in js and '/api/auto' in js
assert '/api/display/lease' in js
assert '/api/icon?visible=true' in js and 'id="showLauncher"' in html
alice = json.loads(raw('/api/alice/button'))
assert alice['ok'] and alice['target']['type'] in ('none', 'app', 'activity', 'intent')
assert '/api/alice/button' in js and all(f'id="alice{element}"' in html for element in
    ('Type', 'App', 'Activity', 'Intent', 'Delivery', 'Save', 'Test'))
bt = json.loads(raw('/api/bluetooth'))
assert bt['ok'] and bt['mode'] in (None, 'sender', 'receiver'), bt
if bt['supported'] and bt['enabled'] and not bt['busy']:
    assert bt['mode'] and bt['name'] and not bt['error'], bt
    assert bt['name'] == bt[bt['mode'] + '_name'], bt
    assert all(1 <= len(bt[k].encode('utf-8')) <= 248 for k in ('receiver_name', 'sender_name'))
    assert not bt['receiving'] or bt['mode'] == 'receiver'
assert '/api/bluetooth' in js and 'id="btReceiver"' in html and 'id="btSender"' in html
assert 'id="btPair"' in html and 'id="btSave"' in html and all(f'data-bt-mode="{m}"' in html for m in ('sender', 'receiver'))
assert 'data-page="overview"' in html and 'data-page="settings"' in html
assert '@media' in css
assert '/api/mods' not in js and '/api/shell' not in js
print(f'PASS: OpenIO {s["version"]}, root, io takeover, hardware, system volume, previews, capture lifecycle, web UI')
print(f'Mode: {s["mode"]}; effective: {s["mode_effective"]}; volume: {s["audio"]["volume_level"]}/{s["audio"]["volume_max"]}')
print(f'Bluetooth: {bt["mode"]}, {bt["name"]}, connected={bt["connected"]}')
print(f'Web UI: http://{s["ip"]}:8080/')
PY
adb_s shell 'su -c "grep \" /odm \" /proc/mounts"' | grep ' ro,'
echo 'PASS: /odm is read-only'
