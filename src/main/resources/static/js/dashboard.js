import { api, fmt } from './api.js';
import { $, el, setText, toast, run, confirmDialog, live } from './ui.js';

const INDEXES = ['NIFTY', 'SENSEX'];
const STATUS_TEXT = { DISARMED: 'Not armed', ARMED: 'Armed', EXITING: 'Closing positions', TRIGGERED: 'Limit reached' };

let latest = null;
let busy = false; // true while an arm/disarm request is in flight

/** Writes a price into a cell and flashes it green or red when it moves. */
function setPrice(td, value, text) {
  const prev = td.dataset.p === undefined ? null : Number(td.dataset.p);
  if (value != null && prev !== null && prev !== value) {
    td.classList.remove('f-up', 'f-down');
    void td.offsetWidth; // restart the animation
    td.classList.add(value > prev ? 'f-up' : 'f-down');
  }
  if (value != null) td.dataset.p = String(value);
  setText(td.firstChild, text);
}


// ---------------------------------------------------------------- option chain

function buildChainPanel(name) {
  const root = el('article', 'panel');
  root.id = `chain-${name}`;

  const head = el('div', 'panel-head');
  head.append(el('h2', null, name), el('span', 'spot', '-'));
  const select = el('select');
  select.setAttribute('aria-label', `${name} expiry`);
  select.addEventListener('change', () => run(() => api(`/api/option-chain/${name}/expiry`, { method: 'PUT', body: { expiry: select.value } })));
  head.append(select);

  const scroll = el('div', 'scroll');
  const table = el('table');
  table.innerHTML =
    '<thead><tr><th colspan="2">Calls</th><th class="strike"></th><th colspan="2">Puts</th></tr>' +
    '<tr><th>OI</th><th>LTP</th><th class="strike">Strike</th><th>LTP</th><th>OI</th></tr></thead>';
  const body = el('tbody');
  table.append(body);
  scroll.append(table);

  const empty = el('p', 'empty', 'Loading instruments');
  root.append(head, scroll, empty);
  root._ = { spot: head.querySelector('.spot'), select, body, empty, key: '' };
  return root;
}

function priceCell() {
  const td = el('td');
  td.append(el('span'), el('small'));
  return td;
}

function buildChainRow(strike) {
  const tr = el('tr');
  const cells = { ceOi: el('td'), ceLtp: priceCell(), strike: el('td', 'strike', fmt.int(strike)), peLtp: priceCell(), peOi: el('td') };
  tr.append(cells.ceOi, cells.ceLtp, cells.strike, cells.peLtp, cells.peOi);
  tr._cells = cells;
  return tr;
}

function renderChain(name, c) {
  const p = $(`chain-${name}`)._;
  setText(p.spot, c && c.spot != null ? fmt.price(c.spot) : '-');
  if (!c) return;

  // expiry dropdown
  const want = c.expiries.join(',');
  if (p.select.dataset.list !== want) {
    p.select.replaceChildren(...c.expiries.map((d) => { const o = el('option', null, d); o.value = d; return o; }));
    p.select.dataset.list = want;
  }
  if (c.expiry && p.select.value !== c.expiry && document.activeElement !== p.select) p.select.value = c.expiry;

  if (!c.rows.length) {
    p.empty.hidden = false;
    setText(p.empty, c.ready ? 'Waiting for the first prices.' : 'Loading instruments');
    p.body.replaceChildren();
    p.key = '';
    return;
  }
  p.empty.hidden = true;

  const key = `${c.expiry}|${c.rows.map((r) => r.strike).join(',')}`;
  if (key !== p.key) { p.body.replaceChildren(...c.rows.map((r) => buildChainRow(r.strike))); p.key = key; }

  c.rows.forEach((r, i) => {
    const tr = p.body.children[i];
    const t = tr._cells;
    tr.classList.toggle('atm', r.atm);
    const spot = c.spot;
    t.ceLtp.classList.toggle('itm', spot != null && r.strike < spot);
    t.ceOi.classList.toggle('itm', spot != null && r.strike < spot);
    t.peLtp.classList.toggle('itm', spot != null && r.strike > spot);
    t.peOi.classList.toggle('itm', spot != null && r.strike > spot);

    setText(t.ceOi, fmt.oi(r.call.oi));
    setText(t.peOi, fmt.oi(r.put.oi));
    setPrice(t.ceLtp, r.call.ltp, fmt.price(r.call.ltp));
    setPrice(t.peLtp, r.put.ltp, fmt.price(r.put.ltp));
    setText(t.ceLtp.lastChild, fmt.pct(r.call.changePct));
    setText(t.peLtp.lastChild, fmt.pct(r.put.changePct));
  });
}

