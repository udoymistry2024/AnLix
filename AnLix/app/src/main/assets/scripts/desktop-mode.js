(function () {
    'use strict';

    if (window.__anlixDesktopModeInstalled) {
        return;
    }
    window.__anlixDesktopModeInstalled = true;

    var DESKTOP_UA = '__DESKTOP_UA__';
    var DESKTOP_WIDTH = 1280;
    var VIEWPORT_CONTENT = 'width=' + DESKTOP_WIDTH + ', initial-scale=1';
    var scheduled = false;

    function disableTouchHints() {
        // WebView exposes touch events on window/document even when a page only
        // consults their presence, so remove the properties instead of nulling them.
        try { delete window.ontouchstart; } catch (e) {}
        try { delete document.ontouchstart; } catch (e) {}
        try {
            if (document.documentElement) {
                delete document.documentElement.ontouchstart;
            }
        } catch (e) {}
    }

    function enforceViewport() {
        try {
            var head = document.head;
            if (!head) {
                return;
            }
            var metas = document.querySelectorAll('meta[name="viewport" i]');
            var meta = metas.length > 0 ? metas[0] : null;
            if (!meta) {
                meta = document.createElement('meta');
                meta.setAttribute('name', 'viewport');
                head.insertBefore(meta, head.firstChild);
            }
            for (var i = 1; i < metas.length; i++) {
                try { metas[i].parentNode.removeChild(metas[i]); } catch (e) {}
            }
            if (meta.getAttribute('content') !== VIEWPORT_CONTENT) {
                meta.setAttribute('content', VIEWPORT_CONTENT);
            }
        } catch (e) {}
    }

    function scheduleViewport() {
        if (scheduled) {
            return;
        }
        scheduled = true;
        var run = function () {
            scheduled = false;
            enforceViewport();
        };
        if (typeof Promise !== 'undefined') {
            Promise.resolve().then(run);
        } else {
            setTimeout(run, 0);
        }
    }

    try {
        Object.defineProperty(navigator, 'maxTouchPoints', {
            get: function () { return 0; },
            configurable: true
        });
    } catch (e) {}
    try {
        Object.defineProperty(navigator, 'msMaxTouchPoints', {
            get: function () { return 0; },
            configurable: true
        });
    } catch (e) {}
    try {
        Object.defineProperty(navigator, 'platform', {
            get: function () { return 'Linux x86_64'; },
            configurable: true
        });
    } catch (e) {}
    try {
        Object.defineProperty(navigator, 'userAgent', {
            get: function () { return DESKTOP_UA; },
            configurable: true
        });
    } catch (e) {}
    try {
        Object.defineProperty(navigator, 'appVersion', {
            get: function () { return DESKTOP_UA.replace(/^Mozilla\//, ''); },
            configurable: true
        });
    } catch (e) {}
    try {
        if (navigator.userAgentData) {
            var brands = [
                { brand: 'Chromium', version: '128' },
                { brand: 'Google Chrome', version: '128' },
                { brand: 'Not.A/Brand', version: '24' }
            ];
            var highEntropyBrands = [
                { brand: 'Chromium', version: '128.0.0.0' },
                { brand: 'Google Chrome', version: '128.0.0.0' },
                { brand: 'Not.A/Brand', version: '24.0.0.0' }
            ];
            var uaData = {
                brands: brands,
                mobile: false,
                platform: 'Linux',
                getHighEntropyValues: function () {
                    return Promise.resolve({
                        architecture: 'x86',
                        bitness: '64',
                        brands: brands,
                        fullVersionList: highEntropyBrands,
                        mobile: false,
                        model: '',
                        platform: 'Linux',
                        platformVersion: '6.0.0',
                        uaFullVersion: '128.0.0.0',
                        wow64: false
                    });
                }
            };
            uaData.toJSON = function () {
                return { brands: brands, mobile: false, platform: 'Linux' };
            };
            Object.defineProperty(navigator, 'userAgentData', {
                get: function () { return uaData; },
                configurable: true
            });
        }
    } catch (e) {}

    try {
        var observer = new MutationObserver(function (mutations) {
            for (var i = 0; i < mutations.length; i++) {
                var mutation = mutations[i];
                if (mutation.type === 'childList') {
                    scheduleViewport();
                    return;
                }
                var target = mutation.target;
                if (target && target.nodeName && target.nodeName.toUpperCase() === 'META') {
                    var name = (target.getAttribute('name') || '').toLowerCase();
                    if (name === 'viewport') {
                        scheduleViewport();
                        return;
                    }
                }
            }
        });
        observer.observe(document, {
            childList: true,
            subtree: true,
            attributes: true,
            attributeFilter: ['name', 'content']
        });
    } catch (e) {}

    disableTouchHints();
    enforceViewport();

    if (document.readyState === 'loading') {
        document.addEventListener('DOMContentLoaded', function () {
            disableTouchHints();
            enforceViewport();
        }, true);
    }
    window.addEventListener('load', function () {
        disableTouchHints();
        enforceViewport();
    }, true);
})();
