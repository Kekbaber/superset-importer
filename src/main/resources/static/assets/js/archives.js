/* Archive cards, selection/dependency model, comparison and import jobs. */

import {
    $, t, esc, icon, api, errorText, short,
    epLabel, epHint, groupLabel, entityStatusTitle, entityStatusLabel,
    jobStatusLabel, ENDPOINT_KEYS, KIND_SINGULAR
} from './core.js';
import { appendLog, appendLiveLog, resetLiveLog, showLiveLog } from './log.js';
import { toast, confirmDialog } from './ui.js';

let onJobsFinished = null;

export function setJobsFinishedHandler(fn) {
    onJobsFinished = typeof fn === 'function' ? fn : null;
}

/* ---------- View status / compare info ---------- */

export function refreshViewStatus(view) {
    const el = view.statusEl();
    if (!el) return;
    const state = view.statusState;
    if (!state) { el.textContent = ''; return; }
    el.textContent = typeof state === 'function' ? state() : t(state.key, state.params || undefined);
}

export function setViewStatus(view, key, params) {
    view.statusState = key ? { key, params: params || null } : null;
    refreshViewStatus(view);
}

export function setViewStatusFn(view, fn) {
    view.statusState = fn || null;
    refreshViewStatus(view);
}

export function refreshViewCompareInfo(view) {
    const el = view.compareInfoEl();
    if (!el) return;
    const info = view.compare.info;
    if (!info) { el.textContent = ''; return; }
    if (info.type === 'loading') {
        el.innerHTML = '<span class="spinner"></span>' + esc(t('compare.loading'));
        return;
    }
    if (info.type === 'counts') {
        const c = info.c;
        el.textContent = t('compare.counts', {
            newCount: c.NEW,
            sameCount: c.SAME,
            changedCount: c.CHANGED
        });
        return;
    }
    el.textContent = t(info.key, info.params || undefined);
}

export function setViewCompareInfo(view, state) {
    view.compare.info = state || null;
    refreshViewCompareInfo(view);
}

/* ---------- Archive model ---------- */

export function makeArchive(preview) {
    const a = {
        preview,
        endpoint: 'assets',
        removeDb: true,
        remapDb: true,
        syncColumns: false,
        syncMetrics: false,
        dbOverrides: {},
        compareStatus: {},
        collapsed: false,
        selection: { dashboards: new Set(), charts: new Set(), datasets: new Set(), databases: new Set() }
    };
    applyEndpointDefaults(a);
    return a;
}

// Mirror of server-side SelectionResolver (dashboard -> charts -> datasets -> databases).
// Keep addDependencies/pruneUp in sync with SelectionResolver.resolve.
function addDependencies(a) {
    if (a.endpoint === 'dashboard_only') return;
    const p = a.preview;
    const sel = a.selection;
    const charts = new Map(p.charts.map(c => [c.uuid, c]));
    const datasets = new Map(p.datasets.map(d => [d.uuid, d]));
    const dbs = new Map(p.databases.map(d => [d.uuid, d]));
    const skipDb = a.endpoint === 'assets' && a.removeDb;
    let changed = true;
    while (changed) {
        changed = false;
        for (const d of p.dashboards) {
            if (sel.dashboards.has(d.uuid)) {
                for (const cu of (d.chartUuids || [])) {
                    if (charts.has(cu) && !sel.charts.has(cu)) { sel.charts.add(cu); changed = true; }
                }
            }
        }
        for (const c of p.charts) {
            if (sel.charts.has(c.uuid) && c.datasetUuid && datasets.has(c.datasetUuid) && !sel.datasets.has(c.datasetUuid)) {
                sel.datasets.add(c.datasetUuid); changed = true;
            }
        }
        if (!skipDb) {
            for (const ds of p.datasets) {
                if (sel.datasets.has(ds.uuid) && ds.databaseUuid && dbs.has(ds.databaseUuid) && !sel.databases.has(ds.databaseUuid)) {
                    sel.databases.add(ds.databaseUuid); changed = true;
                }
            }
        }
    }
}