// ---------------------------------------------------------------- positions

let posKey = '';
function renderPositions(live, risk) {
  $('pos-count').textContent = String(live.openCount);
  const body = $('pos-body');
  $('pos-empty').hidden = live.rows.length > 0;
  setText($('pos-title'), risk.dryRun ? 'Mock positions (dry run)' : 'Kite positions');
  setText($('pos-empty'), risk.dryRun ? 'No mock positions. Deploy a strategy with dry run on, or switch dry run off to see Kite positions.' : 'No positions today.');

  const sel = new Set(risk.selected.keys);
  const locked = risk.selected.status === 'ARMED' || risk.selected.status === 'EXITING';
  setText($('pos-note'), locked
    ? 'The selected-positions limit is armed. Disarm it to change the ticks.'
    : 'Tick positions to put them under the selected-positions limit.');

  const key = live.rows.map((r) => r.key).join(',');
  if (key !== posKey) {
    body.replaceChildren(...live.rows.map((r) => {
      const tr = el('tr');
      const box = el('input');
      box.type = 'checkbox';
      box.setAttribute('aria-label', `Select ${r.symbol}`);
      box.addEventListener('change', () => toggleSelection([r.key], box.checked, box));
      const check = el('td', 'check');
      check.append(box);
      tr._c = { check, sym: el('td', 'left'), prod: el('td', 'left'), qty: el('td'), avg: el('td'), ltp: el('td'), pnl: el('td') };
      tr._box = box;
      tr._c.ltp.append(el('span'));
      tr.append(...Object.values(tr._c));
      return tr;
    }));
    posKey = key;
  }

  const openKeys = live.rows.filter((r) => r.qty !== 0).map((r) => r.key);
  const all = $('pos-all');
  all.disabled = locked || openKeys.length === 0;
  all.checked = openKeys.length > 0 && openKeys.every((k) => sel.has(k));
  all.indeterminate = !all.checked && openKeys.some((k) => sel.has(k));

  live.rows.forEach((r, i) => {
    const tr = body.children[i], c = tr._c;
    const picked = sel.has(r.key);
    if (document.activeElement !== tr._box) tr._box.checked = picked;
    tr._box.disabled = locked || (r.qty === 0 && !picked);
    tr.classList.toggle('picked', picked);
    tr.classList.toggle('closed', r.qty === 0);
    setText(c.sym, r.symbol);
    setText(c.prod, r.product);
    setText(c.qty, String(r.qty));
    setText(c.avg, r.qty === 0 ? '-' : fmt.price(r.avg));
    if (r.qty === 0) setText(c.ltp.firstChild, '-'); else setPrice(c.ltp, r.ltp, fmt.price(r.ltp));
    setText(c.pnl, fmt.signed(r.pnl));
    c.pnl.className = r.pnl > 0 ? 'gain' : r.pnl < 0 ? 'loss' : '';
  });
  const total = $('pos-total');
  setText(total, fmt.signed(live.totalPnl));
  total.className = live.totalPnl > 0 ? 'gain' : live.totalPnl < 0 ? 'loss' : '';
}

/** Adds or removes keys from the server-side selection. The server's list is the truth; checkboxes mirror it. */
async function toggleSelection(keys, on, box) {
  const now = new Set(latest.risk.selected.keys);
  keys.forEach((k) => (on ? now.add(k) : now.delete(k)));
  const res = await run(() => api('/api/risk', { method: 'PUT', body: { selection: [...now] } }));
  if (res) latest.risk = res;
  else if (box) box.checked = !on;
  render(latest);
}

$('pos-all').addEventListener('change', (e) => {
  const open = latest.positions.rows.filter((r) => r.qty !== 0).map((r) => r.key);
  toggleSelection(open, e.target.checked, null);
});

// ---------------------------------------------------------------- selected-positions limit

