package com.anlix.shell.ui.devtools

import java.util.Locale

/**
 * Pure (Android-free) core of the in-browser DevTools: JavaScript generation
 * with safe string escaping, a small JSON reader/writer for the payloads the
 * injected scripts return, and the data models the panel renders.
 *
 * Security notes:
 * - Every user/page supplied value that is embedded into a generated script
 *   goes through [jsString]; nothing is concatenated raw, so an attribute
 *   value or console snippet containing quotes/backslashes cannot break out
 *   of its string literal.
 * - The injected registry (`window.__anlixDt`) only holds references to the
 *   page's own DOM nodes. No app token, credential or bridge object is ever
 *   placed in the page, and no JavascriptInterface is added for DevTools —
 *   results come back through evaluateJavascript callbacks and, for the
 *   element picker, short-lived polling of a page-local variable.
 * - Scripts only ever run in the tab the user opened DevTools on.
 */
object DevToolsJs {

    const val MAX_TREE_NODES = 1000
    const val MAX_OUTER_HTML_CHARS = 120_000
    const val MAX_SOURCE_CHARS = 300_000
    const val MAX_CONSOLE_CODE_CHARS = 100_000

    // ------------------------------------------------------------------
    // String escaping
    // ------------------------------------------------------------------

    /**
     * Returns [value] as a quoted JavaScript string literal. Escapes quotes,
     * backslashes, control characters, the JS line separators U+2028/U+2029
     * and `<`/`>` (so the literal stays inert even if it were ever embedded
     * in HTML). The decoded value in JS is exactly [value].
     */
    fun jsString(value: String): String {
        val sb = StringBuilder(value.length + 2)
        sb.append('"')
        for (ch in value) {
            when (ch) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                '\b' -> sb.append("\\b")
                '\u000C' -> sb.append("\\f")
                '<' -> sb.append("\\u003C")
                '>' -> sb.append("\\u003E")
                '\u2028' -> sb.append("\\u2028")
                '\u2029' -> sb.append("\\u2029")
                else -> {
                    if (ch.code < 0x20 || ch.code == 0x7F) {
                        sb.append("\\u")
                        sb.append(ch.code.toString(16).padStart(4, '0'))
                    } else {
                        sb.append(ch)
                    }
                }
            }
        }
        sb.append('"')
        return sb.toString()
    }

    /**
     * evaluateJavascript hands back the JSON encoding of the script result.
     * Our scripts return a JSON string, so the callback value is that string
     * quoted once more. This unwraps one level; returns null for the JS
     * `null`/`undefined` results and for anything unparseable.
     */
    fun decodeEvaluateResult(raw: String?): String? {
        val value = raw?.trim() ?: return null
        if (value.isEmpty() || value == "null" || value == "undefined") return null
        val parsed = MiniJson.parseOrNull(value) ?: return null
        return parsed as? String
    }

    /** Parses a payload produced by one of the scripts below. */
    fun parsePayload(rawCallbackValue: String?): Map<String, Any?>? {
        val decoded = decodeEvaluateResult(rawCallbackValue) ?: return null
        @Suppress("UNCHECKED_CAST")
        return MiniJson.parseOrNull(decoded) as? Map<String, Any?>
    }

    fun isOk(payload: Map<String, Any?>?): Boolean = payload?.get("ok") == true

    fun errorOf(payload: Map<String, Any?>?): String =
        (payload?.get("error") as? String)?.takeIf { it.isNotBlank() }
            ?: "The page did not respond (it may have navigated or reloaded)."

    // ------------------------------------------------------------------
    // Injected bootstrap: element registry, highlight, picker, formatting.
    // Idempotent and re-checked on every call so it survives navigations
    // (a fresh document simply gets a fresh registry).
    // ------------------------------------------------------------------

    private val bootstrap = """
        (function() {
          if (window.__anlixDt && window.__anlixDt.v === 1) return;
          var ids = new WeakMap();
          var els = new Map();
          var nextId = 1;
          var prevDisplay = new Map();
          var highlighted = null;
          var savedOutline = null;
          var savedOutlineOffset = null;
          var pickState = null;
          var asyncResults = {};
          function idOf(el) {
            var id = ids.get(el);
            if (!id) {
              id = nextId++;
              ids.set(el, id);
              els.set(id, (typeof WeakRef === 'function') ? new WeakRef(el) : el);
            }
            return id;
          }
          function byId(id) {
            var ref = els.get(id);
            var el = (ref && typeof ref.deref === 'function') ? ref.deref() : ref;
            return el || null;
          }
          function liveById(id) {
            var el = byId(id);
            if (!el || !document.contains(el)) return null;
            return el;
          }
          function clearHighlight() {
            if (highlighted) {
              try {
                if (savedOutline === null) highlighted.style.removeProperty('outline');
                else highlighted.style.setProperty('outline', savedOutline);
                if (savedOutlineOffset === null) highlighted.style.removeProperty('outline-offset');
                else highlighted.style.setProperty('outline-offset', savedOutlineOffset);
              } catch (e) {}
              highlighted = null;
              savedOutline = null;
              savedOutlineOffset = null;
            }
          }
          function highlight(el) {
            if (highlighted === el) return;
            clearHighlight();
            if (!el || !el.style) return;
            savedOutline = el.style.getPropertyValue('outline') || null;
            savedOutlineOffset = el.style.getPropertyValue('outline-offset') || null;
            try {
              el.style.setProperty('outline', '2px solid #3FB950', 'important');
              el.style.setProperty('outline-offset', '-2px', 'important');
            } catch (e) {}
            highlighted = el;
          }
          function selectorOf(el) {
            var parts = [];
            var node = el;
            while (node && node.nodeType === 1 && parts.length < 8) {
              var part = node.tagName.toLowerCase();
              if (node.id) {
                part += '#' + node.id;
                parts.unshift(part);
                break;
              }
              var cls = (typeof node.className === 'string' && node.className.trim())
                ? '.' + node.className.trim().split(/\s+/).slice(0, 2).join('.') : '';
              part += cls;
              var parent = node.parentElement;
              if (parent) {
                var same = 0, index = 0;
                for (var i = 0; i < parent.children.length; i++) {
                  if (parent.children[i].tagName === node.tagName) {
                    same++;
                    if (parent.children[i] === node) index = same;
                  }
                }
                if (same > 1) part += ':nth-of-type(' + index + ')';
              }
              parts.unshift(part);
              node = parent;
            }
            return parts.join(' > ');
          }
          function fmt(v) {
            try {
              if (v === undefined) return 'undefined';
              if (v === null) return 'null';
              var t = typeof v;
              if (t === 'string') return v;
              if (t === 'number' || t === 'boolean' || t === 'bigint') return String(v);
              if (t === 'symbol') return v.toString();
              if (t === 'function') return '[Function ' + (v.name || 'anonymous') + ']';
              if (v instanceof Error) return v.name + ': ' + v.message + (v.stack ? '\n' + v.stack : '');
              if (v && v.nodeType === 1) {
                var html = v.outerHTML || ('<' + v.tagName.toLowerCase() + '>');
                return html.length > 500 ? html.slice(0, 500) + '…' : html;
              }
              if (v && typeof v.length === 'number' && v.item) {
                return '[' + v.constructor.name + ' length=' + v.length + ']';
              }
              var seen = new WeakSet();
              var text = JSON.stringify(v, function(key, val) {
                if (typeof val === 'bigint') return String(val) + 'n';
                if (typeof val === 'function') return '[Function ' + (val.name || 'anonymous') + ']';
                if (val && typeof val === 'object') {
                  if (seen.has(val)) return '[Circular]';
                  seen.add(val);
                  if (val.nodeType === 1) return '<' + val.tagName.toLowerCase() + '>';
                }
                return val;
              }, 2);
              if (text === undefined) text = String(v);
              return text.length > 6000 ? text.slice(0, 6000) + '\n… (truncated)' : text;
            } catch (e) {
              try { return String(v); } catch (e2) { return '[unprintable value]'; }
            }
          }
          function runAsync(token, promise) {
            asyncResults[token] = { done: false };
            Promise.resolve(promise).then(function(value) {
              asyncResults[token] = { done: true, ok: true, value: value };
            }, function(err) {
              asyncResults[token] = {
                done: true, ok: false,
                error: String((err && err.message) || err)
              };
            });
          }
          window.__anlixDt = {
            v: 1,
            idOf: idOf,
            byId: byId,
            liveById: liveById,
            highlight: highlight,
            clearHighlight: clearHighlight,
            selectorOf: selectorOf,
            fmt: fmt,
            runAsync: runAsync,
            asyncResults: asyncResults,
            prevDisplay: prevDisplay,
            pick: null,
            startPick: function() {
              if (pickState) return;
              var state = { pickedId: 0, lastEl: null };
              pickState = state;
              window.__anlixDt.pick = state;
              function elFromEvent(e) {
                var t = (e.touches && e.touches[0]) || (e.changedTouches && e.changedTouches[0]) || e;
                if (t && typeof t.clientX === 'number') {
                  return document.elementFromPoint(t.clientX, t.clientY);
                }
                return e.target;
              }
              state.onMove = function(e) {
                var el = elFromEvent(e);
                if (el && el.nodeType === 1) { state.lastEl = el; highlight(el); }
              };
              state.onClick = function(e) {
                e.preventDefault();
                e.stopPropagation();
                var el = elFromEvent(e) || state.lastEl;
                if (el && el.nodeType === 1) {
                  state.pickedId = idOf(el);
                  highlight(el);
                }
              };
              document.addEventListener('touchstart', state.onMove, true);
              document.addEventListener('touchmove', state.onMove, true);
              document.addEventListener('mousemove', state.onMove, true);
              document.addEventListener('click', state.onClick, true);
            },
            stopPick: function() {
              if (!pickState) return;
              document.removeEventListener('touchstart', pickState.onMove, true);
              document.removeEventListener('touchmove', pickState.onMove, true);
              document.removeEventListener('mousemove', pickState.onMove, true);
              document.removeEventListener('click', pickState.onClick, true);
              pickState = null;
              window.__anlixDt.pick = null;
            }
          };
        })();
    """.trimIndent()

    /** Wraps an operation body; the body returns a payload object. */
    private fun script(body: String): String = """
        $bootstrap
        (function() {
          try {
            var dt = window.__anlixDt;
            var result = (function() { $body })();
            return JSON.stringify(result);
          } catch (e) {
            return JSON.stringify({
              ok: false,
              error: String((e && e.message) || e)
            });
          }
        })();
    """.trimIndent()

    private fun missingElement(): String =
        "return { ok: false, error: 'Element is no longer in the page. Refresh the tree.' };"

    // ------------------------------------------------------------------
    // Elements
    // ------------------------------------------------------------------

    fun serializeTreeScript(maxNodes: Int = MAX_TREE_NODES): String = script(
        """
        var cap = ${maxNodes.coerceIn(10, 5000)};
        var nodes = [];
        var truncated = false;
        function ownText(el) {
          var text = '';
          for (var i = 0; i < el.childNodes.length; i++) {
            var child = el.childNodes[i];
            if (child.nodeType === 3) text += child.nodeValue;
          }
          text = text.replace(/\s+/g, ' ').trim();
          return text.length > 80 ? text.slice(0, 80) + '…' : text;
        }
        function walk(el, parentId, depth) {
          if (nodes.length >= cap) { truncated = true; return; }
          var id = dt.idOf(el);
          var hidden = false;
          try {
            var cs = window.getComputedStyle(el);
            hidden = cs.display === 'none' || cs.visibility === 'hidden';
          } catch (e) {}
          nodes.push({
            id: id,
            parent: parentId,
            depth: depth,
            tag: el.tagName.toLowerCase(),
            idAttr: el.id || '',
            className: (typeof el.className === 'string') ? el.className.slice(0, 120) : '',
            text: ownText(el),
            childCount: el.children.length,
            hidden: hidden
          });
          for (var i = 0; i < el.children.length; i++) {
            walk(el.children[i], id, depth + 1);
            if (truncated) return;
          }
        }
        if (document.documentElement) walk(document.documentElement, 0, 0);
        return { ok: true, nodes: nodes, truncated: truncated, url: location.href, title: document.title || '' };
        """.trimIndent()
    )

    fun elementDetailScript(elementId: Int): String = script(
        """
        var el = dt.liveById($elementId);
        if (!el) { ${missingElement()} }
        var attrs = [];
        for (var i = 0; i < el.attributes.length; i++) {
          attrs.push({ name: el.attributes[i].name, value: el.attributes[i].value });
        }
        var inline = [];
        for (var j = 0; j < el.style.length; j++) {
          var prop = el.style[j];
          inline.push({
            name: prop,
            value: el.style.getPropertyValue(prop),
            priority: el.style.getPropertyPriority(prop)
          });
        }
        var wanted = ['display','position','width','height','margin','padding','color',
          'background-color','font-size','font-family','font-weight','line-height',
          'visibility','opacity','z-index','overflow','text-align','border','flex','grid'];
        var computed = [];
        try {
          var cs = window.getComputedStyle(el);
          for (var k = 0; k < wanted.length; k++) {
            computed.push({ name: wanted[k], value: cs.getPropertyValue(wanted[k]) });
          }
        } catch (e) {}
        var rect = { x: 0, y: 0, width: 0, height: 0 };
        try {
          var r = el.getBoundingClientRect();
          rect = { x: Math.round(r.x), y: Math.round(r.y),
                   width: Math.round(r.width), height: Math.round(r.height) };
        } catch (e) {}
        var outer = el.outerHTML || '';
        var text = el.textContent || '';
        return {
          ok: true,
          id: $elementId,
          tag: el.tagName.toLowerCase(),
          idAttr: el.id || '',
          className: (typeof el.className === 'string') ? el.className : '',
          outerHtml: outer.slice(0, $MAX_OUTER_HTML_CHARS),
          outerHtmlTruncated: outer.length > $MAX_OUTER_HTML_CHARS,
          text: text.slice(0, $MAX_OUTER_HTML_CHARS),
          attributes: attrs,
          inlineStyle: inline,
          computedStyle: computed,
          selector: dt.selectorOf(el),
          rect: rect,
          childCount: el.children.length,
          hidden: el.style.display === 'none'
        };
        """.trimIndent()
    )

    fun setOuterHtmlScript(elementId: Int, html: String): String = script(
        """
        var el = dt.liveById($elementId);
        if (!el) { ${missingElement()} }
        if (!el.parentNode) return { ok: false, error: 'The root element cannot be replaced.' };
        el.outerHTML = ${jsString(html)};
        return { ok: true };
        """.trimIndent()
    )

    fun setTextScript(elementId: Int, text: String): String = script(
        """
        var el = dt.liveById($elementId);
        if (!el) { ${missingElement()} }
        el.textContent = ${jsString(text)};
        return { ok: true };
        """.trimIndent()
    )

    fun setAttributeScript(elementId: Int, name: String, value: String): String = script(
        """
        var el = dt.liveById($elementId);
        if (!el) { ${missingElement()} }
        el.setAttribute(${jsString(name)}, ${jsString(value)});
        return { ok: true };
        """.trimIndent()
    )

    fun removeAttributeScript(elementId: Int, name: String): String = script(
        """
        var el = dt.liveById($elementId);
        if (!el) { ${missingElement()} }
        el.removeAttribute(${jsString(name)});
        return { ok: true };
        """.trimIndent()
    )

    fun setStyleScript(
        elementId: Int,
        property: String,
        value: String,
        priority: String = ""
    ): String = script(
        """
        var el = dt.liveById($elementId);
        if (!el) { ${missingElement()} }
        el.style.setProperty(${jsString(property)}, ${jsString(value)}, ${jsString(priority)});
        return { ok: true, applied: el.style.getPropertyValue(${jsString(property)}) };
        """.trimIndent()
    )

    fun removeStyleScript(elementId: Int, property: String): String = script(
        """
        var el = dt.liveById($elementId);
        if (!el) { ${missingElement()} }
        el.style.removeProperty(${jsString(property)});
        return { ok: true };
        """.trimIndent()
    )

    /** Hide remembers the previous inline display so Show can restore it. */
    fun setHiddenScript(elementId: Int, hidden: Boolean): String = script(
        if (hidden) """
        var el = dt.liveById($elementId);
        if (!el) { ${missingElement()} }
        if (el.style.display !== 'none') {
          dt.prevDisplay.set($elementId, el.style.getPropertyValue('display'));
        }
        el.style.setProperty('display', 'none', 'important');
        return { ok: true, hidden: true };
        """.trimIndent() else """
        var el = dt.liveById($elementId);
        if (!el) { ${missingElement()} }
        var prev = dt.prevDisplay.get($elementId);
        if (prev) el.style.setProperty('display', prev);
        else el.style.removeProperty('display');
        dt.prevDisplay.delete($elementId);
        return { ok: true, hidden: false };
        """.trimIndent()
    )

    fun deleteElementScript(elementId: Int): String = script(
        """
        var el = dt.liveById($elementId);
        if (!el) { ${missingElement()} }
        if (el === document.documentElement || el === document.body) {
          return { ok: false, error: 'The ' + el.tagName.toLowerCase() + ' element cannot be deleted.' };
        }
        dt.clearHighlight();
        el.remove();
        return { ok: true };
        """.trimIndent()
    )

    fun highlightScript(elementId: Int?): String = script(
        if (elementId == null) """
        dt.clearHighlight();
        return { ok: true };
        """.trimIndent() else """
        var el = dt.liveById($elementId);
        if (!el) { dt.clearHighlight(); ${missingElement()} }
        dt.highlight(el);
        return { ok: true };
        """.trimIndent()
    )

    fun scrollIntoViewScript(elementId: Int): String = script(
        """
        var el = dt.liveById($elementId);
        if (!el) { ${missingElement()} }
        el.scrollIntoView({ block: 'center', inline: 'nearest' });
        dt.highlight(el);
        return { ok: true };
        """.trimIndent()
    )

    fun pickStartScript(): String = script(
        """
        dt.startPick();
        return { ok: true, picking: true };
        """.trimIndent()
    )

    fun pickStopScript(): String = script(
        """
        dt.stopPick();
        return { ok: true, picking: false };
        """.trimIndent()
    )

    fun pickPollScript(): String = script(
        """
        var pick = dt.pick;
        return { ok: true, picking: !!pick, pickedId: pick ? pick.pickedId : 0 };
        """.trimIndent()
    )

    // ------------------------------------------------------------------
    // Console
    // ------------------------------------------------------------------

    /**
     * Runs user code in the page's global scope (indirect eval), with `$0`
     * bound to the selected element like desktop DevTools. Top-level
     * `await`/`return` fall back to a wrapped async function when the plain
     * eval is a SyntaxError. Promise results are logged back through the
     * page console, which the activity already captures per tab.
     */
    fun consoleEvalScript(code: String, selectedElementId: Int?): String {
        val bounded = code.take(MAX_CONSOLE_CODE_CHARS)
        val dollarZero = if (selectedElementId != null) {
            "var selected = dt.liveById($selectedElementId);" +
                " if (selected) window['\$' + '0'] = selected;"
        } else ""
        return script(
            """
            $dollarZero
            var code = ${jsString(bounded)};
            function describe(value) {
              if (value && typeof value.then === 'function') {
                value.then(function(v) {
                  console.log('[DevTools] Promise resolved: ' + dt.fmt(v));
                }, function(err) {
                  console.error('[DevTools] Promise rejected: ' + dt.fmt(err));
                });
                return { ok: true, type: 'promise',
                         text: 'Promise {<pending>} — the result will appear here' };
              }
              return { ok: true, type: typeof value, text: dt.fmt(value) };
            }
            try {
              return describe((0, eval)(code));
            } catch (e) {
              if (e instanceof SyntaxError &&
                  (code.indexOf('await') >= 0 || code.indexOf('return') >= 0)) {
                // Expression form first so `await fetch(...)` keeps its
                // value; statement form for multi-statement snippets.
                try {
                  return describe((0, eval)(
                    '(async function() { return (\n' + code + '\n); })()'));
                } catch (e2) {
                  try {
                    return describe((0, eval)('(async function() {\n' + code + '\n})()'));
                  } catch (e3) {
                    return { ok: false, error: dt.fmt(e3) };
                  }
                }
              }
              return { ok: false, error: dt.fmt(e) };
            }
            """.trimIndent()
        )
    }

    // ------------------------------------------------------------------
    // Network / performance resources
    // ------------------------------------------------------------------

    fun performanceResourcesScript(): String = script(
        """
        var entries = [];
        try {
          var list = performance.getEntriesByType('resource');
          for (var i = 0; i < list.length && i < 600; i++) {
            var e = list[i];
            entries.push({
              name: e.name,
              initiatorType: e.initiatorType || '',
              durationMs: Math.round(e.duration),
              startMs: Math.round(e.startTime),
              transferSize: e.transferSize || 0,
              encodedBodySize: e.encodedBodySize || 0,
              decodedBodySize: e.decodedBodySize || 0,
              responseStatus: (typeof e.responseStatus === 'number') ? e.responseStatus : 0,
              protocol: e.nextHopProtocol || ''
            });
          }
        } catch (err) {}
        var nav = null;
        try {
          var navList = performance.getEntriesByType('navigation');
          if (navList.length) {
            var n = navList[0];
            nav = {
              name: n.name, durationMs: Math.round(n.duration),
              transferSize: n.transferSize || 0,
              responseStatus: (typeof n.responseStatus === 'number') ? n.responseStatus : 0,
              domContentLoadedMs: Math.round(n.domContentLoadedEventEnd),
              loadMs: Math.round(n.loadEventEnd),
              type: n.type || ''
            };
          }
        } catch (err) {}
        return { ok: true, entries: entries, navigation: nav };
        """.trimIndent()
    )

    fun clearPerformanceScript(): String = script(
        """
        try { performance.clearResourceTimings(); } catch (e) {}
        return { ok: true };
        """.trimIndent()
    )

    // ------------------------------------------------------------------
    // Resources: web storage, cookies, caches, IndexedDB names
    // ------------------------------------------------------------------

    enum class StorageArea(val jsName: String, val label: String) {
        LOCAL("localStorage", "Local Storage"),
        SESSION("sessionStorage", "Session Storage")
    }

    fun storageListScript(): String = script(
        """
        function dump(store) {
          var items = [];
          try {
            for (var i = 0; i < store.length && i < 300; i++) {
              var key = store.key(i);
              var value = store.getItem(key) || '';
              items.push({
                key: key,
                valueLength: value.length,
                valuePreview: value.slice(0, 160)
              });
            }
          } catch (e) {}
          return items;
        }
        var cookies = [];
        try {
          var raw = document.cookie || '';
          if (raw) {
            var parts = raw.split(';');
            for (var i = 0; i < parts.length; i++) {
              var part = parts[i].trim();
              if (!part) continue;
              var eq = part.indexOf('=');
              cookies.push({
                key: eq >= 0 ? part.slice(0, eq) : part,
                valueLength: eq >= 0 ? part.length - eq - 1 : 0,
                valuePreview: eq >= 0 ? part.slice(eq + 1, eq + 161) : ''
              });
            }
          }
        } catch (e) {}
        return {
          ok: true,
          local: dump(window.localStorage),
          session: dump(window.sessionStorage),
          cookies: cookies,
          origin: location.origin
        };
        """.trimIndent()
    )

    fun storageGetScript(area: StorageArea, key: String): String = script(
        """
        var value = window.${area.jsName}.getItem(${jsString(key)});
        return { ok: true, value: value === null ? '' : value, exists: value !== null };
        """.trimIndent()
    )

    fun storageSetScript(area: StorageArea, key: String, value: String): String = script(
        """
        window.${area.jsName}.setItem(${jsString(key)}, ${jsString(value)});
        return { ok: true };
        """.trimIndent()
    )

    fun storageRemoveScript(area: StorageArea, key: String): String = script(
        """
        window.${area.jsName}.removeItem(${jsString(key)});
        return { ok: true };
        """.trimIndent()
    )

    fun cookieSetScript(name: String, value: String): String = script(
        """
        document.cookie = ${jsString(name)} + '=' + encodeURIComponent(${jsString(value)}) +
          '; path=/; SameSite=Lax';
        return { ok: true };
        """.trimIndent()
    )

    /** Full (decoded) value of one JS-visible cookie, fetched on demand. */
    fun cookieGetScript(name: String): String = script(
        """
        var target = ${jsString(name)};
        var value = '';
        var parts = (document.cookie || '').split(';');
        for (var i = 0; i < parts.length; i++) {
          var part = parts[i].trim();
          var eq = part.indexOf('=');
          var key = eq >= 0 ? part.slice(0, eq) : part;
          if (key === target) {
            var raw = eq >= 0 ? part.slice(eq + 1) : '';
            try { value = decodeURIComponent(raw); } catch (e) { value = raw; }
            break;
          }
        }
        return { ok: true, value: value };
        """.trimIndent()
    )

    fun cookieDeleteScript(name: String): String = script(
        """
        document.cookie = ${jsString(name)} +
          '=; path=/; expires=Thu, 01 Jan 1970 00:00:00 GMT';
        return { ok: true };
        """.trimIndent()
    )

    fun cacheListAsyncScript(token: String): String = script(
        """
        if (!window.caches) return { ok: true, supported: false };
        dt.runAsync(${jsString(token)}, caches.keys().then(function(names) {
          return { names: names };
        }));
        return { ok: true, supported: true, pending: true };
        """.trimIndent()
    )

    fun cacheDeleteAsyncScript(token: String, name: String): String = script(
        """
        if (!window.caches) return { ok: false, error: 'Cache Storage is not available on this page.' };
        dt.runAsync(${jsString(token)}, caches.delete(${jsString(name)}).then(function(deleted) {
          return { deleted: deleted };
        }));
        return { ok: true, pending: true };
        """.trimIndent()
    )

    fun indexedDbListAsyncScript(token: String): String = script(
        """
        if (!window.indexedDB || typeof indexedDB.databases !== 'function') {
          return { ok: true, supported: false };
        }
        dt.runAsync(${jsString(token)}, indexedDB.databases().then(function(dbs) {
          return { names: dbs.map(function(db) {
            return (db.name || '(unnamed)') + ' (v' + (db.version || '?') + ')';
          }) };
        }));
        return { ok: true, supported: true, pending: true };
        """.trimIndent()
    )

    fun asyncPollScript(token: String): String = script(
        """
        var entry = dt.asyncResults[${jsString(token)}];
        if (!entry) return { ok: false, error: 'Async result expired (page may have navigated).' };
        if (!entry.done) return { ok: true, pending: true };
        delete dt.asyncResults[${jsString(token)}];
        if (!entry.ok) return { ok: false, error: entry.error || 'Async operation failed.' };
        return { ok: true, pending: false, value: entry.value };
        """.trimIndent()
    )

    // ------------------------------------------------------------------
    // Sources
    // ------------------------------------------------------------------

    fun sourcesListScript(): String = script(
        """
        var items = [];
        items.push({ kind: 'page', label: 'Page HTML', url: location.href, elementId: 0 });
        var scripts = document.querySelectorAll('script');
        for (var i = 0; i < scripts.length && items.length < 300; i++) {
          var s = scripts[i];
          if (s.src) {
            items.push({ kind: 'script', label: s.src.split('/').pop() || s.src,
                         url: s.src, elementId: dt.idOf(s) });
          } else if ((s.textContent || '').trim()) {
            items.push({ kind: 'inline-script', label: 'Inline script #' + (i + 1),
                         url: '', elementId: dt.idOf(s) });
          }
        }
        var links = document.querySelectorAll('link[rel~="stylesheet"]');
        for (var j = 0; j < links.length && items.length < 400; j++) {
          var l = links[j];
          if (l.href) {
            items.push({ kind: 'style', label: l.href.split('/').pop() || l.href,
                         url: l.href, elementId: dt.idOf(l) });
          }
        }
        var styles = document.querySelectorAll('style');
        for (var k = 0; k < styles.length && items.length < 450; k++) {
          if ((styles[k].textContent || '').trim()) {
            items.push({ kind: 'inline-style', label: 'Inline style #' + (k + 1),
                         url: '', elementId: dt.idOf(styles[k]) });
          }
        }
        return { ok: true, items: items };
        """.trimIndent()
    )

    fun pageSourceScript(): String = script(
        """
        var doctype = '';
        try {
          if (document.doctype) {
            doctype = '<!DOCTYPE ' + document.doctype.name + '>\n';
          }
        } catch (e) {}
        var html = doctype + (document.documentElement ? document.documentElement.outerHTML : '');
        return {
          ok: true,
          text: html.slice(0, $MAX_SOURCE_CHARS),
          truncated: html.length > $MAX_SOURCE_CHARS,
          totalLength: html.length
        };
        """.trimIndent()
    )

    fun inlineSourceScript(elementId: Int): String = script(
        """
        var el = dt.liveById($elementId);
        if (!el) { ${missingElement()} }
        var text = el.textContent || '';
        return {
          ok: true,
          text: text.slice(0, $MAX_SOURCE_CHARS),
          truncated: text.length > $MAX_SOURCE_CHARS,
          totalLength: text.length
        };
        """.trimIndent()
    )

    /**
     * Fetches a script/stylesheet body. Same-origin always works; cross-origin
     * files without CORS headers will fail honestly with the fetch error —
     * WebView exposes no other way to read a subresource body.
     */
    fun sourceFetchAsyncScript(token: String, url: String): String = script(
        """
        dt.runAsync(${jsString(token)},
          fetch(${jsString(url)}, { credentials: 'same-origin' }).then(function(res) {
            return res.text().then(function(text) {
              return {
                status: res.status,
                text: text.slice(0, $MAX_SOURCE_CHARS),
                truncated: text.length > $MAX_SOURCE_CHARS,
                totalLength: text.length
              };
            });
          }));
        return { ok: true, pending: true };
        """.trimIndent()
    )

    // ------------------------------------------------------------------
    // Info
    // ------------------------------------------------------------------

    fun infoScript(): String = script(
        """
        var rows = [];
        function add(label, value) { rows.push([label, String(value)]); }
        add('URL', location.href);
        add('Title', document.title || '(none)');
        add('Origin', location.origin);
        add('Ready state', document.readyState);
        add('Character set', document.characterSet || '');
        add('Content type', document.contentType || '');
        add('Doctype', document.doctype ? document.doctype.name : '(none)');
        add('Viewport', window.innerWidth + ' × ' + window.innerHeight);
        add('Device pixel ratio', window.devicePixelRatio);
        add('Screen', window.screen.width + ' × ' + window.screen.height);
        add('Language', navigator.language || '');
        add('Online', navigator.onLine ? 'yes' : 'no');
        add('Cookies enabled', navigator.cookieEnabled ? 'yes' : 'no');
        add('DOM elements', document.getElementsByTagName('*').length);
        add('Scripts', document.scripts.length);
        add('Images', document.images.length);
        add('Links', document.links.length);
        add('Forms', document.forms.length);
        add('User agent', navigator.userAgent);
        try {
          var nav = performance.getEntriesByType('navigation')[0];
          if (nav) {
            add('Navigation type', nav.type || '');
            add('DOM content loaded', Math.round(nav.domContentLoadedEventEnd) + ' ms');
            add('Page load', Math.round(nav.loadEventEnd) + ' ms');
            add('Transfer size', (nav.transferSize || 0) + ' B');
          }
        } catch (e) {}
        return { ok: true, rows: rows };
        """.trimIndent()
    )

    // ------------------------------------------------------------------
    // Payload parsing into models
    // ------------------------------------------------------------------

    fun parseTree(payload: Map<String, Any?>?): List<DomNode> {
        val raw = payload?.get("nodes") as? List<*> ?: return emptyList()
        return raw.mapNotNull { item ->
            val map = item as? Map<*, *> ?: return@mapNotNull null
            DomNode(
                id = map.int("id"),
                parentId = map.int("parent"),
                depth = map.int("depth"),
                tag = map.str("tag"),
                idAttr = map.str("idAttr"),
                className = map.str("className"),
                textPreview = map.str("text"),
                childCount = map.int("childCount"),
                hidden = map.bool("hidden")
            )
        }.filter { it.id > 0 && it.tag.isNotEmpty() }
    }

    fun parseDetail(payload: Map<String, Any?>?): ElementDetail? {
        if (!isOk(payload) || payload == null) return null
        val rect = payload["rect"] as? Map<*, *>
        return ElementDetail(
            id = payload.int("id"),
            tag = payload.str("tag"),
            idAttr = payload.str("idAttr"),
            className = payload.str("className"),
            outerHtml = payload.str("outerHtml"),
            outerHtmlTruncated = payload.bool("outerHtmlTruncated"),
            text = payload.str("text"),
            attributes = parseNameValues(payload["attributes"]).map {
                Attribute(it.first, it.second)
            },
            inlineStyle = parseStyles(payload["inlineStyle"]),
            computedStyle = parseStyles(payload["computedStyle"]),
            selector = payload.str("selector"),
            rectWidth = rect?.int("width") ?: 0,
            rectHeight = rect?.int("height") ?: 0,
            rectX = rect?.int("x") ?: 0,
            rectY = rect?.int("y") ?: 0,
            childCount = payload.int("childCount"),
            hidden = payload.bool("hidden")
        )
    }

    private fun parseNameValues(raw: Any?): List<Pair<String, String>> {
        val list = raw as? List<*> ?: return emptyList()
        return list.mapNotNull { item ->
            val map = item as? Map<*, *> ?: return@mapNotNull null
            map.str("name") to map.str("value")
        }.filter { it.first.isNotEmpty() }
    }

    private fun parseStyles(raw: Any?): List<StyleProperty> {
        val list = raw as? List<*> ?: return emptyList()
        return list.mapNotNull { item ->
            val map = item as? Map<*, *> ?: return@mapNotNull null
            StyleProperty(map.str("name"), map.str("value"), map.str("priority"))
        }.filter { it.name.isNotEmpty() }
    }

    fun parsePerformance(payload: Map<String, Any?>?): List<PerformanceEntry> {
        val raw = payload?.get("entries") as? List<*> ?: return emptyList()
        return raw.mapNotNull { item ->
            val map = item as? Map<*, *> ?: return@mapNotNull null
            PerformanceEntry(
                name = map.str("name"),
                initiatorType = map.str("initiatorType"),
                durationMs = map.long("durationMs"),
                startMs = map.long("startMs"),
                transferSize = map.long("transferSize"),
                encodedBodySize = map.long("encodedBodySize"),
                decodedBodySize = map.long("decodedBodySize"),
                responseStatus = map.int("responseStatus"),
                protocol = map.str("protocol")
            )
        }.filter { it.name.isNotEmpty() }
    }

    fun parseStorageItems(raw: Any?): List<StorageItem> {
        val list = raw as? List<*> ?: return emptyList()
        return list.mapNotNull { item ->
            val map = item as? Map<*, *> ?: return@mapNotNull null
            StorageItem(
                key = map.str("key"),
                valueLength = map.int("valueLength"),
                valuePreview = map.str("valuePreview")
            )
        }.filter { it.key.isNotEmpty() }
    }

    fun parseSources(payload: Map<String, Any?>?): List<SourceItem> {
        val raw = payload?.get("items") as? List<*> ?: return emptyList()
        return raw.mapNotNull { item ->
            val map = item as? Map<*, *> ?: return@mapNotNull null
            SourceItem(
                kind = map.str("kind"),
                label = map.str("label"),
                url = map.str("url"),
                elementId = map.int("elementId")
            )
        }.filter { it.label.isNotEmpty() }
    }

    fun parseInfoRows(payload: Map<String, Any?>?): List<Pair<String, String>> {
        val raw = payload?.get("rows") as? List<*> ?: return emptyList()
        return raw.mapNotNull { item ->
            val pair = item as? List<*> ?: return@mapNotNull null
            val label = pair.getOrNull(0) as? String ?: return@mapNotNull null
            val value = pair.getOrNull(1)?.toString() ?: ""
            label to value
        }
    }

    // ------------------------------------------------------------------
    // Pure display logic
    // ------------------------------------------------------------------

    /**
     * Rows of the element tree that stay visible when [collapsedIds] are
     * folded. [nodes] is the preorder list from [parseTree].
     */
    fun visibleTreeRows(nodes: List<DomNode>, collapsedIds: Set<Int>): List<DomNode> {
        if (collapsedIds.isEmpty()) return nodes
        val result = ArrayList<DomNode>(nodes.size)
        var hiddenBelowDepth = Int.MAX_VALUE
        for (node in nodes) {
            if (node.depth > hiddenBelowDepth) continue
            hiddenBelowDepth = Int.MAX_VALUE
            result.add(node)
            if (node.id in collapsedIds && node.childCount > 0) {
                hiddenBelowDepth = node.depth
            }
        }
        return result
    }

    /** Ancestor chain of [nodeId] (root first, node last) for breadcrumbs. */
    fun breadcrumb(nodes: List<DomNode>, nodeId: Int): List<DomNode> {
        val byId = nodes.associateBy { it.id }
        val chain = mutableListOf<DomNode>()
        var current = byId[nodeId]
        var guard = 0
        while (current != null && guard++ < 200) {
            chain.add(current)
            current = byId[current.parentId]
        }
        return chain.reversed()
    }

    fun nodeLabel(node: DomNode): String {
        val sb = StringBuilder()
        sb.append('<').append(node.tag)
        if (node.idAttr.isNotEmpty()) sb.append(" id=\"").append(node.idAttr).append('"')
        if (node.className.isNotBlank()) {
            sb.append(" class=\"").append(node.className.trim()).append('"')
        }
        sb.append('>')
        if (node.textPreview.isNotBlank() && node.childCount == 0) {
            sb.append(' ').append(node.textPreview)
        }
        return sb.toString()
    }

    fun detailTitle(detail: ElementDetail): String {
        val sb = StringBuilder(detail.tag)
        if (detail.idAttr.isNotEmpty()) sb.append('#').append(detail.idAttr)
        if (detail.className.isNotBlank()) {
            sb.append('.').append(
                detail.className.trim().split(Regex("\\s+")).take(3).joinToString(".")
            )
        }
        return sb.toString()
    }

    private val sensitiveParams = setOf(
        "token", "password", "passwd", "key", "api_key", "apikey", "auth",
        "access_token", "secret", "session", "code", "signature", "sig"
    )

    /**
     * Masks credential-bearing query values (and URL userinfo passwords) so
     * the Network/Resources lists and copied URLs never display a Jupyter or
     * API token, even on the user's own screen / in screenshots.
     */
    fun maskSensitiveUrl(url: String): String {
        var result = url
        // userinfo: scheme://user:pass@host
        val schemeEnd = result.indexOf("://")
        if (schemeEnd >= 0) {
            val authorityEnd = result.indexOf('/', schemeEnd + 3)
                .let { if (it < 0) result.length else it }
            val authority = result.substring(schemeEnd + 3, authorityEnd)
            val at = authority.lastIndexOf('@')
            if (at > 0) {
                val userInfo = authority.substring(0, at)
                val colon = userInfo.indexOf(':')
                if (colon >= 0) {
                    val masked = userInfo.substring(0, colon + 1) + "•••"
                    result = result.substring(0, schemeEnd + 3) + masked +
                        authority.substring(at) + result.substring(authorityEnd)
                }
            }
        }
        val queryStart = result.indexOf('?')
        if (queryStart < 0) return result
        val fragmentStart = result.indexOf('#', queryStart)
        val queryEnd = if (fragmentStart >= 0) fragmentStart else result.length
        val query = result.substring(queryStart + 1, queryEnd)
        if (query.isEmpty()) return result
        val maskedQuery = query.split('&').joinToString("&") { part ->
            val eq = part.indexOf('=')
            if (eq > 0 && part.substring(0, eq).lowercase() in sensitiveParams) {
                part.substring(0, eq + 1) + "•••"
            } else part
        }
        return result.substring(0, queryStart + 1) + maskedQuery + result.substring(queryEnd)
    }

    /**
     * Merges natively intercepted requests (method, main-frame flag, error
     * status — the only facts WebView reports for pass-through loads) with
     * PerformanceResourceTiming entries (real status/size/duration when the
     * WebView exposes them). Matching is by URL, count-aware so repeated
     * requests to the same URL each consume one performance entry.
     */
    fun mergeNetwork(
        intercepted: List<InterceptedRequest>,
        performance: List<PerformanceEntry>
    ): List<NetworkRow> {
        val perfByUrl = HashMap<String, ArrayDeque<PerformanceEntry>>()
        for (entry in performance) {
            perfByUrl.getOrPut(entry.name) { ArrayDeque() }.addLast(entry)
        }
        val rows = mutableListOf<NetworkRow>()
        for (request in intercepted) {
            val perf = perfByUrl[request.url]?.removeFirstOrNull()
            rows.add(
                NetworkRow(
                    url = request.url,
                    method = request.method,
                    type = perf?.initiatorType?.takeIf { it.isNotEmpty() }
                        ?: if (request.mainFrame) "document" else "",
                    status = perf?.responseStatus?.takeIf { it > 0 } ?: request.status,
                    sizeBytes = perf?.let {
                        when {
                            it.transferSize > 0 -> it.transferSize
                            it.encodedBodySize > 0 -> it.encodedBodySize
                            else -> it.decodedBodySize
                        }
                    } ?: 0L,
                    durationMs = perf?.durationMs ?: 0L,
                    error = request.error,
                    mainFrame = request.mainFrame,
                    protocol = perf?.protocol ?: ""
                )
            )
        }
        // Performance entries WebView never reported to shouldInterceptRequest
        // (e.g. some cache hits) still belong in the list.
        val leftovers = perfByUrl.values.flatMap { it }.sortedBy { it.startMs }
        for (perf in leftovers) {
            rows.add(
                NetworkRow(
                    url = perf.name,
                    method = "GET",
                    type = perf.initiatorType,
                    status = perf.responseStatus.takeIf { it > 0 },
                    sizeBytes = when {
                        perf.transferSize > 0 -> perf.transferSize
                        perf.encodedBodySize > 0 -> perf.encodedBodySize
                        else -> perf.decodedBodySize
                    },
                    durationMs = perf.durationMs,
                    error = null,
                    mainFrame = false,
                    protocol = perf.protocol
                )
            )
        }
        return rows
    }

    fun formatBytes(bytes: Long): String = when {
        bytes <= 0L -> "—"
        bytes < 1024L -> "$bytes B"
        bytes < 1024L * 1024L -> String.format(Locale.US, "%.1f KB", bytes / 1024.0)
        else -> String.format(Locale.US, "%.2f MB", bytes / (1024.0 * 1024.0))
    }

    fun formatDurationMs(ms: Long): String = when {
        ms <= 0L -> "—"
        ms < 1000L -> "$ms ms"
        else -> String.format(Locale.US, "%.2f s", ms / 1000.0)
    }

    /** File name part of a URL for compact list rows. */
    fun urlFileName(url: String): String {
        val noQuery = url.substringBefore('?').substringBefore('#').trimEnd('/')
        val afterScheme = noQuery.substringAfter("://", noQuery)
        if (!afterScheme.contains('/')) return noQuery
        val name = noQuery.substringAfterLast('/')
        return name.ifEmpty { noQuery }
    }

    // ------------------------------------------------------------------
    // Input validation for edit dialogs
    // ------------------------------------------------------------------

    /** HTML attribute names: no whitespace, quotes, `<`, `>`, `/` or `=`. */
    fun isValidAttributeName(name: String): Boolean {
        val value = name.trim()
        if (value.isEmpty() || value.length > 128) return false
        return value.none { it.isWhitespace() || it in "\"'<>/=`" }
    }

    /** CSS property names, including `--custom` properties. */
    fun isValidStyleProperty(name: String): Boolean {
        val value = name.trim()
        if (value.isEmpty() || value.length > 128) return false
        if (value.startsWith("--")) {
            return value.length > 2 &&
                value.drop(2).all { it.isLetterOrDigit() || it == '-' || it == '_' }
        }
        val body = value.removePrefix("-")
        return body.isNotEmpty() && body[0].isLetter() &&
            body.all { it.isLetterOrDigit() || it == '-' }
    }

    /** Cookie names per RFC 6265 token rules (simplified). */
    fun isValidCookieName(name: String): Boolean {
        val value = name.trim()
        if (value.isEmpty() || value.length > 256) return false
        return value.none {
            it.isWhitespace() || it.code < 0x20 || it.code == 0x7F ||
                it in "()<>@,;:\\\"/[]?={}"
        }
    }

    // ------------------------------------------------------------------
    // Snippets persistence format (app-private SharedPreferences JSON)
    // ------------------------------------------------------------------

    fun serializeSnippets(snippets: List<Snippet>): String =
        MiniJson.stringify(
            snippets.map {
                mapOf<String, Any?>(
                    "id" to it.id,
                    "name" to it.name,
                    "code" to it.code,
                    "updatedMs" to it.updatedMs.toDouble()
                )
            }
        )

    fun parseSnippets(json: String?): List<Snippet> {
        if (json.isNullOrBlank()) return emptyList()
        val raw = MiniJson.parseOrNull(json) as? List<*> ?: return emptyList()
        return raw.mapNotNull { item ->
            val map = item as? Map<*, *> ?: return@mapNotNull null
            val name = map.str("name")
            val code = map.str("code")
            if (name.isBlank()) return@mapNotNull null
            Snippet(
                id = map.str("id").ifBlank { name },
                name = name,
                code = code,
                updatedMs = map.long("updatedMs")
            )
        }
    }
}

