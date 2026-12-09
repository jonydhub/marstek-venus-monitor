const $ = id => document.getElementById(id);
const TOKEN_KEY = 'marstek_api_token';
function readToken() { try { return localStorage.getItem(TOKEN_KEY) || ''; } catch (e) { return ''; } }
function saveToken(value) { try { value ? localStorage.setItem(TOKEN_KEY, value) : localStorage.removeItem(TOKEN_KEY); } catch (e) { /* private mode */ } }
(function bootstrapToken() {
  // One-time bootstrap: open /?token=XXXX (or #token=XXXX) once, the token moves to localStorage.
  const url = new URL(window.location.href);
  const fromHash = new URLSearchParams(url.hash.replace(/^#/, '')).get('token');
  const token = url.searchParams.get('token') || fromHash;
  if (!token) return;
  saveToken(token.trim());
  url.searchParams.delete('token'); url.hash = '';
  window.history.replaceState(null, '', url.pathname + url.search);
})();
async function apiFetch(path) {
  const token = readToken();
  const headers = token ? {Authorization: `Bearer ${token}`} : {};
  return fetch(path, {cache: 'no-store', headers});
}
function showTokenForm(failed) {
  const form = $('token-form'); if (!form) return;
  form.hidden = false;
  $('token-error').hidden = !failed;
  $('token-input').focus();
}
$('token-form')?.addEventListener('submit', event => {
  event.preventDefault();
  saveToken($('token-input').value.trim());
  $('token-form').hidden = true;
  refresh();
});
const history = [];
const MAX_POINTS = 90;
const labels = {
  'Wifi.GetStatus': 'Wi‑Fi', 'BLE.GetStatus': 'Bluetooth', 'Bat.GetStatus': 'Батарея',
  'ES.GetStatus': 'Енергосистема', 'ES.GetMode': 'Режим', 'EM.GetStatus': 'Лічильник EM'
};
const ukMode = value => ({Auto:'Авто',AI:'ШІ',Manual:'Ручний',Passive:'Пасивний',UPS:'UPS',Ups:'UPS'})[value] || value || '—';
const yesNo = value => value === true ? 'Так' : value === false ? 'Ні' : value ?? '—';
const num = (value, unit = '') => value === null || value === undefined || value === '' ? '—' : `${value}${unit ? ` ${unit}` : ''}`;
function formatKwh(value) {
  const number = Number(value);
  return value === null || value === undefined || value === '' || !Number.isFinite(number)
    ? '—'
    : `${(number / 1000).toLocaleString('uk-UA', {minimumFractionDigits:2, maximumFractionDigits:2})} кВт·год`;
}
/** Today's energy «0,81 кВт·год», «≈ 0,15 кВт·год» when part of it is the capacity-trend estimate; '' without data. */
function todayKwh(wh, estimated) {
  const n = finiteOrNull(wh);
  if (n === null) return '';
  return `${estimated ? '≈\u00A0' : ''}${(n / 1000).toLocaleString('uk-UA', {minimumFractionDigits: 2, maximumFractionDigits: 2})}\u00A0кВт·год`;
}
function formatPowerKw(value) {
  const watts = Number(value);
  if (!Number.isFinite(watts)) return '—';
  const sign = watts > 0 ? '+' : watts < 0 ? '−' : '';
  return `≈ ${sign}${(Math.abs(watts) / 1000).toLocaleString('uk-UA', {minimumFractionDigits:2, maximumFractionDigits:2})} кВт`;
}
const safeText = value => value === null || value === undefined || value === '' ? '—' : String(value);
const good = method => method?.ok && method.data && typeof method.data === 'object' ? method.data : {};

function set(id, value) { const node = $(id); if (node) node.textContent = safeText(value); }
function renderMethodList(methods) {
  const root = $('method-list'); root.replaceChildren();
  for (const [name, label] of Object.entries(labels)) {
    const item = methods?.[name];
    const row = document.createElement('div'); row.className = 'method-row';
    const dot = document.createElement('i'); dot.className = `method-dot ${item?.ok ? 'ok' : 'bad'}`;
    const title = document.createElement('span'); title.textContent = label;
    const state = document.createElement('b'); state.textContent = item?.ok ? 'На зв’язку' : (item?.error === 'No response' ? 'Немає відповіді' : (item?.error || 'Очікування'));
    row.append(dot, title, state); root.append(row);
  }
}
function addPoint(es, bat) {
  history.push({t: Date.now(), backup:Number(es.offgrid_power), grid:Number(es.ongrid_power), soc:Number(bat.soc ?? es.bat_soc)});
  if (history.length > MAX_POINTS) history.shift();
  drawChart();
}
function drawChart() {
  const canvas = $('history-chart'); if (!canvas) return;
  const rect = canvas.getBoundingClientRect();
  if (!rect.width || !rect.height) return;
  const ratio = window.devicePixelRatio || 1;
  canvas.width = Math.round(rect.width * ratio); canvas.height = Math.round(rect.height * ratio);
  const ctx = canvas.getContext('2d'); ctx.scale(ratio, ratio);
  const w=rect.width,h=rect.height,p={l:36,r:12,t:14,b:22},cw=w-p.l-p.r,ch=h-p.t-p.b;
  ctx.clearRect(0,0,w,h);
  ctx.strokeStyle='rgba(176,193,217,.10)'; ctx.lineWidth=1;
  for(let i=0;i<4;i++){const y=p.t+ch*i/3;ctx.beginPath();ctx.moveTo(p.l,y);ctx.lineTo(w-p.r,y);ctx.stroke();}
  if(history.length<2){$('chart-empty').classList.remove('hidden');return;}
  $('chart-empty').classList.add('hidden');
  const finite = key => history.map(x=>x[key]).filter(Number.isFinite);
  const powerValues=[...finite('backup'),...finite('grid')];
  let min=Math.min(0,...powerValues), max=Math.max(100,...powerValues); if(max-min<50) max=min+50;
  const x=i=>p.l+cw*i/(history.length-1), yp=v=>p.t+ch-(v-min)/(max-min)*ch, ys=v=>p.t+ch-v/100*ch;
  const line=(key,color,mapper)=>{ctx.beginPath();let begun=false;history.forEach((pt,i)=>{if(!Number.isFinite(pt[key]))return;const xx=x(i),yy=mapper(pt[key]);if(!begun){ctx.moveTo(xx,yy);begun=true;}else ctx.lineTo(xx,yy);});ctx.strokeStyle=color;ctx.lineWidth=2;ctx.lineJoin='round';ctx.lineCap='round';ctx.stroke();};
  line('backup','#55dfc2',yp); line('grid','#ffb467',yp); line('soc','#ac9aff',ys);
  ctx.fillStyle='rgba(180,194,214,.55)';ctx.font='10px system-ui';ctx.fillText(`${Math.round(max)} Вт`,2,p.t+5);ctx.fillText(`${Math.round(min)} Вт`,2,h-p.b);
}
function formatDuration(seconds) {
  if (seconds === 0) return 'Готово';
  if (seconds === null || seconds === undefined || !Number.isFinite(Number(seconds))) return '—';
  const total = Math.max(1, Math.ceil(Number(seconds) / 60));
  const days = Math.floor(total / 1440), hours = Math.floor((total % 1440) / 60), minutes = total % 60;
  if (days) return `${days} д ${hours} год`;
  if (hours) return minutes ? `${hours} год ${minutes} хв` : `${hours} год`;
  return `${minutes} хв`;
}
/**
 * Big power next to the SOC — same rules as Android PowerBadges (keep in sync): «↓ 445 Вт» discharging, «↑ 1,1 кВт»
 * charging, «≈» when estimated; null when idle / no reading / under 10 W.
 */
function powerBadge(flow = {}) {
  const charging = flow.direction === 'charging';
  if (!flow.available || !(charging || flow.direction === 'discharging')) return null;
  const watts = Math.abs(Number(flow.power_w));
  if (!Number.isFinite(watts) || watts < 10) return null;
  const value = watts < 999.5 ? `${Math.round(watts)}\u00A0Вт` : `${(watts / 1000).toLocaleString('uk-UA', {minimumFractionDigits: 1, maximumFractionDigits: 1})}\u00A0кВт`;
  return {text: `${charging ? '↑' : '↓'}\u00A0${flow.estimated === false ? '' : '≈\u00A0'}${value}`, charging};
}
/**
 * «З мережі 2,1 кВт» under the hero status: battery charge + the backup load the UPS bypass passes through (server
 * grid_draw). Only with light and a pass-through part — charge alone is already the battery power. Same rules as
 * Android GridDrawText (keep in sync).
 */
function gridDrawText(data, lightState) {
  const d = data?.grid_draw;
  if (lightState !== 'on' || !d || d.w === null || d.passthrough_w === null) return '';
  const watts = Number(d.w), through = Number(d.passthrough_w);
  if (!Number.isFinite(watts) || !Number.isFinite(through) || through <= 0) return '';
  const value = watts < 999.5 ? `${Math.round(watts)}\u00A0Вт` : `${(watts / 1000).toLocaleString('uk-UA', {minimumFractionDigits: 1, maximumFractionDigits: 1})}\u00A0кВт`;
  return `З мережі ${value}`;
}
function renderBatteryFlow(flow = {}) {
  const badge = powerBadge(flow), badgeEl = $('soc-power');
  if (badgeEl) {
    badgeEl.hidden = !badge;
    badgeEl.textContent = badge ? badge.text : '';
    badgeEl.classList.toggle('charging', Boolean(badge?.charging));
  }
  const windowSeconds = Number(flow.window_seconds) || 0;
  const windowMinutes = Math.round(windowSeconds / 60);
  const measured = flow.estimated === false;
  set('battery-flow-window', measured ? 'Вимір · мережевий / резервний вихід' : flow.available ? `Вікно ${windowMinutes} хв · ${flow.sample_count} вим.` : `Збір даних · ${windowMinutes} хв`);
  set('battery-flow-basis', measured ? 'Виміряно на мережевому / резервному виході' : 'Середня потужність за трендом ємності (оцінка)');
  if (!flow.available) {
    set('battery-flow-power', '—');
    set('battery-flow-state', 'Батарея ↔ Venus E · збираю виміри');
    set('battery-flow-arrow', '↔');
    set('battery-state', 'Очікую середній потік');
    set('charge-eta', '—'); set('charge-eta-note', 'Очікую стабільний потік');
    set('discharge-eta', '—'); set('discharge-eta-note', 'Очікую стабільний потік');
    return;
  }
  const power = Number(flow.power_w) || 0;
  if (flow.direction === 'charging') {
    set('battery-flow-power', formatPowerKw(power));
    set('battery-flow-state', 'Venus E → батарея · заряд');
    set('battery-flow-arrow', '→');
    set('battery-state', 'Заряджається');
    set('charge-eta', formatDuration(flow.charge_eta_seconds));
    set('charge-eta-note', 'За поточним середнім темпом');
    set('discharge-eta', 'Не розряджається');
    set('discharge-eta-note', 'Зараз є зарядний потік');
  } else if (flow.direction === 'discharging') {
    set('battery-flow-power', formatPowerKw(power));
    set('battery-flow-state', 'Батарея → Venus E · розряд');
    set('battery-flow-arrow', '→');
    set('battery-state', 'Розряджається');
    set('charge-eta', 'Не заряджається');
    set('charge-eta-note', 'Зараз є розрядний потік');
    set('discharge-eta', formatDuration(flow.discharge_eta_seconds));
    set('discharge-eta-note', 'До резерву розряду (оцінка)');
  } else {
    set('battery-flow-power', '≈ 0,00 кВт');
    set('battery-flow-state', 'Батарея ↔ Venus E · очікування');
    set('battery-flow-arrow', '↔');
    set('battery-state', 'Очікування');
    set('charge-eta', '—'); set('charge-eta-note', 'Потік заряджання не виявлено');
    set('discharge-eta', '—'); set('discharge-eta-note', 'Потік розряджання не виявлено');
  }
}
function formatClock(iso) {
  if (!iso) return '—';
  const d = new Date(iso);
  if (Number.isNaN(d.getTime())) return '—';
  const time = d.toLocaleTimeString('uk-UA', {hour:'2-digit', minute:'2-digit', timeZone:'Europe/Kyiv'});
  const today = new Date().toLocaleDateString('uk-UA', {timeZone:'Europe/Kyiv'});
  const day = d.toLocaleDateString('uk-UA', {timeZone:'Europe/Kyiv'});
  return day === today ? time : `${d.toLocaleDateString('uk-UA', {day:'2-digit', month:'2-digit', timeZone:'Europe/Kyiv'})} ${time}`;
}
const finiteOrNull = value => value === null || value === undefined || value === '' || !Number.isFinite(Number(value)) ? null : Number(value);
const watts = value => { const n = finiteOrNull(value); return n === null ? '—' : `${Math.round(Math.abs(n))} Вт`; };
function outageSourceText(outage) {
  if (outage?.schedule_unavailable) return 'Графік недоступний — світло визначається за резервним виходом';
  if (!outage || outage.provider === 'off' || !outage.available) return 'Графік вимкнено';
  if (!outage.source_name) return 'Джерело недоступне';
  const fallback = outage.provider === 'auto' && Object.keys(outage.source_errors || {}).length;
  const name = outage.source === 'ua-outages' && outage.source_detail ? `${outage.source_detail} · ua-outages` : outage.source_name;
  return `${name}${fallback ? ' · резерв' : ''}${outage.source_stale ? ' · застаріле' : ''}`;
}
function autonomyBasisText(a) {
  if (a.load_basis === 'measured_backup_avg_10min') return `при середньому навантаженні ≈ ${Math.round(a.load_w)} Вт за останні 10 хв (вимір резервного виходу)`;
  if (a.load_basis === 'measured_backup_output') return `при поточному навантаженні ${Math.round(a.load_w)} Вт (вимір резервного виходу)`;
  if (a.load_basis === 'measured_average_24h') return `при середньому споживанні ${Math.round(a.load_w)} Вт (за 24 год)`;
  if (a.load_basis === 'configured_average') return `при заданому споживанні ${Math.round(a.load_w)} Вт`;
  if (a.load_basis === 'measured_discharge') return `при поточному розряді ≈ ${Math.round(a.load_w)} Вт (оцінка)`;
  return '';
}
function shortDuration(seconds) {
  const s = finiteOrNull(seconds);
  if (s === null) return '—';
  // «1 год», «2 год 5 хв», «1 хв», «0 хв» — full unit words, never «1г 0хв».
  const total = Math.round(s / 60), h = Math.floor(total / 60), m = total % 60;
  // No-break space keeps «11 год» / «35 хв» whole; a long value wraps between them instead of «11 год …».
  if (!h) return `${m}\u00A0хв`;
  return m ? `${h}\u00A0год ${m}\u00A0хв` : `${h}\u00A0год`;
}
const SVG_NS = 'http://www.w3.org/2000/svg';
function svgEl(name, attrs = {}, text) {
  const node = document.createElementNS(SVG_NS, name);
  for (const [k, v] of Object.entries(attrs)) node.setAttribute(k, String(v));
  if (text !== undefined) node.textContent = text;
  return node;
}
function floorPct(outage) { return finiteOrNull(outage?.autonomy?.floor_pct); }
/** Light state for the hero: ONLY from the backup output; a lost connection is never «світла нема». */
function lightView(data, fetchFailed) {
  const outage = data?.power_outage || {}, methods = data?.methods || {};
  const collected = data?.collected_at ? Date.parse(data.collected_at) : NaN;
  const interval = Number(data?.poll_interval_seconds) || 30;
  const stale = !Number.isFinite(collected) || Date.now() - collected > Math.max(180, interval * 6) * 1000;
  const noLink = fetchFailed || data?.connection?.lost || !methods['ES.GetStatus']?.ok || stale;
  const cur = outage.current_outage, now = Date.now();
  const scheduledNow = Boolean(cur && Date.parse(cur.start) <= now && Date.parse(cur.end) > now);
  if (noLink) return {state: 'nolink', title: 'Немає зв’язку з батареєю', hint: scheduledNow ? 'за графіком зараз відключення' : null};
  if (outage.grid_state === 'off') return {state: 'off', title: 'Світла нема', hint: null};
  if (outage.grid_state === 'on') return {state: 'on', title: 'Світло є', hint: null};
  return {state: 'unknown', title: 'Світло: —', hint: null};
}
function renderToday(today, backupWh) {
  const tiles = $('today-tiles'), note = $('today-note');
  if (tiles) tiles.hidden = !today;
  if (note) note.hidden = Boolean(today);
  today = today || {};
  set('today-charge', shortDuration(today.charge_seconds));
  set('today-discharge', shortDuration(today.discharge_seconds));
  set('today-outage', shortDuration(today.outage_seconds));
  // second line: energy in / out of the battery today (measured AC powers; «≈» = partly the capacity-trend estimate)
  const lines = {'today-charge-kwh': todayKwh(today.charge_wh, today.charge_estimated),
    'today-discharge-kwh': todayKwh(today.discharge_wh, today.discharge_estimated),
    'today-outage-kwh': finiteOrNull(today.outage_seconds) ? todayKwh(backupWh, false) : ''};
  for (const [id, text] of Object.entries(lines)) { const n = $(id); if (n) { n.textContent = text || '\u00A0'; } }
  const t = $('today-tiles');
  if (t) t.title = [today.charge_wh != null ? `Заряджено ${todayKwh(today.charge_wh, today.charge_estimated)}` : null,
    today.discharge_wh != null ? `Розряджено ${todayKwh(today.discharge_wh, today.discharge_estimated)}` : null].filter(Boolean).join(' · ');
}
function kyivMidnight(now = new Date()) {
  const parts = Object.fromEntries(new Intl.DateTimeFormat('en-CA', {timeZone: 'Europe/Kyiv', year: 'numeric', month: '2-digit', day: '2-digit', hour: '2-digit', minute: '2-digit', second: '2-digit', hourCycle: 'h23'}).formatToParts(now).map(p => [p.type, p.value]));
  const sinceMidnight = (Number(parts.hour) * 3600 + Number(parts.minute) * 60 + Number(parts.second)) * 1000;
  return now.getTime() - sinceMidnight - now.getMilliseconds();
}
function kyivHm(ms) { return new Date(ms).toLocaleTimeString('uk-UA', {hour: '2-digit', minute: '2-digit', timeZone: 'Europe/Kyiv'}); }
/** «6 год 30 хв», «17 год», «45 хв», «0 хв» (rounded to the minute). */
function spanText(ms) {
  const m = Math.max(0, Math.round(ms / 60000)), h = Math.floor(m / 60), r = m % 60;
  return h ? (r ? `${h} год ${r} хв` : `${h} год`) : `${r} хв`;
}
/** Total length of [{a, b}] after merging overlaps (ms). */
function unionMs(spans) {
  let total = 0, curA = null, curB = null;
  for (const s of spans.slice().sort((p, q) => p.a - q.a)) {
    if (curB === null || s.a > curB) { if (curB !== null) total += curB - curA; curA = s.a; curB = s.b; } else curB = Math.max(curB, s.b);
  }
  return curB === null ? total : total + curB - curA;
}
/**
 * Day totals under a schedule row — same rules as Android ScheduleDays.totals (keep in sync): definite windows merged,
 * «можливе» counted only where it does not overlap a definite window, «зі світлом» = the rest of the day.
 * «Без світла 6 год 30 хв · зі світлом 17 год 30 хв · ще можливе 2 год»; null for a day without any window.
 */
function scheduleTotals(clipped, dayMs) {
  if (!clipped.length) return null;
  const definite = clipped.filter(w => !w.maybe);
  const offMs = unionMs(definite);
  const maybeMs = unionMs(clipped) - offMs;
  const parts = [`Без світла ${spanText(offMs)}`, `зі світлом ${spanText(Math.max(0, dayMs - offMs - maybeMs))}`];
  if (maybeMs > 0) parts.push(`ще можливе ${spanText(maybeMs)}`);
  return parts.join(' · ');
}
/** Today / tomorrow (Kyiv) with windows clipped to each day; same rules as the Android ScheduleDays. */
function scheduleDays(outage = {}, nowMs = Date.now()) {
  const todayStart = kyivMidnight(new Date(nowMs));
  const tomorrowStart = kyivMidnight(new Date(todayStart + 26 * 3600 * 1000));
  const afterStart = kyivMidnight(new Date(tomorrowStart + 26 * 3600 * 1000));
  const dates = outage.schedule_dates || [];
  const isoDay = ms => new Date(ms).toLocaleDateString('en-CA', {timeZone: 'Europe/Kyiv'});
  return [[todayStart, tomorrowStart, true], [tomorrowStart, afterStart, false]].map(([start, end, isToday]) => {
    const clipped = (outage.windows || []).map(w => ({a: Math.max(Date.parse(w.start), start), b: Math.min(Date.parse(w.end), end), maybe: w.kind === 'maybe'}))
      .filter(w => Number.isFinite(w.a) && Number.isFinite(w.b) && w.b > w.a).sort((x, y) => x.a - y.a);
    const label = w => `${kyivHm(w.a)}–${w.b >= end ? '24:00' : kyivHm(w.b)}`;
    const published = Boolean(outage.available) && (dates.includes(isoDay(start)) || clipped.length > 0 || (!dates.length && outage.schedule_published && isToday));
    const definite = clipped.filter(w => !w.maybe).map(label), maybe = clipped.filter(w => w.maybe).map(label);
    const text = definite.length ? `Відключення ${definite.join(', ')}` : !published ? (isToday ? 'Графік не опубліковано' : 'Графік ще не опубліковано') : maybe.length ? 'Без точних відключень' : 'Без відключень';
    const totals = published ? scheduleTotals(clipped, end - start) : null;
    return {isToday, title: isToday ? 'Сьогодні' : 'Завтра', start, end, published, definite, maybe, text, totals,
      segments: clipped.map(w => ({a: (w.a - start) / (end - start), b: (w.b - start) / (end - start), maybe: w.maybe,
        from: kyivHm(w.a), to: w.b >= end ? '24:00' : kyivHm(w.b)})),
      now: isToday ? Math.max(0, Math.min(1, (nowMs - start) / (end - start))) : null, nowText: isToday ? kyivHm(nowMs) : null};
  });
}
/**
 * Time labels above a 0–24 h schedule bar — same rules as the Android ScheduleTimeLabels (keep in sync):
 * start label left-aligned to the block's left edge, end label right-aligned to its right edge, now label centred
 * on the marker, all clamped to [0, width]. A window whose two labels would touch gets one «07:00–13:00» centred
 * over the block; if that still collides it gets none (the text line lists it). Definite windows before «можливе»;
 * the now label is hidden inside a labelled window or on any collision. segments: [{a, b, maybe, from, to}] (0..1).
 */
function scheduleTimeLabels(segments, now, nowText, width, measure, gap = 4) {
  const placed = [], shown = [];
  const x = f => Math.max(0, Math.min(1, f)) * width;
  const at = (text, kind, leftOf) => { const w = measure(text); return {text, kind, w, left: Math.max(0, Math.min(Math.max(0, width - w), leftOf(w)))}; };
  const touches = (p, q) => p.left < q.left + q.w + gap && q.left < p.left + p.w + gap;
  const free = l => placed.every(p => !touches(p, l));
  // `priority` (optional, bigger first): the week rows label long outages before a short neighbour takes the room
  const ordered = (segments || []).filter(s => s.from && s.to && s.b > s.a).slice()
    .sort((p, q) => (p.maybe - q.maybe) || ((q.priority || 0) - (p.priority || 0)) || (p.a - q.a));
  for (const s of ordered) {
    const kind = s.kind || (s.maybe ? 'maybe' : 'off');
    if (s.label) {  // one fixed label («з 15:58», «до 00:15»): centred, else flush left / right over the block
      const pick = [at(s.label, kind, w => (x(s.a) + x(s.b)) / 2 - w / 2), at(s.label, kind, () => x(s.a)), at(s.label, kind, w => x(s.b) - w)].find(free);
      if (pick) { placed.push(pick); shown.push(s); }
      continue;
    }
    const from = at(s.from, kind, () => x(s.a)), to = at(s.to, kind, w => x(s.b) - w);
    if (!touches(from, to) && free(from) && free(to)) { placed.push(from, to); shown.push(s); continue; }
    // one «07:00–13:00» label: centred over the block, else flush with its left or right edge (a short neighbour's
    // label next to it must not push a long window's times off the bar)
    // a window from midnight continues yesterday's outage: «до 00:30» is shorter and says the same
    const text = s.from === '00:00' && s.to !== '24:00' ? `до ${s.to}` : `${s.from}–${s.to}`;
    const pick = [at(text, kind, w => (x(s.a) + x(s.b)) / 2 - w / 2), at(text, kind, () => x(s.a)), at(text, kind, w => x(s.b) - w)].find(free);
    if (pick) { placed.push(pick); shown.push(s); }
  }
  if (now !== null && now !== undefined && nowText) {
    const inside = shown.some(s => now >= s.a && now <= s.b);
    const label = at(nowText, 'now', w => x(now) - w / 2);
    if (!inside && free(label)) placed.push(label);
  }
  const out = placed.sort((p, q) => p.left - q.left);
  out.unlabeled = ordered.filter(seg => !shown.includes(seg));  // windows whose times are not above the bar
  return out;
}
// end scheduleTimeLabels
/** Schedule sentence that never contradicts the measured light (backup output). */
function scheduleDetail(outage = {}, gridState = outage.grid_state) {
  if (outage.schedule_unavailable) return 'Графік недоступний — світло визначається за резервним виходом';
  if (!outage.available) return 'Графік вимкнено';
  if (outage.emergency) return 'Діють аварійні відключення — графік не застосовується';
  const cur = outage.current_outage, next = outage.next_outage, maybe = (outage.maybe_outages || [])[0];
  if (cur?.end) {
    if (gridState === 'off') return `Світло за графіком о ${formatClock(cur.end)}`;
    if (gridState === 'on') return `За графіком відключення до ${formatClock(cur.end)} · світло є`;
    return `За графіком відключення до ${formatClock(cur.end)}`;
  }
  if (next?.start) {
    const t = Date.parse(next.start), todayStart = kyivMidnight();
    const tomorrowStart = kyivMidnight(new Date(todayStart + 26 * 3600 * 1000)), afterStart = kyivMidnight(new Date(tomorrowStart + 26 * 3600 * 1000));
    if (t < tomorrowStart) return `Відключення о ${kyivHm(t)}`;
    if (t < afterStart) return `Відключення завтра о ${kyivHm(t)}`;
    return `Відключення ${formatClock(next.start).replace(' ', ' о ')}`;
  }
  if (maybe) return `Можливе відключення ${formatClock(maybe.start)}–${formatClock(maybe.end)}`;
  return outage.schedule_published ? 'За графіком без відключень' : 'Графік не опубліковано';
}
/** «За графіком: …» for today's row: the schedule's verdict for right now (never the measured light). */
function scheduleNowText(outage = {}, nowMs = Date.now()) {
  if (!outage.available || outage.schedule_unavailable) return null;
  if (outage.emergency) return 'За графіком: аварійні відключення';
  const cur = outage.current_outage;
  if (cur?.end && Date.parse(cur.start) <= nowMs && Date.parse(cur.end) > nowMs) return `За графіком: відключення до ${kyivHm(Date.parse(cur.end))}`;
  if (!outage.schedule_published) return 'За графіком: графік не опубліковано';
  const next = outage.next_outage, tomorrow = kyivMidnight(new Date(kyivMidnight(new Date(nowMs)) + 26 * 3600e3));
  const t = next?.start ? Date.parse(next.start) : NaN;
  return Number.isFinite(t) && t < tomorrow ? `За графіком: світло є, відключення о ${kyivHm(t)}` : 'За графіком: світло є';
}
/**
 * «Фактично» row: today's confirmed light timeline (insights.today.grid_timeline) as fractions of the day —
 * on = green, off = coral, unknown/no data = dark, after now = grey (track). Same rules as the Android ActualDay.
 */
/** «Без світла 37 хв · зі станції 0,35 кВт·год» under the «Фактично» row; '' without outages (same as Android). */
function actualTotals(outages) {
  if (!outages || !outages.length) return '';
  const seconds = outages.reduce((t, o) => t + (o.seconds || 0), 0), wh = outages.reduce((t, o) => t + (o.energy || 0), 0);
  return `Без світла ${spanText(seconds * 1000)}${wh > 0 ? ` · зі станції ${formatKwh(wh)}` : ''}`;
}
function actualDay(today, nowMs = Date.now()) {
  const timeline = today?.grid_timeline;
  if (!Array.isArray(timeline)) return null;
  const start = kyivMidnight(new Date(nowMs)), end = kyivMidnight(new Date(start + 26 * 3600e3)), span = end - start;
  const segments = timeline.map(s => ({a: Math.max(Date.parse(s.start), start), b: Math.min(Date.parse(s.end), nowMs, end), state: s.state}))
    .filter(s => Number.isFinite(s.a) && Number.isFinite(s.b) && s.b > s.a)
    .map(s => ({...s, fa: (s.a - start) / span, fb: (s.b - start) / span}));
  const last = segments[segments.length - 1];
  const known = last && last.state !== 'unknown' && nowMs - last.b < 10 * 60e3 ? last : null;
  const word = known ? (known.state === 'on' ? 'Світло є' : 'Світла нема') : 'немає даних';
  const since = known && known.a > start ? ` (з ${kyivHm(known.a)})` : '';
  // today's measured outages (server insights.today.outages) as label segments: «до 00:15» for the tail of yesterday's,
  // «з 15:58» for the running one, else «15:58–16:35» — same rules as Android ActualDays (keep in sync)
  const outages = (Array.isArray(today.outages) ? today.outages : []).map(o => {
    const a = Math.max(Date.parse(o.start), start), b = Math.min(Date.parse(o.end), nowMs, end);
    if (!Number.isFinite(a) || !Number.isFinite(b) || b <= a) return null;
    const label = o.ongoing ? `з ${kyivHm(a)}` : Date.parse(o.start) <= start ? `до ${kyivHm(b)}` : '';
    return {a: (a - start) / span, b: (b - start) / span, maybe: false, kind: 'lightoff', from: kyivHm(a), to: kyivHm(b), label,
      seconds: o.seconds || 0, energy: Number(o.energy_wh) || 0};
  }).filter(Boolean);
  return {segments, now: Math.max(0, Math.min(1, (nowMs - start) / span)), state: known ? known.state : 'unknown',
    text: `Фактично: ${word}${since}`, outages, totals: actualTotals(outages)};
}
function el(tag, cls, text) { const n = document.createElement(tag); if (cls) n.className = cls; if (text !== undefined) n.textContent = text; return n; }
let lastScheduleOutage = null, labelCtx = null;
function labelWidth(text) {
  labelCtx = labelCtx || document.createElement('canvas').getContext('2d');
  labelCtx.font = `700 10px ${getComputedStyle(document.body).fontFamily || 'system-ui'}`;
  return Math.ceil(labelCtx.measureText(text).width);
}
/**
 * Times above the bar; the text lines under it list only windows that got no label there (same rule as Android
 * ScheduleDaysView): all labelled → the «Відключення …» / «Можливе …» lines are removed, the bar already says it.
 */
function renderScheduleTimes(host, day, width, offLine = null, maybeLine = null) {
  host.replaceChildren();
  if (!width) return;
  const labels = scheduleTimeLabels(day.segments, day.now, day.nowText, width, labelWidth);
  for (const l of labels) {
    const span = el('span', l.kind, l.text); span.style.left = `${l.left.toFixed(1)}px`; host.append(span);
  }
  const rest = kind => (labels.unlabeled || []).filter(seg => seg.maybe === (kind === 'maybe')).map(seg => `${seg.from}–${seg.to}`);
  if (offLine && day.definite.length) { const r = rest('off'); offLine.hidden = !r.length; offLine.textContent = `Відключення ${r.join(', ')}`; }
  if (maybeLine) { const r = rest('maybe'); maybeLine.hidden = !r.length; maybeLine.textContent = `Можливе ${r.join(', ')}`; }
}
window.addEventListener('resize', () => {
  if (lastScheduleOutage) renderScheduleDays(lastScheduleOutage);
  renderExtraSchedules();
  if (lastSocChart) renderSocChart(lastSocChart.insights, lastSocChart.outage);
});
function scaleRows(box) {
  const ticks = el('div', 'sched-ticks');
  for (let h = 0; h <= 24; h++) { const i = el('i', h % 6 === 0 ? 'major' : ''); i.style.left = `calc(${(h / 24 * 100).toFixed(3)}% - ${h === 24 ? 1 : 0}px)`; ticks.append(i); }
  const axis = el('div', 'sched-axis');
  for (const h of [0, 6, 12, 18, 24]) { const sp = el('span', '', String(h)); sp.style.left = `${h / 24 * 100}%`; axis.append(sp); }
  box.append(ticks, axis);
}
function renderActualRow(box, actual) {
  if (!actual) return;
  box.append(el('p', `actual-head ${actual.state}`, actual.text));
  const times = el('div', 'sched-times'); times.setAttribute('aria-hidden', 'true');
  if (actual.outages?.length) box.append(times);
  const track = el('div', 'sched-track actual');
  track.setAttribute('role', 'img');
  track.setAttribute('aria-label', `${actual.text}; зелене — світло було, червоне — не було, темне — немає даних`);
  const past = el('i', 'seg nodata'); past.style.left = '0'; past.style.width = `${(actual.now * 100).toFixed(2)}%`; track.append(past);
  for (const seg of actual.segments) {
    const i = el('i', `seg ${seg.state === 'on' ? 'on' : seg.state === 'off' ? 'lightoff' : 'nodata'}`);
    i.style.left = `${(seg.fa * 100).toFixed(2)}%`; i.style.width = `${((seg.fb - seg.fa) * 100).toFixed(2)}%`;
    track.append(i);
  }
  for (const h of [6, 12, 18]) { const i = el('i', 'six'); i.style.left = `${(h / 24 * 100).toFixed(3)}%`; track.append(i); }
  const now = el('i', 'now'); now.style.left = `${(actual.now * 100).toFixed(2)}%`; track.append(now);
  box.append(track);
  scaleRows(box);
  if (actual.totals) box.append(el('p', 'sched-total actual-total', actual.totals));
  if (actual.outages?.length) requestAnimationFrame(() => {  // laid out once the row is in the document
    times.replaceChildren();
    const width = track.getBoundingClientRect().width;
    if (!width) return;
    for (const l of scheduleTimeLabels(actual.outages, null, null, width, labelWidth)) {
      const sp = el('span', l.kind, l.text); sp.style.left = `${l.left.toFixed(1)}px`; times.append(sp);
    }
  });
}
function renderScheduleDays(outage = {}, insights = lastData?.insights || {}) {
  const host = $('schedule-days'); if (!host) return;
  host.replaceChildren();
  const block = host.closest('.schedule-block');
  const noSchedule = !outage.available || Boolean(outage.schedule_unavailable);
  const actual = actualDay(insights.today);
  if (block) block.hidden = noSchedule && !actual;
  if (noSchedule) {  // no schedule source: the «Фактично» row alone (light is measured, not scheduled)
    if (actual) { const box = el('div', 'sched-day'); box.append(el('h3', '', 'Сьогодні')); renderActualRow(box, actual); host.append(box); }
    lastScheduleOutage = outage;
    set('schedule-caption', 'Світло сьогодні');
    return;
  }
  for (const day of scheduleDays(outage)) {
    if (!day.isToday && !day.published) { const p = el('div', 'sched-day pending'); p.append(el('p', '', 'Завтра: графік ще не опубліковано')); host.append(p); continue; }
    const box = el('div', 'sched-day');
    box.append(el('h3', '', day.title));
    const nowText = day.isToday ? scheduleNowText(outage) : null;
    if (nowText) box.append(el('p', 'sched-head', nowText));
    const track = el('div', `sched-track${day.published ? '' : ' unpublished'}`);
    track.setAttribute('role', 'img');
    track.setAttribute('aria-label', `${day.title}: ${day.text}${day.maybe.length ? `; можливе ${day.maybe.join(', ')}` : ''}`);
    for (const seg of day.segments) {
      const i = el('i', `seg ${seg.maybe ? 'maybe' : 'off'}`);
      i.style.left = `${(seg.a * 100).toFixed(2)}%`; i.style.width = `${((seg.b - seg.a) * 100).toFixed(2)}%`;
      track.append(i);
    }
    for (const h of [6, 12, 18]) { const i = el('i', 'six'); i.style.left = `${(h / 24 * 100).toFixed(3)}%`; track.append(i); }
    if (day.now !== null) { const i = el('i', 'now'); i.style.left = `${(day.now * 100).toFixed(2)}%`; track.append(i); }
    const times = el('div', 'sched-times'); times.setAttribute('aria-hidden', 'true');
    box.append(times, track);
    scaleRows(box);
    const offLine = el('p', `sched-text${day.definite.length ? ' off' : ''}`, day.text);
    const maybeLine = day.maybe.length ? el('p', 'sched-text maybe', `Можливе ${day.maybe.join(', ')}`) : null;
    box.append(offLine);
    if (maybeLine) box.append(maybeLine);
    if (day.totals) box.append(el('p', 'sched-total', day.totals));
    if (day.isToday) renderActualRow(box, actualDay(insights.today));
    host.append(box);
    if (day.published || day.nowText) renderScheduleTimes(times, day, track.getBoundingClientRect().width, offLine, maybeLine);
  }
  lastScheduleOutage = outage;
  set('schedule-caption', `Графік відключень${outage.group ? ` · черга ${outage.group}` : ''}`);
}
/**
 * «Інші графіки» — extra schedules (робота, батьки, інше місце), display only, kept in this browser (localStorage).
 * Same rules as Android ExtraSchedules (keep in sync, test_extra_schedules_web.py): at most EXTRA_MAX entries,
 * name trimmed to 24 chars (empty → «Графік»), duplicates of the same region+queue dropped.
 */
const EXTRA_KEY = 'marstek.extraSchedules', EXTRA_MAX = 6;
function extraSchedulesParse(raw) {
  let list;
  try { list = JSON.parse(raw || '[]'); } catch { return []; }
  if (!Array.isArray(list)) return [];
  const seen = new Set(), out = [];
  for (const e of list) {
    if (!e || typeof e.region !== 'string' || typeof e.queue !== 'string' || !e.region || !e.queue) continue;
    const key = `${e.region}|${e.queue}`;
    if (seen.has(key)) continue;
    seen.add(key);
    out.push({name: String(e.name || '').trim().slice(0, 24) || 'Графік', region: e.region, queue: e.queue});
    if (out.length >= EXTRA_MAX) break;
  }
  return out;
}
/**
 * One «Інші графіки» row: the bar carries the times, the header only the name and the state by the schedule —
 * «без світла» (inside a definite window now), «світло є», «не опубліковано», «недоступний», «аварійні».
 */
function extraRow(entry, outage, nowMs = Date.now()) {
  const sub = `${(outage?.region_name || entry.region).replace(/ область/, ' обл.')} · черга ${entry.queue}`;
  if (!outage) return {name: entry.name, sub, state: 'loading', status: '…', days: null};
  if (!outage.available || outage.schedule_unavailable || (outage.error && !outage.schedule_published && !(outage.windows || []).length)) {
    return {name: entry.name, sub, state: 'na', status: 'графік недоступний', days: null};
  }
  if (outage.emergency) return {name: entry.name, sub, state: 'off', status: 'аварійні відключення', days: scheduleDays(outage, nowMs)};
  const off = (outage.windows || []).some(w => w.kind !== 'maybe' && Date.parse(w.start) <= nowMs && Date.parse(w.end) > nowMs);
  const state = off ? 'off' : outage.schedule_published ? 'on' : 'none';
  const status = off ? 'без світла' : outage.schedule_published ? 'світло є' : 'не опубліковано';
  return {name: entry.name, sub, state, status, days: scheduleDays(outage, nowMs)};
}
// end extraRow
let extraList = [], extraData = {}, extraEditing = false, extraOpen = new Set(), regionsCatalog = null;
function extraLoadList() { try { extraList = extraSchedulesParse(localStorage.getItem(EXTRA_KEY)); } catch { extraList = []; } }
function extraSaveList() { try { localStorage.setItem(EXTRA_KEY, JSON.stringify(extraList)); } catch { /* private mode */ } }
async function loadExtraSchedules() {
  extraLoadList();
  await Promise.all(extraList.map(async e => {
    const key = `${e.region}|${e.queue}`;
    try {
      const r = await apiFetch(`/api/schedule?region=${encodeURIComponent(e.region)}&queue=${encodeURIComponent(e.queue)}`);
      if (r.ok) extraData[key] = await r.json();
      else if (!extraData[key]) extraData[key] = {available: false};
    } catch { if (!extraData[key]) extraData[key] = {available: false}; }
  }));
  renderExtraSchedules();
}
function extraDayRow(box, day) {
  if (!day.isToday && !day.published) { box.append(el('p', 'extra-pending', 'Завтра: графік ще не опубліковано')); return; }
  if (!day.isToday) box.append(el('p', 'extra-day', 'Завтра'));
  const times = el('div', 'sched-times'); times.setAttribute('aria-hidden', 'true');
  const track = el('div', `sched-track${day.published ? '' : ' unpublished'}`);
  track.setAttribute('role', 'img');
  track.setAttribute('aria-label', `${day.title}: ${day.text}`);
  for (const seg of day.segments) {
    const i = el('i', `seg ${seg.maybe ? 'maybe' : 'off'}`);
    i.style.left = `${(seg.a * 100).toFixed(2)}%`; i.style.width = `${((seg.b - seg.a) * 100).toFixed(2)}%`;
    track.append(i);
  }
  for (const h of [6, 12, 18]) { const i = el('i', 'six'); i.style.left = `${(h / 24 * 100).toFixed(3)}%`; track.append(i); }
  if (day.now !== null) { const i = el('i', 'now'); i.style.left = `${(day.now * 100).toFixed(2)}%`; track.append(i); }
  box.append(times, track);
  requestAnimationFrame(() => {
    const width = track.getBoundingClientRect().width;
    times.replaceChildren();
    if (!width) return;
    // no «now» label here: the marker on the bar is enough in a compact row
    for (const l of scheduleTimeLabels(day.segments, null, null, width, labelWidth)) {
      const sp = el('span', l.kind, l.text); sp.style.left = `${l.left.toFixed(1)}px`; times.append(sp);
    }
  });
}
function renderExtraSchedules() {
  const host = $('extra-schedules'); if (!host) return;
  host.replaceChildren();
  host.classList.toggle('editing', extraEditing);
  const head = el('div', 'extra-head');
  head.append(el('h3', '', 'Інші графіки'));
  const edit = el('button', 'extra-edit', extraEditing ? 'Готово' : extraList.length ? 'Змінити' : '+ Додати');
  edit.type = 'button';
  edit.addEventListener('click', () => { extraEditing = !extraEditing; renderExtraSchedules(); });
  head.append(edit);
  host.append(head);
  const now = Date.now();
  extraList.forEach((entry, index) => {
    const key = `${entry.region}|${entry.queue}`;
    const row = extraRow(entry, extraData[key], now);
    const box = el('div', `extra-row ${row.state}`);
    const top = el('div', 'extra-top');
    const title = el('button', 'extra-name');
    title.type = 'button';
    title.setAttribute('aria-expanded', String(extraOpen.has(key)));
    title.append(el('b', '', row.name), el('span', 'extra-sub', row.sub));
    title.addEventListener('click', () => { extraOpen.has(key) ? extraOpen.delete(key) : extraOpen.add(key); renderExtraSchedules(); });
    top.append(title, el('span', `extra-state ${row.state}`, row.status));
    if (extraEditing) {
      const del = el('button', 'extra-del', '×'); del.type = 'button'; del.setAttribute('aria-label', `Прибрати «${row.name}»`);
      del.addEventListener('click', () => { extraList.splice(index, 1); extraSaveList(); delete extraData[key]; renderExtraSchedules(); });
      top.append(del);
    }
    box.append(top);
    if (row.days) {
      extraDayRow(box, row.days[0]);
      if (extraOpen.has(key)) extraDayRow(box, row.days[1]);
    }
    host.append(box);
  });
  if (extraEditing) host.append(extraForm());
}
function extraForm() {
  const form = el('form', 'extra-form');
  if (extraList.length >= EXTRA_MAX) { form.append(el('p', 'extra-note', `Не більше ${EXTRA_MAX} графіків`)); return form; }
  const name = el('input'); name.placeholder = 'Назва: Робота, Батьки…'; name.maxLength = 24; name.setAttribute('aria-label', 'Назва графіка');
  const region = el('select'); region.setAttribute('aria-label', 'Область');
  const queue = el('select'); queue.setAttribute('aria-label', 'Черга');
  const add = el('button', '', 'Додати'); add.type = 'submit';
  const fillQueues = () => {
    const r = (regionsCatalog || []).find(x => x.id === region.value);
    queue.replaceChildren(...(r?.queues || []).map(q => { const o = el('option', '', `черга ${q}`); o.value = q; return o; }));
    add.disabled = !queue.options.length;
  };
  const fillRegions = () => {
    const usable = (regionsCatalog || []).filter(r => (r.sources || []).length && (r.queues || []).length);
    region.replaceChildren(...usable.map(r => { const o = el('option', '', r.name_ua); o.value = r.id; return o; }));
    const own = lastData?.power_outage?.region;
    if (own && usable.some(r => r.id === own)) region.value = own;
    fillQueues();
  };
  region.addEventListener('change', fillQueues);
  if (regionsCatalog) fillRegions();
  else {
    add.disabled = true;
    apiFetch('/api/regions').then(r => (r.ok ? r.json() : null)).then(d => { regionsCatalog = d?.regions || []; fillRegions(); }).catch(() => {});
  }
  form.addEventListener('submit', ev => {
    ev.preventDefault();
    if (!region.value || !queue.value) return;
    extraList = extraSchedulesParse(JSON.stringify([...extraList, {name: name.value, region: region.value, queue: queue.value}]));
    extraSaveList();
    extraEditing = false;
    renderExtraSchedules();
    loadExtraSchedules();
  });
  form.append(name, region, queue, add);
  return form;
}
/** «Сьогодні», «Вчора», «Пн, 16.11» for a Kyiv ISO date. */
function weekDayTitle(day) {
  if (day.is_today) return 'Сьогодні';
  const d = new Date(`${day.date}T12:00:00Z`);
  const y = new Date(Date.parse(`${day.date}T12:00:00Z`) + 86400e3).toISOString().slice(0, 10);
  const today = new Date().toLocaleDateString('en-CA', {timeZone: 'Europe/Kyiv'});
  if (y === today) return 'Вчора';
  const wd = d.toLocaleDateString('uk-UA', {weekday: 'short', timeZone: 'UTC'});
  return `${wd.charAt(0).toUpperCase()}${wd.slice(1)}, ${d.toLocaleDateString('uk-UA', {day: '2-digit', month: '2-digit', timeZone: 'UTC'})}`;
}
/** «Без світла 12 год 39 хв · у 5 з 7 днів» / «Без відключень за 7 днів» — same as Android LightWeek.summary (keep in sync). */
function weekSummary(days) {
  const off = days.reduce((t, d) => t + (d.off_seconds || 0), 0), withOutage = days.filter(d => d.off_seconds >= 60).length, n = days.length;
  const word = n % 10 === 1 && n % 100 !== 11 ? 'день' : n % 10 >= 2 && n % 10 <= 4 && !(n % 100 >= 12 && n % 100 <= 14) ? 'дні' : 'днів';
  return withOutage ? `Без світла ${spanText(off * 1000)} · у ${withOutage} з ${n} ${n === 1 ? 'дня' : 'днів'}` : `Без відключень за ${n} ${word}`;
}
/** Totals line of a measured day — same rules as Android LightWeek.totalsText (keep in sync). */
function weekDayTotals(day) {
  const off = (day.off_seconds || 0) * 1000, on = (day.on_seconds || 0) * 1000, unknown = (day.unknown_seconds || 0) * 1000;
  if (!off && !on) return day.is_today ? 'Ще немає даних' : 'Немає даних';
  const parts = off >= 60000 ? [`Без світла ${spanText(off)}`] : ['Без відключень'];  // the bar shows the light part
  if (unknown >= 30 * 60000) parts.push(`без даних ${spanText(unknown)}`);
  return parts.join(' · ');
}
/** Energy under one outage: «0,42 кВт·год · 80→62 %», a shorter fallback, '' without data (same as Android WeekOutageLabels). */
function weekEnergyTexts(o) {
  const soc = o.socStart !== null && o.socStart !== undefined && o.socEnd !== null && o.socEnd !== undefined ? `${o.socStart}→${o.socEnd} %` : '';
  const kwh = o.energy > 0 ? formatKwh(o.energy) : '';
  if (kwh && soc) return [`${kwh} · ${soc}`, kwh];
  return kwh ? [kwh] : soc ? [soc] : [];
}
/**
 * Outages of one «Світло за 7 днів» day as label segments: times above the bar («08:10–09:20», «до 00:30» for the tail of
 * yesterday's, «з 21:05» for the running one) and the battery used under it, from /api/stats outages matched by the
 * largest overlap; an outage crossing midnight gets its energy once, on the longer part. Same rules as Android
 * WeekOutageLabels (keep in sync).
 */
function weekDayOutages(day, statsOutages = [], nowMs = Date.now()) {
  const start = Date.parse(day.start), end = Date.parse(day.end), span = end - start;
  const spans = (day.timeline || []).filter(s => s.state === 'off')
    .map(s => ({a: Math.max(Date.parse(s.start), start), b: Math.min(Date.parse(s.end), end)}))
    .filter(s => Number.isFinite(s.a) && Number.isFinite(s.b) && s.b - s.a >= 60000);
  const last = (day.timeline || [])[(day.timeline || []).length - 1];
  const lastEnd = last ? Date.parse(last.end) : NaN;
  const overlap = (a, b, x, y) => Math.max(0, Math.min(b, y) - Math.max(a, x));
  return spans.map((s, i) => {
    const running = day.is_today && i === spans.length - 1 && last?.state === 'off' && Math.abs(lastEnd - s.b) < 1000 && nowMs - s.b < 10 * 60000;
    const label = running ? `з ${kyivHm(s.a)}` : s.a <= start ? `до ${kyivHm(s.b)}` : '';
    // the stats outage this span belongs to, labelled only where most of it lies
    let match = null, best = 0;
    for (const o of statsOutages || []) {
      const oa = Date.parse(o.start), ob = o.ongoing ? nowMs : Date.parse(o.end);
      const ov = overlap(s.a, s.b, oa, ob);
      if (ov > best) { best = ov; match = {o, oa, ob}; }
    }
    let energy = 0, socStart = null, socEnd = null;
    if (match) {
      const {o, oa, ob} = match;
      const dayStartOf = t => kyivMidnight(new Date(t));
      // split the outage at Kyiv midnights; this day must hold its longest piece
      let longest = 0, longestDay = null;
      for (let d = dayStartOf(oa); d < ob; d = kyivMidnight(new Date(d + 26 * 3600e3))) {
        const piece = overlap(oa, ob, d, kyivMidnight(new Date(d + 26 * 3600e3)));
        if (piece > longest) { longest = piece; longestDay = d; }
      }
      if (longestDay === start) { energy = Number(o.energy_wh) || 0; socStart = o.soc_start ?? null; socEnd = o.soc_end ?? null; }
    }
    return {a: (s.a - start) / span, b: (s.b - start) / span, maybe: false, kind: 'lightoff', priority: (s.b - s.a) / 60000,
      from: kyivHm(s.a), to: kyivHm(s.b), label, energy, socStart, socEnd};
  });
}
/** Energy labels under the bar (fallback to the short text, else skipped) + the outages left without one. */
function weekEnergyLabels(outages, width, measure, gap = 4) {
  const placed = [], skipped = [];
  const x = f => Math.max(0, Math.min(1, f)) * width;
  const free = l => placed.every(p => !(p.left < l.left + l.w + gap && l.left < p.left + p.w + gap));
  // the biggest draw gets its place first; a tiny outage's long label must not push it off
  const order = outages.filter(o => weekEnergyTexts(o).length).slice()
    .sort((p, q) => (q.energy - p.energy) || ((q.socStart - q.socEnd) - (p.socStart - p.socEnd)) || (p.a - q.a));
  for (const o of order) {
    const texts = weekEnergyTexts(o);
    let pick = null;
    for (const text of texts) {
      const w = measure(text);
      const at = leftOf => ({text, w, left: Math.max(0, Math.min(Math.max(0, width - w), leftOf))});
      pick = [at((x(o.a) + x(o.b)) / 2 - w / 2), at(x(o.a)), at(x(o.b) - w)].find(free) || null;
      if (pick) break;
    }
    if (pick) placed.push(pick); else skipped.push(o);
  }
  const out = placed.sort((p, q) => p.left - q.left);
  out.skipped = skipped.sort((p, q) => p.a - q.a);
  return out;
}
/**
 * One muted line under a week row for the outages the bar could not fully label (time above or energy below did not
 * fit): «07:47–08:49 — 0,16 кВт·год · 100→96 %; …», in time order; '' when everything is on the bar.
 */
function weekMissingLine(outages, unlabeledTimes = [], skippedEnergy = []) {
  const missing = outages.filter(o => unlabeledTimes.includes(o) || skippedEnergy.includes(o)).sort((p, q) => p.a - q.a);
  return missing.map(o => { const e = weekEnergyTexts(o)[0]; return `${o.label || `${o.from}–${o.to}`}${e ? ` — ${e}` : ''}`; }).join('; ');
}
function renderWeek(payload, stats = null) {
  const host = $('week-days'); if (!host) return;
  const statsOutages = stats?.outages || [];
  host.replaceChildren();
  const days = payload?.days || [];
  let off = 0, known = 0;
  for (const day of days) {
    off += day.off_seconds || 0; known += (day.off_seconds || 0) + (day.on_seconds || 0);
    const start = Date.parse(day.start), end = Date.parse(day.end), span = end - start;
    const box = el('div', 'week-day');
    const head = el('div', 'week-head');
    head.append(el('b', '', weekDayTitle(day)), el('span', day.off_seconds >= 60 ? 'off' : '', weekDayTotals(day)));
    box.append(head);
    const outages = weekDayOutages(day, statsOutages);
    const times = el('div', 'sched-times'); times.setAttribute('aria-hidden', 'true');
    if (outages.length) box.append(times);
    const track = el('div', 'sched-track actual');
    track.setAttribute('role', 'img');
    track.setAttribute('aria-label', `${weekDayTitle(day)}: ${weekDayTotals(day)}`);
    for (const seg of day.timeline || []) {
      const a = (Date.parse(seg.start) - start) / span, b = (Date.parse(seg.end) - start) / span;
      const i = el('i', `seg ${seg.state === 'on' ? 'on' : seg.state === 'off' ? 'lightoff' : 'nodata'}`);
      i.style.left = `${(a * 100).toFixed(2)}%`; i.style.width = `${((b - a) * 100).toFixed(2)}%`;
      track.append(i);
    }
    for (const h of [6, 12, 18]) { const i = el('i', 'six'); i.style.left = `${(h / 24 * 100).toFixed(3)}%`; track.append(i); }
    if (day.is_today) { const now = el('i', 'now'); now.style.left = `${(Math.min(1, (Date.now() - start) / span) * 100).toFixed(2)}%`; track.append(now); }
    box.append(track);
    const energy = el('div', 'sched-times week-energy'); energy.setAttribute('aria-hidden', 'true');
    const skippedLine = el('p', 'week-skipped');
    if (outages.some(o => weekEnergyTexts(o).length)) box.append(energy);
    if (outages.length) box.append(skippedLine);
    host.append(box);
    if (outages.length) requestAnimationFrame(() => {  // labels need the laid-out width
      const width = track.getBoundingClientRect().width;
      if (!width) return;
      times.replaceChildren();
      const timeLabels = scheduleTimeLabels(outages, null, null, width, labelWidth);
      for (const l of timeLabels) {
        const sp = el('span', l.kind, l.text); sp.style.left = `${l.left.toFixed(1)}px`; times.append(sp);
      }
      energy.replaceChildren();
      const placed = weekEnergyLabels(outages, width, labelWidth);
      for (const l of placed) { const sp = el('span', 'energy', l.text); sp.style.left = `${l.left.toFixed(1)}px`; energy.append(sp); }
      const line = weekMissingLine(outages, timeLabels.unlabeled || [], placed.skipped);
      skippedLine.textContent = line; skippedLine.hidden = !line;
      track.setAttribute('aria-label', `${weekDayTitle(day)}: ${weekDayTotals(day)}${outages.length ? `; відключення ${outages.map(o => `${o.label || `${o.from}–${o.to}`}${weekEnergyTexts(o).length ? ` (${weekEnergyTexts(o)[0]})` : ''}`).join(', ')}` : ''}`);
    });
  }
  if (host.lastChild) scaleRows(host.lastChild);
  set('week-summary', known ? weekSummary(days) : 'Ще немає вимірів за ці дні');
}
async function openWeek() {
  const dialog = $('week-dialog'); if (!dialog) return;
  set('week-summary', 'Завантажую…');
  if (typeof dialog.showModal === 'function') dialog.showModal(); else dialog.setAttribute('open', '');
  try {
    const statsReq = apiFetch('/api/stats').then(r => (r.ok ? r.json() : null)).catch(() => null);  // battery used per outage
    const response = await apiFetch('/api/light-week');
    if (!response.ok) throw new Error(`HTTP ${response.status}`);
    renderWeek(await response.json(), await statsReq);
  } catch (err) {
    $('week-days')?.replaceChildren();
    set('week-summary', `Не вдалося завантажити (${err.message || err})`);
  }
}
$('week-open')?.addEventListener('click', openWeek);
$('week-close')?.addEventListener('click', () => $('week-dialog')?.close());
$('week-dialog')?.addEventListener('click', e => { if (e.target === e.currentTarget) e.currentTarget.close(); });
/** «Пт 20.11» for an ISO instant (Kyiv). */
function shortDay(iso) {
  const d = new Date(iso);
  const wd = d.toLocaleDateString('uk-UA', {weekday: 'short', timeZone: 'Europe/Kyiv'});
  return `${wd.charAt(0).toUpperCase()}${wd.slice(1)} ${d.toLocaleDateString('uk-UA', {day: '2-digit', month: '2-digit', timeZone: 'Europe/Kyiv'})}`;
}
function kwhNumber(wh) { return (Number(wh || 0) / 1000).toLocaleString('uk-UA', {minimumFractionDigits: 2, maximumFractionDigits: 2}); }
function outagesWord(n) { return n % 10 >= 1 && n % 10 <= 4 && !(n % 100 >= 11 && n % 100 <= 14) ? 'відключення' : 'відключень'; }
/** Lines of one outage / charge in «Статистика» — same texts as Android StatsTexts (keep in sync). */
function statsOutageLines(o) {
  const hm = t => kyivHm(Date.parse(t));
  const head = o.ongoing ? `${shortDay(o.start)} · з ${hm(o.start)} · ${spanText(o.seconds * 1000)} · триває`
    : `${shortDay(o.start)} · ${hm(o.start)}–${hm(o.end)} · ${spanText(o.seconds * 1000)}`;
  const parts = [];
  if (o.energy_wh > 0) parts.push(`${formatKwh(o.energy_wh)} зі станції`);
  if (o.avg_w) parts.push(`≈${o.avg_w} Вт`);
  if (o.soc_start !== null && o.soc_start !== undefined && o.soc_end !== null && o.soc_end !== undefined) parts.push(`заряд ${o.soc_start} → ${o.soc_end} %`);
  return [head, parts.join(' · ')];
}
function statsChargeLines(c) {
  const hm = t => kyivHm(Date.parse(t));
  const head = c.ongoing ? `${shortDay(c.start)} · з ${hm(c.start)} · ${spanText(c.seconds * 1000)} · триває`
    : `${shortDay(c.start)} · ${hm(c.start)}–${hm(c.end)} · ${spanText(c.seconds * 1000)}`;
  const parts = [`${c.estimated ? '≈ ' : ''}+${formatKwh(c.energy_wh)}`];
  if (c.avg_w) parts.push(`≈${c.avg_w} Вт`);
  if (c.soc_start !== null && c.soc_start !== undefined && c.soc_end !== null && c.soc_end !== undefined) parts.push(`${c.soc_start} → ${c.soc_end} %`);
  return [head, parts.join(' · ')];
}
function statsDayText(d) {
  const charge = `заряд ${formatKwh(d.charge_wh)}`;
  return d.off_seconds > 0 ? `без світла ${spanText(d.off_seconds * 1000)} · зі станції ${kwhNumber(d.outage_energy_wh)} · ${charge}` : `без відключень · ${charge}`;
}
/**
 * «Статистика» tables — same rules as Android StatsTable (keep in sync): column titles once, numbers in the cells,
 * outages / charges grouped by their start day.
 */
const STATS_DAY_HEADER = ['', 'Без світла', 'Станція', 'Заряд'];
const STATS_SESSION_HEADER = ['Час', 'Тривалість', 'кВт·год', 'Заряд, %'];
function statsKwh(wh, plus = false) { return Number.isFinite(Number(wh)) && Number(wh) >= 5 ? `${plus ? '+' : ''}${kwhNumber(wh)}` : '—'; }
function statsSoc(a, b) { return a !== null && a !== undefined && b !== null && b !== undefined ? `${a}→${b}` : '—'; }
function statsDayCells(d) {
  const off = (d.off_seconds || 0) >= 60;
  return {cells: [weekDayTitle(d), off ? spanText(d.off_seconds * 1000) : '—', off ? statsKwh(d.outage_energy_wh) : '—', statsKwh(d.charge_wh)], highlight: off};
}
/** [{title: 'Сьогодні', lines: [{cells: ['09:23–09:40', '17 хв', '0,17', '100→97'], highlight}]}] */
function statsGroups(items, charge = false) {
  const groups = [];
  for (const it of items) {
    const date = new Date(it.start).toLocaleDateString('en-CA', {timeZone: 'Europe/Kyiv'});
    let g = groups[groups.length - 1];
    if (!g || g.date !== date) { g = {date, title: weekDayTitle({date, is_today: date === new Date().toLocaleDateString('en-CA', {timeZone: 'Europe/Kyiv'})}), lines: []}; groups.push(g); }
    const hm = t => kyivHm(Date.parse(t));
    let energy = statsKwh(it.energy_wh, charge);
    if (charge && it.estimated && energy !== '—') energy = `≈ ${energy}`;
    g.lines.push({cells: [it.ongoing ? `з ${hm(it.start)}` : `${hm(it.start)}–${hm(it.end)}`, spanText(it.seconds * 1000), energy, statsSoc(it.soc_start, it.soc_end)], highlight: Boolean(it.ongoing)});
  }
  return groups.map(({title, lines}) => ({title, lines}));
}
function statsRow(cells, cls = '') {
  const row = el('div', `stats-row ${cls}`.trim());
  cells.forEach((c, i) => row.append(el('span', c === '—' && i ? 'dash' : '', c)));
  return row;
}
function renderStats(body) {
  const days = body?.days || [], outages = body?.outages || [], charges = body?.charges || [];
  const off = days.reduce((t, d) => t + (d.off_seconds || 0), 0);
  const count = days.reduce((t, d) => t + (d.outages || 0), 0);
  const fromStation = days.reduce((t, d) => t + (d.outage_energy_wh || 0), 0);
  const charged = days.reduce((t, d) => t + (d.charge_wh || 0), 0);
  const longest = outages.reduce((m, o) => (!m || o.seconds > m.seconds ? o : m), null);
  const tiles = $('stats-tiles'); if (!tiles) return;
  tiles.replaceChildren();
  for (const [label, value, sub, cls] of [
    ['Без світла', spanText(off * 1000), `${count} ${outagesWord(count)}`, 'off'],
    ['Зі станції', formatKwh(fromStation), 'за відключення', ''],
    ['Заряджено', formatKwh(charged), 'у батарею', ''],
    ['Найдовше', longest ? spanText(longest.seconds * 1000) : '—', longest ? `${shortDay(longest.start)}, ${kyivHm(Date.parse(longest.start))}` : '—', ''],
  ]) {
    const t = el('div', `stats-tile ${cls}`); t.append(el('span', '', label), el('b', '', value), el('small', '', sub)); tiles.append(t);
  }
  const dayList = $('stats-days'); dayList.replaceChildren();
  const dayRows = days.filter(d => d.is_today || d.off_seconds || d.charge_wh || d.discharge_wh).map(statsDayCells);
  if (!dayRows.length) dayList.append(el('p', 'stats-empty', 'Ще немає вимірів'));
  else { dayList.append(statsRow(STATS_DAY_HEADER, 'head')); for (const r of dayRows) dayList.append(statsRow(r.cells, r.highlight ? 'off' : '')); }
  for (const [id, items, charge, empty] of [['stats-outages', outages, false, 'Відключень не було'], ['stats-charges', charges, true, 'Заряджань не було']]) {
    const host = $(id); host.replaceChildren();
    if (!items.length) { host.append(el('p', 'stats-empty', empty)); continue; }
    host.append(statsRow(STATS_SESSION_HEADER, 'head'));
    for (const g of statsGroups(items, charge)) {
      host.append(el('div', 'stats-group', g.title));
      for (const l of g.lines) host.append(statsRow(l.cells, l.highlight ? 'live' : ''));
    }
  }
}
/**
 * «Лічильники» — same rules as Android CountersTable (keep in sync): rows × «Сьогодні / 7 днів / Усього» from
 * /api/stats counters (server-side day totals that outlive the 8-day history).
 */
const COUNTER_ROWS = [['Заряджено', 'charge_wh'], ['Розряджено', 'discharge_wh'], ['Спожито без світла', 'outage_energy_wh'], ['Без світла, год', 'off_seconds']];
function counterCell(key, v) {
  const n = Number(v) || 0;
  if (key === 'off_seconds') return n >= 60 ? (n / 3600).toLocaleString('uk-UA', {minimumFractionDigits: 1, maximumFractionDigits: 1}) : '—';
  return n >= 5 ? kwhNumber(n) : '—';
}
function countersRows(c) {
  if (!c?.today || !c?.window || !c?.total) return null;
  const head = ['', 'Сьогодні', `${c.window_days || 7}\u00A0${(c.window_days || 7) === 1 ? 'день' : (c.window_days || 7) < 5 ? 'дні' : 'днів'}`, 'Усього'];
  return {head, rows: COUNTER_ROWS.map(([label, key]) => [label, counterCell(key, c.today[key]), counterCell(key, c.window[key]), counterCell(key, c.total[key])])};
}
function countersNote(c) {
  if (!c?.since) return '';
  const [y, m, d] = c.since.split('-');
  return `Усього — з ${d}.${m}.${y}. Рахує сервер з вимірів (лічильники станції неповні).`;
}
function renderCounters(c) {
  const host = $('counters-table'); if (!host) return;
  const t = countersRows(c);
  $('counters').hidden = !t;
  if (!t) return;
  host.replaceChildren(statsRow(t.head, 'head'), ...t.rows.map(r => statsRow(r)));
  set('counters-note', countersNote(c));
}
/**
 * «Звіт» (GET /api/report) as a table — same rules as Android ReportTable (keep in sync, test_report_web.py):
 * rows × «Цей тиждень / Минулий» (the previous column only when it has data).
 */
function reportRows(body) {
  const cur = body?.current, prev = body?.previous;
  if (!cur || !cur.covered_days) return null;
  const cols = [cur, ...(prev?.covered_days ? [prev] : [])];
  const week = body.period === 'week';
  const head = ['', week ? 'Цей тиждень' : 'Цей місяць', ...(cols.length > 1 ? [week ? 'Минулий' : 'Минулий'] : [])];
  const dash = (v, f) => (Number(v) || 0) > 0 ? f(Number(v)) : '—';
  const rows = [
    ['Без світла', ...cols.map(c => c.off_seconds >= 60 ? spanText(c.off_seconds * 1000) : '—')],
    ['Відключень', ...cols.map(c => dash(c.outages, String))],
    ['Станція віддала, кВт·год', ...cols.map(c => c.outage_energy_wh >= 5 ? kwhNumber(c.outage_energy_wh) : '—')],
    ['Заряджено, кВт·год', ...cols.map(c => c.charge_wh >= 5 ? kwhNumber(c.charge_wh) : '—')],
    ['Вартість заряду, грн', ...cols.map(c => dash(c.charge_cost_uah, v => v.toLocaleString('uk-UA', {minimumFractionDigits: 2, maximumFractionDigits: 2})))],
  ];
  return {head, rows};
}
let reportPeriod = 'week';
async function loadReport(period = reportPeriod) {
  reportPeriod = period;
  const host = $('report-table'); if (!host) return;
  for (const b of document.querySelectorAll('.report-tab')) b.setAttribute('aria-pressed', String(b.dataset.period === period));
  try {
    const response = await apiFetch(`/api/report?period=${period}`);
    if (!response.ok) throw new Error(`HTTP ${response.status}`);
    const body = await response.json(), t = reportRows(body);
    set('report-title', body.title || '');
    host.replaceChildren(...(t ? [statsRow(t.head, 'head'), ...t.rows.map(r => statsRow(r))] : [el('p', 'stats-empty', 'Ще немає вимірів')]));
    $('report').hidden = false;
  } catch (err) {
    host.replaceChildren(el('p', 'stats-empty', `Не вдалося завантажити звіт (${err.message || err})`));
  }
}
async function loadStats() {
  const section = $('stats'); if (!section) return;
  try {
    const response = await apiFetch('/api/stats');
    if (!response.ok) throw new Error(`HTTP ${response.status}`);
    const body = await response.json();
    renderStats(body); renderCounters(body.counters);
    section.hidden = false;
  } catch (err) {
    const tiles = $('stats-tiles');
    if (tiles) tiles.replaceChildren(el('p', 'stats-empty', `Не вдалося завантажити статистику (${err.message || err})`));
  }
}
const EVENT_MARK = {light_lost: {label: '●', cls: 'ev-lost', title: 'Світло зникло'}, light_returned: {label: '○', cls: 'ev-back', title: 'Світло повернулось'},
  charging_started: {label: '⚡', cls: 'ev-charge', title: 'Почалось заряджання'}, charged_full: {label: '✓', cls: 'ev-full', title: 'Заряджено'},
  anomaly_overload_trip: {label: '!', cls: 'ev-trip', title: 'Можливо, спрацював захист від перевантаження'}};
const EVENT_PRIORITY = ['anomaly_overload_trip', 'light_lost', 'light_returned', 'charging_started', 'charged_full'];
/**
 * Chart markers: an event closer than `minGapMs` (~20 min) to the first event of the current cluster, or whose marker box
 * would overlap that cluster's marker (`markerPx` at `x(t)`), joins it; the marker sits at the cluster's first event
 * and shows the count. Same rules as the Android ChartEventClusters (keep in sync).
 */
function clusterChartEvents(events, x, markerPx = 14, minGapMs = 20 * 60e3) {
  const pts = (events || []).map(e => ({kind: e.kind, t: e.t, ms: Date.parse(e.t)})).filter(e => EVENT_MARK[e.kind] && Number.isFinite(e.ms))
    .sort((p, q) => p.ms - q.ms);
  const clusters = [];
  for (const e of pts) {
    const last = clusters[clusters.length - 1];
    if (last && (e.ms - last.firstMs < minGapMs || x(e.ms) - x(last.firstMs) < markerPx)) { last.events.push(e); last.lastMs = e.ms; }
    else clusters.push({events: [e], firstMs: e.ms, lastMs: e.ms});
  }
  return clusters.map(c => {
    const kind = EVENT_PRIORITY.find(k => c.events.some(e => e.kind === k)) || c.events[0].kind;
    return {ms: c.firstMs, firstMs: c.firstMs, lastMs: c.lastMs, count: c.events.length, kind, events: c.events};
  });
}
let lastSocChart = null;
// Phone widths keep the 320×150 drawing scaled to fit; wider screens draw in real pixels
// at a fixed height, so labels and markers stay their designed size instead of growing with the page.
function socChartBox(svg) {
  const cw = Math.round(svg.clientWidth || 0);
  if (cw <= 520) return {W: 320, H: 150};
  return {W: cw, H: cw >= 900 ? 230 : 190};
}
function renderSocChart(insights = {}, outage = {}) {
  const svg = $('soc-chart'); if (!svg) return;
  lastSocChart = {insights, outage};
  svg.replaceChildren();
  const {W, H} = socChartBox(svg);
  svg.setAttribute('viewBox', `0 0 ${W} ${H}`);
  svg.style.aspectRatio = `${W}/${H}`;
  svg.classList.toggle('wide', W !== 320);
  const L = 4, R = W - 34, T = 10, B = H - 18;
  const end = Date.now(), start = end - 24 * 3600 * 1000;
  const x = t => L + Math.max(0, Math.min(1, (t - start) / (end - start))) * (R - L);
  const y = soc => B - Math.max(0, Math.min(100, soc)) / 100 * (B - T);
  for (const p of insights.outage_periods || []) {
    const a = x(Date.parse(p.start)), b = x(Date.parse(p.end));
    if (b - a > 0.3) svg.append(svgEl('rect', {x: a.toFixed(1), y: T, width: (b - a).toFixed(1), height: B - T, class: 'chart-outage'}));
  }
  for (const level of [25, 50, 75, 100]) {
    svg.append(svgEl('line', {x1: L, x2: R, y1: y(level), y2: y(level), class: 'spark-grid'}));
    svg.append(svgEl('text', {x: R + 4, y: y(level) + 3.5, class: 'chart-label'}, `${level}%`));
  }
  const floor = floorPct(outage);
  if (floor !== null) {
    svg.append(svgEl('line', {x1: L, x2: R, y1: y(floor), y2: y(floor), class: 'chart-floor'}));
    svg.append(svgEl('text', {x: R + 4, y: y(floor) + 3.5, class: 'chart-label floor'}, `${Math.round(floor)}%`));
  }
  for (const [i, label] of ['−24 год', '−12 год', 'зараз'].entries()) {
    svg.append(svgEl('text', {x: L + i * (R - L) / 2, y: H - 3, class: 'chart-label', 'text-anchor': i === 0 ? 'start' : i === 2 ? 'end' : 'middle'}, label));
  }
  const clean = (insights.soc_history || []).map(p => ({t: Date.parse(p.t), soc: finiteOrNull(p.soc)})).filter(p => Number.isFinite(p.t) && p.soc !== null);
  if (clean.length < 2) {
    set('spark-range', clean.length ? `${Math.round(clean[0].soc)}% · історія збирається` : 'Історія збирається');
    return;
  }
  const coords = clean.map(p => `${x(p.t).toFixed(1)},${y(p.soc).toFixed(1)}`);
  svg.append(svgEl('path', {d: `M${x(clean[0].t).toFixed(1)},${B} L${coords.join(' L')} L${x(clean[clean.length - 1].t).toFixed(1)},${B} Z`, class: 'spark-area'}));
  svg.append(svgEl('polyline', {points: coords.join(' '), class: 'spark-line'}));
  const last = clean[clean.length - 1];
  svg.append(svgEl('circle', {cx: x(last.t).toFixed(1), cy: y(last.soc).toFixed(1), r: 3.5, class: 'chart-now'}));
  const socAt = t => { let best = clean[0]; for (const p of clean) if (Math.abs(p.t - t) < Math.abs(best.t - t)) best = p; return best.soc; };
  const recent = (insights.chart_events || []).filter(ev => Date.parse(ev.t) >= start);
  for (const c of clusterChartEvents(recent, x)) {
    const mark = EVENT_MARK[c.kind], t = c.ms;
    const g = svgEl('g', {class: `chart-event ${mark.cls}${c.count > 1 ? ' cluster' : ''}`});
    for (const e of c.events) g.append(svgEl('line', {x1: x(e.ms), x2: x(e.ms), y1: T, y2: B, class: 'chart-event-line'}));
    const cy = Math.max(T + 6, y(socAt(t)) - 9);
    g.append(svgEl('circle', {cx: x(t), cy, r: c.count > 1 ? 7 : 6}));
    g.append(svgEl('text', {x: x(t), y: cy + 3, 'text-anchor': 'middle'}, c.count > 1 ? String(c.count) : mark.label));
    g.append(svgEl('title', {}, c.events.map(e => `${formatClock(e.t)} · ${EVENT_MARK[e.kind].title}`).join('\n')));
    svg.append(g);
  }
  const socs = clean.map(p => p.soc);
  set('spark-range', `${Math.round(Math.min(...socs))}–${Math.round(Math.max(...socs))}%`);
}
function renderHero(data, bat, socValue, fetchFailed = false) {
  const hero = $('hero'); if (!hero) return;
  const outage = data.power_outage || {}, insights = data.insights || {}, flow = data.battery_flow || {};
  const a = outage.autonomy || {};
  const soc = finiteOrNull(socValue);
  const light = lightView(data, fetchFailed);
  set('outage-group', outage.group);
  set('outage-source', outageSourceText(outage));
  set('backup-today', formatKwh(insights.backup_energy_today_wh));
  set('standby-w', finiteOrNull(insights.standby_w) !== null ? `≈ ${Math.round(insights.standby_w)} Вт` : '—');
  const topup = insights.last_grid_charge;
  set('last-topup', topup && finiteOrNull(topup.w) !== null ? `${Math.round(topup.w)} Вт · ${formatClock(topup.t)}` : '—');
  renderToday(insights.today || null, insights.backup_energy_today_wh);
  renderScheduleDays(outage, insights);
  renderSocChart(insights, outage);
  const runtime = finiteOrNull(a.runtime_seconds);
  const floor = floorPct(outage);
  const floorText = floor !== null ? `понад резерв ${Math.round(floor)}%` : 'до 0%';
  const err = outage.error && outage.error !== 'not_fetched_yet' ? ` Графік не оновився (${outage.error}).` : '';
  set('hero-title', light.title);
  const forecast = $('hero-forecast');
  forecast.className = 'hero-forecast';
  if (light.state === 'nolink') {
    set('hero-forecast', 'Стан світла невідомий');
    set('hero-sub', light.hint ? `${light.hint} · ${scheduleDetail(outage, 'unknown')}` : scheduleDetail(outage, 'unknown'));
    set('hero-note', `Світло визначається лише за потужністю на резервному виході батареї. Без відповіді батареї стан невідомий — це не означає, що світла немає.${err}`);
  } else if (light.state === 'off') {
    const current = outage.current_outage;
    const covers = a.covers_next_outage;
    // «≈»: the runtime follows the 10-min average load (a cycling compressor), not the last reading
    const approx = a.load_basis === 'measured_backup_avg_10min' ? '≈ ' : '';
    if (runtime === null) set('hero-forecast', 'Запас: збираю виміри навантаження…');
    else if (covers === false) { set('hero-forecast', `Вистачить лише на ${approx}${formatDuration(runtime)}`); forecast.classList.add('bad'); }
    else { set('hero-forecast', `Вистачить на ${approx}${formatDuration(runtime)}`); forecast.classList.add('good'); }
    // Only a positive backup-output reading is the house load (negative = sensor noise).
    const backupW = finiteOrNull(insights.backup_output_w);
    const detail = outage.grid_detail || {};
    const trip = detail.overload_trip;
    const parts = [trip ? `Можливо, спрацював захист від перевантаження (останнє ${Math.round(trip.last_w)} Вт)` : null,
      backupW !== null && backupW > 0 ? `Споживання ${Math.round(backupW)} Вт` : 'навантаження зараз 0 Вт',
      current?.end ? (current.kind === 'schedule' ? `Світло за графіком о ${formatClock(current.end)}` : `Повернення о ${formatClock(current.end)}`) : 'час повернення невідомий'];
    set('hero-sub', parts.filter(Boolean).join(' · '));
    set('hero-note', `Час — енергія ${floorText} ${autonomyBasisText(a)}.${err}`);
  } else {
    // at 100 % the station still tops up a few watts (ETA 0) — same wording as Android WidgetSummary
    if (flow.available && flow.direction === 'charging' && (flow.charge_eta_seconds === 0 || (soc !== null && soc >= 100))) set('hero-forecast', 'Заряджено · дозаряд');
    else if (flow.available && flow.direction === 'charging') set('hero-forecast', `Заряджається · до 100% ≈ ${formatDuration(flow.charge_eta_seconds)}`);
    else if (soc !== null && soc >= 99 && (!flow.available || flow.direction === 'idle')) set('hero-forecast', 'Заряджено');
    else if (runtime !== null) set('hero-forecast', `Запасу на ${formatDuration(runtime)}`);
    else set('hero-forecast', flow.direction === 'discharging' ? 'Розряджається' : 'Очікування');
    // «не опубліковано» / «без відключень» is already in the schedule rows below — not repeated in the hero.
    const detail = scheduleDetail(outage, light.state);
    const shownBelow = outage.available && !outage.schedule_unavailable && ['Графік не опубліковано', 'За графіком без відключень'].includes(detail);
    set('hero-sub', detail);
    const subNode = $('hero-sub'); if (subNode) subNode.dataset.redundant = shownBelow ? '1' : '';
    // UPS bypass: the backup output draws but the grid feeds it (see server/gridstate.py «Bypass»)
    const gd = outage.grid_detail || {};
    const bypass = gd.bypass_now ? ' Визначено: байпас — резервний вихід живиться від мережі, батарея не розряджається.'
      : gd.pending_outage ? ' Резервний вихід споживає — перевіряю, чи розряджається батарея (можливий байпас).' : '';
    set('hero-note', runtime === null
      ? `Прогноз запасу з’явиться після першого відключення (навантаження міряється на резервному виході).${bypass}${err}`
      : `Запас — енергія ${floorText} ${autonomyBasisText(a)}. Світло — за резервним виходом Venus.${bypass}${err}`);
  }
  // «Чи вистачить» + «зарядиться лише до …» — computed by the server (sufficiency.py)
  const suff = data.sufficiency || {};
  const verdictEl = $('hero-verdict'), adviceEl = $('hero-advice');
  if (verdictEl) {
    verdictEl.hidden = !suff.verdict;
    verdictEl.textContent = suff.verdict?.text || '';
    verdictEl.className = `hero-verdict ${suff.verdict ? (suff.verdict.ok ? 'good' : 'bad') : ''}`.trim();
  }
  if (adviceEl) { adviceEl.hidden = !suff.advice; adviceEl.textContent = suff.advice || ''; }
  // with light on the verdict already names the next outage («На відключення завтра 21:00–00:00 …») — no repeat below it
  const subEl = $('hero-sub');
  if (subEl) subEl.hidden = Boolean(suff.verdict && light.state === 'on');
  const fc = $('hero-forecast');  // «Запасу на …» = the reserve the verdict already judges
  if (fc) fc.hidden = Boolean(suff.verdict && light.state === 'on' && fc.textContent.startsWith('Запасу на'));
  const drawEl = $('hero-grid-draw');
  if (drawEl) { const text = gridDrawText(data, light.state); drawEl.hidden = !text; drawEl.textContent = text; }
  hero.dataset.state = light.state;
  const modeChip = $('mode-chip');
  if (modeChip) {
    const modeName = data.methods?.['ES.GetMode']?.ok ? data.methods['ES.GetMode'].data?.mode : null;
    modeChip.hidden = !modeName;
    modeChip.textContent = modeName ? `Режим: ${ukMode(modeName)}` : '';
  }
  const sub = $('hero-sub'); if (sub) { sub.hidden = light.state !== 'off' && light.state !== 'nolink' && sub.dataset.redundant === '1'; }
}
/**
 * «Калькулятор» — same rules as Android EnergyCalc (keep in sync): power × time → energy, cost, share of the battery,
 * charge after it and how long the usable charge lasts at that power. Null when the power or the time is not positive.
 */
const CALC_TARIFF = 4.32, CALC_BACKUP_LIMIT_W = 2500;
const CALC_PRESETS = [['Чайник', 2000, 5], ['Мікрохвильовка', 1000, 5], ['Бойлер', 1500, 60], ['Обігрівач', 1500, 60], ['Пральна', 500, 90],
  ['Холодильник', 100, 1440], ['Телевізор', 100, 180], ['Ноутбук', 65, 240], ['Роутер', 15, 1440]];
function calcNum(v, digits) { return Number(v).toLocaleString('uk-UA', {minimumFractionDigits: digits, maximumFractionDigits: digits}); }
function energyCalc(watts, seconds, battery = null, tariff = CALC_TARIFF) {
  const w = Number(watts), sec = Number(seconds);
  if (watts === null || watts === undefined || !Number.isFinite(w) || w <= 0 || !Number.isFinite(sec) || sec <= 0) return null;
  const fin = v => v !== null && v !== undefined && Number.isFinite(Number(v)) ? Number(v) : null;
  const wh = w * sec / 3600;
  const pick = (v, ok) => { const n = fin(v); return n !== null && ok(n) ? n : null; };  // (null >= 0 is true in JS)
  const rated = pick(battery?.rated_wh, n => n > 0), stored = pick(battery?.stored_wh, n => n >= 0), floor = pick(battery?.floor_pct, n => n > 0);
  let usable = fin(battery?.usable_wh);
  if (usable === null && stored !== null) usable = stored - (rated !== null && floor !== null ? rated * floor / 100 : 0);
  if (usable !== null) usable = Math.max(0, usable);
  const fits = usable === null ? null : wh <= usable;
  const t = fin(tariff);
  return {
    energy: wh < 999.5 ? `${Math.round(wh)}\u00A0Вт·год` : `${calcNum(wh / 1000, 2)}\u00A0кВт·год`,
    cost: t !== null && t > 0 ? `${calcNum(wh / 1000 * t, 2)}\u00A0грн` : null,
    battery_share: rated !== null ? `${Math.round(wh / rated * 100)}\u00A0%` : null,
    soc_after: fits === true && rated !== null && stored !== null ? `${Math.round((stored - wh) / rated * 100)}\u00A0%` : null,
    fits,
    runtime: usable !== null ? spanText(Math.round(usable / w * 3600) * 1000) : null,
    runtime_to: `до ${floor === null ? '0' : floor % 1 ? calcNum(floor, 1) : String(floor)}\u00A0%`,
    over_limit: w > CALC_BACKUP_LIMIT_W,
  };
}
let calcBattery = null;
function calcInput(id) { const v = String($(id)?.value ?? '').trim().replace(',', '.'); return v === '' ? null : Number(v); }
function renderCalc() {
  if (!$('calc-watts')) return;
  const store = {}; for (const id of ['calc-watts', 'calc-hours', 'calc-minutes', 'calc-tariff']) store[id] = $(id).value;
  try { localStorage.setItem('marstek-calc', JSON.stringify(store)); } catch (e) { /* private mode */ }
  const seconds = (calcInput('calc-hours') || 0) * 3600 + (calcInput('calc-minutes') || 0) * 60;
  const r = energyCalc(calcInput('calc-watts'), seconds, calcBattery, calcInput('calc-tariff'));
  const rows = $('calc-rows'); rows.replaceChildren();
  set('calc-energy', r ? r.energy : '—');
  $('calc-warning').hidden = !r?.over_limit;
  if (!r) { rows.append(el('p', 'stats-empty', 'Вкажіть потужність і час')); return; }
  const add = (k, v, cls = '') => { const d = el('div', `calc-row ${cls}`.trim()); d.append(el('span', '', k), el('b', '', v)); rows.append(d); };
  if (r.cost) add('Коштуватиме', r.cost);
  if (r.battery_share) add('Від повної батареї', r.battery_share);
  if (r.fits === true && r.soc_after) add('Заряд після', r.soc_after);
  if (r.fits === false) add('Від поточного заряду', 'не вистачить', 'bad');
  if (r.runtime) add('Заряду вистачить на', `${r.runtime} · ${r.runtime_to}`);
}
function initCalc() {
  const host = $('calc-presets'); if (!host) return;
  let saved = {}; try { saved = JSON.parse(localStorage.getItem('marstek-calc') || '{}'); } catch (e) { saved = {}; }
  const defaults = {'calc-watts': '1500', 'calc-hours': '0', 'calc-minutes': '30', 'calc-tariff': '4,32'};
  for (const [id, v] of Object.entries(defaults)) { $(id).value = saved[id] ?? v; $(id).addEventListener('input', renderCalc); }
  for (const [name, w, min] of CALC_PRESETS) {
    const b = el('button', 'calc-preset'); b.type = 'button';
    b.append(el('span', '', name), el('small', '', `${w}\u00A0Вт`));
    b.addEventListener('click', () => { $('calc-watts').value = w; $('calc-hours').value = Math.floor(min / 60); $('calc-minutes').value = min % 60; renderCalc(); });
    host.append(b);
  }
  renderCalc();
}
function render(data) {
  const m=data.methods||{}, wifi=good(m['Wifi.GetStatus']), ble=good(m['BLE.GetStatus']), bat=good(m['Bat.GetStatus']), es=good(m['ES.GetStatus']), mode=good(m['ES.GetMode']), em=good(m['EM.GetStatus']);
  const required = m['Bat.GetStatus']?.ok && m['ES.GetStatus']?.ok;
  $('conn-dot').className=`status-led ${required?'on':'off'}`;
  set('conn-label', required ? 'Пристрій відповідає' : 'Часткова телеметрія');
  const updated=data.collected_at ? new Date(data.collected_at) : null;
  set('last-updated', updated ? `Оновлено ${updated.toLocaleTimeString('uk-UA',{hour:'2-digit',minute:'2-digit',second:'2-digit'})}` : 'Очікую на перший вимір');
  set('device-model', data.device?.model || 'Marstek'); set('device-ip',data.device?.ip); set('device-port',data.device?.udp_port);
  const soc=bat.soc ?? es.bat_soc;
  const socNumber=Number(soc);
  set('soc-value', Number.isFinite(socNumber) ? Math.round(socNumber) : '—');
  const socPct = Math.max(0, Math.min(100, socNumber || 0));
  $('soc-ring').style.setProperty('--soc', `${socPct}%`);
  // gradient spans the full track: the fill's colour at its tip matches the charge level (like the app)
  const fill = document.querySelector('#soc-ring .soc-fill'); if (fill) fill.style.backgroundSize = socPct > 0 ? `${(10000 / socPct).toFixed(1)}% 100%` : '100% 100%';
  $('soc-ring').setAttribute('aria-valuenow', Number.isFinite(socNumber) ? String(Math.round(socNumber)) : '0');
  const batteryWh = bat.bat_capacity ?? es.bat_cap;
  const ratedWh = bat.rated_capacity ?? es.bat_cap;
  calcBattery = {rated_wh: ratedWh, stored_wh: batteryWh, usable_wh: data.power_outage?.autonomy?.usable_wh, floor_pct: data.power_outage?.autonomy?.floor_pct}; renderCalc();
  set('capacity-kwh', formatKwh(batteryWh));
  set('capacity', batteryWh != null && ratedWh != null ? `${formatKwh(batteryWh)} / ${formatKwh(ratedWh)}` : formatKwh(batteryWh));
  set('temperature', num(bat.bat_temp,'°C'));
  set('mode',ukMode(mode.mode));
  set('charge-permission',`Заряджання: ${yesNo(bat.charg_flag)}`); set('discharge-permission',`Розряджання: ${yesNo(bat.dischrg_flag)}`);
  renderBatteryFlow(data.battery_flow || {});
  const usable = finiteOrNull(data.power_outage?.autonomy?.usable_wh), flowW = finiteOrNull(data.battery_flow?.power_w);
  if (data.battery_flow?.direction === 'discharging' && usable !== null && flowW) set('discharge-eta', formatDuration(usable / Math.abs(flowW) * 3600));
  const floor = floorPct(data.power_outage);
  set('discharge-eta-label', floor !== null ? `До резерву ${Math.round(floor)}%` : 'До 0%');
  lastData = data;
  renderHero(data, bat, soc);
  set('grid-sign-note', 'Знак +/− як у пристрої');
  set('grid-power',num(es.ongrid_power,'Вт')); set('offgrid-power',num(es.offgrid_power,'Вт'));
  set('ct-state',mode.ct_state === 0 ? 'Не підключено' : mode.ct_state === 1 ? 'Підключено' : '—');
  set('total-grid-in',formatKwh(es.total_grid_input_energy)); set('total-grid-out',formatKwh(es.total_grid_output_energy)); set('total-load',formatKwh(es.total_load_energy));
  set('em-a',num(em.a_power,'Вт'));set('em-b',num(em.b_power,'Вт'));set('em-c',num(em.c_power,'Вт'));set('em-total',num(em.total_power,'Вт'));
  set('diag-mode', ukMode(mode.mode));
  set('em-energy',em.input_energy != null || em.output_energy != null ? `${formatKwh(em.input_energy)} / ${formatKwh(em.output_energy)}` : '—');

  set('wifi-rssi',num(wifi.rssi,'dBm'));set('wifi-ip',wifi.sta_ip);set('wifi-gateway',wifi.sta_gate);set('wifi-mask',wifi.sta_mask);set('wifi-dns',wifi.sta_dns);set('wifi-ssid',wifi.ssid);set('wifi-mac',wifi.wifi_mac);set('ble-state',ble.state);set('ble-mac',ble.ble_mac);
  const okCount=Object.values(m).filter(x=>x?.ok).length; set('api-summary',`${okCount}/${Object.keys(labels).length} методів відповіли`);
  renderMethodList(m);
  $('raw-data').textContent=JSON.stringify(m,null,2);
  if (m['ES.GetStatus']?.ok) addPoint(es,bat);
}
async function refresh() {
  try {
    const r = await apiFetch('/api/status');
    if (r.status === 401) { const had = Boolean(readToken()); saveToken(''); showTokenForm(had); throw new Error('Потрібен токен'); }
    if (!r.ok) throw new Error(`HTTP ${r.status}`);
    render(await r.json());
  }
  catch(e){
    $('conn-dot').className='status-led off';set('conn-label','Дашборд не отримує дані');set('last-updated',e.message);
    if (lastData) { const m = lastData.methods || {}; renderHero(lastData, good(m['Bat.GetStatus']), good(m['Bat.GetStatus']).soc, true); }
  }
}
let lastData = null;
let journalEvents = [];
let journalFilter = '';
const CATEGORY_LABEL = {light: 'Світло', battery: 'Батарея', connection: 'Зв’язок', anomaly: 'Аномалія', system: 'Система'};
let journalStartedAt = null;
function sinceText(ms) { const m = Math.max(1, Math.round(ms / 60000)), d = Math.floor(m / 1440), h = Math.floor((m % 1440) / 60); return d ? `${d} дн ${h} год` : h ? `${h} год ${m % 60} хв` : `${m} хв`; }
function journalTime(iso) {
  const d = new Date(iso);
  return Number.isNaN(d.getTime()) ? '—' : d.toLocaleString('uk-UA', {timeZone: 'Europe/Kyiv', year: 'numeric', month: '2-digit', day: '2-digit', hour: '2-digit', minute: '2-digit', second: '2-digit'});
}
function renderJournal() {
  const list = $('journal-list'); if (!list) return;
  list.replaceChildren();
  const rows = journalEvents.filter(e => !journalFilter || e.category === journalFilter);
  if (!rows.length) {
    const li = document.createElement('li'); li.className = 'journal-empty';
    const started = journalStartedAt ? Date.parse(journalStartedAt) : NaN;
    li.textContent = journalFilter ? 'У цій категорії подій ще немає.' : 'Подій ще немає. Вони зʼявляться, коли зміниться стан (світло, заряд, звʼязок).' +
      (Number.isFinite(started) ? ` Журнал сервера ведеться ${sinceText(Date.now() - started)}.` : '');
    list.append(li); return;
  }
  for (const e of rows) {
    const li = document.createElement('li'); li.className = `journal-row cat-${e.category}`;
    const time = document.createElement('time'); time.dateTime = e.ts; time.textContent = journalTime(e.ts);
    const cat = document.createElement('b'); cat.textContent = CATEGORY_LABEL[e.category] || e.category;
    const text = document.createElement('span'); text.textContent = e.text;
    li.append(time, cat, text); list.append(li);
  }
}
async function loadJournal() {
  try {
    const r = await apiFetch('/api/events?limit=200');
    if (r.status === 404) { journalEvents = []; const list = $('journal-list'); if (list) list.replaceChildren(el('li', 'journal-empty', 'Сервер старої версії — оновіть сервер, щоб бачити журнал.')); return; }
    if (!r.ok) return;
    const body = await r.json();
    journalEvents = body.events || [];
    journalStartedAt = body.journal_started_at || null;
    renderJournal();
  } catch (e) { /* keep the last list */ }
}
function csvCell(value) { const s = value === null || value === undefined ? '' : String(value); return /[",\n;]/.test(s) ? `"${s.replace(/"/g, '""')}"` : s; }
function exportJournalCsv() {
  const rows = journalEvents.filter(e => !journalFilter || e.category === journalFilter);
  const lines = ['time;category;kind;value;text', ...rows.map(e => [e.ts, e.category, e.kind, e.value, e.text].map(csvCell).join(';'))];
  const blob = new Blob(['\ufeff' + lines.join('\n')], {type: 'text/csv;charset=utf-8'});
  const a = document.createElement('a'); a.href = URL.createObjectURL(blob); a.download = 'marstek-journal.csv';
  document.body.append(a); a.click(); a.remove(); setTimeout(() => URL.revokeObjectURL(a.href), 1000);
}
document.querySelectorAll('.journal-filter button').forEach(button => button.addEventListener('click', () => {
  journalFilter = button.dataset.filter || '';
  document.querySelectorAll('.journal-filter button').forEach(b => b.classList.toggle('active', b === button));
  renderJournal();
}));
$('journal-csv')?.addEventListener('click', exportJournalCsv);
let deferredInstallPrompt = null;
const installButton = $('install-app');
window.addEventListener('beforeinstallprompt', event => {
  event.preventDefault();
  deferredInstallPrompt = event;
  if (installButton) installButton.hidden = false;
});
if (installButton) installButton.addEventListener('click', async () => {
  if (!deferredInstallPrompt) return;
  deferredInstallPrompt.prompt();
  await deferredInstallPrompt.userChoice;
  deferredInstallPrompt = null;
  installButton.hidden = true;
});
window.addEventListener('appinstalled', () => { if (installButton) installButton.hidden = true; });
if ('serviceWorker' in navigator && window.isSecureContext) {
  navigator.serviceWorker.register('/sw.js', {scope: '/'}).catch(error => console.warn('PWA offline shell registration failed', error));
}
document.querySelector('.diagnostics')?.addEventListener('toggle', drawChart);
initCalc(); refresh(); loadJournal(); loadStats(); loadReport();
for (const b of document.querySelectorAll('.report-tab')) b.addEventListener('click', () => loadReport(b.dataset.period));
 loadExtraSchedules(); setInterval(loadExtraSchedules,300000); setInterval(renderExtraSchedules,60000); setInterval(refresh,15000); setInterval(loadJournal,60000); setInterval(loadStats,300000); window.addEventListener('resize',drawChart);
