package com.suwattekit

import com.dokar.quickjs.QuickJs
import com.dokar.quickjs.binding.function
import org.json.JSONArray
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * Lightweight Jsoup-backed `cheerio` bridge for QuickJS.
 * Enables Paperback 0.8 (and 0.9) extensions that call `cheerio.load(html)`
 * to use standard jQuery/cheerio selectors and traversal without bundling cheerio.js.
 */
internal class JsoupCheerioBridge {
    private val nextId = AtomicInteger(1)
    private val elements = ConcurrentHashMap<Int, Element>()

    private fun store(el: Element): Int {
        val id = nextId.getAndIncrement()
        elements[id] = el
        return id
    }

    private fun parseIds(idsJson: String): List<Element> {
        val arr = JSONArray(idsJson)
        val out = ArrayList<Element>(arr.length())
        for (i in 0 until arr.length()) {
            elements[arr.optInt(i)]?.let { out.add(it) }
        }
        return out
    }

    private fun toIdJson(list: Collection<Element>): String {
        val arr = JSONArray()
        for (el in list) {
            arr.put(store(el))
        }
        return arr.toString()
    }

    fun install(qjs: QuickJs) {
        qjs.function("__pb_cheerio_load") { args ->
            val html = args.getOrNull(0)?.toString().orEmpty()
            val doc = Jsoup.parse(html)
            store(doc)
        }

        qjs.function("__pb_cheerio_find") { args ->
            val idsJson = args.getOrNull(0)?.toString() ?: "[]"
            val selector = args.getOrNull(1)?.toString().orEmpty()
            if (selector.isBlank()) return@function "[]"
            val matched = LinkedHashSet<Element>()
            for (el in parseIds(idsJson)) {
                runCatching { el.select(selector) }.getOrNull()?.let { matched.addAll(it) }
            }
            toIdJson(matched)
        }

        qjs.function("__pb_cheerio_filter") { args ->
            val idsJson = args.getOrNull(0)?.toString() ?: "[]"
            val selector = args.getOrNull(1)?.toString().orEmpty()
            val filtered = parseIds(idsJson).filter { el ->
                runCatching { el.`is`(selector) }.getOrDefault(false)
            }
            toIdJson(filtered)
        }

        qjs.function("__pb_cheerio_not") { args ->
            val idsJson = args.getOrNull(0)?.toString() ?: "[]"
            val selector = args.getOrNull(1)?.toString().orEmpty()
            val filtered = parseIds(idsJson).filter { el ->
                !runCatching { el.`is`(selector) }.getOrDefault(false)
            }
            toIdJson(filtered)
        }

        qjs.function("__pb_cheerio_closest") { args ->
            val idsJson = args.getOrNull(0)?.toString() ?: "[]"
            val selector = args.getOrNull(1)?.toString().orEmpty()
            val matched = LinkedHashSet<Element>()
            for (el in parseIds(idsJson)) {
                runCatching { el.closest(selector) }.getOrNull()?.let { matched.add(it) }
            }
            toIdJson(matched)
        }

        qjs.function("__pb_cheerio_parent") { args ->
            val idsJson = args.getOrNull(0)?.toString() ?: "[]"
            val selector = args.getOrNull(1)?.toString().orEmpty()
            val matched = LinkedHashSet<Element>()
            for (el in parseIds(idsJson)) {
                val p = el.parent() ?: continue
                if (selector.isBlank() || runCatching { p.`is`(selector) }.getOrDefault(false)) {
                    matched.add(p)
                }
            }
            toIdJson(matched)
        }

        qjs.function("__pb_cheerio_parents") { args ->
            val idsJson = args.getOrNull(0)?.toString() ?: "[]"
            val selector = args.getOrNull(1)?.toString().orEmpty()
            val matched = LinkedHashSet<Element>()
            for (el in parseIds(idsJson)) {
                for (p in el.parents()) {
                    if (selector.isBlank() || runCatching { p.`is`(selector) }.getOrDefault(false)) {
                        matched.add(p)
                    }
                }
            }
            toIdJson(matched)
        }

        qjs.function("__pb_cheerio_children") { args ->
            val idsJson = args.getOrNull(0)?.toString() ?: "[]"
            val selector = args.getOrNull(1)?.toString().orEmpty()
            val matched = LinkedHashSet<Element>()
            for (el in parseIds(idsJson)) {
                for (c in el.children()) {
                    if (selector.isBlank() || runCatching { c.`is`(selector) }.getOrDefault(false)) {
                        matched.add(c)
                    }
                }
            }
            toIdJson(matched)
        }

        qjs.function("__pb_cheerio_next") { args ->
            val idsJson = args.getOrNull(0)?.toString() ?: "[]"
            val selector = args.getOrNull(1)?.toString().orEmpty()
            val matched = LinkedHashSet<Element>()
            for (el in parseIds(idsJson)) {
                val n = el.nextElementSibling() ?: continue
                if (selector.isBlank() || runCatching { n.`is`(selector) }.getOrDefault(false)) {
                    matched.add(n)
                }
            }
            toIdJson(matched)
        }

        qjs.function("__pb_cheerio_prev") { args ->
            val idsJson = args.getOrNull(0)?.toString() ?: "[]"
            val selector = args.getOrNull(1)?.toString().orEmpty()
            val matched = LinkedHashSet<Element>()
            for (el in parseIds(idsJson)) {
                val p = el.previousElementSibling() ?: continue
                if (selector.isBlank() || runCatching { p.`is`(selector) }.getOrDefault(false)) {
                    matched.add(p)
                }
            }
            toIdJson(matched)
        }

        qjs.function("__pb_cheerio_siblings") { args ->
            val idsJson = args.getOrNull(0)?.toString() ?: "[]"
            val selector = args.getOrNull(1)?.toString().orEmpty()
            val matched = LinkedHashSet<Element>()
            for (el in parseIds(idsJson)) {
                for (s in el.siblingElements()) {
                    if (selector.isBlank() || runCatching { s.`is`(selector) }.getOrDefault(false)) {
                        matched.add(s)
                    }
                }
            }
            toIdJson(matched)
        }

        qjs.function("__pb_cheerio_text") { args ->
            val idsJson = args.getOrNull(0)?.toString() ?: "[]"
            parseIds(idsJson).joinToString("") { it.text() }
        }

        qjs.function("__pb_cheerio_html") { args ->
            val idsJson = args.getOrNull(0)?.toString() ?: "[]"
            parseIds(idsJson).firstOrNull()?.html()
        }

        qjs.function("__pb_cheerio_outerHtml") { args ->
            val idsJson = args.getOrNull(0)?.toString() ?: "[]"
            parseIds(idsJson).joinToString("") { it.outerHtml() }
        }

        qjs.function("__pb_cheerio_attr") { args ->
            val idsJson = args.getOrNull(0)?.toString() ?: "[]"
            val name = args.getOrNull(1)?.toString().orEmpty()
            val el = parseIds(idsJson).firstOrNull() ?: return@function null
            if (el.hasAttr(name)) el.attr(name) else null
        }

        qjs.function("__pb_cheerio_setAttr") { args ->
            val idsJson = args.getOrNull(0)?.toString() ?: "[]"
            val name = args.getOrNull(1)?.toString().orEmpty()
            val value = args.getOrNull(2)?.toString().orEmpty()
            parseIds(idsJson).forEach { it.attr(name, value) }
            null
        }

        qjs.function("__pb_cheerio_hasClass") { args ->
            val idsJson = args.getOrNull(0)?.toString() ?: "[]"
            val cls = args.getOrNull(1)?.toString().orEmpty()
            parseIds(idsJson).any { it.hasClass(cls) }
        }

        qjs.function("__pb_cheerio_is") { args ->
            val idsJson = args.getOrNull(0)?.toString() ?: "[]"
            val sel = args.getOrNull(1)?.toString().orEmpty()
            parseIds(idsJson).any { runCatching { it.`is`(sel) }.getOrDefault(false) }
        }

        qjs.function("__pb_cheerio_tagName") { args ->
            val idsJson = args.getOrNull(0)?.toString() ?: "[]"
            parseIds(idsJson).firstOrNull()?.tagName()
        }
    }

