/* Core utilities: DOM helpers, API client, escaping and label helpers. */

export const $ = id => document.getElementById(id);

export function t(key, params) {
    return window.SII18n.t(key, params);
}

export function esc(s) {
    return String(s == null ? '' : s)
        .replace(/&/g, '&amp;')
        .replace(/</g, '&lt;')
        .replace(/>/g, '&gt;')
        .replace(/"/g, '&quot;');
}

export function icon(name, extraClass) {
    const cls = extraClass ? 'icon ' + extraClass : 'icon';
    return `<svg class="${cls}" aria-hidden="true"><use href="/assets/icons.svg#i-${esc(name)}"></use></svg>`;
}

export function setButtonLabel(idOrEl, text) {
    const el = typeof idOrEl === 'string' ? $(idOrEl) : idOrEl;
    if (!el) return;
    const label = el.querySelector('.btn-label');
    if (label) label.textContent = text;
    else el.textContent = text;
}

export function csrfToken() {
    const m = document.cookie.match(/(?:^|;\s*)XSRF-TOKEN=([^;]+)/);
    return m ? decodeURIComponent(m[1]) : '';
}

export function authHeaders() {
    return { 'X-XSRF-TOKEN': csrfToken() };
}

export async function api(url, opts = {}) {
    opts.headers = Object.assign({}, opts.headers, authHeaders());
    const res = await fetch(url, opts);
    const ct = res.headers.get('content-type') || '';
    if (res.status === 401 || res.redirected
        || (url.startsWith('/api/') && ct.includes('text/html'))) {
        location.href = '/login.html?expired=1';
        throw new Error('unauthorized');
    }
    return res;
}

export async function errorText(res) {
    try {
        const j = await res.json();
        return j.error || JSON.stringify(j);
    } catch (e) {
        return res.status + ' ' + res.statusText;
    }
}

export function saveBlob(blob, filename) {
    const url = URL.createObjectURL(blob);
    const a = document.createElement('a');
    a.href = url;
    a.download = filename;
    document.body.appendChild(a);
    a.click();
    a.remove();
    setTimeout(() => URL.revokeObjectURL(url), 0);
}

export function short(s) {
    return s ? s.substring(0, 8) : '—';
}

export const ENDPOINT_KEYS = ['assets', 'dashboard', 'dashboard_only', 'chart', 'dataset', 'database'];

export const KIND_SINGULAR = {
    dashboards: 'dashboard',
    charts: 'chart',
    datasets: 'dataset',
    databases: 'database'
};

export function epLabel(key) {
    const k = 'endpoint.' + key + '.label';
    const value = t(k);
    return value === k ? key : value;
}

export function epHint(key) {
    const k = 'endpoint.' + key + '.hint';
    const value = t(k);
    return value === k ? '' : value;
}

export function groupLabel(kind) {
    const k = 'group.' + kind;
    const value = t(k);
    return value === k ? kind : value;
}

export function entityStatusTitle(st) {
    if (!st) return '';
    const k = 'status.' + st + '.title';
    const value = t(k);
    return value === k ? '' : value;
}

export function entityStatusLabel(st) {
    if (!st) return '';
    const k = 'status.' + st + '.label';
    const value = t(k);
    return value === k ? st : value;
}

export function jobStatusLabel(status) {
    if (!status) return '';
    const k = 'jobStatus.' + status;
    const value = t(k);
    return value === k ? String(status) : value;
}