function pruneUp(a) {
    if (a.endpoint === 'dashboard_only') return;
    const p = a.preview;
    const sel = a.selection;
    const skipDb = a.endpoint === 'assets' && a.removeDb;
    let changed = true;
    while (changed) {
        changed = false;
        for (const d of p.dashboards) {
            if (sel.dashboards.has(d.uuid) && (d.chartUuids || []).some(cu => !sel.charts.has(cu))) {
                sel.dashboards.delete(d.uuid); changed = true;
            }
        }
        for (const c of p.charts) {
            if (sel.charts.has(c.uuid) && c.datasetUuid && !sel.datasets.has(c.datasetUuid)) {
                sel.charts.delete(c.uuid); changed = true;
            }
        }
        if (!skipDb) {
            for (const ds of p.datasets) {
                if (sel.datasets.has(ds.uuid) && ds.databaseUuid && !sel.databases.has(ds.databaseUuid)) {
                    sel.datasets.delete(ds.uuid); changed = true;
                }
            }
        }
    }
}

function applyEndpointDefaults(a) {
    const p = a.preview;
    a.selection = { dashboards: new Set(), charts: new Set(), datasets: new Set(), databases: new Set() };
    if (a.endpoint === 'assets') {
        p.dashboards.forEach(d => a.selection.dashboards.add(d.uuid));
        p.charts.forEach(c => a.selection.charts.add(c.uuid));
        p.datasets.forEach(d => a.selection.datasets.add(d.uuid));
        if (!a.removeDb) p.databases.forEach(d => a.selection.databases.add(d.uuid));
    } else if (a.endpoint === 'dashboard' || a.endpoint === 'dashboard_only') {
        p.dashboards.forEach(d => a.selection.dashboards.add(d.uuid));
    } else if (a.endpoint === 'chart') {
        p.charts.forEach(c => a.selection.charts.add(c.uuid));
    } else if (a.endpoint === 'dataset') {
        p.datasets.forEach(d => a.selection.datasets.add(d.uuid));
    } else if (a.endpoint === 'database') {
        p.databases.forEach(d => a.selection.databases.add(d.uuid));
    }
    addDependencies(a);
}

function visibleGroups(a) {
    switch (a.endpoint) {
        case 'dashboard':
        case 'dashboard_only':
            return ['dashboards'];
        case 'chart': return ['charts'];
        case 'dataset': return ['datasets'];
        case 'database': return ['databases'];
        default: return ['dashboards', 'charts', 'datasets', 'databases'];
    }
}

function itemLabel(kind, item) {
    if (kind === 'dashboards') return item.title || t('archive.untitled');
    if (kind === 'charts') return item.name || item.uuid;
    if (kind === 'datasets') return item.tableName || item.uuid;
    return item.name || item.uuid;
}

function itemSub(kind, item) {
    if (kind === 'dashboards') return short(item.uuid) + ' · ' + t('archive.chartsCount', { count: item.chartCount });
    if (kind === 'charts') return short(item.uuid) + ' · ' + (item.vizType || '—');
    if (kind === 'datasets') return short(item.uuid) + (item.databaseUuid ? ' · ' + t('archive.dbPrefix') + ' ' + short(item.databaseUuid) : '');
    return short(item.uuid);
}

function archiveSourceDbs(a) {
    const byUuid = new Map();
    (a.preview.databases || []).forEach(db => {
        if (db && db.uuid) byUuid.set(db.uuid, { uuid: db.uuid, name: db.name || '' });
    });
    const used = new Set();
    (a.preview.datasets || []).forEach(ds => {
        if (ds.databaseUuid) {
            used.add(ds.databaseUuid);
            if (!byUuid.has(ds.databaseUuid)) {
                byUuid.set(ds.databaseUuid, { uuid: ds.databaseUuid, name: '' });
            }
        }
    });
    return [...used].map(uuid => byUuid.get(uuid));
}

function targetDbLabel(db) {
    const name = db.name || db.uuid;
    const backend = db.backend ? ' (' + db.backend + ')' : '';
    return name + backend + ' · ' + short(db.uuid);
}

function targetDbOptions(view, a, sourceUuid) {
    const ov = a.dbOverrides[sourceUuid];
    const cur = (ov && ov.databaseUuid) || '';
    let html = '<option value="">' + esc(t('dbmap.asInArchive')) + '</option>';
    view.targetDbs.forEach(db => {
        html += `<option value="${esc(db.uuid)}"${db.uuid === cur ? ' selected' : ''}>${esc(targetDbLabel(db))}</option>`;
    });
    if (cur && !view.targetDbs.some(db => db.uuid === cur)) {
        html += `<option value="${esc(cur)}" selected>${esc(t('dbmap.missingOption', { uuid: cur }))}</option>`;
    }
    return html;
}

