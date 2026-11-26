// Tiny SVG chart helpers. No libraries: each function returns an SVG string that is drawn only when the Analysis tab asks for it.
// Colours come from CSS classes (see app.css), so charts follow light and dark mode.
import { fmt } from './api.js';

const W = 920;

const esc = (s) => String(s).replace(/[&<>"]/g, (c) => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;' }[c]));

function niceMax(v) {
  if (!(v > 0)) return 1;
  const p = Math.pow(10, Math.floor(Math.log10(v)));
  const f = v / p;
  return (f <= 1 ? 1 : f <= 2 ? 2 : f <= 2.5 ? 2.5 : f <= 5 ? 5 : 10) * p;
}

const compact = (v) => {
  const a = Math.abs(v);
  const s = a >= 1e7 ? `${(a / 1e7).toFixed(1)}Cr` : a >= 1e5 ? `${(a / 1e5).toFixed(a >= 1e6 ? 0 : 1)}L` : a >= 1e3 ? `${(a / 1e3).toFixed(0)}k` : a.toFixed(a < 10 && a % 1 ? 1 : 0);
  return v < 0 ? `-${s}` : s;
};

/**
 * Grouped bars per strike.
 * @param {number[]} strikes     x categories
 * @param {{name:string, cls:string, values:number[]}[]} series
 * @param {number|null} spot     draws a line at the index price
 * @param {{strike:number, label:string, cls:string}[]} marks  dashed vertical lines, for support and resistance
 * @param {boolean} signed       true when values can be negative (change charts)
 */
export function barChart({ strikes, series, spot = null, marks = [], height = 300, signed = false, label = 'Bar chart' }) {
  const m = { l: 52, r: 12, t: 30, b: 42 };
  const pw = W - m.l - m.r, ph = height - m.t - m.b, n = strikes.length;
  if (!n) return '';

  let hi = 0, lo = 0;
  for (const s of series) for (const v of s.values) { hi = Math.max(hi, v); lo = Math.min(lo, v); }
  if (signed) { const a = niceMax(Math.max(hi, -lo)); hi = a; lo = -a; } else { hi = niceMax(hi); lo = 0; }
  const y = (v) => m.t + ph * (1 - (v - lo) / (hi - lo));
  const cw = pw / n, gap = Math.min(3, cw * 0.2), bw = Math.max(1, (cw - gap) / series.length);
  const cx = (i) => m.l + (i + 0.5) * cw;

  let g = '';
  for (let t = 0; t <= 4; t++) {
    const v = lo + ((hi - lo) * t) / 4, yy = y(v);
    g += `<line class="ch-grid" x1="${m.l}" x2="${W - m.r}" y1="${yy}" y2="${yy}"/><text class="ch-axis" x="${m.l - 6}" y="${yy + 4}" text-anchor="end">${esc(compact(v))}</text>`;
  }
  if (signed) g += `<line class="ch-zero" x1="${m.l}" x2="${W - m.r}" y1="${y(0)}" y2="${y(0)}"/>`;

  let bars = '';
  strikes.forEach((_, i) => {
    series.forEach((s, j) => {
      const v = s.values[i];
      if (!v) return;
      const top = v >= 0 ? y(v) : y(0), h = Math.abs(y(v) - y(0));
      bars += `<rect class="${s.cls}" x="${(m.l + i * cw + gap / 2 + j * bw).toFixed(1)}" y="${top.toFixed(1)}" width="${(bw - 0.5).toFixed(1)}" height="${Math.max(0.5, h).toFixed(1)}"/>`;
    });
  });

  const step = Math.ceil(n / 10);
  let xl = '';
  strikes.forEach((k, i) => { if (i % step === 0) xl += `<text class="ch-axis" x="${cx(i)}" y="${height - 26}" text-anchor="middle">${esc(fmt.int(k))}</text>`; });

  let overlay = '';
  marks.forEach((mk, idx) => {
    const i = strikes.indexOf(mk.strike);
    if (i < 0) return;
    const ty = 12 + (idx % 2) * 11;
    overlay += `<line class="ch-mark ${mk.cls}" x1="${cx(i)}" x2="${cx(i)}" y1="${m.t - 8}" y2="${m.t + ph}"/><text class="ch-tag ${mk.cls}" x="${cx(i)}" y="${ty}" text-anchor="middle">${esc(mk.label)}</text>`;
  });
  if (spot != null && spot >= strikes[0] && spot <= strikes[n - 1]) {
    let i = 0;
    while (i < n - 2 && strikes[i + 1] <= spot) i++;
    const frac = strikes[i + 1] === strikes[i] ? 0 : (spot - strikes[i]) / (strikes[i + 1] - strikes[i]);
    const sx = cx(i) + frac * cw;
    overlay += `<line class="ch-spot" x1="${sx}" x2="${sx}" y1="${m.t}" y2="${m.t + ph}"/><text class="ch-spot-t" x="${sx}" y="${height - 8}" text-anchor="middle">Spot ${esc(fmt.int(spot))}</text>`;
  }
  return `<svg viewBox="0 0 ${W} ${height}" role="img" aria-label="${esc(label)}" preserveAspectRatio="xMidYMid meet">${g}${bars}${overlay}${xl}</svg>`;
}

/**
 * Line panels stacked on one shared time axis.
 * @param {number[]} times  epoch millis
 * @param {{height:number, format?:(n:number)=>string, series:{name:string, cls:string, values:(number|null)[]}[]}[]} panels
 */
export function lineChart({ times, panels, label = 'Line chart' }) {
  const m = { l: 52, r: 14, t: 10, b: 26 }, pw = W - m.l - m.r, gapY = 22;
  const n = times.length;
  if (n < 2) return '';
  const t0 = times[0], t1 = times[n - 1];
  const x = (t) => m.l + (t1 === t0 ? pw / 2 : ((t - t0) / (t1 - t0)) * pw);

  let out = '', top = m.t;
  for (const p of panels) {
    let hi = -Infinity, lo = Infinity;
    for (const s of p.series) for (const v of s.values) if (v != null) { hi = Math.max(hi, v); lo = Math.min(lo, v); }
    if (!isFinite(hi)) { top += p.height + gapY; continue; }
    const pad = (hi - lo) * 0.12 || Math.abs(hi) * 0.05 || 1;
    hi += pad; lo -= pad;
    const y = (v) => top + p.height * (1 - (v - lo) / (hi - lo));
    const f = p.format || compact;
    for (let t = 0; t <= 3; t++) {
      const v = lo + ((hi - lo) * t) / 3, yy = y(v);
      out += `<line class="ch-grid" x1="${m.l}" x2="${W - m.r}" y1="${yy}" y2="${yy}"/><text class="ch-axis" x="${m.l - 6}" y="${yy + 4}" text-anchor="end">${esc(f(v))}</text>`;
    }
    for (const s of p.series) {
      let d = '';
      s.values.forEach((v, i) => { if (v != null) d += `${d ? 'L' : 'M'}${x(times[i]).toFixed(1)},${y(v).toFixed(1)}`; });
      out += `<path class="ch-line ${s.cls}" d="${d}"/>`;
      if (n <= 60) s.values.forEach((v, i) => { if (v != null) out += `<circle class="ch-dot ${s.cls}" cx="${x(times[i]).toFixed(1)}" cy="${y(v).toFixed(1)}" r="2.2"/>`; });
    }
    top += p.height + gapY;
  }
  const height = top - gapY + m.b;
  const ticks = Math.min(6, n);
  for (let i = 0; i < ticks; i++) {
    const t = t0 + ((t1 - t0) * i) / Math.max(1, ticks - 1);
    out += `<text class="ch-axis" x="${x(t)}" y="${height - 8}" text-anchor="middle">${esc(fmt.time(t))}</text>`;
  }
  return `<svg viewBox="0 0 ${W} ${height}" role="img" aria-label="${esc(label)}" preserveAspectRatio="xMidYMid meet">${out}</svg>`;
}