// ----------------------------------------------------------------------
// Models
// ----------------------------------------------------------------------

data class DomNode(
    val id: Int,
    val parentId: Int,
    val depth: Int,
    val tag: String,
    val idAttr: String,
    val className: String,
    val textPreview: String,
    val childCount: Int,
    val hidden: Boolean
)

data class Attribute(val name: String, val value: String)

data class StyleProperty(val name: String, val value: String, val priority: String = "")

data class ElementDetail(
    val id: Int,
    val tag: String,
    val idAttr: String,
    val className: String,
    val outerHtml: String,
    val outerHtmlTruncated: Boolean,
    val text: String,
    val attributes: List<Attribute>,
    val inlineStyle: List<StyleProperty>,
    val computedStyle: List<StyleProperty>,
    val selector: String,
    val rectX: Int,
    val rectY: Int,
    val rectWidth: Int,
    val rectHeight: Int,
    val childCount: Int,
    val hidden: Boolean
)

/** One page console message, captured per tab by the activity. */
data class ConsoleEntry(
    val level: String,
    val message: String,
    val source: String,
    val line: Int,
    val timeMs: Long
)

/** A request observed natively via WebViewClient.shouldInterceptRequest. */
data class InterceptedRequest(
    val url: String,
    val method: String,
    val mainFrame: Boolean,
    val startMs: Long,
    var status: Int? = null,
    var error: String? = null
)