function dbMapHtml(view, a) {
    const srcDbs = archiveSourceDbs(a);
    if (a.endpoint !== 'assets' || !srcDbs.length) return '';
    const rows = srcDbs.map(src => {
        const ov = a.dbOverrides[src.uuid];
        const hasTarget = !!(ov && ov.databaseUuid);
        const disabled = hasTarget ? '' : ' disabled';
        return `<div class="db-map-row" data-source-db="${esc(src.uuid)}">
            <span class="db-source" title="${esc(src.uuid)}"><span>${esc(src.name || t('dbmap.archiveDb'))}</span>
            <span class="sub">${short(src.uuid)}${src.name ? ' · <code>' + esc(src.uuid) + '</code>' : ''}</span></span>
            <span>→</span>
            <select data-role="dbTarget" data-source-db="${esc(src.uuid)}" title="${esc(t('dbmap.targetTitle'))}">${targetDbOptions(view, a, src.uuid)}</select>
            <input type="text" data-role="dbCatalog" data-source-db="${esc(src.uuid)}" placeholder="${esc(t('dbmap.catalogPlaceholder'))}" value="${esc(ov && ov.catalog ? ov.catalog : '')}"${disabled}>
            <input type="text" data-role="dbSchema" data-source-db="${esc(src.uuid)}" placeholder="${esc(t('dbmap.schemaPlaceholder'))}" value="${esc(ov && ov.schema ? ov.schema : '')}"${disabled}>
        </div>`;
    }).join('');
    const listState = view.targetDbs.length
        ? ''
        : (view.targetDbsLoadedKey
            ? '<div class="hint">' + esc(t('dbmap.emptyList')) + '</div>'
            : '<div class="hint">' + esc(t('dbmap.listAfterCredentials')) + '</div>');
    return `<div class="db-map">
        <div class="db-map-head"><span class="tree-title">${esc(t('dbmap.title'))}</span>
        <button type="button" class="btn btn-ghost btn-sm" data-role="refreshDbs">${icon('refresh', 'icon-sm')}<span>${esc(t('dbmap.refresh'))}</span></button></div>
        ${rows}
        <div class="hint">${esc(t('dbmap.hint'))}</div>
        ${listState}
    </div>`;
}

function refreshTargetDbSelects(view) {
    const root = $(view.rootId);
    if (!root) return;
    root.querySelectorAll('.db-map-row').forEach(row => {
        const card = row.closest('[data-upload]');
        const a = view.items().find(x => x.preview.uploadId === (card && card.dataset.upload));
        if (!a) return;
        const source = row.dataset.sourceDb;
        const sel = row.querySelector('select[data-role="dbTarget"]');
        if (sel) sel.innerHTML = targetDbOptions(view, a, source);
        const ov = a.dbOverrides[source];
        const disabled = !(ov && ov.databaseUuid);
        row.querySelectorAll('input[data-role="dbCatalog"], input[data-role="dbSchema"]').forEach(inp => {
            inp.disabled = disabled;
        });
    });
}

async function loadTargetDbs(view, force = false) {
    const creds = view.creds();
    const base = (creds.baseUrl || '').trim();
    const user = (creds.username || '').trim();
    const pass = creds.password || '';
    const profile = creds.profile || '';
    if (base === '' || user === '' || (pass === '' && profile === '')) {
        view.targetDbs = [];
        view.targetDbsAttemptedKey = '';
        view.targetDbsLoadedKey = '';
        refreshTargetDbSelects(view);
        return;
    }
    const key = [base, user, pass, profile].join('|');
    if (!force && view.targetDbsAttemptedKey === key) return;
    view.targetDbsAttemptedKey = key;
    if (view.targetDbsLoadedKey !== key) {
        view.targetDbs = [];
        view.targetDbsLoadedKey = '';
        refreshTargetDbSelects(view);
    }
    const seq = ++view.targetDbsSeq;
    try {
        const res = await api('/api/superset/databases', {
            method: 'POST',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({
                baseUrl: base,
                username: user,
                password: pass,
                profile: profile || null
            })
        });
        if (seq !== view.targetDbsSeq) return;
        if (!res.ok) {
            view.targetDbs = [];
            view.targetDbsLoadedKey = '';
            appendLog(t('log.targetDbsLoadError', { error: await errorText(res) }));
            refreshTargetDbSelects(view);
            return;
        }
        const list = await res.json();
        if (seq !== view.targetDbsSeq) return;
        view.targetDbs = Array.isArray(list) ? list : [];
        view.targetDbsLoadedKey = key;
        refreshTargetDbSelects(view);
    } catch (e) {
        if (seq !== view.targetDbsSeq) return;
        view.targetDbs = [];
        view.targetDbsLoadedKey = '';
        appendLog(t('log.targetDbsRequestError', { error: e }));
        refreshTargetDbSelects(view);
    }
}

