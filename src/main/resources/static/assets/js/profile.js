/* Connection profiles: selection, editing, persistence and dirty state. */

import { $, t, api, errorText, setButtonLabel } from './core.js';
import { appendLog } from './log.js';
import { toast, confirmDialog } from './ui.js';

let profilesCache = [];
let activeProfile = '';
let loadedProfile = '';
let profileExpanded = true;
let profileTogglePref = null;
let passwordPlaceholderKey = 'profile.passwordPlaceholder';
let onChangeCallback = null;

try {
    profileTogglePref = localStorage.getItem('supersetImporter.profileExpanded');
} catch (e) { /* ignore */ }

export function getProfiles() {
    return profilesCache;
}

export function getActiveProfile() {
    return activeProfile;
}

export function initProfile({ onChange } = {}) {
    onChangeCallback = typeof onChange === 'function' ? onChange : null;

    $('profileSelect').addEventListener('change', () => { loadSelectedProfile(); });
    $('profileToggleBtn').onclick = () => setProfileExpanded(!profileExpanded, true);
    $('resetProfileBtn').onclick = () => {
        resetProfileForm();
        appendLog(t('log.profileReset'));
        $('name').focus();
    };

    $('saveBtn').onclick = saveProfile;
    $('deleteBtn').onclick = deleteProfile;

    $('name').addEventListener('input', updateProfileSummary);
    ['baseUrl', 'username'].forEach(id => {
        $(id).addEventListener('input', () => {
            if (!loadedProfile) { updateProfileSummary(); return; }
            const p = profilesCache.find(x => x.name === loadedProfile);
            const dirty = !p || p.baseUrl !== $('baseUrl').value || p.username !== $('username').value;
            activeProfile = dirty ? '' : loadedProfile;
            updateProfileHint();
            if (!dirty && onChangeCallback) onChangeCallback();
        });
    });

    setProfileExpanded(true, false);
    updateProfileHint();
    loadProfiles().catch(() => { /* handled on demand */ });
}

function notifyChange() {
    if (onChangeCallback) onChangeCallback();
}

function updateProfileSummary() {
    const summary = $('profileSummary');
    if (!summary) return;
    const name = $('name').value.trim();
    const baseUrl = $('baseUrl').value.trim();
    const username = $('username').value.trim();
    const dirty = !!loadedProfile && activeProfile !== loadedProfile;
    const parts = [];
    if (loadedProfile) parts.push(t('profile.summaryExisting', { name: loadedProfile }));
    else if (name) parts.push(t('profile.summaryNew', { name }));
    if (baseUrl) parts.push(baseUrl);
    if (username) parts.push(username);
    let text = parts.length ? parts.join(' · ') : t('profile.summaryNone');
    if (dirty) text += t('profile.summaryDirtySuffix');
    summary.textContent = text;
    summary.classList.toggle('dirty', dirty);
}

function setProfileExpanded(expanded, persist) {
    profileExpanded = !!expanded;
    $('profileDetails').hidden = !profileExpanded;
    $('profileSummary').hidden = profileExpanded;
    const btn = $('profileToggleBtn');
    setButtonLabel(btn, profileExpanded ? t('profile.collapse') : t('profile.edit'));
    btn.setAttribute('aria-expanded', profileExpanded ? 'true' : 'false');
    const use = btn.querySelector('use');
    if (use) use.setAttribute('href', '/assets/icons.svg#i-' + (profileExpanded ? 'chevron-up' : 'chevron-down'));
    if (persist) {
        profileTogglePref = profileExpanded ? '1' : '0';
        try { localStorage.setItem('supersetImporter.profileExpanded', profileTogglePref); } catch (e) { /* ignore */ }
    }
    updateProfileSummary();
}

function updateDeleteButton() {
    const btn = $('deleteBtn');
    if (!btn) return;
    const name = $('profileSelect').value;
    const hasSaved = !!name && profilesCache.some(p => p.name === name);
    btn.disabled = !hasSaved;
    const label = hasSaved ? t('profile.deleteNamed', { name }) : t('profile.deleteBtn');
    setButtonLabel(btn, label);
    const title = hasSaved ? t('profile.deleteNamed', { name }) : t('profile.deleteDisabled');
    btn.title = title;
    btn.setAttribute('aria-label', title);
}

function updateProfileHint() {
    updateProfileSummary();
    updateDeleteButton();
    const hint = $('profileHint');
    if (!hint) return;
    if (loadedProfile) {
        const dirty = activeProfile !== loadedProfile;
        hint.textContent = dirty
            ? t('profile.hintDirty', { name: loadedProfile })
            : t('profile.hintLoaded', { name: loadedProfile });
    } else {
        hint.textContent = t('profile.hintNew');
    }
}

function updateProfileSelectPlaceholder() {
    const sel = $('profileSelect');
    if (!sel) return;
    const first = sel.querySelector('option[value=""]');
    if (first) first.textContent = t('profile.placeholder');
}

function setPasswordPlaceholder(key) {
    passwordPlaceholderKey = key || null;
    $('password').placeholder = passwordPlaceholderKey ? t(passwordPlaceholderKey) : '';
}