function renderSelected(risk) {
  const s = risk.selected;
  const n = s.keys.length;
  setText($('sel-count'), n === 0 ? '(none ticked)' : `(${n} ticked, ${s.openCount} open)`);
  const pnl = $('sel-pnl');
  setText(pnl, n === 0 ? '-' : fmt.signed(s.pnl));
  pnl.className = `sel-pnl ${s.pnl > 0 ? 'gain' : s.pnl < 0 ? 'loss' : ''}`;
  const pill = $('sel-status');
  setText(pill, STATUS_TEXT[s.status] || s.status);
  pill.className = `pill ${s.status}`;

  const limit = s.maxLoss > 0 ? s.maxLoss : null;
  let help = 'Tick positions in the Positions tab. When their combined loss reaches this limit, only those positions are closed.';
  if (n > 0 && limit) {
    help = s.status === 'ARMED'
      ? `Closes the ticked positions at -${fmt.money(limit)}. ${fmt.money(Math.max(0, limit + s.pnl))} of room left.`
      : `Saved limit -${fmt.money(limit)}. Not armed.`;
  }
  setText($('sel-help'), help);

  const input = $('sel-max-loss'), locked = s.status === 'ARMED' || s.status === 'EXITING';
  input.disabled = locked;
  if (document.activeElement !== input) input.value = limit ? String(limit) : '';
  const arm = $('sel-arm');
  setText(arm, s.status === 'ARMED' ? 'Disarm' : s.status === 'TRIGGERED' ? 'Re-arm' : 'Arm');
  arm.disabled = busy || s.status === 'EXITING';
  $('sel-exit').disabled = s.status === 'EXITING' || s.openCount === 0;
}

$('sel-arm').addEventListener('click', async () => {
  if (busy) return;
  busy = true;
  $('sel-arm').disabled = true;
  try {
    await run(async () => {
      const risk = latest.risk, s = risk.selected;
      if (s.status === 'ARMED') { await api('/api/risk', { method: 'PUT', body: { selArmed: false } }); return; }
      const value = parseFloat($('sel-max-loss').value.replace(/,/g, ''));
      if (!(value > 0)) { toast('Enter a max loss for the selected positions above zero.'); return; }
      if (s.keys.length === 0) { toast('Tick at least one open position in the Positions tab first.'); return; }
      const already = s.pnl <= -value && s.openCount > 0;
      if (already || !risk.dryRun) {
        const text = already
          ? `The ticked positions are already at ${fmt.signed(s.pnl)}, past this limit. Arming closes them right away.`
          : `Live orders are on. If the ticked positions reach -${fmt.money(value)}, they are closed at market.`;
        if (!await confirmDialog(already ? 'Close the ticked positions now?' : 'Arm with live orders?', text, 'Arm')) return;
      }
      await api('/api/risk', { method: 'PUT', body: { selMaxLoss: value, selArmed: true } });
    });
  } finally { busy = false; }
});

$('sel-exit').addEventListener('click', () => run(async () => {
  const dry = latest.risk.dryRun, n = latest.risk.selected.openCount;
  const ok = await confirmDialog('Exit the ticked positions?',
    dry ? `Dry run: ${n} mock position(s) are squared off in the mock account.` : `Pending orders for them are cancelled and ${n} position(s) are closed at market on Zerodha.`,
    'Exit selected');
  if (ok) await api('/api/risk/exit-selected', { method: 'POST' });
}));

// ---------------------------------------------------------------- risk runway