/* ---------- Status rendering ---------- */

function statusKey(kind, uuid) {
    return (KIND_SINGULAR[kind] || kind) + ':' + uuid;
}

function statusMeta(info) {
    const st = info && info.status;
    let title = st ? entityStatusTitle(st) : '';
    if (st === 'CHANGED' && info.details && info.details.length) {
        title += ': ' + info.details.join(', ');
    }
    return { st, title };
}

function updateRowStatus(row, a, kind, uuid, selected) {
    const info = selected ? a.compareStatus[statusKey(kind, uuid)] : null;
    const { st, title } = statusMeta(info);
    row.classList.remove('st-NEW', 'st-SAME', 'st-CHANGED');
    if (st) row.classList.add('st-' + st);
    row.title = title;
    const label = row.querySelector('.st-label');
    if (label) {
        label.textContent = st ? entityStatusLabel(st) : '';
        label.hidden = !st;
    }
}

/* ---------- Archive card rendering ---------- */

function archiveCard(view, a) {
    const root = $(view.rootId);
    if (!root) return null;
    return Array.from(root.querySelectorAll('[data-upload]'))
        .find(el => el.dataset.upload === a.preview.uploadId) || null;
}

function archiveSummaryHtml(a) {
    const chips = [`<span class="summary-chip summary-chip--accent">${esc(epLabel(a.endpoint))}</span>`];
    ['dashboards', 'charts', 'datasets', 'databases'].forEach(kind => {
        const count = a.selection[kind] ? a.selection[kind].size : 0;
        if (count > 0) chips.push(`<span class="summary-chip">${esc(groupLabel(kind))}: ${count}</span>`);
    });
    const overrides = Object.values(a.dbOverrides || {}).filter(v => v && v.databaseUuid).length;
    if (overrides > 0) {
        chips.push(`<span class="summary-chip">${esc(t('archive.dbOverridesCount', { count: overrides }))}</span>`);
    }
    const statusCounts = { NEW: 0, SAME: 0, CHANGED: 0 };
    Object.keys(a.selection || {}).forEach(kind => {
        a.selection[kind].forEach(uuid => {
            const info = (a.compareStatus || {})[statusKey(kind, uuid)];
            if (info && statusCounts[info.status] !== undefined) statusCounts[info.status]++;
        });
    });
    const known = statusCounts.NEW + statusCounts.SAME + statusCounts.CHANGED;
    const statuses = known > 0
        ? `<span class="summary-statuses">
            <span class="summary-status"><i class="dot dot-NEW"></i>${statusCounts.NEW}</span>
            <span class="summary-status"><i class="dot dot-SAME"></i>${statusCounts.SAME}</span>
            <span class="summary-status"><i class="dot dot-CHANGED"></i>${statusCounts.CHANGED}</span>
        </span>`
        : '';
    return `<div class="archive-summary__chips">${chips.join('')}</div>${statuses}`;
}