export async function loadProfiles() {
    const res = await api('/api/profiles');
    const list = await res.json();
    profilesCache = Array.isArray(list) ? list : [];
    const sel = $('profileSelect');
    const prev = sel.value || loadedProfile;
    sel.innerHTML = '';
    const empty = document.createElement('option');
    empty.value = '';
    empty.textContent = t('profile.placeholder');
    sel.appendChild(empty);
    profilesCache.forEach(p => {
        const opt = document.createElement('option');
        opt.value = p.name;
        opt.textContent = p.name;
        sel.appendChild(opt);
    });
    if (prev && profilesCache.some(p => p.name === prev)) {
        sel.value = prev;
    } else if (loadedProfile && profilesCache.some(p => p.name === loadedProfile)) {
        sel.value = loadedProfile;
    }
    updateDeleteButton();
    document.dispatchEvent(new CustomEvent('importer:profiles-changed'));
}

function applyProfileToForm(p) {
    $('name').value = p.name;
    $('baseUrl').value = p.baseUrl;
    $('username').value = p.username;
    $('password').value = '';
    setPasswordPlaceholder('profile.passwordSavedPlaceholder');
    loadedProfile = p.name;
    activeProfile = p.name;
    updateProfileHint();
}

async function loadSelectedProfile() {
    const name = $('profileSelect').value;
    if (!name) {
        resetProfileForm();
        notifyChange();
        return;
    }
    if (!profilesCache.some(p => p.name === name)) {
        await loadProfiles();
    }
    const p = profilesCache.find(x => x.name === name);
    if (p) {
        applyProfileToForm(p);
        setProfileExpanded(profileTogglePref === '1', false);
        notifyChange();
    }
}

function resetProfileForm() {
    $('name').value = '';
    $('baseUrl').value = '';
    $('username').value = '';
    $('password').value = '';
    setPasswordPlaceholder('profile.passwordPlaceholder');
    $('profileSelect').value = '';
    loadedProfile = '';
    activeProfile = '';
    setProfileExpanded(true, true);
    updateProfileHint();
}

function reportError(message) {
    appendLog(message);
    toast(message, 'error');
}

async function saveProfile() {
    const name = $('name').value.trim();
    const baseUrl = $('baseUrl').value.trim();
    const username = $('username').value.trim();
    const password = $('password').value;
    if (!name) { reportError(t('log.profileNameRequired')); return; }
    if (!baseUrl) { reportError(t('log.profileBaseUrlRequired')); return; }
    if (!username) { reportError(t('log.profileLoginRequired')); return; }
    const existingNames = new Set(profilesCache.map(x => x.name));
    if (!loadedProfile) {
        if (existingNames.has(name)) {
            reportError(t('log.profileExistsEdit', { name }));
            return;
        }
        if (!password) { reportError(t('log.profilePasswordRequired')); return; }
    } else if (name !== loadedProfile && existingNames.has(name)) {
        reportError(t('log.profileExistsRename', { name }));
        return;
    }
    const p = {
        name,
        baseUrl,
        username,
        password,
        originalName: loadedProfile || null
    };
    try {
        const res = await api('/api/profiles', {
            method: 'POST',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify(p)
        });
        if (!res.ok) {
            reportError(t('log.profileSaveError', { error: await errorText(res) }));
            return;
        }
    } catch (e) {
        reportError(t('log.profileSaveError', { error: e }));
        return;
    }
    let message;
    if (loadedProfile && loadedProfile !== name) {
        message = t('log.profileRenamed', { oldName: loadedProfile, newName: name });
    } else if (loadedProfile) {
        message = t('log.profileUpdated', { name });
    } else {
        message = t('log.profileCreated', { name });
    }
    appendLog(message);
    toast(message, 'success');
    loadedProfile = name;
    activeProfile = name;
    if ($('password').value) {
        $('password').value = '';
        setPasswordPlaceholder('profile.passwordSavedPlaceholder');
    }
    await loadProfiles();
    $('profileSelect').value = name;
    updateProfileHint();
    notifyChange();
}

async function deleteProfile() {
    const name = $('profileSelect').value;
    if (!name || !profilesCache.some(p => p.name === name)) return;
    if (!(await confirmDialog({
        title: t('profile.deleteTitle'),
        message: t('profile.deleteConfirm', { name }),
        confirmLabel: t('common.delete'),
        danger: true
    }))) return;
    try {
        const res = await api('/api/profiles/' + encodeURIComponent(name), { method: 'DELETE' });
        if (!res.ok) {
            reportError(t('log.profileDeleteError', { error: await errorText(res) }));
            return;
        }
    } catch (e) {
        reportError(t('log.profileDeleteError', { error: e }));
        return;
    }
    const message = t('log.profileDeleted', { name });
    appendLog(message);
    toast(message, 'success');
    if (activeProfile === name) activeProfile = '';
    if (loadedProfile === name) {
        resetProfileForm();
    }
    await loadProfiles();
    updateProfileHint();
}

export function refreshProfileI18n() {
    updateProfileSelectPlaceholder();
    setProfileExpanded(profileExpanded, false);
    updateProfileHint();
    if (passwordPlaceholderKey) setPasswordPlaceholder(passwordPlaceholderKey);
}
