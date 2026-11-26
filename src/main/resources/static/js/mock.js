// The Mock Trading tab: the paper account every dry-run order goes to.
import { api, fmt } from './api.js';
import { $, el, setText, run, confirmDialog, live } from './ui.js';

let timer = null;
let wired = false;
let ordersVersion = -1;

export function start() {
  if (!wired) {
    wired = true;
    window.addEventListener('kd:snapshot', (e) => { if (timer && e.detail.mock.version !== ordersVersion) loadOrders(); });
    $('mk-exit-all').addEventListener('click', () => run(async () => {
      if (!await confirmDialog('Square off all mock positions?', 'Every open mock position is closed at the live market price.', 'Square off', false)) return;
      await api('/api/mock/exit', { method: 'POST', body: {} });
      refresh();
    }));
    $('mk-reset').addEventListener('click', () => run(async () => {
      if (!await confirmDialog('Reset the mock account?', 'Every mock order and position is deleted. This cannot be undone. Your real Kite account is not touched.', 'Reset')) return;
      await api('/api/mock/reset', { method: 'POST' });
      refresh();
    }));
  }
  refresh();
  timer = setInterval(loadPositions, 1000);
}

export function stop() {
  clearInterval(timer);
  timer = null;
}

function refresh() {
  loadPositions();
  loadOrders();
}

async function loadPositions() {
  try { renderPositions(await api('/api/mock/positions')); } catch { /* the next tick retries */ }
}

async function loadOrders() {
  try {
    const r = await api('/api/mock/orders');
    ordersVersion = r.version;
    renderOrders(r.orders);
  } catch { /* the next snapshot retries */ }
}

const tone = (n) => (n > 0 ? 'gain' : n < 0 ? 'loss' : '');

function stat(label, value, cls, sub) {
  const d = el('div', 'stat');
  d.append(el('span', 'label', label), el('span', `value ${cls || ''}`, value));
  if (sub) d.append(el('span', 'sub', sub));
  return d;
}

function renderPositions(p) {
  const charges = live.snapshot && live.snapshot.risk.dryRun ? live.snapshot.charges : null;
  const stats = [
    stat('Mock P&L', fmt.signed(p.totalPnl), tone(p.totalPnl), 'booked plus open'),
    stat('Open', fmt.signed(p.openPnl), tone(p.openPnl), `${p.openCount} open position(s)`),
    stat('Booked', fmt.signed(p.bookedPnl), tone(p.bookedPnl), 'closed trades'),
  ];
  if (charges && charges.enabled) {
    stats.push(stat('Charges (mock)', fmt.money(charges.paidTotal), charges.paidTotal > 0 ? 'loss' : '', `net ${fmt.signed(p.totalPnl - charges.paidTotal)}`));
  }
  $('mk-stats').replaceChildren(...stats);

  $('mk-pos-empty').hidden = p.rows.length > 0;
  $('mk-exit-all').disabled = p.openCount === 0;
  $('mk-pos').replaceChildren(...p.rows.map((r) => {
    const tr = el('tr', r.qty === 0 ? 'closed' : '');
    tr.append(el('td', 'left', r.symbol), el('td', 'left', r.product), el('td', null, String(r.qty)),
      el('td', null, r.qty === 0 ? '-' : fmt.price(r.avg)), el('td', null, r.qty === 0 ? '-' : fmt.price(r.ltp)),
      el('td', tone(r.pnl), fmt.signed(r.pnl)));
    const act = el('td');
    if (r.qty !== 0) {
      const b = el('button', 'btn small', 'Square off');
      b.type = 'button';
      b.addEventListener('click', () => run(async () => {
        b.disabled = true;
        await api('/api/mock/exit', { method: 'POST', body: { key: r.key } });
        refresh();
      }));
      act.append(b);
    }
    tr.append(act);
    return tr;
  }));
}

function renderOrders(orders) {
  $('mk-orders-empty').hidden = orders.length > 0;
  setText($('mk-orders-note'), orders.length ? `${orders.length} order(s), newest first` : '');
  $('mk-orders').replaceChildren(...orders.map((o) => {
    const tr = el('tr');
    const t = new Date(o.ts);
    tr.append(
      el('td', 'left', `${t.toLocaleDateString('en-GB', { timeZone: 'Asia/Kolkata', day: '2-digit', month: 'short' })} ${t.toLocaleTimeString('en-GB', { timeZone: 'Asia/Kolkata' })}`),
      el('td', 'left', `M${o.id}`),
      el('td', 'left', o.source),
      el('td', 'left', o.symbol),
      el('td', `left side-${o.side.toLowerCase()}`, o.side),
      el('td', null, String(o.qty)),
      el('td', null, o.price > 0 ? fmt.price(o.price) : '-'),
      el('td', `left st-${o.status}`, o.status),
      el('td', 'left muted', o.note));
    return tr;
  }));
}