export function buildArchiveCard(view, a) {
    const p = a.preview;
    const collapsed = !!a.collapsed;
    const card = document.createElement('div');
    card.className = 'card archive-card' + (collapsed ? ' is-collapsed' : '');
    card.dataset.upload = p.uploadId;

    const epOptions = ENDPOINT_KEYS.map(k =>
        `<option value="${k}"${a.endpoint === k ? ' selected' : ''}>${esc(epLabel(k))}</option>`).join('');

    const overridesActive = Object.values(a.dbOverrides || {}).some(v => v && v.databaseUuid);
    let opts = `<select data-role="endpoint" title="${esc(epHint(a.endpoint) || '')}">${epOptions}</select>`;
    if (a.endpoint === 'assets') {
        opts += `<label class="check-inline"${overridesActive ? ' title="' + esc(t('archive.removeDbOverrideTitle')) + '"' : ''}><input type="checkbox" data-role="removeDb"${a.removeDb ? ' checked' : ''}${overridesActive ? ' disabled' : ''}> <span>${esc(t('archive.removeDb'))}</span></label>`;
        opts += `<label class="check-inline" title="${esc(t('archive.remapDbTitle'))}"><input type="checkbox" data-role="remapDb"${a.remapDb ? ' checked' : ''}> <span>${esc(t('archive.remapDb'))}</span></label>`;
    }
    if (a.endpoint === 'dataset') {
        opts += `<label class="check-inline"><input type="checkbox" data-role="syncColumns"${a.syncColumns ? ' checked' : ''}> <span>sync_columns</span></label>`;
        opts += `<label class="check-inline"><input type="checkbox" data-role="syncMetrics"${a.syncMetrics ? ' checked' : ''}> <span>sync_metrics</span></label>`;
    }

    let groupsHtml = '';
    for (const kind of visibleGroups(a)) {
        const items = p[kind] || [];
        if (!items.length) continue;
        const rows = items.map(item => {
            const selected = a.selection[kind].has(item.uuid);
            const checked = selected ? ' checked' : '';
            const info = selected ? a.compareStatus[statusKey(kind, item.uuid)] : null;
            const { st, title } = statusMeta(info);
            const stClass = st ? ' st-' + st : '';
            const label = st
                ? `<span class="st-label">${esc(entityStatusLabel(st))}</span>`
                : '<span class="st-label" hidden></span>';
            return `<label class="tree-item${stClass}" data-kind="${kind}" data-uuid="${esc(item.uuid)}" title="${esc(title)}">
                <input type="checkbox" data-role="item" data-kind="${kind}" data-uuid="${esc(item.uuid)}"${checked}>
                <span class="tree-main"><span>${esc(itemLabel(kind, item))}</span>
                <span class="sub">${esc(itemSub(kind, item))}${item.uuid ? ' · <code>' + esc(item.uuid) + '</code>' : ''}</span></span>
                ${label}
            </label>`;
        }).join('');
        groupsHtml += `<div class="tree-group"><div class="tree-title">${esc(groupLabel(kind))} (${items.length})</div>${rows}</div>`;
    }
    if (!groupsHtml) groupsHtml = '<div class="hint">' + esc(t('archive.noEntities')) + '</div>';

    const displayName = a.sourceTitle || p.fileName;
    const toggleTitle = collapsed ? t('archive.expandDetails') : t('archive.collapseDetails');
    const toggleBtn = `<button type="button" class="btn btn-ghost btn-sm btn-icon" data-role="toggleCollapse" title="${esc(toggleTitle)}" aria-label="${esc(toggleTitle)}" aria-expanded="${collapsed ? 'false' : 'true'}">${icon(collapsed ? 'chevron-down' : 'chevron-up', 'icon-sm')}</button>`;
    const refreshSourceBtn = (view.allowRefreshSource && a.dashboardId)
        ? `<button type="button" class="btn btn-ghost btn-sm btn-icon" data-role="refreshSource" title="${esc(t('transfer.refreshSourceTitle'))}" aria-label="${esc(t('transfer.refreshSourceTitle'))}">${icon('refresh', 'icon-sm')}</button>`
        : '';
    card.innerHTML = `
        <div class="arc-head">
            <span class="arc-icon">${icon('file', 'icon-sm')}</span>
            <div class="arc-title">
                <span class="name" title="${esc(p.fileName)}">${esc(displayName)}</span>
                <span class="hint">${esc(t('archive.fileMeta', { size: (p.size / 1024).toFixed(1), type: p.metadataType || '—' }))}</span>
            </div>
            <div class="arc-actions">
                ${toggleBtn}
                ${refreshSourceBtn}
                <button type="button" class="btn btn-ghost btn-sm btn-icon btn-danger-ghost" data-role="remove" title="${esc(t('static.delete'))}" aria-label="${esc(t('static.delete'))}">${icon('x', 'icon-sm')}</button>
            </div>
        </div>
        <div class="archive-summary"${collapsed ? '' : ' hidden'}>${archiveSummaryHtml(a)}</div>
        <div class="archive-details"${collapsed ? ' hidden' : ''}>
            <div class="archive-options">
                <span class="field-label">${esc(t('archive.endpointLabel'))}</span>
                ${opts}
            </div>
            <div class="hint endpoint-hint">${esc(epHint(a.endpoint) || '')}</div>
            ${dbMapHtml(view, a)}
            <div class="tree">${groupsHtml}</div>
        </div>
    `;
    return card;
}

export function renderArchives(view) {
    const root = $(view.rootId);
    if (!root) return;
    root.innerHTML = '';
    view.items().forEach(a => root.appendChild(buildArchiveCard(view, a)));
}

function rerenderArchive(view, a) {
    const old = archiveCard(view, a);
    if (old) old.replaceWith(buildArchiveCard(view, a));
}

