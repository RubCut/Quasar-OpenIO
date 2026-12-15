'use strict';

const $ = id => document.getElementById(id);
const titles = { auto: 'Авто', clock: 'Часы', oscilloscope: 'Визуализатор', off: 'Экран выключен' };
let state = null;
let online = false;
let busy = false;
let editing = new Set();
let toastTimer;
let events;
let activePage = 'overview';
let revision = 0;

const pages = { overview: 'Обзор', settings: 'Настройки' };
function navigate(focus = false) {
  const oldPages = { status: 'overview', clock: 'settings', visualizer: 'settings', volume: 'overview' };
  const hash = location.hash.slice(1);
  const page = oldPages[hash] || hash;
  activePage = Object.hasOwn(pages, page) ? page : 'overview';
  document.querySelectorAll('[data-view]').forEach(el => { el.hidden = el.dataset.view !== activePage; });
  document.querySelectorAll('[data-page]').forEach(el => {
    if (el.dataset.page === activePage) el.setAttribute('aria-current', 'page');
    else el.removeAttribute('aria-current');
  });
  $('pageTitle').textContent = pages[activePage];
  document.title = `${pages[activePage]} · Quasar OpenIO`;
  if (activePage === 'settings' && online && !aliceApps) loadAlice();
  if (focus) $('pageTitle').focus({ preventScroll: true });
}
window.addEventListener('hashchange', () => navigate(true));

async function request(path, body) {
  const response = await fetch(path, {
    method: body === undefined ? 'GET' : 'POST',
    headers: body === undefined ? {} : { 'Content-Type': 'application/json' },
    body: body === undefined ? undefined : JSON.stringify(body),
    cache: 'no-store',
    signal: AbortSignal.timeout(180000),
  });
  const result = await response.json();
  if (!response.ok || result.ok === false) throw new Error(result.error || 'Станция не применила настройку');
  return result;
}

function connection(connected) {
  online = connected;
  $('connection').textContent = connected ? 'На связи' : 'Нет связи';
  $('connection').classList.toggle('online', connected);
  document.querySelectorAll('[data-mode], [data-controller], input, select, #volumeUp, #volumeDown, #showLauncher').forEach(el => {
    el.disabled = !connected || busy || (el.hasAttribute('data-mode') && state?.controller !== 'openio');
  });
  syncSdkControls();
  syncDisplayLeaseControls();
  syncBluetooth();
  syncAlice();
  if (connected && activePage === 'settings' && !aliceApps && !aliceLoadFailed) loadAlice();
  if (!connected) $('previewState').textContent = 'Нет связи · последний кадр';
}

const btDraft = new Set();
let btPending = '';
const btLabels = { receiver: 'Приёмник', sender: 'Отправитель' };
function syncBluetooth() {
  const bt = state?.bluetooth;
  const blocked = !online || busy || !state?.root || !bt?.supported || !bt.enabled || bt.busy || !!btPending;
  document.querySelectorAll('[data-bt-mode]').forEach(button => {
    const selected = button.dataset.btMode === bt?.mode;
    button.setAttribute('aria-pressed', String(selected));
    button.disabled = blocked || (selected && bt.name === bt[`${bt.mode}_name`]);
  });
  for (const [id, key] of [['btReceiver', 'receiver_name'], ['btSender', 'sender_name']]) {
    $(id).disabled = blocked;
    if (!btDraft.has(id)) field(id, bt?.[key] || '');
  }
  $('btSave').disabled = blocked || !btDraft.size;
  const sender = bt?.mode === 'sender';
  $('btPair').disabled = blocked || !bt?.mode || (!sender && bt.discoverable);
  $('btPair').textContent = sender ? 'Открыть сопряжение на ТВ' : bt?.discoverable ? 'Станция видна' : 'Показать на 2 минуты';
  $('btPairHint').textContent = sender
    ? 'Включите ТВ, переведите наушники или колонку в режим сопряжения и выберите устройство пультом.'
    : 'Выберите Станцию в настройках Bluetooth телефона. Если появится код, подтвердите его на ТВ.';
  const link = bt?.receiving ? 'Принимает звук' : bt?.audio_output ? 'Выход Bluetooth подключён'
    : bt?.connected ? (sender ? 'Устройство подключено, выход не выбран' : 'Источник подключён') : 'Нет аудиосоединения';
  $('btState').textContent = btPending || (bt?.busy ? 'Проверяем Bluetooth…'
    : !bt?.supported || !state?.root ? 'Управление Bluetooth недоступно'
    : !bt.enabled ? 'Bluetooth выключен'
    : bt.mode ? `${btLabels[bt.mode]} · ${bt.name} · ${link}` : 'Режим не определён');
  if (bt?.error && !btPending) showBluetoothError(bt.error);
}

