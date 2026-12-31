/* Transfer tab: source catalog, export queue and target transfer. */

import { $, t, esc, icon, api, errorText, setButtonLabel } from './core.js';
import { getProfiles, getActiveProfile } from './profile.js';
import { appendLog } from './log.js';
import { toast, confirmDialog } from './ui.js';
import {
    buildArchiveCard, handleArchiveClick, handleArchiveChange, makeArchive, resetCompare,
    refreshCompareAfterArchivesChange, refreshViewCompareInfo, refreshViewStatus,
    scheduleCompare, startImport
} from './archives.js';

let transferItems = [];
let transferExportQueue = [];
let transferExportActive = 0;
let transferSource = '';
let transferTarget = '';
let transferCatalog = [];
let transferCatalogPage = 0;
let transferCatalogTotal = 0;
let transferCatalogSeq = 0;
let transferCatalogTimer = null;
let transferCatalogSelected = new Set();
let transferCatalogHint = null;
let transferCatalogLoading = false;
let transferSourceKey = '';
let transferTabActive = false;

const SOURCE_STORAGE_KEY = 'supersetImporter.transferSource';

function readStoredSource() {
    try {
        return localStorage.getItem(SOURCE_STORAGE_KEY) || '';
    } catch (e) {
        return '';
    }
}

function storeSource(name) {
    try {
        if (name) localStorage.setItem(SOURCE_STORAGE_KEY, name);
        else localStorage.removeItem(SOURCE_STORAGE_KEY);
    } catch (e) { /* ignore */ }
}

function transferSourceCreds() {
    const p = getProfiles().find(x => x.name === transferSource);
    if (!p) return { baseUrl: '', username: '', password: '', profile: null };
    return { baseUrl: p.baseUrl, username: p.username, password: '', profile: p.name };
}

function transferTargetCreds() {
    const p = getProfiles().find(x => x.name === transferTarget);
    if (!p) return { baseUrl: '', username: '', password: '', profile: null };
    return { baseUrl: p.baseUrl, username: p.username, password: '', profile: p.name };
}

function sourceKeyFor(name) {
    const p = getProfiles().find(x => x.name === name);
    if (!p) return '';
    return [p.name, p.baseUrl || '', p.username || ''].join('\u0000');
}

function currentTransferSourceKey() {
    return sourceKeyFor(transferSource);
}

function clearTransferCatalogState() {
    transferCatalogSeq++;
    transferCatalogLoading = false;
    transferCatalog = [];
    transferCatalogTotal = 0;
    transferCatalogPage = 0;
    transferCatalogSelected.clear();
    setTransferCatalogHint(null);
    renderTransferCatalog();
}

export const transferView = {
    id: 'transfer',
    rootId: 'transferQueue',
    items: () => transferItems.filter(x => x.preview),
    removeArchive: a => {
        transferItems = transferItems.filter(x => x !== a);
        renderTransferCatalog();
    },
    render: () => renderTransferQueue(),
    creds: transferTargetCreds,
    targetDbs: [],
    targetDbsAttemptedKey: '',
    targetDbsLoadedKey: '',
    targetDbsSeq: 0,
    compare: { timer: null, seq: 0, abort: null, info: null },
    statusState: null,
    statusEl: () => $('transferStatusLine'),
    compareInfoEl: () => $('transferCompareInfo'),
    buttonId: 'transferBtn',
    allowRefreshSource: true,
    refreshSource: refreshTransferArchive
};

function fillTransferSelect(id, current) {
    const sel = $(id);
    if (!sel) return '';
    sel.innerHTML = '';
    const empty = document.createElement('option');
    empty.value = '';
    empty.textContent = t('transfer.profilePlaceholder');
    sel.appendChild(empty);
    getProfiles().forEach(p => {
        const opt = document.createElement('option');
        opt.value = p.name;
        opt.textContent = p.baseUrl ? p.name + ' — ' + p.baseUrl : p.name;
        sel.appendChild(opt);
    });
    if (current && getProfiles().some(p => p.name === current)) {
        sel.value = current;
    } else {
        sel.value = '';
    }
    return sel.value;
}

function populateTransferProfileSelects() {
    const prevSource = transferSource;
    const prevKey = transferSourceKey;
    transferSource = fillTransferSelect('transferSourceProfile', transferSource);
    transferTarget = fillTransferSelect('transferTargetProfile', transferTarget);
    const nextKey = currentTransferSourceKey();
    const changed = prevSource !== transferSource || prevKey !== nextKey;
    transferSourceKey = nextKey;
    if (changed) {
        clearTransferCatalogState();
        setTransferCatalogHint(transferSource ? null : { key: 'transfer.needSource' });
    }
    return changed;
}