data class PerformanceEntry(
    val name: String,
    val initiatorType: String,
    val durationMs: Long,
    val startMs: Long,
    val transferSize: Long,
    val encodedBodySize: Long,
    val decodedBodySize: Long,
    val responseStatus: Int,
    val protocol: String
)

data class NetworkRow(
    val url: String,
    val method: String,
    val type: String,
    val status: Int?,
    val sizeBytes: Long,
    val durationMs: Long,
    val error: String?,
    val mainFrame: Boolean,
    val protocol: String
)

data class StorageItem(
    val key: String,
    val valueLength: Int,
    val valuePreview: String
)

data class SourceItem(
    val kind: String,
    val label: String,
    val url: String,
    val elementId: Int
)

data class Snippet(
    val id: String,
    val name: String,
    val code: String,
    val updatedMs: Long
)

// ----------------------------------------------------------------------
// Map access helpers for parsed payloads
// ----------------------------------------------------------------------

internal fun Map<*, *>.str(key: String): String = this[key] as? String ?: ""

internal fun Map<*, *>.int(key: String): Int =
    (this[key] as? Number)?.toInt() ?: 0

internal fun Map<*, *>.long(key: String): Long =
    (this[key] as? Number)?.toLong() ?: 0L

internal fun Map<*, *>.bool(key: String): Boolean = this[key] == true