function showBluetoothError(message) {
  $('btError').textContent = message;
  $('btError').hidden = !message;
}

async function applyBluetooth(mode, pair = false) {
  if (!online || busy || btPending) return;
  const body = pair ? { action: 'pair' } : mode ? { mode } : {};
  if (!mode && !pair) {
    for (const [id, key] of [['btReceiver', 'receiver_name'], ['btSender', 'sender_name']]) {
      if (!btDraft.has(id)) continue;
      const name = $(id).value.trim();
      if (!name || new TextEncoder().encode(name).length > 248) {
        showBluetoothError('Введите имя длиной от 1 до 248 байт UTF-8.');
        $(id).focus();
        return;
      }
      body[key] = name;
    }
  }
  btPending = pair ? 'Готовим сопряжение…' : mode ? `Включаем режим «${btLabels[mode]}»…` : 'Сохраняем имена…';
  showBluetoothError('');
  syncBluetooth();
  try {
    const confirmed = await request('/api/bluetooth', body);
    revision++;
    state.bluetooth = confirmed;
    if (!mode && !pair) btDraft.clear();
  } catch (error) {
    showBluetoothError(error.message);
  } finally {
    btPending = '';
    syncBluetooth();
  }
}

document.querySelectorAll('[data-bt-mode]').forEach(button => button.addEventListener('click', () => applyBluetooth(button.dataset.btMode)));
$('btPair').addEventListener('click', () => applyBluetooth(null, true));
$('btNames').addEventListener('input', event => {
  btDraft.add(event.target.id);
  showBluetoothError('');
  syncBluetooth();
});
$('btNames').addEventListener('submit', event => {
  event.preventDefault();
  applyBluetooth();
});

let aliceApps = null;
let alicePending = false;
let aliceLoadFailed = false;
let aliceDirty = false;
function aliceMessage(message, failed = false) {
  $('aliceMessage').textContent = message;
  $('aliceMessage').classList.toggle('failed', failed);
}

function aliceOptions(select, options, value, empty) {
  select.replaceChildren(new Option(empty, ''));
  for (const [label, key] of options) select.add(new Option(label, key));
  if (value && !options.some(([, key]) => key === value)) select.add(new Option(`Недоступно · ${value}`, value));
  select.value = value || '';
}

function fillAliceActivities(value = '') {
  const app = aliceApps.find(item => item.package === $('aliceApp').value);
  if (app && value.startsWith('.')) value = app.package + value;
  const items = (app?.activities || []).map(name => [name.startsWith(app.package + '.') ? name.slice(app.package.length) : name, name]);
  aliceOptions($('aliceActivity'), items, value, 'Выберите Activity');
}

function fillAliceApps(pkg = '', activity = '') {
  const type = $('aliceType').value;
  const items = aliceApps.filter(app => type === 'app' ? app.launchable : type !== 'activity' || app.activities.length)
    .map(app => [app.label + ' · ' + app.package, app.package]);
  aliceOptions($('aliceApp'), items, pkg, type === 'intent' ? 'Определить по Intent' : 'Выберите приложение');
  fillAliceActivities(activity);
}

