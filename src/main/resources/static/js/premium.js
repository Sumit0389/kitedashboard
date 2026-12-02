// Premium Drop: the second tab under Deploy Strategy, and the "Run Premium Drop today?" prompt shown after sign-in.
// The strategy runs on the server; this page only shows it and sends the user's choices.
import { api, fmt } from './api.js';
import { $, el, setText, option, notice, toast, confirmDialog } from './ui.js';

const MAX_LOTS = 50;
const PHASE = {
  IDLE: 'Not scheduled', OFF: 'Off today', SCHEDULED: 'Waiting', WATCHING: 'Watching', ENTERING: 'Selling',
  SOLD: 'Sold', STOPPED_OUT: 'Stop-loss hit', SQUARED_OFF: 'Squared off', NO_TRADE: 'No trade today',
  EXITED: 'Stopped', FAILED: 'Failed',
};
const BUSY = new Set(['WATCHING', 'ENTERING', 'SOLD']);

let started = false;
let timer = null;
let view = null;
let formDirty = false;
let busy = false;

const fillLots = (sel) => { if (!sel.options.length) sel.replaceChildren(...Array.from({ length: MAX_LOTS }, (_, i) => option(String(i + 1)))); };

function modeText(mode) {
  if (mode === 'LIVE') return { cls: 'live', text: 'Live orders are on: the app will place real orders in your Zerodha account on its own.' };
  if (mode === 'DRY_RUN') return { cls: '', text: 'Dry run is on: the orders are only written to the log, nothing is sent to Zerodha.' };
  return { cls: '', text: 'Mock account: every order fills on paper. Nothing can reach your real account.' };
}

function rangeText(index) {
  return index === 'SENSEX' ? 'premium ₹300–350, closest to ₹325' : 'premium ₹200–220, closest to ₹210';
}

// ---------------------------------------------------------------- tab

export function start() {
  if (!started) {
    started = true;
    fillLots($('pd-lots'));
    $('pd-form').addEventListener('input', () => { formDirty = true; rule(); });
    $('pd-form').addEventListener('change', () => { formDirty = true; rule(); });
    $('pd-form').addEventListener('submit', (e) => { e.preventDefault(); saveSettings(); });
    $('pd-run').addEventListener('change', toggleRun);
    $('pd-stop').addEventListener('click', stopStrategy);
  }
  refresh();
  if (!timer) timer = setInterval(() => { if ($('pd-view').hidden || $('view-deploy').hidden) { stop(); return; } refresh(); }, 1000);
}

export function stop() {
  clearInterval(timer);
  timer = null;
}

async function refresh() {
  try {
    render(await api('/api/strategy/premium-drop'));
  } catch (e) {
    notice($('pd-error'), e.message);
  }
}

function formValues() {
  return { index: $('pd-index').value, startTime: $('pd-start').value, lots: parseInt($('pd-lots').value, 10) };
}

function rule() {
  const f = formValues();
  setText($('pd-rule'), `${f.index === 'SENSEX' ? 'SENSEX' : 'NIFTY 50'}, nearest expiry: at ${f.startTime || '09:30'} mark one call and one put (${rangeText(f.index)}). `
    + 'Sell the first that falls 10% below its mark at market, stop-loss buy at the mark. One trade a day. Watching ends 14:30; square-off 15:14. Product NRML.');
}

function render(v) {
  view = v;
  notice($('pd-error'), '');
  const locked = BUSY.has(v.phase);
  if (!formDirty || locked) {
    $('pd-index').value = v.settings.index;
    $('pd-start').value = v.settings.startTime;
    $('pd-lots').value = String(v.settings.lots);
    formDirty = false;
  }
  for (const id of ['pd-index', 'pd-start', 'pd-lots', 'pd-save']) $(id).disabled = locked || busy;
  const run = $('pd-run');
  run.checked = v.runToday || locked;
  run.disabled = busy || locked || !v.weekday || ['STOPPED_OUT', 'SQUARED_OFF', 'NO_TRADE', 'EXITED', 'FAILED'].includes(v.phase);
  run.parentElement.classList.toggle('on', run.checked);
  rule();

  const phase = $('pd-phase');
  phase.className = `pd-phase ${v.phase}`;
  setText(phase, PHASE[v.phase] || v.phase);
  setText($('pd-message'), v.message + (v.runMode === 'DRY_RUN' ? ' (dry run)' : ''));
  setText($('pd-countdown'), countdown(v));
  $('pd-stop').hidden = !['SCHEDULED', 'WATCHING', 'SOLD'].includes(v.phase);
  $('pd-stop').textContent = v.phase === 'SOLD' ? 'Stop strategy and buy back' : 'Stop strategy';

  renderSides(v);
  renderTrade(v);
  renderLog(v);
}