function renderRisk(risk, live, charges) {
  const gross = live.totalPnl;
  const counted = risk.includeCharges && charges.enabled ? charges.total : 0;
  const pnl = gross - counted; // the figure compared with the limit
  const limit = risk.maxLoss > 0 ? risk.maxLoss : null;

  setText($('pnl-label'), risk.dryRun ? 'Mock account P&L (dry run)' : "Today's P&L across all positions");
  const pnlEl = $('pnl');
  setText(pnlEl, fmt.signed(gross));
  pnlEl.className = `pnl ${gross > 0 ? 'gain' : gross < 0 ? 'loss' : ''}`;
  document.title = `${fmt.signed(gross)} - Kite Dash`;

  const pill = $('risk-status');
  setText(pill, STATUS_TEXT[risk.status] || risk.status);
  pill.className = `pill ${risk.status}`;

  const track = $('track'), fill = $('fill'), mark = $('mark');
  if (limit) {
    const frac = Math.max(-1, Math.min(1, pnl / limit));
    track.classList.remove('off');
    track.classList.toggle('losing', frac < 0);
    track.classList.toggle('idle', risk.status === 'DISARMED');
    mark.style.left = `${50 + frac * 50}%`;
    fill.style.left = `${frac < 0 ? 50 + frac * 50 : 50}%`;
    fill.style.width = `${Math.abs(frac) * 50}%`;
    setText($('scale-left'), risk.status === 'DISARMED' ? `Saved limit -${fmt.money(limit)} (not armed)` : `Exit at -${fmt.money(limit)}`);
    setText($('scale-right'), `+${fmt.money(limit)}`);
  } else {
    track.classList.add('off');
    setText($('scale-left'), 'Exit line');
    setText($('scale-right'), '');
  }

  let line;
  if (!limit) line = 'Set a max loss to see how close you are to the exit line.';
  else if (pnl <= -limit) line = 'At or past the limit.';
  else if (risk.status === 'DISARMED') line = 'Not armed. Nothing will be closed until you press Arm.';
  else line = `${fmt.money(limit + pnl)} of room before the exit line${counted ? ', with charges counted' : ''}.`;
  if (risk.status === 'ARMED' && risk.marketHoursOnly && !risk.marketOpen) line += ' The limit is checked once the market opens.';
  if (live.error) line += ` Positions could not refresh: ${live.error}`;
  setText($('headroom'), line);

  const input = $('max-loss'), locked = risk.status === 'ARMED' || risk.status === 'EXITING';
  input.disabled = locked;
  if (document.activeElement !== input) input.value = limit ? String(limit) : '';

  const arm = $('arm');
  setText(arm, risk.status === 'ARMED' ? 'Disarm' : risk.status === 'TRIGGERED' ? 'Re-arm' : 'Arm');
  arm.disabled = busy || risk.status === 'EXITING';
  $('exit-all').disabled = risk.status === 'EXITING' || live.openCount === 0;

  const dry = $('dry-run');
  dry.checked = risk.dryRun; // always mirror the server; the change handler reverts manually until confirmed
  setText($('dry-label'), risk.dryRun ? 'Dry run' : 'Live orders');
  $('dry-switch').classList.toggle('live-mode', !risk.dryRun);

  $('count-charges').checked = risk.includeCharges;
  $('charges-switch').hidden = !charges.enabled;

  renderReport(risk);
  renderSelected(risk);
  renderBreakdown(live, charges);
}

function renderBreakdown(live, charges) {
  const tone = (n) => (n > 0 ? 'value gain' : n < 0 ? 'value loss' : 'value');
  const open = $('b-open'), booked = $('b-booked');
  setText(open, fmt.signed(live.openPnl)); open.className = tone(live.openPnl);
  setText(booked, fmt.signed(live.bookedPnl)); booked.className = tone(live.bookedPnl);

  for (const id of ['b-charges-box', 'b-net-box', 'b-close-box']) $(id).hidden = !charges.enabled;
  if (!charges.enabled) return;
  const net = live.totalPnl - charges.paidTotal, netClose = net - charges.exitTotal;
  setText($('b-charges'), fmt.money(charges.paidTotal));
  $('b-charges').className = charges.paidTotal > 0 ? 'value loss' : 'value';
  setText($('b-charges-sub'), 'brokerage, STT and other charges');
  const n = $('b-net'), c = $('b-net-close');
  setText(n, fmt.signed(net)); n.className = tone(net);
  setText(c, live.openCount > 0 ? fmt.signed(netClose) : fmt.signed(net)); c.className = tone(live.openCount > 0 ? netClose : net);
  setText($('b-net-close-sub'), live.openCount > 0 ? `also pays ${fmt.money(charges.exitTotal)} to close` : 'nothing open to close');
}

