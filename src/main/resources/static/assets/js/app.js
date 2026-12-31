/* Application bootstrap: header controls, tab navigation and cross-module wiring. */

import { $, t, icon, authHeaders } from './core.js';
import { registerMessages } from './messages.js';
import { initUi } from './ui.js';
import { initLog, updateLogControls } from './log.js';
import { initChangelog, refreshChangelogI18n } from './changelog.js';
import { initProfile, refreshProfileI18n } from './profile.js';
import { initImport, importView, refreshImportI18n } from './import.js';
import { initTransfer, refreshTransferI18n, activateTransferTab } from './transfer.js';
import {
    initHistory, loadHistory, refreshHistoryI18n, closeHistMenu
} from './history.js';
import {
    setJobsFinishedHandler, setViewStatusFn, scheduleCompare
} from './archives.js';

registerMessages(window.SII18n);

const TABS = {
    import: { panel: 'importTab', button: 'tabImportBtn' },
    transfer: { panel: 'transferTab', button: 'tabTransferBtn' },
    history: { panel: 'historyTab', button: 'tabHistoryBtn' }
};
let activeTab = 'import';

function updateLangButton() {
    const btn = $('langBtn');
    if (!btn) return;
    const lang = window.SII18n.getLang();
    btn.textContent = lang.toUpperCase();
    const label = t(lang === 'ru' ? 'header.langSwitchToEn' : 'header.langSwitchToRu');
    btn.title = label;
    btn.setAttribute('aria-label', label);
}

function updateThemeButton() {
    const btn = $('themeBtn');
    if (!btn) return;
    const mode = window.SITheme.getMode();
    const resolved = window.SITheme.getResolved();
    const iconName = mode === 'light' ? 'sun' : (mode === 'dark' ? 'moon' : 'monitor');
    btn.innerHTML = icon(iconName);
    let key;
    let params = null;
    if (mode === 'light') {
        key = 'theme.titleLight';
    } else if (mode === 'dark') {
        key = 'theme.titleDark';
    } else {
        key = 'theme.titleSystem';
        params = { resolved: t(resolved === 'dark' ? 'theme.modeDark' : 'theme.modeLight') };
    }
    const label = t(key, params);
    btn.title = label;
    btn.setAttribute('aria-label', label);
}

function updateHeaderControls() {
    updateLangButton();
    updateThemeButton();
}

function onI18nChange() {
    closeHistMenu();
    window.SII18n.applyI18n(document);
    updateHeaderControls();
    refreshProfileI18n();
    refreshImportI18n();
    refreshTransferI18n();
    refreshHistoryI18n();
    updateLogControls();
    refreshChangelogI18n();
}

function showTab(tab) {
    activeTab = TABS[tab] ? tab : 'import';
    Object.keys(TABS).forEach(key => {
        const meta = TABS[key];
        const active = key === activeTab;
        const panel = $(meta.panel);
        const button = $(meta.button);
        if (panel) panel.hidden = !active;
        if (button) {
            button.classList.toggle('active', active);
            button.setAttribute('aria-selected', active ? 'true' : 'false');
            button.tabIndex = active ? 0 : -1;
        }
    });
    if (activeTab === 'transfer') {
        activateTransferTab();
    } else if (activeTab === 'history') {
        loadHistory();
    }
}

function bindTabs() {
    const buttons = Object.keys(TABS).map(key => $(TABS[key].button)).filter(Boolean);
    buttons.forEach(btn => {
        btn.addEventListener('click', () => showTab(btn.dataset.tab));
        btn.addEventListener('keydown', e => {
            if (!['ArrowLeft', 'ArrowRight', 'Home', 'End'].includes(e.key)) return;
            e.preventDefault();
            const current = buttons.indexOf(btn);
            let next = current;
            if (e.key === 'ArrowRight') next = (current + 1) % buttons.length;
            else if (e.key === 'ArrowLeft') next = (current - 1 + buttons.length) % buttons.length;
            else if (e.key === 'Home') next = 0;
            else if (e.key === 'End') next = buttons.length - 1;
            const target = buttons[next];
            target.focus();
            showTab(target.dataset.tab);
        });
    });
    buttons.forEach(btn => {
        const isActive = btn.dataset.tab === activeTab;
        btn.tabIndex = isActive ? 0 : -1;
        btn.setAttribute('aria-selected', isActive ? 'true' : 'false');
    });
}

function bindHeader() {
    $('langBtn').onclick = () => { window.SII18n.toggleLang(); };
    $('themeBtn').onclick = () => { window.SITheme.cycleMode(); };
    document.addEventListener('themechange', updateThemeButton);
    document.addEventListener('i18nchange', onI18nChange);
    $('logoutBtn').onclick = async () => {
        await fetch('/logout', { method: 'POST', headers: authHeaders() });
        location.href = '/login.html';
    };
}

function boot() {
    initUi();
    initLog({ setStatusFn: fn => setViewStatusFn(importView, fn) });
    initImport();
    initTransfer();
    initHistory({ showTab });
    initChangelog();
    bindHeader();
    bindTabs();
    setJobsFinishedHandler(() => { loadHistory(); });

    window.SII18n.applyI18n(document);
    updateHeaderControls();
    showTab('import');
    initProfile({
        onChange: () => scheduleCompare(importView)
    });
}

boot();
