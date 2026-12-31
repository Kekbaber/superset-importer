/* Log panel: live output, job logs, copy/download/expand controls. */

import { $, t, jobStatusLabel, setButtonLabel, api, saveBlob } from './core.js';
import { toast } from './ui.js';

let logLines = [];
let liveLogLines = [];
let logView = 'live';
let logTitleKey = 'log.titleCurrent';
let logTitleParams = null;
let logFileName = 'superset-importer.log';
let logLoading = false;
let logCopyState = null;
let logCopyTimer = null;
let statusSetter = null;

export function initLog({ setStatusFn } = {}) {
    statusSetter = typeof setStatusFn === 'function' ? setStatusFn : null;

    $('log').addEventListener('scroll', updateLogControls);
    $('logFollow').addEventListener('change', () => {
        if ($('logFollow').checked) $('log').scrollTop = $('log').scrollHeight;
        updateLogControls();
    });
    $('logBottomBtn').onclick = () => {
        $('log').scrollTop = $('log').scrollHeight;
        updateLogControls();
    };
    $('logLiveBtn').onclick = () => showLiveLog();
    $('logCopyBtn').onclick = copyLog;
    $('logDownloadBtn').onclick = () => {
        const text = logLines.join('\n');
        if (!text) return;
        saveBlob(new Blob([text + '\n'], { type: 'text/plain;charset=utf-8' }), logFileName);
    };
    $('logExpandBtn').onclick = () => {
        const expanded = $('logCard').classList.toggle('log-expanded');
        document.body.classList.toggle('log-expanded-open', expanded);
        updateLogControls();
    };
    document.addEventListener('keydown', e => {
        if (e.key === 'Escape' && $('logCard').classList.contains('log-expanded')) {
            $('logExpandBtn').click();
        }
    });
    updateLogControls();
}

function logAtBottom() {
    const el = $('log');
    return el.scrollHeight - el.scrollTop - el.clientHeight <= 24;
}

export function updateLogControls() {
    const el = $('log');
    if (logTitleKey === 'log.jobTitle' && logTitleParams) {
        $('logTitle').textContent = t(logTitleKey, {
            id: logTitleParams.id,
            status: jobStatusLabel(logTitleParams.status)
        });
    } else {
        $('logTitle').textContent = t(logTitleKey, logTitleParams || undefined);
    }
    $('logLiveBtn').hidden = logView === 'live' || liveLogLines.length === 0;
    $('logBottomBtn').disabled = logAtBottom();
    const empty = logLoading || logLines.length === 0;
    $('logCopyBtn').disabled = empty;
    $('logDownloadBtn').disabled = empty;
    setButtonLabel('logCopyBtn', logCopyState === 'ok'
        ? t('log.copied')
        : (logCopyState === 'fail' ? t('log.copyFailed') : t('log.copy')));
    setButtonLabel('logExpandBtn', $('logCard').classList.contains('log-expanded')
        ? t('log.collapse')
        : t('log.expand'));
}

function setLogDisplayLines(lines, { scrollBottom = false } = {}) {
    const el = $('log');
    logLines = lines.slice();
    logLoading = false;
    el.textContent = logLines.length ? logLines.join('\n') + '\n' : '';
    if (scrollBottom && $('logFollow').checked) el.scrollTop = el.scrollHeight;
    updateLogControls();
}

function appendLinesToView(lines) {
    if (!lines.length) return;
    const el = $('log');
    const shouldFollow = $('logFollow').checked && logAtBottom();
    el.appendChild(document.createTextNode(lines.join('\n') + '\n'));
    logLines.push(...lines);
    if (shouldFollow) el.scrollTop = el.scrollHeight;
    updateLogControls();
}

export function appendLiveLog(lines) {
    if (!lines.length) return;
    liveLogLines.push(...lines);
    if (logView === 'live') {
        appendLinesToView(lines);
    } else {
        updateLogControls();
    }
}

export function appendLog(line) {
    appendLiveLog([line]);
}

export function resetLiveLog() {
    liveLogLines = [];
    if (logView === 'live') setLogDisplayLines([]);
    updateLogControls();
}

export function showLiveLog({ scrollBottom = true } = {}) {
    logView = 'live';
    logTitleKey = 'log.titleCurrent';
    logTitleParams = null;
    logFileName = 'superset-importer.log';
    setLogDisplayLines(liveLogLines, { scrollBottom });
}

async function copyLog() {
    const text = logLines.join('\n');
    if (!text) return;
    let ok = false;
    try {
        if (navigator.clipboard && window.isSecureContext) {
            await navigator.clipboard.writeText(text);
            ok = true;
        }
    } catch (e) { /* fall through to legacy copy */ }
    if (!ok) {
        const ta = document.createElement('textarea');
        ta.value = text;
        ta.style.position = 'fixed';
        ta.style.top = '-1000px';
        document.body.appendChild(ta);
        ta.select();
        try { ok = document.execCommand('copy'); } catch (e) { ok = false; }
        ta.remove();
    }
    logCopyState = ok ? 'ok' : 'fail';
    if (ok) toast(t('toast.copied'), 'success');
    if (logCopyTimer) clearTimeout(logCopyTimer);
    logCopyTimer = setTimeout(() => {
        logCopyTimer = null;
        logCopyState = null;
        updateLogControls();
    }, 1200);
    updateLogControls();
}

export async function showJobLog(id) {
    const viewKey = 'job:' + id;
    logView = viewKey;
    logTitleKey = 'log.jobLoading';
    logTitleParams = { id };
    logFileName = 'job-' + id + '.log';
    logLoading = true;
    updateLogControls();
    try {
        const res = await api('/api/jobs/' + id + '?since=0');
        const j = await res.json();
        if (logView !== viewKey) return;
        logTitleKey = 'log.jobTitle';
        logTitleParams = { id, status: j.status };
        logLoading = false;
        setLogDisplayLines(j.log || [], { scrollBottom: true });
        if (statusSetter) {
            statusSetter(() => t('history.jobStatus', {
                id,
                status: jobStatusLabel(j.status)
            }));
        }
    } catch (e) {
        if (logView !== viewKey) return;
        setLogDisplayLines([t('log.jobLogLoadError', { error: e })], { scrollBottom: true });
    }
}