function refreshArchiveStatuses(view, a) {
    const card = archiveCard(view, a);
    if (!card) return;
    card.querySelectorAll('.tree-item[data-kind][data-uuid]').forEach(row => {
        const kind = row.dataset.kind;
        const uuid = row.dataset.uuid;
        const selected = a.selection[kind] && a.selection[kind].has(uuid);
        updateRowStatus(row, a, kind, uuid, !!selected);
    });
    updateArchiveSummary(card, a);
}

function updateArchiveSummary(card, a) {
    const summary = card.querySelector('.archive-summary');
    if (summary) summary.innerHTML = archiveSummaryHtml(a);
}

function refreshAllStatuses(view) {
    view.items().forEach(a => refreshArchiveStatuses(view, a));
}

function pruneCompareStatus(a) {
    const valid = new Set();
    Object.keys(a.selection || {}).forEach(kind => {
        a.selection[kind].forEach(uuid => valid.add(statusKey(kind, uuid)));
    });
    Object.keys(a.compareStatus || {}).forEach(key => {
        if (!valid.has(key)) delete a.compareStatus[key];
    });
}

function syncArchiveSelection(view, a) {
    pruneCompareStatus(a);
    const card = archiveCard(view, a);
    if (!card) return;
    card.querySelectorAll('.tree-item[data-kind][data-uuid]').forEach(row => {
        const kind = row.dataset.kind;
        const uuid = row.dataset.uuid;
        const selected = a.selection[kind] && a.selection[kind].has(uuid);
        const cb = row.querySelector('input[data-role="item"]');
        if (cb) cb.checked = !!selected;
        updateRowStatus(row, a, kind, uuid, !!selected);
    });
    updateArchiveSummary(card, a);
}

/* ---------- Compare ---------- */

export function resetCompare(view) {
    if (view.compare.timer) { clearTimeout(view.compare.timer); view.compare.timer = null; }
    if (view.compare.abort) { view.compare.abort.abort(); view.compare.abort = null; }
    view.compare.seq++;
    view.items().forEach(a => { a.compareStatus = {}; });
    setViewCompareInfo(view, null);
}

export function refreshCompareAfterArchivesChange(view) {
    if (!view.items().length) { resetCompare(view); return; }
    scheduleCompare(view, 0);
}

/* ---------- Shared archive events ---------- */

export function handleArchiveClick(view, e) {
    const refreshBtn = e.target.closest('button[data-role="refreshDbs"]');
    if (refreshBtn) {
        loadTargetDbs(view, true);
        return;
    }
    const cardEl = e.target.closest('[data-upload]');
    if (!cardEl) return;
    const a = view.items().find(x => x.preview.uploadId === cardEl.dataset.upload);
    if (!a) return;
    const collapseBtn = e.target.closest('button[data-role="toggleCollapse"]');
    if (collapseBtn) {
        a.collapsed = !a.collapsed;
        rerenderArchive(view, a);
        return;
    }
    const refreshSourceBtn = e.target.closest('button[data-role="refreshSource"]');
    if (refreshSourceBtn && view.allowRefreshSource) {
        view.refreshSource(a);
        return;
    }
    const btn = e.target.closest('button[data-role="remove"]');
    if (!btn) return;
    view.removeArchive(a);
    view.render();
    refreshCompareAfterArchivesChange(view);
}

export function handleArchiveChange(view, e) {
    const card = e.target.closest('[data-upload]');
    if (!card) return;
    const a = view.items().find(x => x.preview.uploadId === card.dataset.upload);
    if (!a) return;
    const role = e.target.dataset.role;
    if (role === 'endpoint') {
        a.endpoint = e.target.value;
        applyEndpointDefaults(a);
        a.compareStatus = {};
        rerenderArchive(view, a);
        scheduleCompare(view);
    } else if (role === 'removeDb') {
        a.removeDb = e.target.checked;
        if (a.removeDb) a.selection.databases.clear();
        addDependencies(a);
        syncArchiveSelection(view, a);
        scheduleCompare(view);
    } else if (role === 'remapDb') {
        a.remapDb = e.target.checked;
        scheduleCompare(view);
    } else if (role === 'dbTarget') {
        const source = e.target.dataset.sourceDb;
        const val = e.target.value;
        if (!val) {
            delete a.dbOverrides[source];
        } else {
            const prev = a.dbOverrides[source] || {};
            a.dbOverrides[source] = {
                databaseUuid: val,
                catalog: prev.catalog || '',
                schema: prev.schema || ''
            };
            a.removeDb = true;
            a.selection.databases.clear();
            addDependencies(a);
        }
        if (a.endpoint === 'assets' && !val) addDependencies(a);
        rerenderArchive(view, a);
        scheduleCompare(view);
    } else if (role === 'dbCatalog' || role === 'dbSchema') {
        const source = e.target.dataset.sourceDb;
        const ov = a.dbOverrides[source];
        if (ov) {
            if (role === 'dbCatalog') ov.catalog = e.target.value;
            else ov.schema = e.target.value;
        }
        scheduleCompare(view);
    } else if (role === 'syncColumns') {
        a.syncColumns = e.target.checked;
    } else if (role === 'syncMetrics') {
        a.syncMetrics = e.target.checked;
    } else if (role === 'item') {
        const kind = e.target.dataset.kind;
        const uuid = e.target.dataset.uuid;
        if (e.target.checked) {
            a.selection[kind].add(uuid);
            addDependencies(a);
        } else {
            a.selection[kind].delete(uuid);
            pruneUp(a);
        }
        syncArchiveSelection(view, a);
        scheduleCompare(view);
    }
}