function ensureSourceSelected() {
    const profiles = getProfiles();
    if (!profiles.length) return '';
    if (transferSource && profiles.some(p => p.name === transferSource)) return transferSource;
    let preferred = readStoredSource();
    if (!preferred || !profiles.some(p => p.name === preferred)) {
        const active = getActiveProfile();
        if (active && profiles.some(p => p.name === active)) preferred = active;
        else if (profiles.length === 1) preferred = profiles[0].name;
        else preferred = '';
    }
    if (!preferred) return '';
    transferSource = preferred;
    fillTransferSelect('transferSourceProfile', transferSource);
    transferSourceKey = currentTransferSourceKey();
    storeSource(transferSource);
    return transferSource;
}

function renderCatalogState(kind, message, retry) {
    const root = $('transferCatalog');
    if (!root) return;
    const retryBtn = retry
        ? `<button type="button" class="btn btn-sm" data-role="catalogRetry">${icon('refresh', 'icon-sm')}<span>${esc(t('transfer.retryLoad'))}</span></button>`
        : '';
    root.innerHTML = `<div class="catalog-state catalog-state--${kind}">
        ${kind === 'loading' ? '<span class="spinner"></span>' : ''}
        <div class="catalog-state__text">${esc(message)}</div>
        ${retryBtn}
    </div>`;
    updateCatalogBulkUI();
}

function setTransferCatalogHint(state) {
    transferCatalogHint = state || null;
    refreshTransferCatalogHint();
}

function refreshTransferCatalogHint() {
    const el = $('transferCatalogHint');
    if (!el) return;
    if (!transferCatalogHint) { el.textContent = ''; return; }
    if (transferCatalogHint.text !== undefined) { el.textContent = transferCatalogHint.text; return; }
    el.textContent = t(transferCatalogHint.key, transferCatalogHint.params || undefined);
}

function transferIsAdded(id) {
    return transferItems.some(x => String(x.dashboardId) === String(id));
}

function updateCatalogBulkUI() {
    const bulk = $('transferBulkRow');
    const more = $('transferMoreRow');
    const countEl = $('transferCatalogCount');
    if (countEl) {
        countEl.hidden = !(transferCatalogTotal > 0 && transferCatalog.length > 0);
        countEl.textContent = transferCatalogTotal > 0 && transferCatalog.length > 0
            ? t('transfer.foundPage', { total: transferCatalogTotal, shown: transferCatalog.length })
            : '';
    }
    if (!bulk) return;
    if (!transferCatalog.length) {
        bulk.hidden = true;
        if (more) more.hidden = true;
        return;
    }
    const selectable = transferCatalog.filter(it => !transferIsAdded(it.id));
    const selectedCount = selectable.filter(it => transferCatalogSelected.has(String(it.id))).length;
    const selectAll = $('transferSelectAll');
    if (selectAll) {
        selectAll.checked = selectable.length > 0 && selectedCount === selectable.length;
        selectAll.indeterminate = selectedCount > 0 && selectedCount < selectable.length;
        selectAll.disabled = selectable.length === 0;
    }
    const addBtn = $('transferAddSelected');
    if (addBtn) {
        addBtn.disabled = selectedCount === 0;
        setButtonLabel(addBtn, t('transfer.addSelectedCount', { count: selectedCount }));
    }
    bulk.hidden = false;
    if (more) more.hidden = !(transferCatalog.length < transferCatalogTotal);
}

function renderTransferCatalog() {
    const root = $('transferCatalog');
    if (!root) return;
    if (!transferCatalog.length) {
        root.innerHTML = '';
        updateCatalogBulkUI();
        return;
    }
    root.innerHTML = '<div class="cat-list">' + transferCatalog.map(it => {
        const id = String(it.id);
        const added = transferIsAdded(it.id);
        const checked = transferCatalogSelected.has(id) && !added;
        const meta = [];
        if (it.uuid) meta.push(it.uuid);
        if (it.status) meta.push(it.status);
        if (it.changedOn) meta.push(it.changedOn);
        if (it.owners && it.owners.length) meta.push(it.owners.join(', '));
        return `<label class="cat-row${added ? ' added' : ''}" data-id="${esc(id)}">
            <input type="checkbox" data-role="catalogPick" data-id="${esc(id)}"${checked ? ' checked' : ''}${added ? ' disabled' : ''}>
            <span class="cat-title" title="${esc(it.title || '')}">${esc(it.title || it.uuid || id)}
                <span class="sub">${esc(meta.join(' · '))}</span></span>
            ${added ? `<span class="cat-state">${esc(t('transfer.added'))}</span>` : ''}
        </label>`;
    }).join('') + '</div>';
    updateCatalogBulkUI();
}