function renderReport(risk) {
  const box = $('report');
  const r = risk.report;
  if (!r) { box.hidden = true; return; }
  box.hidden = false;

  const exiting = risk.status === 'EXITING' || risk.selected.status === 'EXITING';
  const scope = r.scope === 'SELECTED' ? 'ticked positions' : 'all positions';
  const head = el('h3', null, exiting ? 'Closing positions' : r.dryRun ? `Mock exit of ${scope} finished, nothing was sent to Zerodha` : `Exit of ${scope} finished`);
  const plural = (n, w) => `${n} ${w}${n === 1 ? '' : 's'}`;
  const cancelled = r.cancelledOrders ? ` ${plural(r.cancelledOrders, 'pending order')} cancelled.` : '';
  const summary = el('p', 'muted', r.dryRun
    ? `${r.reason} at ${fmt.signed(r.pnl)}. ${plural(r.openBefore, 'mock position')} squared off, ${r.stillOpen} still open. See the Mock Trading tab.`
    : `${r.reason} at ${fmt.signed(r.pnl)}. ${r.openBefore} open before, ${r.stillOpen < 0 ? 'unknown' : r.stillOpen} still open.${cancelled}`);
  const list = el('ul');
  r.legs.forEach((l) => {
    const li = el('li');
    const good = l.status === 'PLACED' || l.status === 'FILLED';
    const price = l.price > 0 ? ` @ ${fmt.price(l.price)}` : '';
    li.append(el('span', good ? 'ok' : 'bad', l.status.replace('_', ' ').toLowerCase()), el('span', null, `${l.side} ${l.qty} ${l.symbol}${price}`));
    if (l.message) li.append(el('span', 'muted', l.message));
    list.append(li);
  });
  const children = [head, summary, list];
  if (!r.dryRun && r.stillOpen > 0) children.push(el('p', 'loss', `${r.stillOpen} position(s) are still open. Close them in Kite now.`));
  box.replaceChildren(...children);
}

// ---------------------------------------------------------------- header

function renderHeader(s) {
  const t = s.ticker;
  const dot = $('tick-dot');
  if (t.connected && t.lastTickAgeMs >= 0 && t.lastTickAgeMs < 3000) { dot.className = 'dot live'; setText($('tick-text'), 'Live prices'); }
  else if (t.connected) { dot.className = 'dot stale'; setText($('tick-text'), 'Connected, waiting for ticks'); }
  else { dot.className = 'dot down'; setText($('tick-text'), 'Prices offline'); }

  setText($('who'), s.session.userName ? `${s.session.userName} (${s.session.userId})` : s.session.userId);
  setText($('clock'), new Date(s.now).toLocaleTimeString('en-GB', { timeZone: 'Asia/Kolkata' }));
}

// ---------------------------------------------------------------- render and stream

function render(s) {
  if (s.session.state !== 'ACTIVE') { goToLogin(); return; }
  renderHeader(s);
  renderRisk(s.risk, s.positions, s.charges);
  renderPositions(s.positions, s.risk);
  setText($('mock-count'), String(s.mock.openCount));
  INDEXES.forEach((n) => renderChain(n, s.chains[n]));
  live.snapshot = s;
  window.dispatchEvent(new CustomEvent('kd:snapshot', { detail: s }));
}

let leaving = false;
function goToLogin() {
  if (leaving) return;
  leaving = true;
  location.replace('/?error=' + encodeURIComponent('Your session ended. Sign in again to continue.'));
}

let checkTimer;
function checkSessionSoon() {
  clearTimeout(checkTimer);
  checkTimer = setTimeout(async () => {
    try { const s = await api('/api/auth/status'); if (s.state !== 'ACTIVE') goToLogin(); } catch { /* server restarting */ }
  }, 2000);
}

function connect() {
  const es = new EventSource('/api/stream');
  es.addEventListener('snapshot', (ev) => { latest = JSON.parse(ev.data); render(latest); });
  es.onerror = () => { setText($('tick-text'), 'Reconnecting'); $('tick-dot').className = 'dot down'; checkSessionSoon(); };
}

// ---------------------------------------------------------------- actions

$('arm').addEventListener('click', async () => {
  if (busy) return;
  busy = true;
  $('arm').disabled = true;
  try { await armClicked(); } finally { busy = false; }
});