function syncAlice() {
  const type = $('aliceType').value;
  const disabled = !online || busy || alicePending || !aliceApps;
  $('aliceReload').disabled = !online || busy || alicePending;
  $('aliceAppRow').hidden = type === 'none';
  $('aliceActivityRow').hidden = type !== 'activity';
  $('aliceDeliveryRow').hidden = $('aliceIntentRow').hidden = type !== 'intent';
  const delivery = $('aliceDelivery').value;
  $('aliceServiceHint').hidden = !['service', 'foreground_service'].includes(delivery);
  $('aliceServiceHint').textContent = delivery === 'foreground_service'
    ? 'Используйте только для служб, которые сами показывают уведомление через startForeground().'
    : 'Android может запретить запуск обычной службы, если приложение в фоне.';
  for (const el of $('aliceForm').querySelectorAll('input,select')) el.disabled = disabled || el.closest('.form-row').hidden;
  $('aliceApp').required = type === 'activity' || type === 'app';
  $('aliceActivity').required = type === 'activity';
  $('aliceIntent').required = type === 'intent';
  $('alicePackage').textContent = $('aliceApp').value;
  $('aliceClass').textContent = $('aliceActivity').value;
  $('aliceSave').disabled = disabled || !aliceDirty;
  $('aliceTest').disabled = disabled || type === 'none';
  $('aliceHint').textContent = state?.controller !== 'openio' ? 'Назначение заработает при управлении OpenIO.'
    : !state.sdk.stop_requested ? 'При запущенном штатном io он тоже может обработать кнопку на корпусе.'
    : 'Настройка относится к кнопке на корпусе. Кнопка пульта работает отдельно.';
}

async function loadAlice() {
  if (alicePending) return;
  alicePending = true;
  syncAlice();
  try {
    const {apps, target} = await request('/api/alice/button?choices=1');
    aliceApps = apps;
    aliceLoadFailed = false;
    if (aliceDirty) fillAliceApps($('aliceApp').value, $('aliceActivity').value);
    else {
      $('aliceType').value = target.type;
      $('aliceDelivery').value = target.delivery;
      $('aliceIntent').value = target.intent;
      fillAliceApps(target.package, target.activity);
    }
    aliceMessage(aliceDirty ? 'Изменения ещё не сохранены.' : '«Проверить запуск» выполнит действие один раз без сохранения.');
  } catch (error) {
    aliceLoadFailed = true;
    aliceMessage(error.message, true);
  } finally {
    alicePending = false;
    syncAlice();
  }
}

async function applyAlice(test) {
  if (!online || busy || alicePending || !$('aliceForm').reportValidity()) return;
  const type = $('aliceType').value;
  const body = {type};
  if (type !== 'none') body.package = $('aliceApp').value;
  if (type === 'activity') body.activity = $('aliceActivity').value;
  if (type === 'intent') Object.assign(body, {intent: $('aliceIntent').value.trim(), delivery: $('aliceDelivery').value});
  alicePending = true;
  syncAlice();
  try {
    await request('/api/alice/button' + (test ? '/test' : ''), body);
    if (!test) aliceDirty = false;
    aliceMessage(test ? 'Команда отправлена. Назначение кнопки не изменилось.' : 'Действие сохранено.');
  } catch (error) { aliceMessage(error.message, true); }
  finally { alicePending = false; syncAlice(); }
}

$('aliceForm').addEventListener('input', event => {
  if (event.target.id === 'aliceType') {
    const pkg = $('aliceApp').value;
    fillAliceApps($('aliceType').value !== 'app' || aliceApps.some(app => app.package === pkg && app.launchable) ? pkg : '');
  }
  if (event.target.id === 'aliceApp') fillAliceActivities();
  aliceDirty = true;
  aliceMessage('Изменения ещё не сохранены.');
  syncAlice();
});
$('aliceForm').addEventListener('submit', event => { event.preventDefault(); applyAlice(false); });
$('aliceTest').addEventListener('click', () => applyAlice(true));
$('aliceReload').addEventListener('click', loadAlice);