/** Seconds from now (India time) to an HH:MM time today, or null when it has passed. */
function secondsUntil(nowMs, hhmm) {
  const parts = Object.fromEntries(new Intl.DateTimeFormat('en-GB', { timeZone: 'Asia/Kolkata', hour: '2-digit', minute: '2-digit', second: '2-digit', hourCycle: 'h23' })
    .formatToParts(new Date(nowMs)).map((p) => [p.type, p.value]));
  const now = (+parts.hour) * 3600 + (+parts.minute) * 60 + (+parts.second);
  const [h, m] = hhmm.split(':').map(Number);
  const s = h * 3600 + m * 60 - now;
  return s > 0 ? s : null;
}

function hms(s) {
  const h = Math.floor(s / 3600), m = Math.floor((s % 3600) / 60), sec = s % 60;
  return h ? `${h}h ${String(m).padStart(2, '0')}m` : `${m}:${String(sec).padStart(2, '0')}`;
}

function countdown(v) {
  const at = (label, t) => { const s = secondsUntil(v.now, t); return s == null ? '' : `${label} in ${hms(s)} (${t})`; };
  if (v.phase === 'SCHEDULED') return at('Marks', v.settings.startTime) || 'Marking now';
  if (v.phase === 'WATCHING') return at('Watch ends', v.watchUntil);
  if (v.phase === 'SOLD') return at('Square-off', v.squareOff);
  return '';
}

function row(dl, label, value, cls) {
  dl.append(el('dt', null, label));
  dl.append(el('dd', cls || null, value));
}

function renderSides(v) {
  const box = $('pd-sides');
  if (!v.sides.length) {
    const index = v.settings.index;
    const card = (kind) => {
      const d = el('div', 'pd-side EMPTY');
      d.append(el('h3', null, kind === 'CE' ? 'CALL' : 'PUT'));
      d.append(el('p', 'muted', ['IDLE', 'OFF', 'SCHEDULED'].includes(v.phase)
        ? `Picked at ${v.settings.startTime}: ${rangeText(index)}.` : 'Not marked today.'));
      return d;
    };
    box.replaceChildren(card('CE'), card('PE'));
    return;
  }
  const order = ['CE', 'PE'];
  const nodes = order.map((kind) => {
    const s = v.sides.find((x) => x.kind === kind);
    if (!s) {
      const d = el('div', 'pd-side EMPTY');
      d.append(el('h3', null, kind === 'CE' ? 'CALL' : 'PUT'), el('p', 'muted', 'Nothing was priced in range, so this side is not watched.'));
      return d;
    }
    const d = el('div', `pd-side ${s.state}`);
    const h = el('h3', null, `${kind === 'CE' ? 'CALL' : 'PUT'} ${fmt.int(s.strike)}`);
    h.append(el('small', null, { WATCHING: 'Watching', SOLD: 'Sold', NOT_WATCHED: 'Not watched', ENDED: 'Ended' }[s.state] || s.state));
    d.append(h);
    const dl = el('dl');
    row(dl, 'Contract', s.symbol);
    row(dl, 'Marked price', fmt.price(s.marked));
    row(dl, 'Sells at (−10%)', fmt.price(s.level));
    row(dl, 'Live price', fmt.price(s.ltp), s.ltp != null && s.ltp <= s.level ? 'loss' : null);
    row(dl, 'Move from mark', s.movePct == null ? '-' : fmt.pct(s.movePct), s.movePct != null && s.movePct < 0 ? 'loss' : s.movePct > 0 ? 'gain' : null);
    d.append(dl);
    // how far the price has fallen towards the 10% entry level
    const progress = s.movePct == null ? 0 : Math.max(0, Math.min(100, (-s.movePct / 10) * 100));
    const bar = el('div', `pd-bar${progress >= 100 ? ' hit' : ''}`);
    const fill = el('i');
    fill.style.width = `${progress}%`;
    bar.append(fill);
    bar.title = `${progress.toFixed(0)}% of the way to the entry level`;
    if (s.state === 'WATCHING') d.append(bar);
    return d;
  });
  box.replaceChildren(...nodes);
}

function cell(label, value, cls) {
  const d = el('div');
  d.append(el('span', null, label), el('b', cls || null, value));
  return d;
}

function renderTrade(v) {
  const box = $('pd-trade');
  const t = v.trade;
  if (!t) { box.replaceChildren(); return; }
  const g = el('div', 'pd-trade');
  g.append(cell('Sold', `${t.qty} × ${t.symbol}`));
  g.append(cell('Sell price', t.sellPrice > 0 ? fmt.price(t.sellPrice) : 'waiting for fill'));
  if (t.trigger > 0) g.append(cell('Stop-loss', `trigger ${fmt.price(t.trigger)}, limit ${fmt.price(t.limit)}`));
  if (t.trigger > 0) g.append(cell('Stop-loss kept by', t.appStop ? 'the app (market buy)' : `Zerodha order ${t.stopOrderId}`));
  if (t.exitPrice > 0 || t.exitIds) g.append(cell('Bought back', t.exitPrice > 0 ? fmt.price(t.exitPrice) : `order ${t.exitIds}`));
  else g.append(cell('Live price', fmt.price(t.ltp)));
  if (t.pnl != null) g.append(cell(t.exitPrice > 0 ? 'P&L' : 'Open P&L', fmt.signed(t.pnl), t.pnl >= 0 ? 'gain' : 'loss'));
  box.replaceChildren(g);
}

