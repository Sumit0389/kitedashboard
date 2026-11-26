// The Analysis tab. Nothing here runs until the tab is opened, and nothing computes until a button is pressed.
import { api, fmt } from './api.js';
import { barChart, lineChart } from './charts.js';

const $ = (id) => document.getElementById(id);
let started = false;

function el(tag, cls, text) {
  const n = document.createElement(tag);
  if (cls) n.className = cls;
  if (text != null) n.textContent = text;
  return n;
}
function option(value, text) { const o = el('option', null, text || value); o.value = value; return o; }
function notice(box, message) { box.replaceChildren(); if (message) box.append(el('div', 'notice', message)); }
function busy(button, on, label) { button.disabled = on; if (label) button.textContent = label; }
const signedLakh = (n) => `${n >= 0 ? '+' : '-'}${fmt.oi(Math.abs(n)) === '-' ? '0' : fmt.oi(Math.abs(n))}`;
const strike = (n) => (n == null ? '-' : fmt.int(n));

export function init() {
  if (started) return;
  started = true;
  initOi();
}

// ================================================================= open interest

let oiOptions = null;

async function loadOiOptions() {
  try {
    oiOptions = await api('/api/analysis/oi/options');
  } catch (e) { notice($('oi-error'), e.message); return; }
  const indexSel = $('oi-index'), previous = indexSel.value;
  indexSel.replaceChildren(...oiOptions.indices.map((i) => option(i.index)));
  if (previous && oiOptions.indices.some((i) => i.index === previous)) indexSel.value = previous;
  fillExpiries();
}

function fillExpiries() {
  const ix = oiOptions.indices.find((i) => i.index === $('oi-index').value);
  const expSel = $('oi-expiry'), previous = expSel.value;
  expSel.replaceChildren(...(ix ? ix.expiries : []).map((d) => option(d)));
  if (previous && ix && ix.expiries.includes(previous)) expSel.value = previous;

  let note;
  if (!oiOptions.captureEnabled) note = 'Background capture is switched off (app.capture.enabled).';
  else if (!ix || ix.lastTs === 0) note = 'Nothing captured yet. Snapshots are taken every few minutes while the market is open, and one is taken when you press Analyze.';
  else note = `${ix.snapshotsToday} snapshot${ix.snapshotsToday === 1 ? '' : 's'} captured today, latest at ${fmt.time(ix.lastTs)}. One is taken every ${oiOptions.intervalMinutes} minutes while the app is running and you are signed in.`;
  $('oi-note').textContent = note;
}

function initOi() {
  $('oi-index').addEventListener('change', fillExpiries);
  $('oi-run').addEventListener('click', runOi);
  loadOiOptions();
}

async function runOi() {
  const btn = $('oi-run');
  notice($('oi-error'), '');
  busy(btn, true, 'Analyzing');
  try {
    const q = new URLSearchParams({ index: $('oi-index').value, base: $('oi-base').value });
    if ($('oi-expiry').value) q.set('expiry', $('oi-expiry').value);
    renderOi(await api(`/api/analysis/oi?${q}`));
    loadOiOptions();
  } catch (e) {
    notice($('oi-error'), e.message);
  } finally {
    busy(btn, false, 'Analyze open interest');
  }
}

function stat(label, value, sub, valueClass) {
  const s = el('div', 'stat');
  s.append(el('span', 'label', label));
  const v = el('span', `value ${valueClass || ''}`);
  if (value instanceof Node) v.append(value); else v.textContent = value;
  s.append(v);
  if (sub) s.append(el('span', 'sub', sub));
  return s;
}

function legend(items) {
  const l = el('div', 'legend');
  for (const [cls, text] of items) {
    const item = el('span');
    const sw = el('i');
    sw.style.background = cls === 'call' ? 'var(--loss)' : cls === 'put' ? 'var(--gain)' : 'var(--accent)';
    item.append(sw, document.createTextNode(text));
    l.append(item);
  }
  return l;
}

function chartCard(title, items, svg, extra) {
  const c = el('div', 'card');
  c.append(el('h3', null, title));
  if (items) c.append(legend(items));
  const box = el('div', 'chart');
  box.innerHTML = svg; // the string is built from numbers and escaped text in charts.js
  c.append(box);
  if (extra) c.append(extra);
  return c;
}

