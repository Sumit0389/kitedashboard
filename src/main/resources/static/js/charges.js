// The Charges tab: what today's orders cost, shaped like Zerodha's brokerage calculator but fed by your real orders.
// It polls only while the tab is open.
import { api, fmt } from './api.js';

const $ = (id) => document.getElementById(id);
let timer = null, running = false;

function el(tag, cls, text) {
  const n = document.createElement(tag);
  if (cls) n.className = cls;
  if (text != null) n.textContent = text;
  return n;
}

export function start() { running = true; load(); }
export function stop() { running = false; clearTimeout(timer); }

async function load() {
  clearTimeout(timer);
  try {
    render(await api('/api/charges'));
    $('ch-error').replaceChildren();
  } catch (e) {
    $('ch-error').replaceChildren(el('div', 'notice', e.message));
  }
  if (running) timer = setTimeout(load, 3000);
}

const ROWS = [
  ['Orders executed', (b) => String(b.orders)],
  ['Turnover', (b) => fmt.price(b.turnover)],
  ['Brokerage', (b) => fmt.price(b.brokerage)],
  ['STT', (b) => fmt.price(b.stt)],
  ['Exchange transaction charges', (b) => fmt.price(b.exchange)],
  ['GST', (b) => fmt.price(b.gst)],
  ['SEBI charges', (b) => fmt.price(b.sebi)],
  ['Stamp duty', (b) => fmt.price(b.stamp)],
];

function sectionTable(title, note, s) {
  const card = el('div', 'card');
  card.append(el('h3', null, title));
  if (note) card.append(el('p', 'muted', note));
  const scroll = el('div', 'scroll');
  const t = el('table', 'charges');
  const head = el('tr');
  ['', 'Futures', 'Options', 'Total'].forEach((h, i) => head.append(el('th', i === 0 ? 'left' : i === 3 ? 'sum' : null, h)));
  const thead = el('thead'); thead.append(head); t.append(thead);
  const body = el('tbody');
  for (const [label, f] of ROWS) {
    const tr = el('tr');
    tr.append(el('td', 'left', label), el('td', null, f(s.futures)), el('td', null, f(s.options)), el('td', 'sum', f(s.total)));
    body.append(tr);
  }
  const total = el('tr', 'total');
  total.append(el('td', 'left', 'Total charges'), el('td', null, fmt.price(s.futures.total)), el('td', null, fmt.price(s.options.total)), el('td', null, fmt.price(s.total.total)));
  body.append(total);
  t.append(body);
  scroll.append(t);
  card.append(scroll);
  return card;
}

function render(v) {
  const out = $('ch-out');
  if (!v.enabled) { out.replaceChildren(el('p', 'muted', 'Charge tracking is switched off (app.charges.enabled).')); return; }

  const wrap = el('div', 'stack');

  const head = el('div', 'card');
  head.append(el('h2', null, 'What today has cost'));
  const grid = el('div', 'stat-grid');
  const stat = (label, value, sub) => {
    const s = el('div', 'stat');
    s.append(el('span', 'label', label), el('span', 'value', value));
    if (sub) s.append(el('span', 'sub', sub));
    return s;
  };
  grid.append(stat('Charges so far', fmt.money(v.paidTotal), `${v.paid.total.orders} executed orders`));
  grid.append(stat('To close open positions', fmt.money(v.exitTotal), 'Estimate at the latest prices'));
  grid.append(stat('Total if closed now', fmt.money(v.total), 'So far plus the closing orders'));
  head.append(grid);
  wrap.append(head);

  const pair = el('div', 'pair');
  pair.append(sectionTable('Charges so far today', 'From your executed orders.', v.paid));
  pair.append(sectionTable('If every open position were closed now', 'Estimate: closing orders at the latest prices.', v.exit));
  wrap.append(pair);

  const orders = el('div', 'card');
  orders.append(el('h3', null, `Executed orders today (${v.orders.length})`));
  if (!v.orders.length) {
    orders.append(el('p', 'muted', 'No executed F&O orders yet today.'));
  } else {
    const scroll = el('div', 'scroll');
    const t = el('table', 'charges');
    const hr = el('tr');
    ['Time', 'Instrument', 'Side', 'Quantity', 'Average price', 'Value', 'Charges (estimate)'].forEach((h, i) => hr.append(el('th', i < 3 ? 'left' : null, h)));
    const thead = el('thead'); thead.append(hr); t.append(thead);
    const body = el('tbody');
    v.orders.forEach((o) => {
      const tr = el('tr');
      tr.append(el('td', 'left', o.ts ? fmt.time(o.ts) : '-'), el('td', 'left', o.symbol), el('td', 'left', o.side),
        el('td', null, String(o.qty)), el('td', null, fmt.price(o.price)), el('td', null, fmt.price(o.value)), el('td', null, fmt.price(o.charges)));
      body.append(tr);
    });
    t.append(body);
    scroll.append(t);
    orders.append(scroll);
  }
  wrap.append(orders);

  const notes = el('div', 'fineprint');
  notes.append(
    el('span', null, 'Rates are Zerodha\'s current F&O charges (NSE for NIFTY and BANKNIFTY, BSE for SENSEX) and match their brokerage calculator. They live in application.yml under app.charges, so update them there if the exchanges or Zerodha change them.'),
    el('span', null, 'Only today\'s orders are counted. A position carried over from an earlier day paid its opening charges then, so those are not included.'),
    el('span', null, 'STT and stamp duty are rounded to a whole rupee, as in the calculator. Per-order figures are unrounded, so they can differ from the totals by a few paise. IPFT charges are tiny and not included.'),
  );
  if (v.skippedOrders > 0) notes.append(el('span', null, `${v.skippedOrders} executed order(s) outside NFO and BFO futures and options were not priced.`));
  if (v.error) notes.append(el('span', 'loss', `Could not refresh orders: ${v.error}`));
  wrap.append(notes);

  out.replaceChildren(wrap);
}