function syncSdkControls() {
  document.querySelectorAll('[data-sdk-action]').forEach(button => {
    const sdk = state?.sdk;
    const blocked = !online || busy || !state?.root || !sdk;
    button.disabled = blocked || (button.dataset.sdkAction === 'start' && sdk?.running && !sdk?.stop_requested);
  });
  const resume = $('sdkResume');
  const sdk = state?.sdk;
  resume.hidden = !sdk?.frozen;
  resume.disabled = !online || busy || !state?.root || state?.controller !== 'stock' || !sdk?.frozen;
}

function syncDisplayLeaseControls() {
  const external = state?.display?.external;
  const blocked = !online || busy || !state?.root || state?.controller !== 'openio';
  $('displayLeaseAcquire').disabled = blocked || !state?.takeover || !!external?.active;
  $('displayLeaseRelease').disabled = blocked || !external?.active || !!external.revocation_requested;
}

function field(id, value, isCheck = false, force = false) {
  if (!force && (editing.has(id) || document.activeElement === $(id))) return;
  if (isCheck) $(id).checked = value;
  else $(id).value = value;
}

function render(status, force = false) {
  state = status;
  const r = status.render;
  const stock = status.controller === 'stock';
  const external = status.display.external?.active ? status.display.external : null;
  const sound = status.auto.detection === 'sound';
  const volume = Math.round(status.audio.volume * 100);
  document.querySelectorAll('[data-mode]').forEach(el => el.setAttribute('aria-pressed', String(el.dataset.mode === status.mode)));
  document.querySelectorAll('[data-controller]').forEach(el => el.setAttribute('aria-pressed', String(el.dataset.controller === status.controller)));
  $('activeMode').textContent = stock ? 'Штатный io' : status.mode === 'auto' ? `Авто · ${titles[status.mode_effective] || status.mode_effective}` : titles[status.mode] || status.mode;
  $('ownerHint').textContent = stock ? 'Экран, кольцо и кнопки обслуживает штатный io. Панель OpenIO остаётся на связи.' : 'Экраном и кольцом управляет OpenIO. Штатные системные службы и запуск приложений продолжают работать.';
  if (external) $('ownerHint').textContent = `Экран и кольцо временно переданы ${external.owner}. Автоматический возврат через ${Math.ceil(external.remaining_ms / 1000)} сек. Защита от штатного io работает.`;
  $('displayLeaseState').textContent = external ? `${Math.floor(Math.ceil(external.remaining_ms / 1000) / 60)}:${String(Math.ceil(external.remaining_ms / 1000) % 60).padStart(2, '0')} до возврата` : stock ? 'Под управлением штатного io' : 'Под управлением OpenIO';
  $('displayLeaseHint').textContent = external
    ? external.revocation_requested
      ? `Ждём, пока ${external.owner} закроет экран и кольцо. Затем OpenIO восстановит выбранный режим.`
      : `${external.owner === 'web-panel' ? 'Вывод освобождён из веб-панели' : `Вывод передан ${external.owner}`}. Экран и кольцо вернутся автоматически. Кнопка «Вернуть управление» запросит досрочный возврат.`
    : 'OpenIO временно прекращает вывод на экран и кольцо. Защита от штатного io остаётся включённой. Через пять минут вывод вернётся автоматически.';
  syncDisplayLeaseControls();
  $('modeHint').textContent = stock ? 'Переключите управление на OpenIO, чтобы выбрать режим.' : status.auto.detection === 'sound' ? `Авто: ${status.auto.start_ms / 1000} сек. звука → визуализатор; ${status.auto.silence_ms / 1000} сек. тишины → часы.` : 'Авто: воспроизведение → визуализатор; пауза или остановка → часы.';
  field('autoDetection', status.auto.detection, false, force);
  field('silenceSeconds', status.auto.silence_ms / 1000, false, force);
  field('startSeconds', status.auto.start_ms / 1000, false, force);
  $('silenceRow').hidden = !sound;
  $('startRow').hidden = !sound;
  $('detectionHint').textContent = sound ? 'Визуализатор включается только после продолжительного звука. Время ожидания звука и тишины задаётся отдельно.' : 'Визуализатор включается при воспроизведении. Открытый плеер на паузе его не включает.';
  field('clockSize', r.clock_size, false, force);
  field('clockRingEnabled', r.clock_ring_enabled, true, force);
  field('visualizerRingEnabled', r.visualizer_ring_enabled, true, force);
  field('visualizerStyle', status.selection.visualizer, false, force);
  field('ringColor', r.ring_color, false, force);
  $('ringColorValue').textContent = r.ring_color;
  for (const [id, value] of [['screenBrightness', r.screen_brightness], ['ringBrightness', r.ring_brightness]]) {
    field(id, value, false, force);
    if (!editing.has(id)) $(`${id}Value`).textContent = `${value} %`;
  }
  field('sensitivity', r.scope_sensitivity, false, force);
  if (!editing.has('sensitivity')) $('sensitivityValue').textContent = `${r.scope_sensitivity.toFixed(2).replace(/0+$/, '').replace(/\.$/, '')}×`;
  // Keep old saved values selectable rather than silently showing another value.
  for (const [id, value, unit] of [['fps', r.scope_fps, 'кадров/с'], ['smooth', r.scope_smooth, 'мс']]) {
    if (!Array.from($(id).options).some(option => option.value === String(value))) $(id).add(new Option(`${value} ${unit}`, value));
    field(id, value, false, force);
  }
  field('volume', volume, false, force);
  if (!editing.has('volume')) $('volumeValue').textContent = volume;
  field('volumeFeedback', status.general.ring_volume.anim, true, force);
  field('mediaAnimations', status.media_anim.enabled, true, force);
  field('micPassthrough', status.general.mic_passthrough, true, force);
  $('microphoneState').textContent = status.mic.muted === true ? 'Выключен переключателем' : status.mic.muted !== false ? 'Состояние неизвестно' : status.mic.system_muted === true ? 'Выключен в Android' : status.mic.active ? 'Для приложений Android' : status.mic.passthrough ? (stock ? 'Ожидает управления OpenIO' : 'Передача недоступна') : 'Включён';
  $('microphoneHint').textContent = status.mic.error || (status.mic.active ? 'Микрофон доступен приложениям с разрешением на запись. Аппаратный переключатель выключает микрофон для всех приложений.' : status.mic.passthrough ? 'Запрос на передачу сохранён. Подключение микрофона проверяется при управлении OpenIO.' : 'Включите передачу для голосового поиска и записи в приложениях Android.');
  $('audioState').textContent = stock ? 'Обработку звука выполняет штатный io' : status.audio.capture ? `Выходной звук подключён${sound && status.mode === 'auto' ? ' · обнаружение по звуку' : ''}` : status.audio.capture_pending ? 'Подключение выходного звука…' : 'Выходной звук сейчас не анализируется';
  $('previewState').textContent = stock ? 'Штатный io · в реальном времени' : 'В реальном времени';
  $('deviceState').textContent = stock ? 'Штатный io' : external && status.takeover ? 'Вывод передан приложению' : status.takeover && status.display.started && status.input.started ? 'OpenIO работает' : 'Нет управления';
  $('stockState').textContent = status.sdk.frozen ? 'Приостановлен' : status.sdk.running ? (status.sdk.display_suppressed ? 'Работает · экран у OpenIO' : 'Работает') : 'Не запущен';
  const sdkPids = status.sdk.pids || [];
  $('sdkProcessState').textContent = status.sdk.stop_requested
    ? `Остановлен · watchdog ${status.sdk.stop_watchdog_running ? 'работает' : 'недоступен'}`
    : status.sdk.running
    ? `${status.sdk.frozen ? 'Приостановлен' : 'Работает'} · PID ${sdkPids.join(', ') || '—'}`
    : 'Не запущен';
  $('sdkProcessHint').textContent = status.sdk.stop_requested
    ? 'Watchdog проверяет процесс каждые 100 мс и завершает его при повторном запуске. «Запустить» отключает watchdog и возвращает штатный io.'
    : 'Остановка доступна при любом управлении экраном и включает watchdog. При завершении OpenIO штатный io снова запускается.';
  syncSdkControls();
  $('playbackState').textContent = stock ? 'Под управлением штатного io' : !status.auto.enabled ? 'Ручной режим' : status.auto.playing ? (sound ? 'Есть звук' : 'Воспроизведение') : (sound ? 'Тишина' : 'Пауза / остановка');
  if (!stock && status.auto.enabled && sound && !status.auto.playing && status.auto.signal_rms > 0.001) {
    const remaining = Math.max(0, status.auto.start_ms - status.auto.sound_for_ms) / 1000;
    $('playbackState').textContent = `Звук · ожидание ${remaining.toFixed(1)} сек.`;
  }
  $('detectionState').textContent = sound ? `По звуку · ожидание ${status.auto.start_ms / 1000} сек.` : 'По воспроизведению';
  $('rootState').textContent = status.root ? 'Разрешён' : 'Недоступен';
  const minutes = Math.floor(status.uptime_ms / 60000);
  $('uptime').textContent = minutes < 1 ? 'Меньше минуты' : minutes < 60 ? `${minutes} мин.` : `${Math.floor(minutes / 60)} ч. ${minutes % 60} мин.`;
  $('statusVolume').textContent = `${volume} %`;
  $('statusRing').textContent = stock ? 'Экран и кольцо штатного io' : `Экран ${r.screen_brightness} % · Кольцо ${r.ring_enabled ? `${r.ring_brightness} %` : 'выкл.'}`;
  $('version').textContent = status.version;
  $('stationAddress').textContent = status.ip;
  const issues = [];
  if (status.controller_error) issues.push(`Управление OpenIO недоступно: ${status.controller_error}`);
  if (status.mic.error) issues.push(`Микрофон: ${status.mic.error}`);
  if (!stock) {
    if (!status.display.started && !external) issues.push('Нет доступа к экрану Станции. Проверьте root-доступ OpenIO.');
    if (!status.input.started) issues.push('Не удалось подключить кольцо и пульт.');
    if (!status.takeover) issues.push('OpenIO не получил управление у штатного io. Проверьте root-доступ.');
    if (status.general.master && (status.mode_effective === 'oscilloscope' || (status.auto.enabled && sound)) && !status.audio.capture && status.audio.input_error) issues.push(`Не удалось получить звук: ${status.audio.input_error}. Повторное подключение…`);
  }
  $('error').textContent = issues.join(' ');
  $('error').hidden = !issues.length;
}

