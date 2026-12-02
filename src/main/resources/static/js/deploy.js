// The Deploy Strategy tab: Ratio Spread search and one-click deploy at market.
// Rule: BUY the strike nearer the index, SELL more of the strike farther away.
import { api, fmt } from './api.js';
import { $, el, setText, option, notice, toast, confirmDialog, live } from './ui.js';

let started = false;
let opts = null;
let lastSearch = null; // the request behind the results on screen

export function start() {
  renderMode(live.snapshot);
  if (!started) {
    $('st-ratio').addEventListener('click', () => showStrategy('ratio'));
    $('st-pd').addEventListener('click', () => showStrategy('pd'));
  }
  if (!$('pd-view').hidden) showStrategy('pd');
  if (started) return;
  started = true;
  window.addEventListener('kd:snapshot', (e) => renderMode(e.detail));
  $('dp-index').addEventListener('change', fillExpiries);
  $('dp-type').addEventListener('change', rangeLabel);
  $('dp-form').addEventListener('submit', (e) => { e.preventDefault(); search(); });
  loadOptions();
}

async function loadOptions() {
  try {
    opts = await api('/api/strategy/options');
  } catch (e) { notice($('dp-error'), e.message); return; }
  $('dp-index').replaceChildren(...opts.indices.map((i) => option(i.index, i.index === 'NIFTY' ? 'NIFTY 50' : i.index)));
  $('dp-ratio').replaceChildren(...opts.ratios.map((r) => option(r)));
  $('dp-lots').value = String(opts.defaultLots);
  $('dp-product').value = opts.product;
  fillExpiries();
  rangeLabel();
  if (!opts.ready) setText($('dp-note'), 'Instruments are still loading. Expiries appear in a moment.');
  if (!opts.ready) setTimeout(loadOptions, 3000);
}

// Ratio Spread and Premium Drop share the Deploy Strategy tab and its mode banner.
function showStrategy(which) {
  $('st-ratio').setAttribute('aria-selected', String(which === 'ratio'));
  $('st-pd').setAttribute('aria-selected', String(which === 'pd'));
  $('dp-ratio-view').hidden = which !== 'ratio';
  $('pd-view').hidden = which !== 'pd';
  import('./premium.js').then((m) => (which === 'pd' ? m.start() : m.stop())).catch((e) => toast(`Could not load Premium Drop: ${e.message}`));
}

function fillExpiries() {
  const info = opts && opts.indices.find((i) => i.index === $('dp-index').value);
  const sel = $('dp-expiry');
  sel.replaceChildren(...(info ? info.expiries : []).map((d) => option(d)));
  setText($('dp-note'), info && info.lotSize ? `Lot size ${info.lotSize}. Premium is in index points per set (one set = buy ratio x 1 lot and sell ratio x 1 lot).` : '');
}

function rangeLabel() {
  setText($('dp-range-label'), $('dp-type').value === 'CREDIT' ? 'Credit from (points)' : 'Debit from (points)');
}

function renderMode(s) {
  if (!s) return;
  const box = $('dp-mode');
  const dry = s.risk.dryRun;
  box.className = `mode-banner ${dry ? 'dry' : 'live'}`;
  setText(box, dry
    ? 'Dry run is on. Strategy orders are only written to the log; nothing is sent to Zerodha. For paper fills, use the Mock Trading app.'
    : 'Live orders are on. Strategies send real orders to Zerodha.');
  // results were priced for a mode; if the mode changes, deploying from them is refused by the server anyway
  document.querySelectorAll('#dp-out button[data-deploy]').forEach((b) => {
    b.textContent = dry ? 'Deploy (dry run)' : 'Deploy live';
    b.className = dry ? 'btn primary small' : 'btn danger small';
  });
}

const num = (id) => parseFloat($(id).value.replace(/,/g, ''));
const int = (id) => parseInt($(id).value, 10);

async function search() {
  notice($('dp-error'), '');
  const req = {
    index: $('dp-index').value, expiry: $('dp-expiry').value, side: $('dp-side').value, type: $('dp-type').value,
    ratio: $('dp-ratio').value, minPremium: num('dp-min'), maxPremium: num('dp-max'), strikes: int('dp-strikes'), lots: int('dp-lots'),
  };
  if (!Number.isFinite(req.minPremium) || !Number.isFinite(req.maxPremium)) { notice($('dp-error'), 'Enter the premium range in points.'); return; }
  if (!(req.lots >= 1)) { notice($('dp-error'), 'Lots must be at least 1.'); return; }
  const btn = $('dp-search');
  btn.disabled = true;
  btn.textContent = 'Fetching quotes...';
  try {
    const r = await api('/api/strategy/ratio-spread/search', { method: 'POST', body: req });
    lastSearch = { ...req, product: $('dp-product').value };
    renderResults(r);
  } catch (e) {
    notice($('dp-error'), e.message);
  } finally {
    btn.disabled = false;
    btn.textContent = 'Find strikes';
  }
}

function legCell(cls, verb, qty, strike, kind, ltp, market, marketWord) {
  const td = el('td', 'left');
  const d = el('div', `leg ${cls}`);
  d.append(el('b', null, `${verb} ${qty} x ${fmt.int(strike)} ${kind}`));
  d.append(el('small', null, `LTP ${fmt.price(ltp)}${market != null ? `, ${marketWord} ${fmt.price(market)}` : ''}`));
  td.append(d);
  return td;
}

