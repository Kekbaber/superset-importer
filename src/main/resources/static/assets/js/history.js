/* History tab: job list, row actions, log/reuse/retry. */

import {
    $, t, esc, icon, api, errorText, epLabel, jobStatusLabel, saveBlob
} from './core.js';
import { appendLog, resetLiveLog, showLiveLog, showJobLog } from './log.js';
import { toast } from './ui.js';
import { pollJobs, scheduleCompare } from './archives.js';
import { importView, addArchiveFromPreview } from './import.js';

let historyJobs = [];
let histMenuJob = null;
let histMenuBtn = null;
let showTabCallback = null;

export async function loadHistory() {
    try {
        const res = await api('/api/jobs?limit=50');
        const jobs = await res.json();
        historyJobs = Array.isArray(jobs) ? jobs : [];
        renderHistory();
    } catch (e) {
        /* keep last known list */
    }
}

export function renderHistory() {
    const tbody = document.querySelector('#histTable tbody');
    if (!tbody) return;
    tbody.innerHTML = '';
    if (!historyJobs.length) {
        const tr = document.createElement('tr');
        tr.className = 'history-empty';
        const td = document.createElement('td');
        td.colSpan = 7;
        td.textContent = t('history.empty');
        tr.appendChild(td);
        tbody.appendChild(tr);
        return;
    }
    historyJobs.forEach(j => {
        const tr = document.createElement('tr');
        const target = j.targetName || '—';
        const targetShort = target.length > 48 ? target.slice(0, 45) + '...' : target;
        tr.innerHTML =
            '<td data-label="' + esc(t('history.headers.time')) + '">' + esc(j.createdAt || '') + '</td>' +
            '<td data-label="' + esc(t('history.headers.status')) + '"><span class="badge b-' + esc(j.status) + '">' + esc(jobStatusLabel(j.status)) + '</span></td>' +
            '<td data-label="' + esc(t('history.headers.target')) + '" class="cell-wrap" title="' + esc(target) + '">' + esc(targetShort) + '</td>' +
            '<td data-label="' + esc(t('history.headers.archive')) + '" class="cell-wrap" title="' + esc(j.fileName || '') + '">' + esc(j.fileName || '—') + '</td>' +
            '<td data-label="' + esc(t('history.headers.type')) + '">' + esc(epLabel(j.endpoint || 'assets')) + '</td>' +
            '<td data-label="' + esc(t('history.headers.baseUrl')) + '" class="cell-wrap">' + esc(j.baseUrl || '') + '</td>';
        const td = document.createElement('td');
        td.className = 'hist-actions';
        const actionsBtn = document.createElement('button');
        actionsBtn.type = 'button';
        actionsBtn.className = 'btn btn-ghost btn-sm btn-icon menu-toggle';
        actionsBtn.innerHTML = icon('more', 'icon-sm');
        actionsBtn.title = t('history.actions');
        actionsBtn.setAttribute('aria-label', t('history.actions'));
        actionsBtn.setAttribute('aria-haspopup', 'menu');
        actionsBtn.setAttribute('aria-expanded', 'false');
        actionsBtn.onclick = e => { e.stopPropagation(); openHistMenu(j, actionsBtn); };
        td.appendChild(actionsBtn);
        tr.appendChild(td);
        tbody.appendChild(tr);
    });
}

export function closeHistMenu() {
    const menu = $('histMenu');
    if (!menu) return;
    menu.hidden = true;
    if (histMenuBtn) histMenuBtn.setAttribute('aria-expanded', 'false');
    histMenuJob = null;
    histMenuBtn = null;
}

function setMenuItem(action, disabled, title) {
    const btn = $('histMenu').querySelector('button[data-action="' + action + '"]');
    if (!btn) return;
    btn.disabled = !!disabled;
    btn.title = title || '';
}

