/* Shared theme manager (no dependencies, loaded synchronously in <head>). */
(function () {
    'use strict';

    if (window.SITheme && window.SITheme.__siTheme) {
        return;
    }

    var STORAGE_KEY = 'supersetImporter.theme';
    var MODES = ['light', 'dark', 'system'];
    var mode = 'system';
    var resolved = 'light';
    var listeners = [];
    var media = (typeof window.matchMedia === 'function')
        ? window.matchMedia('(prefers-color-scheme: dark)')
        : null;
    var mediaBound = false;

    function isMode(value) {
        return MODES.indexOf(value) !== -1;
    }

    function readStoredMode() {
        try {
            var value = window.localStorage.getItem(STORAGE_KEY);
            return isMode(value) ? value : 'system';
        } catch (e) {
            return 'system';
        }
    }

    function writeStoredMode(value) {
        try {
            window.localStorage.setItem(STORAGE_KEY, value);
        } catch (e) {
            /* storage unavailable: ignore */
        }
    }

    function resolveMode(value) {
        if (value === 'light' || value === 'dark') {
            return value;
        }
        return (media && media.matches) ? 'dark' : 'light';
    }

    function detail() {
        return { mode: mode, resolved: resolved };
    }

    function emitChange() {
        var info = detail();
        try {
            document.dispatchEvent(new CustomEvent('themechange', { detail: info }));
        } catch (e) {
            /* CustomEvent unavailable: ignore */
        }
        var copy = listeners.slice();
        for (var i = 0; i < copy.length; i++) {
            try {
                copy[i](info);
            } catch (e) {
                /* listener failure must not break theme application */
            }
        }
    }

    function applyResolved() {
        resolved = resolveMode(mode);
        document.documentElement.dataset.theme = resolved;
    }

    function handleSystemChange() {
        if (mode !== 'system') {
            return;
        }
        var next = resolveMode('system');
        if (next !== resolved) {
            resolved = next;
            document.documentElement.dataset.theme = resolved;
            emitChange();
        }
    }

    function bindMedia() {
        if (mediaBound || !media) {
            return;
        }
        mediaBound = true;
        if (typeof media.addEventListener === 'function') {
            media.addEventListener('change', handleSystemChange);
        } else if (typeof media.addListener === 'function') {
            media.addListener(handleSystemChange);
        }
    }

    function init() {
        mode = readStoredMode();
        bindMedia();
        applyResolved();
        return api;
    }

    function getMode() {
        return mode;
    }

    function getResolved() {
        return resolved;
    }

    function setMode(next) {
        if (!isMode(next)) {
            return resolved;
        }
        mode = next;
        writeStoredMode(mode);
        bindMedia();
        applyResolved();
        emitChange();
        return resolved;
    }

    function cycleMode() {
        var index = MODES.indexOf(mode);
        var next = MODES[(index + 1) % MODES.length];
        setMode(next);
        return mode;
    }

    function onChange(callback) {
        if (typeof callback !== 'function') {
            return function () {};
        }
        listeners.push(callback);
        return function () {
            var index = listeners.indexOf(callback);
            if (index !== -1) {
                listeners.splice(index, 1);
            }
        };
    }

    // Apply immediately on script execution to avoid a flash of the wrong theme.
    mode = readStoredMode();
    bindMedia();
    applyResolved();

    var api = {
        __siTheme: true,
        init: init,
        getMode: getMode,
        getResolved: getResolved,
        setMode: setMode,
        cycleMode: cycleMode,
        onChange: onChange
    };

    window.SITheme = api;
})();