function renderResults(r) {
  const out = $('dp-out');
  const kind = r.side === 'CALL' ? 'CE' : 'PE';
  const card = el('div', 'panel');
  const head = el('div', 'panel-head');
  head.append(el('h2', null, `${r.index} ${r.ratio} ${r.type.toLowerCase()} ratio spread, ${r.side.toLowerCase()} side`));
  head.append(el('span', 'muted', `Spot ${fmt.price(r.spot)}, ATM ${fmt.int(r.atmStrike)}, expiry ${r.expiry}, ${r.strikesConsidered} strikes checked, ${r.lots} lot(s) of ${r.lotSize}. Quotes at ${new Date(r.at).toLocaleTimeString('en-GB', { timeZone: 'Asia/Kolkata' })}.`));
  card.append(head);

  if (!r.candidates.length) {
    card.append(el('p', 'empty', `No pair in ${r.strikesConsidered} strikes gives a ${r.type.toLowerCase()} in that range. Widen the range or the strikes.`));
    out.replaceChildren(card);
    return;
  }

  const dry = live.snapshot ? live.snapshot.risk.dryRun : true;
  const table = el('table');
  table.innerHTML = '<thead><tr><th class="left">Buy (near)</th><th class="left">Sell (far)</th><th>Net / set</th><th>Net total</th><th>Max profit</th><th>Breakeven</th><th class="left">Risk</th><th></th></tr></thead>';
  const body = el('tbody');
  r.candidates.forEach((c) => {
    const tr = el('tr');
    tr.append(legCell('buy', 'BUY', c.buyQty, c.buyStrike, kind, c.buyLtp, c.buyAsk, 'ask'));
    tr.append(legCell('sell', 'SELL', c.sellQty, c.sellStrike, kind, c.sellLtp, c.sellBid, 'bid'));
    const net = el('td', c.netPoints >= 0 ? 'gain' : 'loss');
    net.append(el('span', null, `${c.netPoints >= 0 ? 'Credit' : 'Debit'} ${fmt.price(Math.abs(c.netPoints))}`));
    if (c.netAtMarket != null) net.append(el('small', null, `at market ${fmt.price(c.netAtMarket)}`));
    tr.append(net);
    const tot = el('td', c.netRupees >= 0 ? 'gain' : 'loss', fmt.signed(c.netRupees));
    tr.append(tot);
    const mp = el('td', 'gain');
    mp.append(el('span', null, fmt.money(c.maxProfitRupees)), el('small', null, `at ${fmt.int(c.maxProfitAt)}`));
    tr.append(mp);
    const be = el('td');
    be.append(el('span', null, [c.lowerBreakeven, c.upperBreakeven].filter((x) => x != null).map((x) => fmt.int(x)).join(' / ') || '-'));
    tr.append(be);
    const risk = el('td', 'left');
    risk.append(el('span', 'risk-note', c.riskNote));
    tr.append(risk);
    const act = el('td');
    const b = el('button', dry ? 'btn primary small' : 'btn danger small', dry ? 'Deploy (dry run)' : 'Deploy live');
    b.type = 'button';
    b.dataset.deploy = '1';
    b.addEventListener('click', () => deploy(r, c, b));
    act.append(b);
    tr.append(act);
    body.append(tr);
  });
  table.append(body);
  const scroll = el('div', 'scroll');
  scroll.append(table);
  card.append(scroll);
  card.append(el('p', 'fineprint', 'Net is on last traded prices; "at market" uses the best ask for the buy and the best bid for the sell. Orders go at MARKET, buy leg first, then the sell leg. Profit and breakevens are at expiry.'));
  out.replaceChildren(card);
}

async function deploy(r, c, button) {
  const dry = live.snapshot ? live.snapshot.risk.dryRun : true;
  const kind = r.side === 'CALL' ? 'CE' : 'PE';
  const legs = `BUY ${c.buyQty} ${c.buySymbol} then SELL ${c.sellQty} ${c.sellSymbol} at market.`;
  if (!dry) {
    const ok = await confirmDialog('Send live orders to Zerodha?',
      `${legs} Expected ${c.netPoints >= 0 ? 'credit' : 'debit'} about ${fmt.money(Math.abs(c.netRupees))}. ${c.riskNote}`, 'Send live orders');
    if (!ok) return;
  }
  button.disabled = true;
  try {
    const res = await api('/api/strategy/ratio-spread/deploy', {
      method: 'POST',
      body: { index: r.index, expiry: r.expiry, side: r.side, ratio: r.ratio, lots: r.lots, buySymbol: c.buySymbol, sellSymbol: c.sellSymbol,
        product: lastSearch ? lastSearch.product : 'NRML', dryRun: dry },
    });
    const lines = res.legs.map((l) => `${l.status.toLowerCase()} ${l.side} ${l.qty} ${l.symbol}${l.price > 0 ? ` @ ${fmt.price(l.price)}` : ''}${l.message ? ` (${l.message})` : ''}`);
    notice($('dp-error'), `${res.summary}. ${lines.join('; ')}`, res.legs.every((l) => l.status === 'DRY_RUN' || l.status === 'PLACED'));
    toast(res.dryRun ? `Dry run: ${fmt.int(c.buyStrike)}/${fmt.int(c.sellStrike)} ${kind} logged, nothing sent.` : 'Live orders sent. Check positions.');
  } catch (e) {
    notice($('dp-error'), e.message);
  } finally {
    button.disabled = false;
  }
}