// ----------------------------------------------------------------------
// Minimal JSON reader/writer (no Android org.json, so it unit-tests on JVM)
// ----------------------------------------------------------------------

object MiniJson {

    fun parseOrNull(text: String): Any? = try {
        val parser = Parser(text)
        val value = parser.parseValue(0)
        parser.skipWhitespace()
        if (parser.atEnd()) value else null
    } catch (e: Exception) {
        null
    }

    fun stringify(value: Any?): String {
        val sb = StringBuilder()
        writeValue(sb, value)
        return sb.toString()
    }

    private fun writeValue(sb: StringBuilder, value: Any?) {
        when (value) {
            null -> sb.append("null")
            is String -> sb.append(DevToolsJs.jsString(value))
            is Boolean -> sb.append(value.toString())
            is Number -> {
                val d = value.toDouble()
                if (d.isNaN() || d.isInfinite()) sb.append("null")
                else if (d == d.toLong().toDouble() && kotlin.math.abs(d) < 1e15) {
                    sb.append(d.toLong().toString())
                } else sb.append(d.toString())
            }
            is Map<*, *> -> {
                sb.append('{')
                var first = true
                for ((k, v) in value) {
                    if (!first) sb.append(',')
                    first = false
                    sb.append(DevToolsJs.jsString(k.toString()))
                    sb.append(':')
                    writeValue(sb, v)
                }
                sb.append('}')
            }
            is List<*> -> {
                sb.append('[')
                value.forEachIndexed { index, item ->
                    if (index > 0) sb.append(',')
                    writeValue(sb, item)
                }
                sb.append(']')
            }
            else -> sb.append(DevToolsJs.jsString(value.toString()))
        }
    }

