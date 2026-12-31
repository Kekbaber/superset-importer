/* Lightweight UI primitives: toasts and accessible confirmation dialogs. */

import { $, t, icon } from './core.js';

let toastStack = null;

function ensureToastStack() {
    if (toastStack) return toastStack;
    toastStack = document.createElement('div');
    toastStack.className = 'toast-stack';
    toastStack.setAttribute('aria-live', 'polite');
    toastStack.setAttribute('aria-atomic', 'false');
    document.body.appendChild(toastStack);
    return toastStack;
}

export function toast(message, type = 'info', duration = 3600) {
    const text = String(message == null ? '' : message);
    if (!text) return;
    const stack = ensureToastStack();
    const el = document.createElement('div');
    el.className = 'toast toast--' + type;
    el.setAttribute('role', type === 'error' ? 'alert' : 'status');

    const textEl = document.createElement('span');
    textEl.className = 'toast__text';
    textEl.textContent = text;
    el.appendChild(textEl);

    const close = document.createElement('button');
    close.type = 'button';
    close.className = 'toast__close';
    close.setAttribute('aria-label', t('common.close'));
    close.innerHTML = icon('x', 'icon-sm');
    el.appendChild(close);

    let timer = null;
    const remove = () => {
        if (timer) clearTimeout(timer);
        el.remove();
    };
    close.addEventListener('click', remove);
    stack.appendChild(el);
    timer = setTimeout(remove, duration);
}

export function initUi() {
    // Native dialog markup is part of the page; nothing to pre-build.
}

export function confirmDialog({
    title,
    message,
    confirmLabel,
    cancelLabel,
    danger = false
}) {
    const dlg = $('confirmDialog');
    if (!dlg || typeof dlg.showModal !== 'function') {
        return Promise.resolve(window.confirm(message));
    }
    const titleEl = dlg.querySelector('[data-role="confirmTitle"]');
    const messageEl = dlg.querySelector('[data-role="confirmMessage"]');
    const okBtn = dlg.querySelector('[data-role="confirmOk"]');
    const cancelBtn = dlg.querySelector('[data-role="confirmCancel"]');

    if (titleEl) titleEl.textContent = title || t('confirm.title');
    if (messageEl) messageEl.textContent = message || '';
    if (okBtn) {
        okBtn.textContent = confirmLabel || t('common.confirm');
        okBtn.className = 'btn ' + (danger ? 'btn-danger' : 'btn-primary');
    }
    if (cancelBtn) cancelBtn.textContent = cancelLabel || t('common.cancel');

    return new Promise(resolve => {
        let settled = false;

        const cleanup = () => {
            dlg.removeEventListener('cancel', onCancel);
            dlg.removeEventListener('click', onBackdrop);
            okBtn.removeEventListener('click', onOk);
            cancelBtn.removeEventListener('click', onCancelBtn);
        };

        const finish = value => {
            if (settled) return;
            settled = true;
            cleanup();
            if (dlg.open) dlg.close();
            resolve(value);
        };

        const onOk = () => finish(true);
        const onCancelBtn = () => finish(false);
        const onCancel = e => {
            e.preventDefault();
            finish(false);
        };
        const onBackdrop = e => {
            if (e.target === dlg) finish(false);
        };

        okBtn.addEventListener('click', onOk);
        cancelBtn.addEventListener('click', onCancelBtn);
        dlg.addEventListener('cancel', onCancel);
        dlg.addEventListener('click', onBackdrop);

        dlg.showModal();
        (danger ? cancelBtn : okBtn).focus();
    });
}