async function loadTransferCatalog(reset) {
    const creds = transferSourceCreds();
    if (!creds.profile) {
        transferCatalogSeq++;
        transferCatalogLoading = false;
        if (reset) {
            transferCatalog = [];
            transferCatalogTotal = 0;
            transferCatalogPage = 0;
            transferCatalogSelected.clear();
            renderCatalogState('empty', t('transfer.needSource'), false);
        }
        setTransferCatalogHint({ key: 'transfer.needSource' });
        return;
    }
    const requestKey = [creds.profile, creds.baseUrl || '', creds.username || ''].join('\u0000');
    const page = reset ? 1 : transferCatalogPage + 1;
    const seq = ++transferCatalogSeq;
    const isCurrent = () => seq === transferCatalogSeq && requestKey === currentTransferSourceKey();
    transferCatalogLoading = true;
    if (reset) {
        transferCatalog = [];
        transferCatalogTotal = 0;
        transferCatalogPage = 0;
        transferCatalogSelected.clear();
        renderCatalogState('loading', t('transfer.loading'), false);
    }
    setTransferCatalogHint({ key: 'transfer.loading' });
    try {
        const res = await api('/api/source/dashboards', {
            method: 'POST',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({
                baseUrl: creds.baseUrl,
                username: creds.username,
                password: creds.password || '',
                profile: creds.profile || null,
                search: $('transferSearch').value.trim(),
                page,
                pageSize: 50
            })
        });
        if (!isCurrent()) return;
        if (!res.ok) {
            const err = await errorText(res);
            if (reset) {
                transferCatalog = [];
                transferCatalogTotal = 0;
                renderCatalogState('error', t('log.transferCatalogError', { error: err }), true);
            }
            setTransferCatalogHint({ text: t('log.transferCatalogError', { error: err }) });
            appendLog(t('log.transferCatalogError', { error: err }));
            return;
        }
        const data = await res.json();
        if (!isCurrent()) return;
        const items = Array.isArray(data.items) ? data.items : [];
        if (reset) {
            transferCatalog = items;
            transferCatalogSelected.clear();
        } else {
            const known = new Set(transferCatalog.map(x => String(x.id)));
            items.forEach(it => { if (!known.has(String(it.id))) transferCatalog.push(it); });
        }
        transferCatalogPage = page;
        transferCatalogTotal = data.total != null ? data.total : transferCatalog.length;
        if (transferCatalogTotal > 0 && transferCatalog.length === 0) {
            const msg = t('transfer.catalogMismatch', { total: transferCatalogTotal });
            setTransferCatalogHint({ text: msg });
            renderCatalogState('error', msg, true);
            appendLog(msg);
            return;
        }
        if (transferCatalogTotal === 0) {
            setTransferCatalogHint({ key: 'transfer.notFound' });
            renderCatalogState('empty', t('transfer.notFound'), true);
            return;
        }
        setTransferCatalogHint({ key: 'transfer.selectHint' });
        renderTransferCatalog();
    } catch (e) {
        if (!isCurrent()) return;
        if (reset) {
            transferCatalog = [];
            transferCatalogTotal = 0;
            renderCatalogState('error', t('log.transferCatalogError', { error: e }), true);
        }
        setTransferCatalogHint({ text: t('log.transferCatalogError', { error: e }) });
        appendLog(t('log.transferCatalogError', { error: e }));
    } finally {
        if (isCurrent()) transferCatalogLoading = false;
    }
}

function clearTransferQueue() {
    transferItems = [];
    transferExportQueue = [];
    resetCompare(transferView);
    renderTransferQueue();
    renderTransferCatalog();
}