async function refresh() {
  const started = revision;
  const status = await request('/api/status');
  if (started !== revision) return;
  render(status);
  connection(true);
}

async function change(path, body) {
  if (!online || busy) return;
  busy = true;
  revision++;
  connection(online);
  try {
    await request(path, body);
    editing.clear();
    await refresh();
    $('toast').textContent = 'Сохранено';
    $('toast').hidden = false;
    clearTimeout(toastTimer);
    toastTimer = setTimeout(() => { $('toast').hidden = true; }, 1500);
  } catch (error) {
    editing.clear();
    try { await refresh(); } catch { /* Keep the last confirmed status if unreachable. */ }
    if (state) render(state, true);
    $('error').textContent = `Не удалось применить: ${error.message}.`;
    $('error').hidden = false;
  } finally {
    busy = false;
    connection(online);
  }
}

document.querySelectorAll('[data-mode]').forEach(button => button.addEventListener('click', async () => {
  if (state && !state.general.master) {
    await change('/api/general', { master: true });
    if (!state.general.master) return;
  }
  await change('/api/mode', { mode: button.dataset.mode });
}));
document.querySelectorAll('[data-controller]').forEach(button => button.addEventListener('click', () => change('/api/controller', { controller: button.dataset.controller })));
$('displayLeaseAcquire').addEventListener('click', () => change('/api/display/lease', { action: 'acquire' }));
$('displayLeaseRelease').addEventListener('click', () => change('/api/display/lease', { action: 'release' }));
document.querySelectorAll('[data-sdk-action]').forEach(button => button.addEventListener('click', async () => {
  await change('/api/sdk/process', { action: button.dataset.sdkAction });
}));
$('sdkResume').addEventListener('click', () => change('/api/controller', { controller: 'stock' }));
$('autoDetection').addEventListener('change', () => change('/api/auto', { detection: $('autoDetection').value }));
for (const [id, key] of [['startSeconds', 'start_ms'], ['silenceSeconds', 'silence_ms']]) {
  $(id).addEventListener('input', () => editing.add(id));
  $(id).addEventListener('change', () => {
    if (!$(id).reportValidity() || !$(id).value) return;
    change('/api/auto', { [key]: Math.round(Number($(id).value) * 1000) });
  });
}
for (const id of ['volume', 'sensitivity', 'screenBrightness', 'ringBrightness']) {
  $(id).addEventListener('input', () => {
    editing.add(id);
    $(`${id}Value`).textContent = id === 'volume' ? $(id).value : `${$(id).value}${id === 'sensitivity' ? '×' : ' %'}`;
  });
}
$('volume').addEventListener('change', () => change('/api/volume', { value: Number($('volume').value) / 100 }));
$('volumeDown').addEventListener('click', () => change('/api/volume', { value: Math.max(0, state.audio.volume_level - 1) / state.audio.volume_max }));
$('volumeUp').addEventListener('click', () => change('/api/volume', { value: Math.min(state.audio.volume_max, state.audio.volume_level + 1) / state.audio.volume_max }));
$('clockSize').addEventListener('change', () => change('/api/clock', { size: $('clockSize').value }));
$('clockRingEnabled').addEventListener('change', () => change('/api/render', { clock_ring_enabled: $('clockRingEnabled').checked }));
$('visualizerRingEnabled').addEventListener('change', () => change('/api/render', { visualizer_ring_enabled: $('visualizerRingEnabled').checked }));
$('visualizerStyle').addEventListener('change', () => change('/api/screen', { type: 'visualizer', provider: $('visualizerStyle').value }));
$('ringColor').addEventListener('change', () => change('/api/render', { ring_color: $('ringColor').value }));
$('screenBrightness').addEventListener('change', () => change('/api/render', { screen_brightness: Number($('screenBrightness').value) }));
$('ringBrightness').addEventListener('change', () => change('/api/render', { ring_brightness: Number($('ringBrightness').value) }));
$('sensitivity').addEventListener('change', () => change('/api/render', { scope_sensitivity: Number($('sensitivity').value) }));
$('fps').addEventListener('change', () => change('/api/render', { scope_fps: Number($('fps').value) }));
$('smooth').addEventListener('change', () => change('/api/render', { scope_smooth: Number($('smooth').value) }));
$('volumeFeedback').addEventListener('change', () => change('/api/general', { ring_volume_anim: $('volumeFeedback').checked }));
$('mediaAnimations').addEventListener('change', () => change('/api/media-anim', { enabled: $('mediaAnimations').checked }));
$('micPassthrough').addEventListener('change', () => change('/api/general', { mic_passthrough: $('micPassthrough').checked }));
$('showLauncher').addEventListener('click', () => change('/api/icon?visible=true', {}));

