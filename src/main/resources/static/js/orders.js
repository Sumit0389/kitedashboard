// The Open orders tab: unfinished orders from Kite, with cancel selected and cancel all.
import { api, fmt } from './api.js';
import { $, el, setText, toast, confirmDialog, live } from './ui.js';

let timer = null;
let wired = false;
let rows = [];               // the orders on screen
const picked = new Set();    // ticked order IDs

export function start() {
  if (!wired) {
    wired = true;
    $('oo-all').addEventListener('change', (e) => {
      rows.filter((o) => o.cancellable).forEach((o) => (e.target.checked ? picked.add(o.orderId) : picked.delete(o.orderId)));
      render();
    });
    $('oo-body').addEventListener('change', (e) => {
      const box = e.target.closest('input[data-id]');
      if (!box) return;
      if (box.checked) picked.add(box.dataset.id); else picked.delete(box.dataset.id);
      render();
    });
    $('oo-cancel-sel').addEventListener('click', () => cancel([...picked]));
    $('oo-cancel-all').addEventListener('click', () => cancel(null));
  }
  load(true);
  timer = setInterval(() => load(false), 2000);
}

export function stop() {
  clearInterval(timer);
  timer = null;
}

async function load(fresh) {
  try {
    const v = await api(`/api/orders/open${fresh ? '?fresh=true' : ''}`);
    rows = v.orders;
    const ids = new Set(rows.filter((o) => o.cancellable).map((o) => o.orderId));
    [...picked].forEach((id) => { if (!ids.has(id)) picked.delete(id); }); // finished orders drop out of the selection
    render(v);
  } catch (e) {
    setText($('oo-note'), `Could not read orders: ${e.message}`);
  }
}

let lastView = null;
function render(v) {
  if (v) lastView = v;
  const dry = live.snapshot ? live.snapshot.risk.dryRun : true;
  const cancellable = rows.filter((o) => o.cancellable);

  let note = lastView && lastView.updatedAt ? `From Kite, updated ${fmt.time(lastView.updatedAt)}.` : 'From Kite, every few seconds.';
  if (lastView && lastView.error) note += ` Last refresh failed: ${lastView.error}`;
  if (dry) note += ' Dry run is on: cancelling only writes to the log.';
  setText($('oo-note'), note);

  $('oo-empty').hidden = rows.length > 0;
  const all = $('oo-all');
  all.disabled = cancellable.length === 0;
  all.checked = cancellable.length > 0 && cancellable.every((o) => picked.has(o.orderId));
  all.indeterminate = !all.checked && cancellable.some((o) => picked.has(o.orderId));
  $('oo-cancel-sel').disabled = picked.size === 0;
  setText($('oo-cancel-sel'), picked.size ? `Cancel selected (${picked.size})` : 'Cancel selected');
  $('oo-cancel-all').disabled = cancellable.length === 0;

  const focused = document.activeElement && document.activeElement.dataset ? document.activeElement.dataset.id : null;
  $('oo-body').replaceChildren(...rows.map((o) => {
    const tr = el('tr', picked.has(o.orderId) ? 'picked' : '');
    const check = el('td', 'check');
    if (o.cancellable) {
      const box = el('input');
      box.type = 'checkbox';
      box.dataset.id = o.orderId;
      box.checked = picked.has(o.orderId);
      box.setAttribute('aria-label', `Select order ${o.orderId} ${o.symbol}`);
      check.append(box);
      if (focused === o.orderId) queueMicrotask(() => box.focus());
    }
    const t = o.ts ? new Date(o.ts).toLocaleTimeString('en-GB', { timeZone: 'Asia/Kolkata' }) : '-';
    const status = el('td', 'left', o.status);
    if (o.message) status.title = o.message;
    tr.append(check,
      el('td', 'left', t),
      el('td', 'left', o.symbol),
      el('td', `left side-${(o.side || '').toLowerCase()}`, o.side),
      el('td', null, String(o.qty)),
      el('td', null, `${o.filled}/${o.qty}`),
      el('td', 'left', o.type),
      el('td', 'left', o.product),
      el('td', null, o.price > 0 ? fmt.price(o.price) : '-'),
      el('td', null, o.trigger > 0 ? fmt.price(o.trigger) : '-'),
      status,
      el('td', 'left muted', o.orderId));
    return tr;
  }));
}

async function cancel(ids) {
  const dry = live.snapshot ? live.snapshot.risk.dryRun : true;
  const n = ids ? ids.length : rows.filter((o) => o.cancellable).length;
  if (n === 0) return;
  const what = ids ? `${n} selected order(s)` : `all ${n} open order(s)`;
  const ok = await confirmDialog(ids ? 'Cancel the selected orders?' : 'Cancel all open orders?',
    dry ? `Dry run is on, so cancelling ${what} is only written to the log. Nothing is sent to Zerodha.`
      : `${what[0].toUpperCase()}${what.slice(1)} will be cancelled on Zerodha. Orders that fill before the cancel arrives stay filled.`,
    ids ? 'Cancel selected' : 'Cancel all');
  if (!ok) return;
  for (const id of ['oo-cancel-sel', 'oo-cancel-all']) $(id).disabled = true;
  try {
    const r = await api(ids ? '/api/orders/cancel' : '/api/orders/cancel-all', { method: 'POST', body: ids ? { orderIds: ids } : {} });
    const head = r.dryRun ? `Dry run: ${r.cancelled} cancel(s) logged, nothing sent.` : `${r.cancelled} of ${r.requested} order(s) cancelled.`;
    toast(r.problems.length ? `${head} ${r.problems.join('; ')}` : head);
    if (!r.dryRun) picked.clear();
  } catch (e) {
    toast(e.message);
  } finally {
    load(true);
  }
}
