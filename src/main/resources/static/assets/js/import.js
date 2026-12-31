/* Import tab: file upload/dropzone, archive list, compare and import launch. */

import { $, t, api, errorText } from './core.js';
import { appendLog } from './log.js';
import { toast, confirmDialog } from './ui.js';
import { getActiveProfile } from './profile.js';
import {
    makeArchive, buildArchiveCard, renderArchives, handleArchiveClick, handleArchiveChange,
    resetCompare, refreshViewCompareInfo, refreshViewStatus, scheduleCompare, startImport
} from './archives.js';

let archives = [];
let uploading = false;
let analyzeHintKey = null;

function importCreds() {
    return {
        baseUrl: $('baseUrl').value,
        username: $('username').value,
        password: $('password').value,
        profile: getActiveProfile() || null
    };
}

export const importView = {
    id: 'import',
    rootId: 'archives',
    items: () => archives,
    removeArchive: a => { archives = archives.filter(x => x !== a); },
    render: () => renderArchives(importView),
    creds: importCreds,
    targetDbs: [],
    targetDbsAttemptedKey: '',
    targetDbsLoadedKey: '',
    targetDbsSeq: 0,
    compare: { timer: null, seq: 0, abort: null, info: null },
    statusState: null,
    statusEl: () => $('statusLine'),
    compareInfoEl: () => $('compareInfo'),
    buttonId: 'importBtn',
    allowRefreshSource: false
};

export function addArchiveFromPreview(preview) {
    const a = makeArchive(preview);
    archives.push(a);
    const root = $('archives');
    if (root) root.appendChild(buildArchiveCard(importView, a));
    return a;
}

function setAnalyzeHint(key) {
    analyzeHintKey = key || null;
    const el = $('analyzeHint');
    if (el) el.textContent = analyzeHintKey ? t(analyzeHintKey) : '';
}

async function analyzeFiles(files) {
    const picked = Array.from(files || []);
    if (!picked.length) return;
    if (uploading) {
        setAnalyzeHint('archive.waitAnalyzing');
        return;
    }
    const zipFiles = picked.filter(f => f.name.toLowerCase().endsWith('.zip'));
    const skipped = picked.filter(f => !f.name.toLowerCase().endsWith('.zip'));
    if (skipped.length) {
        appendLog(t('log.skippedNonZip', { files: skipped.map(f => f.name).join(', ') }));
    }
    if (!zipFiles.length) {
        setAnalyzeHint('archive.needZip');
        return;
    }
    uploading = true;
    setAnalyzeHint('archive.analyzing');
    try {
        const fd = new FormData();
        zipFiles.forEach(f => fd.append('files', f));
        const res = await api('/api/archives/preview', { method: 'POST', body: fd });
        if (!res.ok) {
            const err = t('log.analyzeError', { error: await errorText(res) });
            appendLog(err);
            toast(err, 'error');
            setAnalyzeHint(null);
            return;
        }
        const previews = await res.json();
        previews.forEach(p => addArchiveFromPreview(p));
        setAnalyzeHint(null);
        appendLog(t('log.analyzedCount', { count: previews.length }));
        scheduleCompare(importView);
    } catch (e) {
        appendLog(t('log.requestError', { error: e }));
        setAnalyzeHint(null);
    } finally {
        uploading = false;
    }
}

function dragHasFiles(e) {
    return !!(e.dataTransfer && Array.from(e.dataTransfer.types || []).includes('Files'));
}

export function initImport() {
    $('archives').addEventListener('click', e => handleArchiveClick(importView, e));
    $('archives').addEventListener('change', e => handleArchiveChange(importView, e));

    $('fileInput').onchange = () => {
        const picked = [...$('fileInput').files];
        $('fileInput').value = '';
        analyzeFiles(picked);
    };

    const dropCard = $('archiveDropCard');
    const dropZone = $('dropZone');
    let dragDepth = 0;
    dropZone.onclick = () => { if (!uploading) $('fileInput').click(); };
    dropZone.onkeydown = e => {
        if (e.key === 'Enter' || e.key === ' ') {
            e.preventDefault();
            dropZone.click();
        }
    };
    ['dragenter', 'dragover'].forEach(evt => dropCard.addEventListener(evt, e => {
        if (!dragHasFiles(e)) return;
        e.preventDefault();
        e.dataTransfer.dropEffect = 'copy';
        if (evt === 'dragenter') dragDepth++;
        dropCard.classList.add('drag-over');
    }));
    dropCard.addEventListener('dragleave', () => {
        dragDepth = Math.max(0, dragDepth - 1);
        if (!dragDepth) dropCard.classList.remove('drag-over');
    });
    dropCard.addEventListener('drop', e => {
        if (!dragHasFiles(e)) return;
        e.preventDefault();
        dragDepth = 0;
        dropCard.classList.remove('drag-over');
        analyzeFiles(e.dataTransfer.files);
    });
    window.addEventListener('dragover', e => { if (dragHasFiles(e)) e.preventDefault(); });
    window.addEventListener('drop', e => { if (dragHasFiles(e)) e.preventDefault(); });

    $('clearBtn').onclick = () => {
        archives = [];
        renderArchives(importView);
        resetCompare(importView);
    };

    ['baseUrl', 'username', 'password'].forEach(id => {
        $(id).addEventListener('change', () => scheduleCompare(importView));
    });

    $('importBtn').onclick = () => startImport(importView, {
        noItemsKey: 'log.noArchives',
        confirm: params => confirmDialog({
            title: t('import.confirmTitle'),
            message: t('import.confirm', params),
            confirmLabel: t('static.importBtn')
        })
    });
}

export function refreshImportI18n() {
    if (analyzeHintKey) setAnalyzeHint(analyzeHintKey);
    renderArchives(importView);
    refreshViewCompareInfo(importView);
    refreshViewStatus(importView);
}