    companion object {
        val CHEERIO_JS_SHIM = """
            (function() {
                function CheerioSelection(ids, rootDocId) {
                    this.__ids = Array.isArray(ids) ? ids : [];
                    this.__rootDocId = rootDocId;
                    this.length = this.__ids.length;
                    for (var i = 0; i < this.__ids.length; i++) {
                        this[i] = { __pbElId: this.__ids[i], name: undefined };
                    }
                }
                CheerioSelection.prototype._wrap = function(ids) {
                    return new CheerioSelection(ids, this.__rootDocId);
                };
                CheerioSelection.prototype.find = function(sel) {
                    if (!sel) return this._wrap([]);
                    return this._wrap(JSON.parse(__pb_cheerio_find(JSON.stringify(this.__ids), String(sel))));
                };
                CheerioSelection.prototype.filter = function(sel) {
                    if (typeof sel === 'function') {
                        var out = [];
                        for (var i = 0; i < this.__ids.length; i++) {
                            var elObj = { __pbElId: this.__ids[i] };
                            if (sel.call(elObj, i, elObj)) out.push(this.__ids[i]);
                        }
                        return this._wrap(out);
                    }
                    return this._wrap(JSON.parse(__pb_cheerio_filter(JSON.stringify(this.__ids), String(sel || ''))));
                };
                CheerioSelection.prototype.not = function(sel) {
                    return this._wrap(JSON.parse(__pb_cheerio_not(JSON.stringify(this.__ids), String(sel || ''))));
                };
                CheerioSelection.prototype.closest = function(sel) {
                    return this._wrap(JSON.parse(__pb_cheerio_closest(JSON.stringify(this.__ids), String(sel || ''))));
                };
                CheerioSelection.prototype.parent = function(sel) {
                    return this._wrap(JSON.parse(__pb_cheerio_parent(JSON.stringify(this.__ids), String(sel || ''))));
                };
                CheerioSelection.prototype.parents = function(sel) {
                    return this._wrap(JSON.parse(__pb_cheerio_parents(JSON.stringify(this.__ids), String(sel || ''))));
                };
                CheerioSelection.prototype.children = function(sel) {
                    return this._wrap(JSON.parse(__pb_cheerio_children(JSON.stringify(this.__ids), String(sel || ''))));
                };
                CheerioSelection.prototype.next = function(sel) {
                    return this._wrap(JSON.parse(__pb_cheerio_next(JSON.stringify(this.__ids), String(sel || ''))));
                };
                CheerioSelection.prototype.prev = function(sel) {
                    return this._wrap(JSON.parse(__pb_cheerio_prev(JSON.stringify(this.__ids), String(sel || ''))));
                };
                CheerioSelection.prototype.siblings = function(sel) {
                    return this._wrap(JSON.parse(__pb_cheerio_siblings(JSON.stringify(this.__ids), String(sel || ''))));
                };
                CheerioSelection.prototype.first = function() {
                    return this._wrap(this.__ids.length > 0 ? [this.__ids[0]] : []);
                };
                CheerioSelection.prototype.last = function() {
                    return this._wrap(this.__ids.length > 0 ? [this.__ids[this.__ids.length - 1]] : []);
                };
                CheerioSelection.prototype.eq = function(idx) {
                    var i = idx < 0 ? this.__ids.length + idx : idx;
                    return this._wrap(i >= 0 && i < this.__ids.length ? [this.__ids[i]] : []);
                };
                CheerioSelection.prototype.get = function(idx) {
                    if (idx === undefined) {
                        return this.__ids.map(function(id) { return { __pbElId: id }; });
                    }
                    var i = idx < 0 ? this.__ids.length + idx : idx;
                    return i >= 0 && i < this.__ids.length ? { __pbElId: this.__ids[i] } : undefined;
                };
                CheerioSelection.prototype.toArray = function() {
                    return this.get();
                };
                CheerioSelection.prototype.each = function(fn) {
                    for (var i = 0; i < this.__ids.length; i++) {
                        var elObj = { __pbElId: this.__ids[i] };
                        if (fn.call(elObj, i, elObj) === false) break;
                    }
                    return this;
                };
                CheerioSelection.prototype.map = function(fn) {
                    var res = [];
                    for (var i = 0; i < this.__ids.length; i++) {
                        var elObj = { __pbElId: this.__ids[i] };
                        var val = fn.call(elObj, i, elObj);
                        if (val !== null && val !== undefined) res.push(val);
                    }
                    var sel = this._wrap([]);
                    sel.get = function(idx) { return idx === undefined ? res : res[idx]; };
                    sel.toArray = function() { return res; };
                    return sel;
                };
                CheerioSelection.prototype.text = function() {
                    return __pb_cheerio_text(JSON.stringify(this.__ids)) || '';
                };
                CheerioSelection.prototype.html = function() {
                    return __pb_cheerio_html(JSON.stringify(this.__ids));
                };
                CheerioSelection.prototype.attr = function(name, val) {
                    if (val !== undefined) {
                        __pb_cheerio_setAttr(JSON.stringify(this.__ids), String(name), String(val));
                        return this;
                    }
                    var v = __pb_cheerio_attr(JSON.stringify(this.__ids), String(name));
                    return v === null ? undefined : v;
                };
                CheerioSelection.prototype.prop = function(name) {
                    if (name === 'tagName') return __pb_cheerio_tagName(JSON.stringify(this.__ids));
                    return this.attr(name);
                };
                CheerioSelection.prototype.data = function(name) {
                    return name === undefined ? {} : this.attr('data-' + name);
                };
                CheerioSelection.prototype.val = function() {
                    return this.attr('value') || '';
                };
                CheerioSelection.prototype.hasClass = function(cls) {
                    return Boolean(__pb_cheerio_hasClass(JSON.stringify(this.__ids), String(cls)));
                };
                CheerioSelection.prototype.is = function(sel) {
                    return Boolean(__pb_cheerio_is(JSON.stringify(this.__ids), String(sel)));
                };
                CheerioSelection.prototype.trim = function() {
                    return this.text().trim();
                };
                CheerioSelection.prototype[Symbol.iterator] = function() {
                    var i = 0, ids = this.__ids;
                    return {
                        next: function() {
                            return i < ids.length ? { value: { __pbElId: ids[i++] }, done: false } : { done: true };
                        }
                    };
                };

                function createCheerioRoot(html) {
                    var docId = __pb_cheerio_load(String(html || ''));
                    var $ = function(selector, context) {
                        if (!selector) return new CheerioSelection([], docId);
                        if (typeof selector === 'object') {
                            if (selector.__ids) return selector;
                            if (selector.__pbElId !== undefined) return new CheerioSelection([selector.__pbElId], docId);
                            return new CheerioSelection([], docId);
                        }
                        var ctxIds = [docId];
                        if (context) {
                            if (typeof context === 'string') {
                                ctxIds = JSON.parse(__pb_cheerio_find(JSON.stringify([docId]), context));
                            } else if (context.__ids) {
                                ctxIds = context.__ids;
                            } else if (context.__pbElId !== undefined) {
                                ctxIds = [context.__pbElId];
                            }
                        }
                        var found = JSON.parse(__pb_cheerio_find(JSON.stringify(ctxIds), String(selector)));
                        return new CheerioSelection(found, docId);
                    };
                    $.html = function(sel) {
                        if (sel) return $(sel).html() || '';
                        return __pb_cheerio_outerHtml(JSON.stringify([docId])) || '';
                    };
                    $.text = function(sel) {
                        return sel ? $(sel).text() : (__pb_cheerio_text(JSON.stringify([docId])) || '');
                    };
                    $.root = function() {
                        return new CheerioSelection([docId], docId);
                    };
                    return $;
                }

                globalThis.cheerio = {
                    load: function(html) {
                        return createCheerioRoot(html);
                    }
                };
            })();
        """.trimIndent()
    }
}