async function armClicked() {
  return run(async () => {
  const risk = latest.risk;
  if (risk.status === 'ARMED') { await api('/api/risk', { method: 'PUT', body: { armed: false } }); return; }

  const value = parseFloat($('max-loss').value.replace(/,/g, ''));
  if (!(value > 0)) { toast('Enter a max loss above zero.'); return; }

  const pnl = latest.positions.totalPnl;
  const already = pnl <= -value && latest.positions.openCount > 0;
  if (already || !risk.dryRun) {
    const text = already
      ? `Today's P&L is already ${fmt.signed(pnl)}, past this limit. Arming will close every open position right away.`
      : `Live orders are on. If P&L reaches -${fmt.money(value)}, every open position is closed at market.`;
    if (!await confirmDialog(already ? 'Close everything now?' : 'Arm with live orders?', text, 'Arm')) return;
  }
  await api('/api/risk', { method: 'PUT', body: { maxLoss: value, armed: true } });
  });
}

$('exit-all').addEventListener('click', () => run(async () => {
  const dry = latest.risk.dryRun;
  const ok = await confirmDialog('Exit all positions?',
    dry ? 'Dry run is on: every mock position is squared off in the mock account. Nothing is sent to Zerodha.' : 'Pending orders are cancelled and every open position is closed at market on Zerodha.',
    'Exit all');
  if (ok) await api('/api/risk/exit-all', { method: 'POST' });
}));

$('dry-run').addEventListener('change', (e) => run(async () => {
  const wantDry = e.target.checked;
  e.target.checked = !wantDry; // keep the old value until the server confirms
  const text = wantDry
    ? 'The limits, the Positions tab and Deploy Strategy switch to the mock account. No order goes to Zerodha.'
    : 'The limits will watch your real Kite positions, and Deploy Strategy and exits will send real orders to Zerodha.';
  if (!await confirmDialog(wantDry ? 'Switch to dry run?' : 'Switch to live orders?', text, wantDry ? 'Use dry run' : 'Use live orders', !wantDry)) return;
  await api('/api/risk', { method: 'PUT', body: { dryRun: wantDry } });
}));

$('count-charges').addEventListener('change', (e) => run(async () => {
  const want = e.target.checked;
  e.target.checked = !want; // keep the old value until the server confirms
  const l = latest, net = l.positions.totalPnl - l.charges.total;
  if (want && l.risk.status === 'ARMED' && l.positions.openCount > 0 && net <= -l.risk.maxLoss) {
    const ok = await confirmDialog('Close everything now?',
      `With charges counted, today's P&L is ${fmt.signed(net)}, which is past your limit. Turning this on will close every open position right away.`, 'Count charges');
    if (!ok) return;
  }
  await api('/api/risk', { method: 'PUT', body: { includeCharges: want } });
}));

$('logout').addEventListener('click', () => run(async () => {
  await api('/api/auth/logout', { method: 'POST' });
  goToLogin();
}));

const TABS = [['tab-chain', 'view-chain'], ['tab-pos', 'view-pos'], ['tab-deploy', 'view-deploy'], ['tab-mock', 'view-mock'],
  ['tab-charges', 'view-charges'], ['tab-analysis', 'view-analysis']];
let analysisLoaded = false;
let chargesModule = null;
let mockModule = null;
for (const [id, view] of TABS) {
  $(id).addEventListener('click', () => {
    for (const [i, v] of TABS) {
      $(i).setAttribute('aria-selected', String(i === id));
      $(v).hidden = v !== view;
    }
    if (chargesModule) chargesModule.stop();
    if (mockModule) mockModule.stop();
    if (id === 'tab-deploy') {
      import('./deploy.js').then((m) => m.start()).catch((e) => toast(`Could not load the deploy tab: ${e.message}`));
    }
    if (id === 'tab-mock') {
      import('./mock.js').then((m) => { mockModule = m; m.start(); }).catch((e) => toast(`Could not load the mock tab: ${e.message}`));
    }
    if (id === 'tab-charges') {
      import('./charges.js').then((m) => { chargesModule = m; m.start(); }).catch((e) => toast(`Could not load the charges tab: ${e.message}`));
    }
    if (id === 'tab-analysis' && !analysisLoaded) {
      analysisLoaded = true; // the analysis code is only downloaded and started when someone opens the tab
      import('./analysis.js').then((m) => m.init()).catch((e) => toast(`Could not load the analysis tab: ${e.message}`));
    }
  });
}

// ---------------------------------------------------------------- start

INDEXES.forEach((n) => $('chains').append(buildChainPanel(n)));
api('/api/auth/status').then((s) => { if (s.state !== 'ACTIVE') goToLogin(); else connect(); }).catch(connect);