function enqueueDashboard(item) {
    if (!item || transferIsAdded(item.id)) return;
    const entry = {
        dashboardId: item.id,
        uuid: item.uuid || '',
        sourceTitle: item.title || item.uuid || String(item.id),
        status: 'pending',
        error: null
    };
    transferItems.push(entry);
    transferExportQueue.push(entry);
    renderTransferQueue();
    renderTransferCatalog();
    pumpTransferExports();
}

function pumpTransferExports() {
    while (transferExportActive < 3 && transferExportQueue.length) {
        const entry = transferExportQueue.shift();
        if (!transferItems.includes(entry) || entry.status !== 'pending') continue;
        transferExportActive++;
        exportTransferEntry(entry).finally(() => {
            transferExportActive--;
            pumpTransferExports();
        });
    }
}

async function exportTransferEntry(entry) {
    entry.status = 'loading';
    entry.error = null;
    renderTransferQueue();
    const creds = transferSourceCreds();
    try {
        const res = await api('/api/source/export', {
            method: 'POST',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({
                baseUrl: creds.baseUrl,
                username: creds.username,
                password: creds.password || '',
                profile: creds.profile || null,
                id: entry.dashboardId
            })
        });
        if (!res.ok) {
            throw new Error(await errorText(res));
        }
        const preview = await res.json();
        if (!transferItems.includes(entry)) return;
        const a = makeArchive(preview);
        a.dashboardId = entry.dashboardId;
        a.uuid = entry.uuid;
        a.sourceTitle = entry.sourceTitle;
        const idx = transferItems.indexOf(entry);
        transferItems[idx] = a;
        renderTransferQueue();
        renderTransferCatalog();
        scheduleCompare(transferView, 0);
    } catch (e) {
        if (!transferItems.includes(entry)) return;
        entry.status = 'error';
        entry.error = (e && e.message) ? e.message : String(e);
        renderTransferQueue();
        appendLog(t('log.transferExportError', { name: entry.sourceTitle, error: entry.error }));
    }
}

function refreshTransferArchive(a) {
    const idx = transferItems.indexOf(a);
    if (idx < 0) return;
    const entry = {
        dashboardId: a.dashboardId,
        uuid: a.uuid,
        sourceTitle: a.sourceTitle,
        status: 'pending',
        error: null
    };
    transferItems[idx] = entry;
    transferExportQueue.push(entry);
    renderTransferQueue();
    renderTransferCatalog();
    pumpTransferExports();
    scheduleCompare(transferView, 0);
}

function renderTransferQueue() {
    const root = $('transferQueue');
    if (!root) return;
    root.innerHTML = '';
    if (!transferItems.length) {
        root.innerHTML = '<div class="hint transfer-queue-empty">' + esc(t('transfer.queueEmpty')) + '</div>';
    } else {
        transferItems.forEach(entry => {
            if (entry.preview) {
                root.appendChild(buildArchiveCard(transferView, entry));
                return;
            }
            const card = document.createElement('div');
            card.className = 'card archive-card';
            card.dataset.dashboardId = String(entry.dashboardId);
            if (entry.status === 'error') {
                card.innerHTML = `<div class="arc-head">
                    <span class="arc-icon">${icon('file', 'icon-sm')}</span>
                    <div class="arc-title">
                        <span class="name">${esc(entry.sourceTitle)}</span>
                        <span class="hint hint-error">${esc(t('transfer.exportError'))}: ${esc(entry.error || '')}</span>
                    </div>
                    <div class="arc-actions">
                        <button type="button" class="btn btn-ghost btn-sm btn-icon" data-role="retryExport" title="${esc(t('transfer.retry'))}" aria-label="${esc(t('transfer.retry'))}">${icon('refresh', 'icon-sm')}</button>
                        <button type="button" class="btn btn-ghost btn-sm btn-icon btn-danger-ghost" data-role="removeTransfer" title="${esc(t('static.delete'))}" aria-label="${esc(t('static.delete'))}">${icon('x', 'icon-sm')}</button>
                    </div>
                </div>`;
            } else {
                card.innerHTML = `<div class="arc-head">
                    <span class="arc-icon">${icon('file', 'icon-sm')}</span>
                    <div class="arc-title">
                        <span class="name">${esc(entry.sourceTitle)}</span>
                        <span class="hint"><span class="spinner"></span>${esc(t('transfer.exporting'))}</span>
                    </div>
                    <div class="arc-actions">
                        <button type="button" class="btn btn-ghost btn-sm btn-icon btn-danger-ghost" data-role="removeTransfer" title="${esc(t('static.delete'))}" aria-label="${esc(t('static.delete'))}">${icon('x', 'icon-sm')}</button>
                    </div>
                </div>`;
            }
            root.appendChild(card);
        });
    }
    const pending = transferItems.some(x => !x.preview && (x.status === 'pending' || x.status === 'loading'));
    const ready = transferItems.some(x => x.preview);
    const btn = $('transferBtn');
    if (btn) btn.disabled = pending || !ready;
    updateCollapseControls();
}

