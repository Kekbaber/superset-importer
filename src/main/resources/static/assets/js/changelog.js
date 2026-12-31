/* Version badge and changelog dialog. */

import { $, t, esc, api, errorText } from './core.js';

let appVersion = '';
let changelogCache = null;
let changelogLoading = false;
let changelogError = null;

const CHANGELOG_TYPES = {
    added: { key: 'changelog.type.added', cls: 'ch-added' },
    changed: { key: 'changelog.type.changed', cls: 'ch-changed' },
    fixed: { key: 'changelog.type.fixed', cls: 'ch-fixed' },
    security: { key: 'changelog.type.security', cls: 'ch-security' },
    removed: { key: 'changelog.type.removed', cls: 'ch-removed' }
};

function localizedEntryField(obj, field) {
    if (!obj) return '';
    if (window.SII18n.getLang() === 'en') {
        const enValue = obj[field + '_en'];
        if (enValue !== undefined && enValue !== null && String(enValue).trim() !== '') {
            return String(enValue);
        }
    }
    const value = obj[field];
    return value !== undefined && value !== null ? String(value) : '';
}

function renderChangelogEntry(entry) {
    const version = entry && entry.version != null ? String(entry.version) : '';
    const isCurrent = !!(version && appVersion && version === appVersion);
    const changes = Array.isArray(entry && entry.changes) ? entry.changes : [];
    const rows = changes.map(c => {
        const type = c && c.type != null ? String(c.type) : '';
        const meta = CHANGELOG_TYPES[type];
        const badgeLabel = meta ? t(meta.key) : (type || t('changelog.type.other'));
        const badgeCls = meta ? meta.cls : 'ch-changed';
        const text = localizedEntryField(c, 'text');
        return `<li><span class="ch-badge ${esc(badgeCls)}">${esc(badgeLabel)}</span><span>${esc(text)}</span></li>`;
    }).join('');
    const badges = (isCurrent
        ? ' <span class="ch-badge ch-current">' + esc(t('changelog.currentBadge')) + '</span>'
        : '')
        + (entry && entry.released === false
            ? ' <span class="ch-badge ch-unreleased">' + esc(t('changelog.unreleasedBadge')) + '</span>'
            : '');
    const date = entry && entry.date ? ` <span class="hint">${esc(entry.date)}</span>` : '';
    const titleText = localizedEntryField(entry, 'title');
    const title = titleText
        ? `<div class="changelog-entry-title">${esc(titleText)}</div>` : '';
    return `<div class="changelog-entry">
        <div class="changelog-version-row"><span class="changelog-version">v${esc(version)}</span>${badges}${date}</div>
        ${title}
        <ul class="changelog-list">${rows}</ul>
    </div>`;
}

function renderChangelogSubtitle() {
    const el = $('changelogSub');
    if (!el) return;
    el.textContent = appVersion ? t('changelog.currentVersion', { version: appVersion }) : '';
}

function renderChangelogBody() {
    const body = $('changelogBody');
    if (!body) return;
    if (changelogLoading) {
        body.innerHTML = '<span class="spinner"></span>' + esc(t('changelog.loading'));
        return;
    }
    if (changelogError) {
        body.textContent = t(changelogError.key, { error: changelogError.error });
        return;
    }
    if (!Array.isArray(changelogCache) || !changelogCache.length) {
        body.innerHTML = '<div class="hint">' + esc(t('changelog.empty')) + '</div>';
        return;
    }
    body.innerHTML = changelogCache.map(renderChangelogEntry).join('');
}

function dialogEl() {
    return $('changelogModal');
}

function isOpen() {
    const dlg = dialogEl();
    return !!(dlg && (dlg.open || dlg.hasAttribute('open')));
}

function closeChangelog() {
    const dlg = dialogEl();
    if (!dlg) return;
    if (typeof dlg.close === 'function' && dlg.open) dlg.close();
    else dlg.removeAttribute('open');
}

async function openChangelog() {
    renderChangelogSubtitle();
    const dlg = dialogEl();
    if (!dlg) return;
    if (!dlg.open) {
        if (typeof dlg.showModal === 'function') dlg.showModal();
        else dlg.setAttribute('open', '');
    }
    if (changelogCache) {
        changelogLoading = false;
        changelogError = null;
        renderChangelogBody();
        return;
    }
    if (changelogLoading) {
        renderChangelogBody();
        return;
    }
    changelogLoading = true;
    changelogError = null;
    renderChangelogBody();
    try {
        const res = await api('/api/changelog');
        if (!res.ok) {
            changelogLoading = false;
            changelogError = { key: 'changelog.loadError', error: await errorText(res) };
            renderChangelogBody();
            return;
        }
        changelogCache = await res.json();
        changelogLoading = false;
        renderChangelogBody();
    } catch (e) {
        changelogLoading = false;
        changelogError = { key: 'changelog.error', error: e };
        renderChangelogBody();
    }
}

export async function loadVersion() {
    try {
        const res = await api('/api/version');
        const data = await res.json();
        if (data.version) {
            appVersion = String(data.version);
            $('version').textContent = 'v' + appVersion;
            renderChangelogSubtitle();
        }
    } catch (e) { /* ignore */ }
}

export function initChangelog() {
    const dlg = dialogEl();
    $('changelogBtn').onclick = openChangelog;
    $('changelogClose').onclick = closeChangelog;
    if (dlg) {
        dlg.addEventListener('click', e => {
            if (e.target === dlg) closeChangelog();
        });
        dlg.addEventListener('cancel', e => {
            e.preventDefault();
            closeChangelog();
        });
    }
    loadVersion();
}

export function refreshChangelogI18n() {
    if (isOpen()) {
        renderChangelogSubtitle();
        renderChangelogBody();
    }
}