// Framebuffer values are linear LED drive levels, already scaled by the
// station's brightness. Encode for a browser display so 5% remains visible;
// preserve intermediate shades and zero without normalizing each frame.
function previewColor(bytes, offset) {
  return `rgb(${bytes.slice(offset, offset + 3).map(value => {
    const linear = value / 255;
    return Math.round(255 * (linear <= 0.0031308 ? linear * 12.92 : 1.055 * linear ** (1 / 2.4) - 0.055));
  }).join(',')})`;
}

function drawMatrix(bytes) {
  const ctx = $('matrix').getContext('2d');
  ctx.clearRect(0, 0, 500, 320);
  for (let i = 0; i < 400; i++) {
    ctx.fillStyle = previewColor(bytes, i * 3);
    ctx.fillRect((i % 25) * 20 + 1, Math.floor(i / 25) * 20 + 1, 18, 18);
  }
}

function drawRing(bytes) {
  const ctx = $('ring').getContext('2d');
  ctx.clearRect(0, 0, 240, 240);
  for (let i = 0; i < 24; i++) {
    const angle = (i / 24) * Math.PI * 2 - Math.PI / 2;
    ctx.fillStyle = previewColor(bytes, i * 3);
    ctx.beginPath();
    ctx.arc(120 + Math.cos(angle) * 94, 120 + Math.sin(angle) * 94, 7, 0, Math.PI * 2);
    ctx.fill();
  }
}