    private class Parser(private val text: String) {
        private var pos = 0

        fun atEnd(): Boolean = pos >= text.length

        fun skipWhitespace() {
            while (pos < text.length && text[pos] in " \t\n\r") pos++
        }

        fun parseValue(depth: Int): Any? {
            if (depth > 200) throw IllegalArgumentException("JSON too deep")
            skipWhitespace()
            if (atEnd()) throw IllegalArgumentException("Unexpected end of JSON")
            return when (text[pos]) {
                '{' -> parseObject(depth)
                '[' -> parseArray(depth)
                '"' -> parseString()
                't' -> parseLiteral("true", true)
                'f' -> parseLiteral("false", false)
                'n' -> parseLiteral("null", null)
                else -> parseNumber()
            }
        }

        private fun parseObject(depth: Int): Map<String, Any?> {
            expect('{')
            val map = LinkedHashMap<String, Any?>()
            skipWhitespace()
            if (consume('}')) return map
            while (true) {
                skipWhitespace()
                val key = parseString()
                skipWhitespace()
                expect(':')
                map[key] = parseValue(depth + 1)
                skipWhitespace()
                if (consume('}')) return map
                expect(',')
            }
        }

        private fun parseArray(depth: Int): List<Any?> {
            expect('[')
            val list = mutableListOf<Any?>()
            skipWhitespace()
            if (consume(']')) return list
            while (true) {
                list.add(parseValue(depth + 1))
                skipWhitespace()
                if (consume(']')) return list
                expect(',')
            }
        }

