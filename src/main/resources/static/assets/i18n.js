/* Shared i18n helper (no dependencies). Pages register their own messages. */
(function () {
    'use strict';

    if (window.SII18n && window.SII18n.__siI18n) {
        return;
    }

    var STORAGE_KEY = 'supersetImporter.lang';
    var SUPPORTED = ['ru', 'en'];
    var messages = { ru: {}, en: {} };
    var lang = detectLang();

    function isSupported(value) {
        return SUPPORTED.indexOf(value) !== -1;
    }

    function readStoredLang() {
        try {
            var value = window.localStorage.getItem(STORAGE_KEY);
            return isSupported(value) ? value : null;
        } catch (e) {
            return null;
        }
    }

    function writeStoredLang(value) {
        try {
            window.localStorage.setItem(STORAGE_KEY, value);
        } catch (e) {
            /* storage unavailable: ignore */
        }
    }

    function detectLang() {
        var stored = readStoredLang();
        if (stored) {
            return stored;
        }
        var navLang = (navigator.language || navigator.userLanguage || '').toLowerCase();
        return navLang.indexOf('ru') === 0 ? 'ru' : 'en';
    }

    function applyHtmlLang() {
        try {
            document.documentElement.lang = lang;
        } catch (e) {
            /* ignore */
        }
    }

    function registerMessages(targetLang, dict) {
        if (!isSupported(targetLang) || !dict || typeof dict !== 'object') {
            return;
        }
        var target = messages[targetLang];
        var keys = Object.keys(dict);
        for (var i = 0; i < keys.length; i++) {
            target[keys[i]] = dict[keys[i]];
        }
    }

    function lookup(key) {
        var current = messages[lang];
        if (current && Object.prototype.hasOwnProperty.call(current, key)) {
            return current[key];
        }
        var fallback = messages.ru;
        if (fallback && Object.prototype.hasOwnProperty.call(fallback, key)) {
            return fallback[key];
        }
        return undefined;
    }

    function t(key, params) {
        var value = lookup(key);
        if (value === undefined || value === null) {
            value = key;
        }
        value = String(value);
        if (params && typeof params === 'object') {
            value = value.replace(/\{([^{}]+)\}/g, function (match, name) {
                return Object.prototype.hasOwnProperty.call(params, name)
                    ? String(params[name])
                    : match;
            });
        }
        return value;
    }

    function getLang() {
        return lang;
    }

    function setLang(next) {
        if (!isSupported(next)) {
            return lang;
        }
        lang = next;
        writeStoredLang(lang);
        applyHtmlLang();
        try {
            document.dispatchEvent(new CustomEvent('i18nchange', { detail: { lang: lang } }));
        } catch (e) {
            /* CustomEvent unavailable: ignore */
        }
        return lang;
    }

    function toggleLang() {
        setLang(lang === 'ru' ? 'en' : 'ru');
        return lang;
    }

    function applyI18n(root) {
        var scope = root || document;
        if (!scope || typeof scope.querySelectorAll !== 'function') {
            return;
        }

        function each(selector, handler) {
            if (scope.nodeType === 1 && typeof scope.matches === 'function' && scope.matches(selector)) {
                handler(scope);
            }
            var nodes = scope.querySelectorAll(selector);
            for (var i = 0; i < nodes.length; i++) {
                handler(nodes[i]);
            }
        }

        each('[data-i18n]', function (el) {
            el.textContent = t(el.getAttribute('data-i18n'));
        });

        each('[data-i18n-title]', function (el) {
            el.title = t(el.getAttribute('data-i18n-title'));
        });

        each('[data-i18n-placeholder]', function (el) {
            el.placeholder = t(el.getAttribute('data-i18n-placeholder'));
        });

        each('[data-i18n-aria-label]', function (el) {
            el.setAttribute('aria-label', t(el.getAttribute('data-i18n-aria-label')));
        });

        if (document.documentElement.hasAttribute('data-i18n-doc-title')) {
            document.title = t(document.documentElement.getAttribute('data-i18n-doc-title'));
        }
    }

    applyHtmlLang();

    var api = {
        __siI18n: true,
        registerMessages: registerMessages,
        t: t,
        getLang: getLang,
        setLang: setLang,
        toggleLang: toggleLang,
        applyI18n: applyI18n
    };

    window.SII18n = api;
})();
