// Small DOM helpers shared by the dashboard and its lazily loaded tabs.

export const $ = (id) => document.getElementById(id);

export function el(tag, cls, text) {
  const n = document.createElement(tag);
  if (cls) n.className = cls;
  if (text != null) n.textContent = text;
  return n;
}

export function setText(node, text) { if (node.textContent !== text) node.textContent = text; }

export function option(value, text) { const o = el('option', null, text || value); o.value = value; return o; }

export function notice(box, message, info) {
  box.replaceChildren();
  if (message) box.append(el('div', info ? 'notice info' : 'notice', message));
}

let toastTimer;
export function toast(message) {
  const t = $('toast');
  t.textContent = message;
  t.hidden = false;
  clearTimeout(toastTimer);
  toastTimer = setTimeout(() => { t.hidden = true; }, 4500);
}

export async function run(fn) {
  try { return await fn(); } catch (e) { toast(e.message); return null; }
}

export function confirmDialog(title, text, okLabel, danger = true) {
  return new Promise((resolve) => {
    const dlg = $('confirm');
    $('c-title').textContent = title;
    $('c-text').textContent = text;
    $('c-ok').textContent = okLabel;
    $('c-ok').className = danger ? 'btn danger' : 'btn primary';
    const finish = (v) => { dlg.close(); resolve(v); };
    $('c-ok').onclick = () => finish(true);
    $('c-cancel').onclick = () => finish(false);
    dlg.addEventListener('cancel', () => resolve(false), { once: true });
    dlg.showModal();
  });
}

/** The newest dashboard snapshot, for tabs that load later. */
export const live = { snapshot: null };