/* ---------- Payloads ---------- */

function dbOverridesPayload(a) {
    const out = {};
    Object.entries(a.dbOverrides || {}).forEach(([source, ov]) => {
        if (!ov || !ov.databaseUuid) return;
        out[source] = {
            databaseUuid: ov.databaseUuid,
            catalog: (ov.catalog || '').trim() || null,
            schema: (ov.schema || '').trim() || null
        };
    });
    return out;
}

export function archivesPayload(view) {
    return view.items().map(a => ({
        uploadId: a.preview.uploadId,
        endpoint: a.endpoint,
        removeDb: a.endpoint === 'assets' ? a.removeDb : false,
        remapDb: a.endpoint === 'assets' ? a.remapDb : false,
        syncColumns: a.endpoint === 'dataset' ? a.syncColumns : false,
        syncMetrics: a.endpoint === 'dataset' ? a.syncMetrics : false,
        dbOverrides: a.endpoint === 'assets' ? dbOverridesPayload(a) : {},
        selection: {
            dashboards: [...a.selection.dashboards],
            charts: [...a.selection.charts],
            datasets: [...a.selection.datasets],
            databases: [...a.selection.databases]
        }
    }));
}

export function hasCredentials(view) {
    const c = view.creds();
    const base = (c.baseUrl || '').trim();
    const user = (c.username || '').trim();
    return base !== '' && user !== '' && ((c.password || '') !== '' || !!c.profile);
}

export function scheduleCompare(view, delay = 300) {
    if (view.compare.timer) clearTimeout(view.compare.timer);
    view.compare.timer = setTimeout(() => { view.compare.timer = null; runCompare(view); }, delay);
}

export async function runCompare(view) {
    if (view.compare.abort) { view.compare.abort.abort(); view.compare.abort = null; }
    loadTargetDbs(view);
    const items = view.items();
    if (!items.length) { setViewCompareInfo(view, null); return; }
    if (!hasCredentials(view)) {
        view.compare.seq++;
        items.forEach(a => { a.compareStatus = {}; });
        refreshAllStatuses(view);
        setViewCompareInfo(view, { type: 'text', key: 'compare.needCredentials' });
        return;
    }
    const seq = ++view.compare.seq;
    const controller = new AbortController();
    view.compare.abort = controller;
    setViewCompareInfo(view, { type: 'loading' });
    const creds = view.creds();
    try {
        const body = {
            baseUrl: creds.baseUrl,
            username: creds.username,
            password: creds.password || '',
            profile: creds.profile || null,
            archives: archivesPayload(view)
        };
        const res = await api('/api/archives/compare', {
            method: 'POST',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify(body),
            signal: controller.signal
        });
        if (seq !== view.compare.seq) return;
        if (!res.ok) {
            setViewCompareInfo(view, null);
            const err = t('log.compareError', { error: await errorText(res) });
            appendLog(err);
            toast(err, 'error');
            return;
        }
        const data = await res.json();
        if (seq !== view.compare.seq) return;
        const byUpload = {};
        (data.results || []).forEach(r => {
            byUpload[r.uploadId] = byUpload[r.uploadId] || {};
            byUpload[r.uploadId][r.kind + ':' + r.uuid] = { status: r.status, details: r.details || [] };
            if (r.details && r.details.length) {
                console.log('compare', r.kind, r.name || r.uuid, r.status, 'fields:', r.details);
            }
        });
        items.forEach(a => {
            const incoming = byUpload[a.preview.uploadId] || {};
            const merged = {};
            Object.keys(a.selection).forEach(kind => {
                a.selection[kind].forEach(uuid => {
                    const key = statusKey(kind, uuid);
                    if (incoming[key]) merged[key] = incoming[key];
                });
            });
            a.compareStatus = merged;
        });
        refreshAllStatuses(view);
        const c = { NEW: 0, SAME: 0, CHANGED: 0 };
        (data.results || []).forEach(r => { if (c[r.status] !== undefined) c[r.status]++; });
        setViewCompareInfo(view, { type: 'counts', c });
    } catch (e) {
        if (e && e.name === 'AbortError') return;
        if (seq === view.compare.seq) {
            setViewCompareInfo(view, null);
            appendLog(t('log.compareRequestError', { error: e }));
        }
    } finally {
        if (view.compare.abort === controller) view.compare.abort = null;
    }
}