function renderOi(r) {
  const out = $('oi-out');
  const wrap = el('div', 'stack');
  const t = r.totals, lv = r.levels;
  const chgText = (chg, pct) => (r.baseTs == null ? 'No comparison yet' : `${signedLakh(chg)}${pct == null ? '' : ` (${fmt.pct1(pct)})`} since ${r.baseLabel}`);

  const head = el('div', 'card');
  head.append(el('h2', null, `${r.index} open interest, expiry ${r.expiry}`));
  head.append(el('p', 'muted', `Snapshot at ${fmt.time(r.nowTs)} with the index at ${fmt.price(r.spot)}. ${r.baseTs ? `Compared with ${r.baseLabel} (${fmt.time(r.baseTs)}).` : 'No earlier snapshot to compare with.'} ${r.snapshotsToday} captured today.`));
  const grid = el('div', 'stat-grid');
  grid.append(stat('Call OI', fmt.oi(t.callOi), chgText(t.callChg, t.callChgPct), 'loss'));
  grid.append(stat('Put OI', fmt.oi(t.putOi), chgText(t.putChg, t.putChgPct), 'gain'));
  grid.append(stat('Put/call ratio', t.pcr == null ? '-' : t.pcr.toFixed(2), t.nearPcr == null ? '' : `${t.nearPcr.toFixed(2)} near the money`));
  const lean = el('span', `badge ${r.bias === 'BULLISH' ? 'up' : r.bias === 'BEARISH' ? 'down' : ''}`, r.bias.charAt(0) + r.bias.slice(1).toLowerCase());
  grid.append(stat('Open interest lean', lean, r.baseTs ? 'From what changed' : 'Needs a comparison'));
  grid.append(stat('Floor / ceiling', `${strike(lv.support)} / ${strike(lv.resistance)}`, `Max pain ${strike(lv.maxPain)}`));
  head.append(grid);
  wrap.append(head);

  const read = el('div', 'card');
  read.append(el('h3', null, 'What it says'));
  const ul = el('ul', 'readout');
  r.readout.forEach((line) => ul.append(el('li', null, line)));
  read.append(ul);
  wrap.append(read);

  const strikes = r.strikes.map((s) => s.strike);
  const marks = [];
  if (lv.resistance != null) marks.push({ strike: lv.resistance, label: `Ceiling ${strike(lv.resistance)}`, cls: 'res' });
  if (lv.support != null) marks.push({ strike: lv.support, label: `Floor ${strike(lv.support)}`, cls: 'sup' });
  if (lv.maxPain != null && lv.maxPain !== lv.support && lv.maxPain !== lv.resistance) marks.push({ strike: lv.maxPain, label: `Max pain ${strike(lv.maxPain)}`, cls: 'pain' });

  wrap.append(chartCard('Open interest by strike', [['call', 'Call OI (sellers cap the price)'], ['put', 'Put OI (sellers support the price)']],
    barChart({ strikes, spot: r.spot, marks, label: `Call and put open interest by strike for ${r.index}`,
      series: [{ name: 'Calls', cls: 'ch-call', values: r.strikes.map((s) => s.callOi) }, { name: 'Puts', cls: 'ch-put', values: r.strikes.map((s) => s.putOi) }] })));

  if (r.baseTs != null) {
    wrap.append(chartCard(`Change in open interest since ${r.baseLabel}`, [['call', 'Call OI change'], ['put', 'Put OI change']],
      barChart({ strikes, spot: r.spot, signed: true, height: 260, label: `Change in call and put open interest by strike for ${r.index}`,
        series: [{ name: 'Calls', cls: 'ch-call', values: r.strikes.map((s) => s.callChg) }, { name: 'Puts', cls: 'ch-put', values: r.strikes.map((s) => s.putChg) }] })));
  }

  if (r.timeline.length >= 3) {
    wrap.append(chartCard('Through the day', [['call', 'Total call OI'], ['put', 'Total put OI'], ['pcr', 'Put/call ratio (lower panel)']],
      lineChart({ times: r.timeline.map((p) => p.ts), label: `Total call and put open interest and put/call ratio through the day for ${r.index}`,
        panels: [
          { height: 150, series: [{ name: 'Calls', cls: 'ch-call', values: r.timeline.map((p) => p.callOi) }, { name: 'Puts', cls: 'ch-put', values: r.timeline.map((p) => p.putOi) }] },
          { height: 90, format: (v) => v.toFixed(2), series: [{ name: 'PCR', cls: 'ch-pcr', values: r.timeline.map((p) => p.pcr) }] },
        ] })));
  } else {
    const c = el('div', 'card');
    c.append(el('h3', null, 'Through the day'), el('p', 'muted', `Only ${r.timeline.length} snapshot${r.timeline.length === 1 ? '' : 's'} so far today. The timeline appears once there are at least three, and fills in as the app keeps running.`));
    wrap.append(c);
  }

  const notes = el('div', 'fineprint');
  r.notes.forEach((n) => notes.append(el('span', null, n)));
  wrap.append(notes);
  out.replaceChildren(wrap);
}
