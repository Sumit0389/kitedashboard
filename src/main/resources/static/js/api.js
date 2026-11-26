// Small fetch wrapper. The custom header is required by the server for every state-changing call.
export async function api(path, { method = 'GET', body } = {}) {
  const res = await fetch(path, {
    method,
    headers: { 'X-Requested-With': 'kitedash', ...(body ? { 'Content-Type': 'application/json' } : {}) },
    body: body ? JSON.stringify(body) : undefined,
  });
  let data = null;
  try { data = await res.json(); } catch { /* empty body */ }
  if (!res.ok) {
    const err = new Error((data && data.error) || `Request failed (${res.status})`);
    err.status = res.status;
    throw err;
  }
  return data;
}

const two = new Intl.NumberFormat('en-IN', { minimumFractionDigits: 2, maximumFractionDigits: 2 });
const zero = new Intl.NumberFormat('en-IN', { maximumFractionDigits: 0 });

export const fmt = {
  price: (n) => (n == null ? '-' : two.format(n)),
  int: (n) => (n == null ? '-' : zero.format(n)),
  money: (n) => `${n < 0 ? '-' : ''}\u20B9${two.format(Math.abs(n))}`,
  signed: (n) => `${n < 0 ? '-' : n > 0 ? '+' : ''}\u20B9${two.format(Math.abs(n))}`,
  pct: (n) => (n == null ? '' : `${n > 0 ? '+' : ''}${n.toFixed(2)}%`),
  pct1: (n) => (n == null ? '-' : `${n > 0 ? '+' : ''}${n.toFixed(1)}%`),
  plain1: (n) => (n == null ? '-' : `${n.toFixed(1)}%`),
  num2: (n) => (n == null ? '-' : n.toFixed(2)),
  time: (ms) => new Date(ms).toLocaleTimeString('en-GB', { timeZone: 'Asia/Kolkata', hour: '2-digit', minute: '2-digit' }),
  oi: (n) => (n == null || n === 0 ? '-' : n >= 1e5 ? `${(n / 1e5).toFixed(2)}L` : zero.format(n)),
};
