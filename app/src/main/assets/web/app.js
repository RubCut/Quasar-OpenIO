'use strict';

const $ = id => document.getElementById(id);
const titles = { auto: 'Авто', clock: 'Часы', oscilloscope: 'Визуализатор', off: 'Экран выключен' };
let state = null;
let online = false;
let busy = false;
let editing = new Set();
let toastTimer;
let events;
let activePage = 'status';
let revision = 0;

const pages = { status: 'Состояние', clock: 'Часы', visualizer: 'Визуализатор', volume: 'Громкость' };
function navigate(focus = false) {
  const page = location.hash.slice(1);
  activePage = Object.hasOwn(pages, page) ? page : 'status';
  document.querySelectorAll('[data-view]').forEach(el => { el.hidden = el.dataset.view !== activePage; });
  document.querySelectorAll('[data-page]').forEach(el => {
    if (el.dataset.page === activePage) el.setAttribute('aria-current', 'page');
    else el.removeAttribute('aria-current');
  });
  $('pageTitle').textContent = pages[activePage];
  $('breadcrumb').textContent = pages[activePage];
  document.title = `${pages[activePage]} · Quasar OpenIO`;
  if (focus) $('pageTitle').focus({ preventScroll: true });
}
window.addEventListener('hashchange', () => navigate(true));

async function request(path, body) {
  const response = await fetch(path, {
    method: body === undefined ? 'GET' : 'POST',
    headers: body === undefined ? {} : { 'Content-Type': 'application/json' },
    body: body === undefined ? undefined : JSON.stringify(body),
    cache: 'no-store',
    signal: AbortSignal.timeout(6000),
  });
  const result = await response.json();
  if (!response.ok || result.ok === false) throw new Error(result.error || 'Станция не применила настройку');
  return result;
}

function connection(connected) {
  online = connected;
  $('connection').textContent = connected ? 'На связи' : 'Нет связи';
  $('connection').classList.toggle('online', connected);
  document.querySelectorAll('[data-mode], input, select, #volumeUp, #volumeDown').forEach(el => { el.disabled = !connected || busy; });
  if (!connected) $('previewState').textContent = 'Нет связи · последний кадр';
}

function field(id, value, isCheck = false, force = false) {
  if (!force && (editing.has(id) || document.activeElement === $(id))) return;
  if (isCheck) $(id).checked = value;
  else $(id).value = value;
}

function render(status, force = false) {
  state = status;
  const r = status.render;
  const volume = Math.round(status.audio.volume * 100);
  document.querySelectorAll('[data-mode]').forEach(el => el.setAttribute('aria-pressed', String(el.dataset.mode === status.mode)));
  $('activeMode').textContent = status.mode === 'auto' ? `Авто · ${titles[status.mode_effective] || status.mode_effective}` : titles[status.mode] || status.mode;
  field('clockSize', r.clock_size, false, force);
  field('clockRingEnabled', r.clock_ring_enabled, true, force);
  field('visualizerRingEnabled', r.visualizer_ring_enabled, true, force);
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
  $('audioState').textContent = status.mode_effective !== 'oscilloscope' ? 'Включится вместе с визуализатором' : status.audio.capture ? `Звук подключён · ${r.scope_fps_actual} кадров/с` : 'Звук недоступен';
  $('previewState').textContent = status.display.started ? 'Живой предпросмотр' : 'Экран недоступен';
  $('deviceState').textContent = status.takeover && status.display.started && status.input.started ? 'OpenIO работает' : 'Оборудование недоступно';
  $('statusVolume').textContent = `${volume} %`;
  $('statusRing').textContent = `Часы: ${r.clock_ring_enabled ? 'вкл.' : 'выкл.'} · Визуализатор: ${r.visualizer_ring_enabled ? 'вкл.' : 'выкл.'}`;
  $('version').textContent = status.version;
  const issues = [];
  if (!status.display.started) issues.push('Нет доступа к экрану Станции. Проверьте root-доступ OpenIO.');
  if (!status.input.started) issues.push('Не удалось подключить кольцо и пульт.');
  if (!status.takeover) issues.push('OpenIO не получил управление у штатного io. Проверьте root-доступ.');
  if (status.mode_effective === 'oscilloscope' && !status.audio.capture) issues.push(`Не удалось получить звук: ${status.audio.input_error || 'источник недоступен'}.`);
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
    if (state) render(state, true);
    $('error').textContent = `Не удалось сохранить: ${error.message}.`;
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
$('ringColor').addEventListener('change', () => change('/api/render', { ring_color: $('ringColor').value }));
$('screenBrightness').addEventListener('change', () => change('/api/render', { screen_brightness: Number($('screenBrightness').value) }));
$('ringBrightness').addEventListener('change', () => change('/api/render', { ring_brightness: Number($('ringBrightness').value) }));
$('sensitivity').addEventListener('change', () => change('/api/render', { scope_sensitivity: Number($('sensitivity').value) }));
$('fps').addEventListener('change', () => change('/api/render', { scope_fps: Number($('fps').value) }));
$('smooth').addEventListener('change', () => change('/api/render', { scope_smooth: Number($('smooth').value) }));
$('volumeFeedback').addEventListener('change', () => change('/api/general', { ring_volume_anim: $('volumeFeedback').checked }));

function drawMatrix(bytes) {
  const ctx = $('matrix').getContext('2d');
  ctx.clearRect(0, 0, 500, 320);
  for (let i = 0; i < 400; i++) {
    const rgb = bytes.slice(i * 3, i * 3 + 3);
    ctx.fillStyle = rgb.some(v => v > 0) ? `rgb(${rgb.join(',')})` : '#19231d';
    ctx.beginPath();
    ctx.arc((i % 25) * 20 + 10, Math.floor(i / 25) * 20 + 10, 5.5, 0, Math.PI * 2);
    ctx.fill();
  }
}

function drawRing(bytes) {
  const ctx = $('ring').getContext('2d');
  ctx.clearRect(0, 0, 240, 240);
  for (let i = 0; i < 24; i++) {
    const angle = (i / 24) * Math.PI * 2 - Math.PI / 2;
    const rgb = bytes.slice(i * 3, i * 3 + 3);
    ctx.fillStyle = rgb.some(v => v > 0) ? `rgb(${rgb.join(',')})` : '#303c34';
    ctx.beginPath();
    ctx.arc(120 + Math.cos(angle) * 94, 120 + Math.sin(angle) * 94, 7, 0, Math.PI * 2);
    ctx.fill();
  }
}

async function preview() {
  if (!document.hidden && online && activePage === 'status') {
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
    if (inputNames.includes(data.event)) $('lastInput').textContent = `${data.device === 'event2' ? 'Кольцо' : 'Пульт'} · ${labels[data.event]}`;
    if (data.event === 'volume_changed' && !busy) refresh().catch(() => connection(false));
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