function renderLog(v) {
  const list = $('pd-log');
  if (!v.events.length) { list.replaceChildren(el('li', 'empty', 'Nothing yet today.')); return; }
  list.replaceChildren(...v.events.slice().reverse().map((e) => {
    const li = el('li');
    const time = el('time', null, new Date(e.at).toLocaleTimeString('en-GB', { timeZone: 'Asia/Kolkata' }));
    li.append(time, el('span', null, e.text));
    return li;
  }));
}

async function send(path, method, body) {
  busy = true;
  try {
    const v = await api(path, { method, body });
    formDirty = false;
    render(v);
    return v;
  } catch (e) {
    notice($('pd-error'), e.message);
    refresh();
    return null;
  } finally {
    busy = false;
  }
}

async function saveSettings() {
  const v = await send('/api/strategy/premium-drop/settings', 'PUT', formValues());
  if (v) toast('Premium Drop settings saved.');
}

async function toggleRun() {
  const on = $('pd-run').checked;
  if (on && view && view.mode === 'LIVE') {
    const f = formValues();
    const ok = await confirmDialog('Run Premium Drop with live orders?',
      `${f.index} at ${f.startTime}, ${f.lots} lot(s). The app will sell and place a stop-loss in your Zerodha account on its own today.`, 'Run today with live orders');
    if (!ok) { $('pd-run').checked = false; return; }
  }
  const v = await send('/api/strategy/premium-drop/today', 'POST', { run: on, ...formValues() });
  if (v) toast(on ? 'Premium Drop scheduled for today.' : 'Premium Drop is off for today.');
}

async function stopStrategy() {
  const sold = view && view.phase === 'SOLD';
  const ok = await confirmDialog(sold ? 'Stop and buy back now?' : 'Stop Premium Drop for today?',
    sold ? `Cancels the stop-loss and buys back ${view.trade.qty} ${view.trade.symbol} at market now. No more trades today.`
      : 'Nothing has been sold. It stops watching and does not trade today.', sold ? 'Buy back now' : 'Stop');
  if (!ok) return;
  const v = await send('/api/strategy/premium-drop/stop', 'POST');
  if (v) toast(v.message);
}

// ---------------------------------------------------------------- prompt after sign-in

const ASKED = 'kd-pd-asked';

/** Asks "Run Premium Drop today?" once a day, until it is answered. */
export async function askIfNeeded() {
  let v;
  try { v = await api('/api/strategy/premium-drop'); } catch { return; }
  if (!v.ask || sessionStorage.getItem(ASKED) === v.today) return;
  const dlg = $('pd-ask');
  fillLots($('pd-ask-lots'));
  $('pd-ask-index').value = v.settings.index;
  $('pd-ask-start').value = v.settings.startTime;
  $('pd-ask-lots').value = String(v.settings.lots);
  const m = modeText(v.mode);
  const box = $('pd-ask-mode');
  box.className = `pd-ask-mode ${m.cls}`;
  box.textContent = m.text;
  const err = $('pd-ask-error');
  err.hidden = true;
  const ruleText = () => setText($('pd-ask-text'), `At the start time it marks one call and one put of the nearest expiry (${rangeText($('pd-ask-index').value)}), `
    + 'sells the first one that falls 10% at market with a stop-loss at the mark, and squares off at 15:14. Only one trade a day.');
  ruleText();
  $('pd-ask-index').onchange = ruleText;

  const answer = async (run) => {
    $('pd-ask-yes').disabled = $('pd-ask-no').disabled = true;
    try {
      await api('/api/strategy/premium-drop/today', {
        method: 'POST',
        body: { run, index: $('pd-ask-index').value, startTime: $('pd-ask-start').value, lots: parseInt($('pd-ask-lots').value, 10) },
      });
      dlg.close();
      toast(run ? `Premium Drop scheduled: ${$('pd-ask-index').value} at ${$('pd-ask-start').value}.` : 'Premium Drop will not run today.');
      if (started && !$('pd-view').hidden) refresh();
    } catch (e) {
      err.textContent = e.message;
      err.hidden = false;
    } finally {
      $('pd-ask-yes').disabled = $('pd-ask-no').disabled = false;
    }
  };
  $('pd-ask-yes').onclick = () => answer(true);
  $('pd-ask-no').onclick = () => answer(false);
  // Esc closes it without answering; it asks again on the next visit today, not again in this tab
  dlg.addEventListener('cancel', () => sessionStorage.setItem(ASKED, v.today), { once: true });
  dlg.showModal();
}