async function preview() {
  if (!document.hidden && online && activePage === 'overview') {
    try {
      const results = await Promise.all(['/api/frame.rgb', '/api/ring.rgb'].map(async path => {
        const response = await fetch(path, { cache: 'no-store', signal: AbortSignal.timeout(4000) });
        if (!response.ok) throw new Error('preview');
        return Array.from(new Uint8Array(await response.arrayBuffer()));
      }));
      if (results[0].length === 1200) drawMatrix(results[0]);
      if (results[1].length === 72) drawRing(results[1]);
    } catch { $('previewState').textContent = 'Предпросмотр недоступен'; }
  }
  setTimeout(preview, state?.mode_effective === 'oscilloscope' ? 180 : 700);
}

function connectEvents() {
  events = new EventSource('/api/events');
  // Input notifications are deliberately limited
  // to the relevant keys; there is no full log or developer console in the UI.
  const inputNames = ['volume_up', 'volume_down', 'remote_play_pause', 'remote_next', 'remote_previous', 'remote_home', 'remote_ok', 'remote_back', 'remote_up', 'remote_down', 'remote_left', 'remote_right', 'remote_power'];
  const labels = { volume_up: 'Громкость +', volume_down: 'Громкость −', remote_play_pause: 'Пауза / воспроизведение', remote_next: 'Следующий трек', remote_previous: 'Предыдущий трек', remote_home: 'Домой', remote_ok: 'OK', remote_back: 'Назад', remote_up: 'Вверх', remote_down: 'Вниз', remote_left: 'Влево', remote_right: 'Вправо', remote_power: 'Питание' };
  events.onmessage = event => {
    const data = JSON.parse(event.data);
    if (data.event === 'alice_launch' && data.source === 'button') {
      const message = data.ok ? 'Кнопка Алисы · команда отправлена' : data.error;
      $('lastInput').textContent = message;
      aliceMessage(message, !data.ok);
    }
    if (inputNames.includes(data.event)) $('lastInput').textContent = `${data.device === 'event2' ? 'Кольцо' : 'Пульт'} · ${labels[data.event]}`;
    if (['volume_changed', 'auto_mode', 'controller', 'mic_mute', 'mic_passthrough', 'sdk_process', 'media_anim_config', 'display_lease'].includes(data.event) && !busy) refresh().catch(() => connection(false));
  };
}

async function poll() {
  if (!document.hidden && !busy) {
    try { await refresh(); } catch {
      connection(false);
      $('error').textContent = 'Станция не отвечает. Подключение восстановится автоматически.';
      $('error').hidden = false;
    }
  }
  setTimeout(poll, 2000);
}

drawMatrix(new Array(1200).fill(0));
drawRing(new Array(72).fill(0));
navigate();
connectEvents();
poll();
preview();
