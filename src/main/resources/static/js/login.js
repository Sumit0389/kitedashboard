import { api } from './api.js';

const $ = (id) => document.getElementById(id);

// ---- show an error passed back from the server redirect
const err = new URLSearchParams(location.search).get('error');
if (err) { const n = $('notice'); n.textContent = err; n.hidden = false; }

$('redirect-url').textContent = `${location.origin}/api/auth/callback`;

// ---- already signed in today? go straight to the dashboard
api('/api/auth/status').then((s) => {
  if (s.state === 'ACTIVE') location.replace('/dashboard.html');
  if (!s.configured) {
    const n = $('notice');
    n.textContent = 'API key and secret are missing. Set KITE_API_KEY and KITE_API_SECRET, then restart the app.';
    n.hidden = false;
    $('login-btn').setAttribute('aria-disabled', 'true');
    $('login-btn').style.pointerEvents = 'none';
    $('login-btn').style.opacity = '.5';
  }
}).catch(() => {});

// ---- paste fallback
$('manual').addEventListener('submit', async (e) => {
  e.preventDefault();
  const n = $('notice');
  try {
    await api('/api/auth/session', { method: 'POST', body: { requestToken: $('token').value } });
    location.replace('/dashboard.html');
  } catch (ex) {
    n.textContent = ex.message; n.hidden = false;
  }
});

// ---- market clock (IST), the first thing a trader wants to know in the morning
function istNow() {
  const d = new Date();
  return new Date(d.getTime() + (330 + d.getTimezoneOffset()) * 60000); // fields now read as IST
}
function untilText(ms) {
  const s = Math.max(0, Math.floor(ms / 1000));
  const h = Math.floor(s / 3600), m = Math.floor((s % 3600) / 60), sec = s % 60;
  return h > 0 ? `${h}h ${String(m).padStart(2, '0')}m` : `${m}m ${String(sec).padStart(2, '0')}s`;
}
function tick() {
  const now = istNow();
  const pad = (n) => String(n).padStart(2, '0');
  $('clock-time').textContent = `${pad(now.getHours())}:${pad(now.getMinutes())}:${pad(now.getSeconds())}`;

  const day = now.getDay();
  const secs = now.getHours() * 3600 + now.getMinutes() * 60 + now.getSeconds();
  const open = 9 * 3600 + 15 * 60, close = 15 * 3600 + 30 * 60;
  const weekday = day >= 1 && day <= 5;
  let note;
  if (weekday && secs >= open && secs < close) note = `Market is open, closes in ${untilText((close - secs) * 1000)}`;
  else if (weekday && secs < open) note = `Market opens in ${untilText((open - secs) * 1000)}`;
  else {
    let add = 1;
    while ([0, 6].includes((day + add) % 7)) add++;
    note = `Market is closed, next open in ${untilText(((add * 86400) - secs + open) * 1000)} (holidays not counted)`;
  }
  $('clock-note').textContent = note;
}
tick();
setInterval(tick, 1000);