        private fun parseString(): String {
            expect('"')
            val sb = StringBuilder()
            while (pos < text.length) {
                val ch = text[pos++]
                when (ch) {
                    '"' -> return sb.toString()
                    '\\' -> {
                        if (pos >= text.length) break
                        when (val esc = text[pos++]) {
                            '"' -> sb.append('"')
                            '\\' -> sb.append('\\')
                            '/' -> sb.append('/')
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000C')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> {
                                if (pos + 4 > text.length) {
                                    throw IllegalArgumentException("Bad \\u escape")
                                }
                                val hex = text.substring(pos, pos + 4)
                                pos += 4
                                sb.append(
                                    hex.toIntOrNull(16)?.toChar()
                                        ?: throw IllegalArgumentException("Bad \\u escape")
                                )
                            }
                            else -> throw IllegalArgumentException("Bad escape: $esc")
                        }
                    }
                    else -> sb.append(ch)
                }
            }
            throw IllegalArgumentException("Unterminated string")
        }

        private fun parseLiteral(word: String, value: Any?): Any? {
            if (!text.startsWith(word, pos)) {
                throw IllegalArgumentException("Bad literal at $pos")
            }
            pos += word.length
            return value
        }

        private fun parseNumber(): Double {
            val start = pos
            if (pos < text.length && text[pos] == '-') pos++
            while (pos < text.length && text[pos].isDigit()) pos++
            if (pos < text.length && text[pos] == '.') {
                pos++
                while (pos < text.length && text[pos].isDigit()) pos++
            }
            if (pos < text.length && (text[pos] == 'e' || text[pos] == 'E')) {
                pos++
                if (pos < text.length && (text[pos] == '+' || text[pos] == '-')) pos++
                while (pos < text.length && text[pos].isDigit()) pos++
            }
            if (start == pos) throw IllegalArgumentException("Bad value at $pos")
            return text.substring(start, pos).toDoubleOrNull()
                ?: throw IllegalArgumentException("Bad number at $start")
        }

        private fun expect(ch: Char) {
            if (pos >= text.length || text[pos] != ch) {
                throw IllegalArgumentException("Expected '$ch' at $pos")
            }
            pos++
        }

        private fun consume(ch: Char): Boolean {
            if (pos < text.length && text[pos] == ch) {
                pos++
                return true
            }
            return false
        }
    }
}