function updateCollapseControls() {
    const previewItems = transferItems.filter(x => x.preview);
    const ready = previewItems.length > 0;
    const collapseAllBtn = $('transferCollapseAllBtn');
    const expandAllBtn = $('transferExpandAllBtn');
    if (collapseAllBtn) {
        collapseAllBtn.hidden = !ready;
        collapseAllBtn.disabled = !previewItems.some(x => !x.collapsed);
    }
    if (expandAllBtn) {
        expandAllBtn.hidden = !ready;
        expandAllBtn.disabled = !previewItems.some(x => x.collapsed);
    }
}

function findTransferEntryByCard(cardEl) {
    const id = cardEl && cardEl.dataset.dashboardId;
    return transferItems.find(x => !x.preview && String(x.dashboardId) === String(id));
}

export function initTransfer() {
    document.addEventListener('importer:profiles-changed', () => {
        const sourceChanged = populateTransferProfileSelects();
        if (!transferTabActive) return;
        const selected = ensureSourceSelected();
        if (!selected) {
            setTransferCatalogHint({ key: 'transfer.needSource' });
            renderCatalogState('empty', t('transfer.needSource'), false);
        } else if (sourceChanged || (!transferCatalog.length && !transferCatalogLoading)) {
            loadTransferCatalog(true);
        }
    });
    populateTransferProfileSelects();

    $('transferQueue').addEventListener('click', e => {
        const retry = e.target.closest('button[data-role="retryExport"]');
        if (retry) {
            const cardEl = retry.closest('[data-dashboard-id]');
            const entry = findTransferEntryByCard(cardEl);
            if (entry) {
                entry.status = 'pending';
                entry.error = null;
                transferExportQueue.push(entry);
                renderTransferQueue();
                pumpTransferExports();
            }
            return;
        }
        const remove = e.target.closest('button[data-role="removeTransfer"]');
        if (remove) {
            const cardEl = remove.closest('[data-dashboard-id]');
            const entry = findTransferEntryByCard(cardEl);
            if (entry) {
                transferItems = transferItems.filter(x => x !== entry);
                transferExportQueue = transferExportQueue.filter(x => x !== entry);
                renderTransferQueue();
                renderTransferCatalog();
                refreshCompareAfterArchivesChange(transferView);
            }
            return;
        }
        handleArchiveClick(transferView, e);
        if (e.target.closest('button[data-role="toggleCollapse"]')) {
            updateCollapseControls();
        }
    });
    $('transferQueue').addEventListener('change', e => handleArchiveChange(transferView, e));

    $('transferSourceProfile').addEventListener('change', async e => {
        const next = e.target.value;
        if (next !== transferSource && transferItems.length) {
            const ok = await confirmDialog({
                title: t('transfer.sourceChangeTitle'),
                message: t('transfer.sourceChangeConfirm'),
                confirmLabel: t('common.confirm')
            });
            if (!ok) {
                e.target.value = transferSource;
                return;
            }
        }
        transferSource = next;
        transferSourceKey = currentTransferSourceKey();
        storeSource(transferSource);
        clearTransferCatalogState();
        clearTransferQueue();
        if (transferSource) {
            loadTransferCatalog(true);
        } else {
            setTransferCatalogHint({ key: 'transfer.needSource' });
            renderCatalogState('empty', t('transfer.needSource'), false);
        }
    });

    $('transferTargetProfile').addEventListener('change', e => {
        transferTarget = e.target.value;
        transferView.targetDbs = [];
        transferView.targetDbsAttemptedKey = '';
        transferView.targetDbsLoadedKey = '';
        transferView.targetDbsSeq++;
        transferItems.forEach(a => { if (a.preview) a.compareStatus = {}; });
        renderTransferQueue();
        scheduleCompare(transferView, 0);
    });

    $('transferSearch').addEventListener('input', () => {
        if (transferCatalogTimer) clearTimeout(transferCatalogTimer);
        transferCatalogTimer = setTimeout(() => {
            transferCatalogTimer = null;
            loadTransferCatalog(true);
        }, 450);
    });
    $('transferSearch').addEventListener('keydown', e => {
        if (e.key === 'Enter') {
            e.preventDefault();
            if (transferCatalogTimer) { clearTimeout(transferCatalogTimer); transferCatalogTimer = null; }
            loadTransferCatalog(true);
        }
    });
    $('transferLoadBtn').onclick = () => loadTransferCatalog(true);
    $('transferMoreBtn').onclick = () => loadTransferCatalog(false);
    const collapseAllBtn = $('transferCollapseAllBtn');
    const expandAllBtn = $('transferExpandAllBtn');
    if (collapseAllBtn) {
        collapseAllBtn.onclick = () => {
            transferView.items().forEach(a => { a.collapsed = true; });
            renderTransferQueue();
        };
    }
    if (expandAllBtn) {
        expandAllBtn.onclick = () => {
            transferView.items().forEach(a => { a.collapsed = false; });
            renderTransferQueue();
        };
    }

    $('transferCatalog').addEventListener('click', e => {
        if (e.target.closest('button[data-role="catalogRetry"]')) {
            loadTransferCatalog(true);
        }
    });
    $('transferCatalog').addEventListener('change', e => {
        const cb = e.target.closest('input[data-role="catalogPick"]');
        if (!cb) return;
        if (cb.checked) transferCatalogSelected.add(cb.dataset.id);
        else transferCatalogSelected.delete(cb.dataset.id);
        updateCatalogBulkUI();
    });
    $('transferSelectAll').addEventListener('change', e => {
        const checked = e.target.checked;
        transferCatalog.forEach(it => {
            if (transferIsAdded(it.id)) return;
            const id = String(it.id);
            if (checked) transferCatalogSelected.add(id);
            else transferCatalogSelected.delete(id);
        });
        renderTransferCatalog();
    });
    $('transferAddSelected').addEventListener('click', () => {
        const toAdd = transferCatalog.filter(it =>
            !transferIsAdded(it.id) && transferCatalogSelected.has(String(it.id)));
        toAdd.forEach(it => transferCatalogSelected.delete(String(it.id)));
        toAdd.forEach(enqueueDashboard);
        updateCatalogBulkUI();
    });

    $('transferBtn').onclick = async () => {
        if (!transferTarget) {
            const msg = t('transfer.needTarget');
            appendLog(msg);
            toast(msg, 'error');
            return;
        }
        if (transferItems.some(x => !x.preview && (x.status === 'pending' || x.status === 'loading'))) {
            const msg = t('log.transferWaitExport');
            appendLog(msg);
            toast(msg, 'error');
            return;
        }
        await startImport(transferView, {
            noItemsKey: 'transfer.noReady',
            confirm: params => confirmDialog({
                title: t('transfer.confirmTitle'),
                message: t('transfer.confirm', params),
                confirmLabel: t('transfer.btn')
            })
        });
    };
}