/* ---------- Import / retry job flow ---------- */

export async function startImport(view, opts) {
    const items = view.items();
    if (!items.length) { appendLog(t(opts.noItemsKey || 'log.noArchives')); return; }
    const creds = view.creds();
    const target = (creds.baseUrl || '').trim() || '?';
    const overrides = items.filter(a => a.endpoint === 'assets'
        && Object.keys(dbOverridesPayload(a)).length > 0);
    if (overrides.length) {
        const lines = [];
        overrides.forEach(a => {
            archiveSourceDbs(a).forEach(src => {
                const ov = a.dbOverrides[src.uuid];
                if (ov && ov.databaseUuid) {
                    lines.push(`${src.name || short(src.uuid)} → ${short(ov.databaseUuid)}`);
                }
            });
        });
        const ok = await confirmDialog({
            title: t('import.overrideTitle'),
            message: t('import.overrideConfirm', { list: lines.join('; ') }),
            confirmLabel: t('common.confirm')
        });
        if (!ok) return;
    }
    const confirmed = await opts.confirm({ count: items.length, target });
    if (!confirmed) return;
    const body = {
        baseUrl: creds.baseUrl,
        username: creds.username,
        password: creds.password || '',
        profile: creds.profile || null,
        archives: archivesPayload(view),
        lang: window.SII18n.getLang()
    };

    const btn = $(view.buttonId);
    btn.disabled = true;
    resetLiveLog();
    showLiveLog();
    setViewStatus(view, 'import.queuing');
    try {
        const res = await api('/api/import', {
            method: 'POST',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify(body)
        });
        if (!res.ok) {
            const err = t('log.importError', { error: await errorText(res) });
            appendLog(err);
            toast(err, 'error');
            btn.disabled = false;
            setViewStatus(view, null);
            return;
        }
        const data = await res.json();
        const jobIds = data.jobIds || [];
        if (jobIds.length) toast(t('import.inQueue', { count: jobIds.length }), 'info');
        pollJobs(jobIds, view);
    } catch (e) {
        const err = t('log.requestError', { error: e });
        appendLog(err);
        toast(err, 'error');
        btn.disabled = false;
        setViewStatus(view, null);
    }
}

export function pollJobs(jobIds, view) {
    const btn = $(view.buttonId);
    if (!jobIds.length) { btn.disabled = false; return; }
    const since = {};
    const done = {};
    jobIds.forEach(id => since[id] = 0);
    setViewStatus(view, 'import.inQueue', { count: jobIds.length });
    async function tick() {
        for (const id of jobIds) {
            if (done[id]) continue;
            try {
                const res = await api('/api/jobs/' + id + '?since=' + since[id]);
                if (!res.ok) continue;
                const j = await res.json();
                appendLiveLog(j.log || []);
                since[id] = j.totalLines;
                if (j.finished) {
                    done[id] = true;
                    const jobName = j.fileName || id;
                    if (j.status === 'DONE') {
                        appendLog(t('log.jobDone', { name: jobName, status: jobStatusLabel('DONE') }));
                    } else {
                        appendLog(t('log.jobFailed', {
                            name: jobName,
                            status: jobStatusLabel(j.status),
                            error: j.error ? ': ' + j.error : ''
                        }));
                    }
                }
            } catch (e) { /* retry on next tick */ }
        }
        const finishedCount = Object.keys(done).length;
        setViewStatus(view, 'import.finishedCount', { done: finishedCount, total: jobIds.length });
        if (finishedCount < jobIds.length) {
            setTimeout(tick, 1000);
        } else {
            btn.disabled = false;
            if (onJobsFinished) onJobsFinished();
            if (view.items().length) runCompare(view);
        }
    }
    tick();
}
