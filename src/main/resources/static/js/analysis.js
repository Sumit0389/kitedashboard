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
  for (const [btn, view] of [['sub-oi', 'oi-view'], ['sub-strat', 'strat-view']]) {
    $(btn).addEventListener('click', () => {
      for (const [b, v] of [['sub-oi', 'oi-view'], ['sub-strat', 'strat-view']]) {
        $(b).setAttribute('aria-selected', String(b === btn));
        $(v).hidden = v !== view;
      }
    });
  }
  initOi();
  initStrategies();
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

// ================================================================= strategies

let pollTimer = null;

function initStrategies() {
  $('st-tf').addEventListener('change', () => { notice($('st-error'), ''); loadReport(); });
  $('st-run').addEventListener('click', runStrategies);
  loadReport();
}

async function loadReport() {
  try { handleState(await api(`/api/analysis/strategies?timeframe=${$('st-tf').value}`)); } catch (e) { notice($('st-error'), e.message); }
}

async function runStrategies() {
  notice($('st-error'), '');
  try {
    handleState(await api('/api/analysis/strategies', { method: 'POST', body: { timeframe: $('st-tf').value } }));
  } catch (e) { notice($('st-error'), e.message); }
}

function handleState(s) {
  const status = $('st-status'), btn = $('st-run');
  clearTimeout(pollTimer);
  if (s.state === 'RUNNING') {
    busy(btn, true);
    status.replaceChildren(el('span', 'spinner'), document.createTextNode(s.message));
    pollTimer = setTimeout(loadReport, 1000);
    return;
  }
  busy(btn, false);
  const frame = $('st-tf').value;
  if (s.state === 'FAILED' && s.timeframe === frame) notice($('st-error'), s.message);
  if (s.report) {
    status.textContent = `Last run ${new Date(s.report.generatedAt).toLocaleTimeString('en-GB', { timeZone: 'Asia/Kolkata', hour: '2-digit', minute: '2-digit' })}. Results are kept until the app restarts.`;
    renderReport(s.report);
  } else {
    status.textContent = 'Not run yet. Press Analyze market. It downloads history the first time, so that run takes longer.';
    $('st-out').replaceChildren();
  }
}

function renderReport(report) {
  const wrap = el('div', 'stack');
  report.indices.forEach((r) => wrap.append(renderIndex(r)));
  if (report.notes.length) {
    const n = el('div', 'fineprint');
    report.notes.forEach((x) => n.append(el('span', null, x)));
    wrap.append(n);
  }
  $('st-out').replaceChildren(wrap);
}

function table(headers, rows, foot) {
  const scroll = el('div', 'scroll');
  const t = el('table', 'analysis');
  const hr = el('tr');
  headers.forEach((h, i) => hr.append(el('th', i === 0 ? 'left' : null, h)));
  const thead = el('thead'); thead.append(hr); t.append(thead);
  const body = el('tbody');
  rows.forEach((cells) => {
    const tr = el('tr');
    cells.forEach((c, i) => {
      const td = el('td', i === 0 ? 'left' : null);
      if (c instanceof Node) td.append(c); else td.textContent = c;
      tr.append(td);
    });
    body.append(tr);
  });
  t.append(body);
  if (foot) {
    const tf = el('tfoot'), tr = el('tr');
    foot.forEach((c, i) => tr.append(el('td', i === 0 ? 'left' : null, c)));
    tf.append(tr); t.append(tf);
  }
  scroll.append(t);
  return scroll;
}

function twoLines(top, small) {
  const f = document.createDocumentFragment();
  f.append(document.createTextNode(top), el('small', 'since', small));
  return f;
}