export function activateTransferTab() {
    transferTabActive = true;
    populateTransferProfileSelects();
    renderTransferQueue();
    const selected = ensureSourceSelected();
    if (!selected) {
        setTransferCatalogHint({ key: 'transfer.needSource' });
        renderCatalogState('empty', t('transfer.needSource'), false);
    } else if (!transferCatalog.length && !transferCatalogLoading) {
        loadTransferCatalog(true);
    } else {
        renderTransferCatalog();
    }
    if (transferItems.some(x => x.preview)) scheduleCompare(transferView, 0);
}

export function refreshTransferI18n() {
    renderTransferQueue();
    refreshTransferCatalogHint();
    populateTransferProfileSelects();
    if (!transferCatalog.length) {
        if (transferCatalogHint && transferCatalogHint.key === 'transfer.needSource') {
            renderCatalogState('empty', t('transfer.needSource'), false);
        } else if (transferCatalogHint && transferCatalogHint.key === 'transfer.notFound') {
            renderCatalogState('empty', t('transfer.notFound'), true);
        } else if (transferCatalogLoading) {
            renderCatalogState('loading', t('transfer.loading'), false);
        } else if (transferCatalogHint && transferCatalogHint.text !== undefined) {
            renderCatalogState('error', transferCatalogHint.text, true);
        } else {
            renderTransferCatalog();
        }
    } else {
        renderTransferCatalog();
    }
    refreshViewCompareInfo(transferView);
    refreshViewStatus(transferView);
}