function openHistMenu(job, btn) {
    const menu = $('histMenu');
    if (histMenuBtn === btn && !menu.hidden) {
        closeHistMenu();
        return;
    }
    closeHistMenu();
    histMenuJob = job;
    histMenuBtn = btn;
    btn.setAttribute('aria-expanded', 'true');
    const active = job.status === 'QUEUED' || job.status === 'RUNNING';
    const hasArchive = !!job.archiveAvailable;
    const hasSource = !!job.sourceAvailable;
    setMenuItem('retry', active || !hasArchive,
        active ? t('history.menu.retryActive') : (!hasArchive ? t('history.menu.archiveRemoved') : ''));
    setMenuItem('download', !hasArchive, hasArchive ? '' : t('history.menu.archiveRemoved'));
    setMenuItem('downloadSource', !hasSource, hasSource ? '' : t('history.menu.sourceMissing'));
    setMenuItem('reuse', !hasSource, hasSource ? '' : t('history.menu.sourceMissing'));
    menu.hidden = false;
    const rect = btn.getBoundingClientRect();
    const mw = menu.offsetWidth;
    const mh = menu.offsetHeight;
    const left = Math.max(8, Math.min(rect.right - mw, window.innerWidth - mw - 8));
    let top = rect.bottom + 4;
    if (top + mh > window.innerHeight - 8) {
        top = Math.max(8, rect.top - mh - 4);
    }
    menu.style.left = left + 'px';
    menu.style.top = top + 'px';
}

async function downloadJobFile(id, kind) {
    try {
        const res = await api('/api/jobs/' + id + '/' + kind);
        if (!res.ok) {
            const err = t('log.downloadError', { error: await errorText(res) });
            appendLog(err);
            toast(err, 'error');
            return;
        }
        const blob = await res.blob();
        let name = 'job-' + id + '.zip';
        const cd = res.headers.get('content-disposition') || '';
        const m = /filename="?([^";]+)"?/i.exec(cd);
        if (m) {
            try { name = decodeURIComponent(m[1]); } catch (err) { name = m[1]; }
        }
        saveBlob(blob, name);
    } catch (e) {
        appendLog(t('log.requestError', { error: e }));
    }
}

async function reuseJob(id) {
    try {
        const res = await api('/api/jobs/' + id + '/reuse', { method: 'POST' });
        if (!res.ok) {
            const err = t('log.reuseError', { error: await errorText(res) });
            appendLog(err);
            toast(err, 'error');
            return;
        }
        const p = await res.json();
        addArchiveFromPreview(p);
        appendLog(t('log.archiveReused', { name: p.fileName || '' }));
        if (showTabCallback) showTabCallback('import');
        const cards = $('archives').querySelectorAll('.archive-card');
        if (cards.length) cards[cards.length - 1].scrollIntoView({ behavior: 'smooth', block: 'center' });
        scheduleCompare(importView);
    } catch (e) {
        appendLog(t('log.requestError', { error: e }));
    }
}

function retryJob(id) {
    (async () => {
        const res = await api('/api/jobs/' + id + '/retry', { method: 'POST' });
        if (!res.ok) {
            const err = t('log.retryError', { error: await errorText(res) });
            appendLog(err);
            toast(err, 'error');
            return;
        }
        const data = await res.json();
        resetLiveLog();
        showLiveLog();
        appendLog(t('log.jobRetried', { id: data.jobId }));
        pollJobs([data.jobId], importView);
    })();
}

export function initHistory({ showTab } = {}) {
    showTabCallback = typeof showTab === 'function' ? showTab : null;

    $('histMenu').addEventListener('click', e => {
        const item = e.target.closest('button[data-action]');
        if (!item || item.disabled || !histMenuJob) return;
        const job = histMenuJob;
        const action = item.dataset.action;
        closeHistMenu();
        if (action === 'log') showJobLog(job.id);
        else if (action === 'retry') retryJob(job.id);
        else if (action === 'download') downloadJobFile(job.id, 'archive');
        else if (action === 'downloadSource') downloadJobFile(job.id, 'source');
        else if (action === 'reuse') reuseJob(job.id);
    });
    document.addEventListener('click', e => {
        if (!$('histMenu').hidden
            && !e.target.closest('#histMenu')
            && !e.target.closest('.menu-toggle')) {
            closeHistMenu();
        }
    });
    document.addEventListener('keydown', e => {
        if (e.key === 'Escape' && !$('histMenu').hidden) closeHistMenu();
    });
    window.addEventListener('resize', closeHistMenu);
    window.addEventListener('scroll', closeHistMenu);

    const refreshBtn = $('historyRefreshBtn');
    if (refreshBtn) refreshBtn.onclick = () => loadHistory();

    loadHistory();
}

export function refreshHistoryI18n() {
    closeHistMenu();
    renderHistory();
}