function renderIndex(r) {
  const card = el('div', 'card');
  const v = r.regime;
  const title = el('div');
  title.style.cssText = 'display:flex;gap:10px;align-items:center;flex-wrap:wrap';
  title.append(el('h2', null, r.index));
  if (v) {
    title.append(el('span', `badge ${v.trend === 'Uptrend' ? 'up' : v.trend === 'Downtrend' ? 'down' : ''}`, v.trend));
    title.append(el('span', 'badge', `${v.vol} volatility`));
    title.append(el('span', 'muted', `as of ${v.asOf}, close ${fmt.price(v.close)}`));
  }
  card.append(title);

  if (r.advice.length) {
    const a = el('div', 'advice');
    r.advice.forEach((p) => a.append(el('p', null, p)));
    card.append(a);
  }

  if (v) {
    const kv = el('div', 'kv');
    const item = (label, value) => { const d = el('span'); d.append(document.createTextNode(`${label}: `), el('b', null, value)); kv.append(d); };
    const d = (x, ma) => fmt.pct1((x / ma - 1) * 100);
    item('Trend strength (ADX)', `${v.adx.toFixed(0)} (+DI ${v.plusDi.toFixed(0)}, -DI ${v.minusDi.toFixed(0)})`);
    item('RSI (14)', v.rsi14.toFixed(0));
    item('Daily ATR', `${v.atr.toFixed(0)} points (${v.atrPct.toFixed(1)}%)`);
    item('Volatility percentile', `${v.volPercentile.toFixed(0)} of 100`);
    item('Versus 20, 50, 200-day average', `${d(v.close, v.sma20)}, ${d(v.close, v.sma50)}, ${d(v.close, v.sma200)}`);
    item('20-day range', `${strike(v.low20)} to ${strike(v.high20)}`);
    item('50-day range', `${strike(v.low50)} to ${strike(v.high50)}`);
    item('52-week range', `${strike(v.low252)} to ${strike(v.high252)}`);
    item('Two ATR from close', `${strike(v.stopLong)} below, ${strike(v.stopShort)} above`);
    card.append(kv);
  }

  card.append(el('h3', null, `Most robust strategies on ${r.timeframe === 'HOUR' ? 'hourly' : 'daily'} candles, ${r.from} to ${r.to}`));
  const sig = (row) => {
    const s = el('span', `signal-${row.signal.toLowerCase()}`, row.signal);
    const f = document.createDocumentFragment();
    f.append(s, el('small', 'since', `since ${row.since}`));
    return f;
  };
  const rows = r.top.map((x) => [twoLines(x.name, x.mode), sig(x), fmt.num2(x.score), fmt.plain1(x.positiveWindowsPct), fmt.plain1(x.beatsHoldPct),
    fmt.pct1(x.cagrPct), fmt.pct1(x.maxDdPct), fmt.plain1(x.winRatePct), x.profitFactor == null ? '-' : x.profitFactor.toFixed(2), String(x.trades),
    x.regimeAnnReturnPct == null ? '-' : fmt.pct1(x.regimeAnnReturnPct)]);
  const b = r.buyHold;
  if (r.regimeScope) card.append(el('p', 'muted', `Last column: average yearly return on past days that looked like today (${r.regimeScope}).`));
  card.append(table(['Strategy', 'Signal now', 'Score', 'Profitable 12-month windows', 'Beat holding', 'Per year', 'Worst drawdown', 'Win rate', 'Profit factor', 'Trades', 'Like today, per year'],
    rows, ['Buy and hold', '-', '-', '-', '-', fmt.pct1(b.cagrPct), fmt.pct1(b.maxDdPct), '-', '-', '-', '-']));

  if (r.walkForward) {
    const w = r.walkForward;
    const wf = el('div', 'stack');
    wf.append(el('h3', null, 'Honest test: choose settings on the past, trade the next unseen months'));
    wf.append(el('p', 'muted', `${w.folds} rolling tests, from ${w.from} to ${r.to}. Each time the best settings were picked on the previous three years, then used for the following six months.`));
    wf.append(table(['', 'Strategy approach', 'Buy and hold'], [
      ['Total return', fmt.pct1(w.oosReturnPct), fmt.pct1(w.bhReturnPct)],
      ['Per year', fmt.pct1(w.oosCagrPct), fmt.pct1(w.bhCagrPct)],
      ['Worst drawdown', fmt.pct1(w.oosMaxDdPct), fmt.pct1(w.bhMaxDdPct)],
    ]));
    const det = el('details');
    det.append(el('summary', null, 'Which settings were picked each time'));
    det.append(table(['Test period', 'Settings picked', 'Past Sharpe', 'Result in the test'],
      w.picks.map((p) => [`${p.testFrom} to ${p.testTo}`, p.name, fmt.num2(p.trainSharpe), fmt.pct1(p.testReturnPct)])));
    det.append(el('p', 'muted', 'If the picks change a lot from one test to the next, no single setting is reliably best.'));
    wf.append(det);
    card.append(wf);
  }

  const notes = el('details');
  notes.append(el('summary', null, 'How to read this'));
  const f = el('div', 'fineprint');
  r.notes.forEach((n) => f.append(el('span', null, n)));
  notes.append(f);
  card.append(notes);
  return card;
}
