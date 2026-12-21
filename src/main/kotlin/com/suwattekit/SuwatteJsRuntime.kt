package com.suwattekit

import com.dokar.quickjs.QuickJs
import com.dokar.quickjs.binding.asyncFunction
import com.dokar.quickjs.binding.function
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.Headers.Companion.toHeaders
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.Closeable
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Structured exception thrown when a Suwatte extension fails during bootstrap, execution, or timeout.
 */
class SuwatteRuntimeException(
    val sourceId: String,
    message: String,
    cause: Throwable? = null
) : RuntimeException("[$sourceId] $message", cause)

/**
 * Sandboxed QuickJS runtime that executes Suwatte `.stt` JavaScript extension bundles
 * (`SourcePackage`) and exposes a clean Kotlin suspend API over `Delegate`.
 */
class SuwatteJsRuntime(
    val sourceInfo: SuwatteCatalogSource,
    private val scriptContent: String,
    private val httpClient: OkHttpClient = defaultHttpClient,
    private val objectStore: MutableMap<String, String> = ConcurrentHashMap(),
    private val secureStore: MutableMap<String, String> = ConcurrentHashMap(),
    private val isSafeModeEnabled: Boolean = false,
    private val webViewBridge: SuwatteWebViewBridge? = null,
    private val callTimeoutMs: Long = DEFAULT_CALL_TIMEOUT_MS
) : Closeable {

    private var executor = newVmExecutor()
    private var vmDispatcher = executor.asCoroutineDispatcher()
    private val vmMutex = Mutex()
    private var qjsInstance: QuickJs? = null
    private var isBootstrapped = false

    private fun newVmExecutor() = Executors.newSingleThreadExecutor { r ->
        Thread(r, "suwatte-qjs-${sourceInfo.id}").apply { isDaemon = true }
    }

    override fun close() {
        runCatching { qjsInstance?.close() }
        qjsInstance = null
        isBootstrapped = false
        runCatching { vmDispatcher.close() }
        runCatching { executor.shutdownNow() }
    }

    /**
     * Returns source configuration from `getConfiguration()` (falling back to catalog config).
     */
    suspend fun getConfiguration(): SuwatteSourceConfiguration {
        val raw = runDelegateCall(
            """
            (async () => {
                let cfg = null;
                if (typeof __sk_delegate.getConfiguration === 'function') {
                    cfg = await __sk_delegate.getConfiguration();
                } else if (typeof SourcePackage !== 'undefined' && SourcePackage.SourceConfiguration) {
                    cfg = SourcePackage.SourceConfiguration;
                }
                return JSON.stringify(cfg || {});
            })()
            """.trimIndent()
        )
        return parseConfiguration(raw) ?: sourceInfo.config ?: SuwatteSourceConfiguration()
    }

    /**
     * Checks whether the source is ready to browse/search (`getSetupState()`).
     */
    suspend fun getSetupState(): SuwatteSetupState {
        val raw = runDelegateCall(
            """
            (async () => {
                if (typeof __sk_delegate.getSetupState === 'function') {
                    const res = await __sk_delegate.getSetupState();
                    return JSON.stringify(res || { ready: true });
                }
                return JSON.stringify({ ready: true });
            })()
            """.trimIndent()
        )
        val obj = runCatching { JSONObject(raw) }.getOrNull() ?: return SuwatteSetupState()
        return SuwatteSetupState(
            ready = obj.optBoolean("ready", true),
            message = obj.optString("message").takeIf { it.isNotBlank() && it != "null" }
        )
    }

    /**
     * Fetches the home page feeds (`getHomePage()`).
     */
    suspend fun getHomePage(): SuwatteHomePage {
        val raw = runDelegateCall(
            """
            (async () => {
                if (typeof __sk_delegate.getHomePage === 'function') {
                    const res = await __sk_delegate.getHomePage();
                    return JSON.stringify(res || { feeds: [] });
                }
                return JSON.stringify({ feeds: [] });
            })()
            """.trimIndent()
        )
        return parseHomePage(raw)
    }

    /**
     * Fetches a paged item list for a feed/list (`getItemList(request, page)`).
     */
    suspend fun getItemList(request: SuwatteItemListRequest, page: Int = 1): SuwattePagedItemList {
        val reqObj = JSONObject().apply {
            if (request.key != null) put("key", request.key)
            if (request.sort != null) {
                put("sort", JSONObject().apply {
                    put("key", request.sort.key)
                    if (request.sort.ascending != null) put("ascending", request.sort.ascending)
                })
            }
            if (request.disableSorting != null) put("disableSorting", request.disableSorting)
        }
        val raw = runDelegateCall(
            """
            (async () => {
                if (typeof __sk_delegate.getItemList === 'function') {
                    const res = await __sk_delegate.getItemList($reqObj, $page);
                    return JSON.stringify(__sk_normalizePagedItemList(res));
                }
                return JSON.stringify({ items: [], isLastPage: true });
            })()
            """.trimIndent()
        )
        return parsePagedItemList(raw)
    }

    /**
     * Fetches a custom item page (`getItemPage(key, page)`).
     */
    suspend fun getItemPage(key: String, page: Int = 1): SuwatteItemPageResponse {
        val keyJson = JSONObject.quote(key)
        val raw = runDelegateCall(
            """
            (async () => {
                if (typeof __sk_delegate.getItemPage === 'function') {
                    const res = await __sk_delegate.getItemPage($keyJson, $page);
                    return JSON.stringify(res || { sections: [], isLastPage: true });
                }
                return JSON.stringify({ sections: [], isLastPage: true });
            })()
            """.trimIndent()
        )
        return parseItemPageResponse(raw)
    }

    /**
     * Resolves items for a lazy section on an item page (`getPageSectionItems(sectionKey, pageKey)`).
     */
    suspend fun getPageSectionItems(sectionKey: String, pageKey: String): List<SuwatteItem> {
        val secJson = JSONObject.quote(sectionKey)
        val pageJson = JSONObject.quote(pageKey)
        val raw = runDelegateCall(
            """
            (async () => {
                if (typeof __sk_delegate.getPageSectionItems === 'function') {
                    const res = await __sk_delegate.getPageSectionItems($secJson, $pageJson);
                    return JSON.stringify((res || []).map(__sk_normalizeItem));
                }
                return '[]';
            })()
            """.trimIndent()
        )
        return parseItemsArray(JSONArray(raw))
    }

    /**
     * Searches the source (`getSearchResults(request, page)`).
     */
    suspend fun getSearchResults(
        request: SuwatteSearchRequest,
        page: Int = 1
    ): SuwattePagedItemList {
        val reqObj = JSONObject().apply {
            if (request.query != null) put("query", request.query)
            if (request.scopeId != null) put("scopeId", request.scopeId)
            if (request.sort != null) {
                put("sort", JSONObject().apply {
                    put("key", request.sort.key)
                    if (request.sort.ascending != null) put("ascending", request.sort.ascending)
                })
            }
            if (request.filters.isNotEmpty()) {
                val filtersObj = JSONObject()
                for ((k, v) in request.filters) {
                    when (v) {
                        is SuwatteFilterValue.Toggle -> filtersObj.put(k, v.value)
                        is SuwatteFilterValue.Picker -> filtersObj.put(k, v.optionId)
                        is SuwatteFilterValue.Text -> filtersObj.put(k, v.value)
                        is SuwatteFilterValue.Select -> filtersObj.put(
                            k,
                            JSONObject().apply {
                                put("include", JSONArray(v.include))
                                put("exclude", JSONArray(v.exclude))
                            }
                        )
                    }
                }
                put("filters", filtersObj)
            }
        }
        val raw = runDelegateCall(
            """
            (async () => {
                if (typeof __sk_delegate.getSearchResults === 'function') {
                    const res = await __sk_delegate.getSearchResults($reqObj, $page);
                    return JSON.stringify(__sk_normalizePagedItemList(res));
                }
                return JSON.stringify({ items: [], isLastPage: true });
            })()
            """.trimIndent()
        )
        return parsePagedItemList(raw)
    }

    /**
     * Convenience overload for simple keyword search.
     */
    suspend fun search(query: String, page: Int = 1): SuwattePagedItemList =
        getSearchResults(SuwatteSearchRequest(query = query), page)

    /**
     * Fetches sort options (`getSortOptions()`).
     */
    suspend fun getSortOptions(): SuwatteSortOptions {
        val raw = runDelegateCall(
            """
            (async () => {
                if (typeof __sk_delegate.getSortOptions === 'function') {
                    const res = await __sk_delegate.getSortOptions();
                    return JSON.stringify(res || { options: [] });
                }
                return JSON.stringify({ options: [] });
            })()
            """.trimIndent()
        )
        return parseSortOptions(raw)
    }

    /**
     * Fetches search filters (`getSearchFilters()`).
     */
    suspend fun getSearchFilters(): List<SuwatteSearchFilter> {
        val raw = runDelegateCall(
            """
            (async () => {
                if (typeof __sk_delegate.getSearchFilters === 'function') {
                    const res = await __sk_delegate.getSearchFilters();
                    return JSON.stringify(__sk_normalizeFilters(res || []));
                }
                return '[]';
            })()
            """.trimIndent()
        )
        return parseSearchFilters(raw)
    }

    /**
     * Fetches search scopes (`getSearchScopes()`).
     */
    suspend fun getSearchScopes(): SuwatteSearchScopes? {
        val raw = runDelegateCall(
            """
            (async () => {
                if (typeof __sk_delegate.getSearchScopes === 'function') {
                    const res = await __sk_delegate.getSearchScopes();
                    return JSON.stringify(res || null);
                }
                return 'null';
            })()
            """.trimIndent()
        )
        if (raw == "null") return null
        val obj = JSONObject(raw)
        val scopesArr = obj.optJSONArray("scopes") ?: JSONArray()
        val scopes = buildList {
            for (i in 0 until scopesArr.length()) {
                val s = scopesArr.optJSONObject(i) ?: continue
                val setupObj = s.optJSONObject("setupState")
                add(
                    SuwatteSearchScope(
                        id = s.optString("id"),
                        title = s.optString("title"),
                        supportsQuery = s.optBoolean("supportsQuery", true),
                        setupState = setupObj?.let {
                            SuwatteSetupState(
                                ready = it.optBoolean("ready", true),
                                message = it.optString("message").takeIf { m -> m.isNotBlank() && m != "null" }
                            )
                        }
                    )
                )
            }
        }
        return SuwatteSearchScopes(
            defaultScopeId = obj.optString("defaultScopeId"),
            scopes = scopes
        )
    }

    /**
     * Fetches filters & sort options for a specific search scope (`getSearchOptions(scopeId)`).
     */
    suspend fun getSearchOptions(scopeId: String): SuwatteSearchOptions {
        val scopeJson = JSONObject.quote(scopeId)
        val raw = runDelegateCall(
            """
            (async () => {
                if (typeof __sk_delegate.getSearchOptions === 'function') {
                    const res = await __sk_delegate.getSearchOptions($scopeJson);
                    return JSON.stringify({
                        filters: __sk_normalizeFilters((res && res.filters) || []),
                        sortOptions: (res && res.sortOptions) || null
                    });
                }
                return JSON.stringify({ filters: [], sortOptions: null });
            })()
            """.trimIndent()
        )
        val obj = JSONObject(raw)
        val filters = parseSearchFilters((obj.optJSONArray("filters") ?: JSONArray()).toString())
        val sortObj = obj.optJSONObject("sortOptions")
        return SuwatteSearchOptions(
            filters = filters,
            sortOptions = sortObj?.let { parseSortOptions(it.toString()) }
        )
    }

    /**
     * Fetches full title details (`getContent(contentId)`).
     */
    suspend fun getContent(contentId: String): SuwatteContent {
        val idJson = JSONObject.quote(contentId)
        val raw = runDelegateCall(
            """
            (async () => {
                const res = await __sk_delegate.getContent($idJson);
                return JSON.stringify(__sk_normalizeContent(res));
            })()
            """.trimIndent()
        )
        return parseContent(raw)
    }

    /**
     * Fetches chapters for a title (`getChapters(contentId)`).
     */
    suspend fun getChapters(contentId: String): List<SuwatteChapter> {
        val idJson = JSONObject.quote(contentId)
        val raw = runDelegateCall(
            """
            (async () => {
                if (typeof __sk_delegate.getChapters === 'function') {
                    const res = await __sk_delegate.getChapters($idJson);
                    return JSON.stringify((res || []).map(__sk_normalizeChapter));
                }
                return '[]';
            })()
            """.trimIndent()
        )
        return parseChapters(JSONArray(raw))
    }

    /**
     * Fetches image pages for a chapter (`getChapterPages(contentId, chapterId)`).
     */
    suspend fun getChapterPages(contentId: String, chapterId: String): List<SuwatteChapterPage> {
        val cIdJson = JSONObject.quote(contentId)
        val chIdJson = JSONObject.quote(chapterId)
        val raw = runDelegateCall(
            """
            (async () => {
                if (typeof __sk_delegate.getChapterPages === 'function') {
                    const res = await __sk_delegate.getChapterPages($cIdJson, $chIdJson);
                    return JSON.stringify((res || []).map(__sk_normalizeChapterPage));
                }
                return '[]';
            })()
            """.trimIndent()
        )
        val arr = JSONArray(raw)
        return buildList {
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                add(
                    SuwatteChapterPage(
                        url = obj.optString("url").takeIf { it.isNotBlank() && it != "null" },
                        b64 = obj.optString("b64").takeIf { it.isNotBlank() && it != "null" },
                        contextJson = obj.optJSONObject("context")?.toString()
                    )
                )
            }
        }
    }

    /**
     * Fetches novel text for a chapter (`getChapterText(contentId, chapterId)`).
     */
    suspend fun getChapterText(contentId: String, chapterId: String): SuwatteChapterText {
        val cIdJson = JSONObject.quote(contentId)
        val chIdJson = JSONObject.quote(chapterId)
        val raw = runDelegateCall(
            """
            (async () => {
                if (typeof __sk_delegate.getChapterText === 'function') {
                    const res = await __sk_delegate.getChapterText($cIdJson, $chIdJson);
                    return JSON.stringify(res || { format: 'plainText', body: '' });
                }
                return JSON.stringify({ format: 'plainText', body: '' });
            })()
            """.trimIndent()
        )
        val obj = JSONObject(raw)
        return SuwatteChapterText(
            format = obj.optString("format", "html"),
            body = obj.optString("body", "")
        )
    }

    /**
     * Resolves final URL and headers for an image request via `willRequestImage` and `getConfiguration().imageReferer`.
     */
    suspend fun resolveImageRequest(
        imageUrl: String,
        headers: Map<String, String> = emptyMap(),
        contextJson: String? = null
    ): SuwatteResolvedImageRequest {
        val urlJson = JSONObject.quote(imageUrl)
        val hdrObj = JSONObject(headers)
        val ctxExpr = contextJson?.takeIf { it.isNotBlank() } ?: "undefined"
        val raw = runDelegateCall(
            """
            (async () => {
                let req = { url: $urlJson, headers: $hdrObj, context: $ctxExpr };
                if (typeof __sk_delegate.willRequestImage === 'function') {
                    req = await __sk_delegate.willRequestImage(req);
                }
                let cfg = null;
                if (typeof __sk_delegate.getConfiguration === 'function') {
                    cfg = await __sk_delegate.getConfiguration();
                }
                const outHeaders = Object.assign({}, req.headers || {});
                if (cfg && cfg.imageReferer && !outHeaders['Referer'] && !outHeaders['referer']) {
                    outHeaders['Referer'] = cfg.imageReferer;
                }
                return JSON.stringify({ url: req.url || $urlJson, headers: outHeaders });
            })()
            """.trimIndent()
        )
        val obj = JSONObject(raw)
        val outHeaders = mutableMapOf<String, String>()
        val hObj = obj.optJSONObject("headers")
        if (hObj != null) {
            for (k in hObj.keys()) {
                val v = hObj.optString(k)
                if (v.isNotBlank()) outHeaders[k] = v
            }
        }
        return SuwatteResolvedImageRequest(
            url = obj.optString("url", imageUrl),
            headers = outHeaders
        )
    }

    // ==================== QuickJS VM Lifecycle ====================

    private suspend fun ensureBootstrapped(): QuickJs {
        qjsInstance?.let { if (isBootstrapped) return it }

        val qjs = qjsInstance ?: QuickJs.create(vmDispatcher).also {
            qjsInstance = it
            JsoupCheerioBridge().install(it)
            installHostBindings(it)
            it.evaluate<Any?>(JsoupCheerioBridge.CHEERIO_JS_SHIM, asModule = false)
            it.evaluate<Any?>(RUNTIME_POLYFILLS_JS, asModule = false)
            val cleanScript = stripLeadingDirectives(scriptContent)
            it.evaluate<Any?>(cleanScript, asModule = false)
            it.evaluate<Any?>(DELEGATE_BOOTSTRAP_JS, asModule = false)
        }
        isBootstrapped = true
        return qjs
    }

    private suspend fun runDelegateCall(callScript: String): String = vmMutex.withLock {
        val executeBlock: suspend () -> String = {
            coroutineScope {
                val job = async(vmDispatcher) {
                    val qjs = ensureBootstrapped()
                    val callDeferred = CompletableDeferred<String>()
                    qjs.function("__sk_resolve") { args ->
                        callDeferred.complete(args.getOrNull(0)?.toString() ?: "null")
                    }
                    qjs.function("__sk_reject") { args ->
                        val msg = args.getOrNull(0)?.toString() ?: "Unknown JS error"
                        callDeferred.completeExceptionally(
                            SuwatteRuntimeException(sourceInfo.id, msg)
                        )
                    }
                    qjs.evaluate<Any?>(
                        """
                        (async () => {
                            try {
                                const __res = await ($callScript);
                                __sk_resolve(__res === undefined || __res === null ? 'null' : String(__res));
                            } catch (e) {
                                __sk_reject(e ? ((e.message || String(e)) + "\n" + (e.stack || "")) : "Unknown JS error");
                            }
                        })()
                        """.trimIndent(),
                        asModule = false
                    )
                    callDeferred.await()
                }
                job.await()
            }
        }

        try {
            if (callTimeoutMs > 0L) {
                withTimeout(callTimeoutMs) { executeBlock() }
            } else {
                executeBlock()
            }
        } catch (t: TimeoutCancellationException) {
            // Reset wedged VM & executor so future calls start in a clean QuickJS instance
            resetVmAfterFailure()
            throw SuwatteRuntimeException(
                sourceId = sourceInfo.id,
                message = "JS execution timed out after ${callTimeoutMs}ms",
                cause = t
            )
        } catch (e: SuwatteRuntimeException) {
            throw e
        } catch (t: Throwable) {
            throw SuwatteRuntimeException(
                sourceId = sourceInfo.id,
                message = t.message ?: t::class.simpleName ?: "Unknown runtime error",
                cause = t
            )
        }
    }

    private fun resetVmAfterFailure() {
        runCatching { qjsInstance?.close() }
        qjsInstance = null
        isBootstrapped = false
        runCatching { vmDispatcher.close() }
        runCatching { executor.shutdownNow() }
        executor = newVmExecutor()
        vmDispatcher = executor.asCoroutineDispatcher()
    }

    private fun stripLeadingDirectives(source: String): String {
        return source.replace(Regex("^\\s*(?:(?:\"use [^\"]+\"|'use [^']+')\\s*;?\\s*)+"), "")
    }

    // ==================== Host Bindings ====================

    private fun installHostBindings(qjs: QuickJs) {
        qjs.asyncFunction("__sk_http") { args ->
            val reqJson = args.getOrNull(0)?.toString() ?: "{}"
            withContext(Dispatchers.IO) {
                executeHttp(reqJson)
            }
        }

        qjs.asyncFunction("__sk_sleep") { args ->
            val ms = (args.getOrNull(0) as? Number)?.toLong() ?: 0L
            if (ms > 0) delay(ms)
            null
        }

        // ObjectStore & SecureStore
        qjs.function("__sk_storeGet") { args ->
            val storeName = args.getOrNull(0)?.toString().orEmpty()
            val key = args.getOrNull(1)?.toString().orEmpty()
            val target = if (storeName == "ss") secureStore else objectStore
            target[key]
        }

        qjs.function("__sk_storeSet") { args ->
            val storeName = args.getOrNull(0)?.toString().orEmpty()
            val key = args.getOrNull(1)?.toString().orEmpty()
            val value = args.getOrNull(2)?.toString()
            val target = if (storeName == "ss") secureStore else objectStore
            if (value == null) target.remove(key) else target[key] = value
            null
        }

        qjs.function("__sk_storeRemove") { args ->
            val storeName = args.getOrNull(0)?.toString().orEmpty()
            val key = args.getOrNull(1)?.toString().orEmpty()
            val target = if (storeName == "ss") secureStore else objectStore
            target.remove(key)
            null
        }

        // Application
        qjs.function("__sk_isSafeMode") {
            isSafeModeEnabled
        }

        // Base64 helpers (UTF-8 & binary-safe)
        qjs.function("__sk_b64EncodeUtf8") { args ->
            val text = args.getOrNull(0)?.toString().orEmpty()
            Base64.getEncoder().encodeToString(text.toByteArray(Charsets.UTF_8))
        }

        qjs.function("__sk_b64DecodeUtf8") { args ->
            val b64 = args.getOrNull(0)?.toString().orEmpty()
            runCatching { String(Base64.getDecoder().decode(b64), Charsets.UTF_8) }.getOrDefault("")
        }

        qjs.function("__sk_b64EncodeLatin1") { args ->
            val text = args.getOrNull(0)?.toString().orEmpty()
            Base64.getEncoder().encodeToString(text.toByteArray(Charsets.ISO_8859_1))
        }

        qjs.function("__sk_b64DecodeLatin1") { args ->
            val b64 = args.getOrNull(0)?.toString().orEmpty()
            runCatching { String(Base64.getDecoder().decode(b64), Charsets.ISO_8859_1) }.getOrDefault("")
        }

        // Native Crypto primitives
        qjs.function("__sk_cryptoHash") { args ->
            val algo = args.getOrNull(0)?.toString().orEmpty()
            val b64Input = args.getOrNull(1)?.toString().orEmpty()
            val bytes = Base64.getDecoder().decode(b64Input)
            val digest = MessageDigest.getInstance(algo).digest(bytes)
            Base64.getEncoder().encodeToString(digest)
        }

        qjs.function("__sk_cryptoAesDecrypt") { args ->
            val dataB64 = args.getOrNull(0)?.toString().orEmpty()
            val keyB64 = args.getOrNull(1)?.toString().orEmpty()
            val ivB64 = args.getOrNull(2)?.toString().orEmpty()
            val data = Base64.getDecoder().decode(dataB64)
            val key = Base64.getDecoder().decode(keyB64)
            val iv = Base64.getDecoder().decode(ivB64)
            val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
            Base64.getEncoder().encodeToString(cipher.doFinal(data))
        }

        qjs.function("__sk_cryptoXorKeystream") { args ->
            val dataB64 = args.getOrNull(0)?.toString().orEmpty()
            val optsJson = args.getOrNull(1)?.toString() ?: "{}"
            val data = Base64.getDecoder().decode(dataB64)
            val opts = JSONObject(optsJson)
            val prng = opts.optString("prng", "lcg")
            var state = opts.optInt("seed", 0)
            val length = if (opts.has("length") && !opts.isNull("length")) {
                opts.optInt("length", data.size).coerceIn(0, data.size)
            } else {
                data.size
            }
            val useLowByte = opts.optString("byte", "high") == "low"
            val multiplier = opts.optInt("multiplier", 0)
            val increment = opts.optInt("increment", 0)

            val out = data.copyOf()
            for (i in 0 until length) {
                state = if (prng == "xorshift32") {
                    var x = state
                    x = x xor (x shl 13)
                    x = x xor (x ushr 17)
                    x = x xor (x shl 5)
                    x
                } else {
                    state * multiplier + increment
                }
                val keyByte = if (useLowByte) (state and 0xFF) else ((state ushr 24) and 0xFF)
                out[i] = (out[i].toInt() xor keyByte).toByte()
            }
            Base64.getEncoder().encodeToString(out)
        }

        qjs.function("__sk_log") {
            null
        }

        qjs.function("__sk_decodeHtmlEntities") { args ->
            val text = args.getOrNull(0)?.toString().orEmpty()
            org.jsoup.parser.Parser.unescapeEntities(text, false)
        }

        // Native WebView bridge
        qjs.function("__sk_wvHasBridge") {
            webViewBridge != null
        }

        qjs.asyncFunction("__sk_wvLoad") { args ->
            val bridge = webViewBridge ?: throw IllegalStateException("WebView runtime is not available")
            val opts = JSONObject(args.getOrNull(0)?.toString() ?: "{}")
            val sessionId = opts.optString("id").ifBlank { "default" }
            val url = opts.optString("url")
            val persistent = opts.optBoolean("persistent", true)
            val blockImages = opts.optBoolean("blockImages", true)
            val timeoutMs = opts.optLong("timeout", 30_000L).coerceAtLeast(1000L)
            val headers = mutableMapOf<String, String>()
            opts.optJSONObject("headers")?.let { h ->
                for (k in h.keys()) {
                    val v = h.optString(k)
                    if (v.isNotBlank()) headers[k] = v
                }
            }
            bridge.load(sessionId, url, persistent, blockImages, timeoutMs, headers)
            null
        }

        qjs.asyncFunction("__sk_wvEval") { args ->
            val bridge = webViewBridge ?: throw IllegalStateException("WebView runtime is not available")
            val opts = JSONObject(args.getOrNull(0)?.toString() ?: "{}")
            val sessionId = opts.optString("sessionId").ifBlank { opts.optString("id").ifBlank { "default" } }
            val script = opts.optString("script")
            val argsJson = if (opts.has("args") && !opts.isNull("args")) opts.opt("args")?.toString() else null
            val timeoutMs = opts.optLong("timeout", 30_000L).coerceAtLeast(1000L)
            bridge.evaluate(sessionId, script, argsJson, timeoutMs)
        }

        qjs.asyncFunction("__sk_wvRequest") { args ->
            val bridge = webViewBridge ?: throw IllegalStateException("WebView runtime is not available")
            val opts = JSONObject(args.getOrNull(0)?.toString() ?: "{}")
            val sessionId = opts.optString("sessionId").ifBlank { opts.optString("id").ifBlank { "default" } }
            val url = opts.optString("url")
            val method = opts.optString("method", "GET")
            val body = if (opts.has("body") && !opts.isNull("body")) opts.opt("body")?.toString() else null
            val timeoutMs = opts.optLong("timeout", 30_000L).coerceAtLeast(1000L)
            val headers = mutableMapOf<String, String>()
            opts.optJSONObject("headers")?.let { h ->
                for (k in h.keys()) {
                    val v = h.optString(k)
                    if (v.isNotBlank()) headers[k] = v
                }
            }
            val resp = bridge.request(sessionId, url, method, headers, body, timeoutMs)
            JSONObject().apply {
                put("status", resp.status)
                put("url", resp.url)
                put("headers", JSONObject(resp.headers))
                put("data", resp.data)
            }.toString()
        }

        qjs.asyncFunction("__sk_wvInvalidate") { args ->
            val bridge = webViewBridge ?: return@asyncFunction null
            val sessionId = args.getOrNull(0)?.toString()?.ifBlank { "default" } ?: "default"
            bridge.invalidate(sessionId)
            null
        }
    }

    private fun executeHttp(reqJson: String): String {
        val obj = JSONObject(reqJson)
        val rawUrl = obj.optString("url")
        val method = obj.optString("method", "GET").uppercase()

        val httpUrlBuilder = rawUrl.toHttpUrlOrNull()?.newBuilder()
            ?: throw IllegalArgumentException("Invalid URL: $rawUrl")

        val paramsObj = obj.optJSONObject("params")
        if (paramsObj != null) {
            for (key in paramsObj.keys()) {
                val v = paramsObj.opt(key)
                if (v is JSONArray) {
                    for (i in 0 until v.length()) {
                        httpUrlBuilder.addQueryParameter(key, v.optString(i))
                    }
                } else if (v != null && v != JSONObject.NULL) {
                    httpUrlBuilder.addQueryParameter(key, v.toString())
                }
            }
        }

        val headersMap = linkedMapOf<String, String>()
        val headersObj = obj.optJSONObject("headers")
        if (headersObj != null) {
            for (key in headersObj.keys()) {
                val v = headersObj.opt(key)
                if (v != null && v != JSONObject.NULL) {
                    headersMap[key] = v.toString()
                }
            }
        }
        if (headersMap.keys.none { it.equals("User-Agent", ignoreCase = true) }) {
            headersMap["User-Agent"] = DEFAULT_USER_AGENT
        }

        val cookiesArr = obj.optJSONArray("cookies")
        if (cookiesArr != null && cookiesArr.length() > 0) {
            val cookieHeader = buildString {
                for (i in 0 until cookiesArr.length()) {
                    val c = cookiesArr.optJSONObject(i) ?: continue
                    val name = c.optString("name")
                    val value = c.optString("value")
                    if (name.isNotBlank()) {
                        if (isNotEmpty()) append("; ")
                        append("$name=$value")
                    }
                }
            }
            if (cookieHeader.isNotBlank()) {
                val existing = headersMap["Cookie"] ?: headersMap["cookie"]
                headersMap["Cookie"] = if (existing.isNullOrBlank()) cookieHeader else "$existing; $cookieHeader"
            }
        }

        val bodyBytes: ByteArray? = when {
            obj.has("bodyB64") && !obj.isNull("bodyB64") -> {
                Base64.getDecoder().decode(obj.optString("bodyB64"))
            }
            obj.has("bodyText") && !obj.isNull("bodyText") -> {
                obj.optString("bodyText").toByteArray(Charsets.UTF_8)
            }
            else -> null
        }

        val contentType = headersMap.entries
            .firstOrNull { it.key.equals("Content-Type", ignoreCase = true) }
            ?.value
            ?.toMediaTypeOrNull()

        val requestBody = when {
            method == "GET" || method == "HEAD" -> null
            bodyBytes != null -> bodyBytes.toRequestBody(contentType)
            else -> ByteArray(0).toRequestBody(contentType)
        }

        val request = Request.Builder()
            .url(httpUrlBuilder.build())
            .headers(headersMap.toHeaders())
            .method(method, requestBody)
            .build()

        val timeoutMs = obj.optLong("timeout", 30_000L).coerceAtLeast(1000L)
        val client = if (timeoutMs != 30_000L) {
            httpClient.newBuilder()
                .connectTimeout(timeoutMs, TimeUnit.MILLISECONDS)
                .readTimeout(timeoutMs, TimeUnit.MILLISECONDS)
                .build()
        } else {
            httpClient
        }

        client.newCall(request).execute().use { response ->
            val respBytes = response.body?.bytes() ?: ByteArray(0)
            val respHeaders = JSONObject()
            for (name in response.headers.names()) {
                respHeaders.put(name, response.headers.values(name).joinToString(", "))
            }
            return JSONObject().apply {
                put("status", response.code)
                put("url", response.request.url.toString())
                put("headers", respHeaders)
                put("bodyB64", Base64.getEncoder().encodeToString(respBytes))
            }.toString()
        }
    }

    // ==================== JSON Parsers ====================

    private fun parseConfiguration(raw: String): SuwatteSourceConfiguration? {
        val obj = runCatching { JSONObject(raw) }.getOrNull() ?: return null
        if (obj.length() == 0) return null
        return SuwatteSourceConfiguration(
            imageReferer = obj.optString("imageReferer").takeIf { it.isNotBlank() && it != "null" },
            endpoint = obj.optJSONArray("endpoint").toStringList(),
            useClientForImageRequests = obj.optBoolean("useClientForImageRequests", false),
            urlHosts = obj.optJSONArray("urlHosts").toStringList()
        )
    }

    private fun parseHomePage(raw: String): SuwatteHomePage {
        val obj = JSONObject(raw)
        val feedsArr = obj.optJSONArray("feeds") ?: JSONArray()
        val feeds = buildList {
            for (i in 0 until feedsArr.length()) {
                val f = feedsArr.optJSONObject(i) ?: continue
                val contentObj = f.optJSONObject("content")
                val listObj = contentObj?.optJSONObject("list")
                add(
                    SuwatteHomePageFeed(
                        id = f.optString("id"),
                        title = f.optString("title"),
                        page = contentObj?.optString("page")?.takeIf { it.isNotBlank() && it != "null" },
                        list = listObj?.let { l ->
                            val sortObj = l.optJSONObject("sort")
                            SuwatteItemListRequest(
                                key = l.optString("key").takeIf { it.isNotBlank() && it != "null" },
                                sort = sortObj?.let {
                                    SuwatteSortSelection(
                                        key = it.optString("key"),
                                        ascending = if (it.has("ascending") && !it.isNull("ascending")) it.optBoolean("ascending") else null
                                    )
                                },
                                disableSorting = if (l.has("disableSorting") && !l.isNull("disableSorting")) l.optBoolean("disableSorting") else null
                            )
                        }
                    )
                )
            }
        }
        return SuwatteHomePage(feeds = feeds)
    }

    private fun parseItemPageResponse(raw: String): SuwatteItemPageResponse {
        val obj = JSONObject(raw)
        val sectionsArr = obj.optJSONArray("sections") ?: JSONArray()
        val sections = buildList {
            for (i in 0 until sectionsArr.length()) {
                val s = sectionsArr.optJSONObject(i) ?: continue
                add(
                    SuwatteItemPageSection(
                        id = s.optString("id"),
                        title = s.optString("title"),
                        subtitle = s.optString("subtitle").takeIf { it.isNotBlank() && it != "null" },
                        style = if (s.has("style") && !s.isNull("style")) s.optInt("style") else null,
                        items = parseItemsArray(s.optJSONArray("items") ?: JSONArray())
                    )
                )
            }
        }
        return SuwatteItemPageResponse(
            sections = sections,
            isLastPage = obj.optBoolean("isLastPage", true)
        )
    }

    private fun parsePagedItemList(raw: String): SuwattePagedItemList {
        val obj = JSONObject(raw)
        return SuwattePagedItemList(
            total = if (obj.has("total") && !obj.isNull("total")) obj.optInt("total") else null,
            isLastPage = obj.optBoolean("isLastPage", true),
            items = parseItemsArray(obj.optJSONArray("items") ?: JSONArray())
        )
    }

    private fun parseItemsArray(arr: JSONArray): List<SuwatteItem> = buildList {
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val statsObj = obj.optJSONObject("statistics")
            add(
                SuwatteItem(
                    id = obj.optString("id"),
                    title = obj.optString("title"),
                    subtitle = obj.optString("subtitle").takeIf { it.isNotBlank() && it != "null" },
                    coverImage = obj.optString("coverImage").takeIf { it.isNotBlank() && it != "null" },
                    bannerImage = obj.optString("bannerImage").takeIf { it.isNotBlank() && it != "null" },
                    webUrl = obj.optString("webUrl").takeIf { it.isNotBlank() && it != "null" },
                    statistics = statsObj?.let { parseStatistics(it) },
                    rating = SuwatteContentRating.fromCode(if (obj.has("rating") && !obj.isNull("rating")) obj.optInt("rating") else null),
                    isStandalone = if (obj.has("isStandalone") && !obj.isNull("isStandalone")) obj.optBoolean("isStandalone") else null,
                    contextJson = obj.optJSONObject("context")?.toString()
                )
            )
        }
    }

    private fun parseContent(raw: String): SuwatteContent {
        val obj = JSONObject(raw)
        val creditsArr = obj.optJSONArray("credits") ?: JSONArray()
        val credits = buildList {
            for (i in 0 until creditsArr.length()) {
                val c = creditsArr.optJSONObject(i) ?: continue
                add(
                    SuwatteCredit(
                        name = c.optString("name"),
                        role = c.optString("role").takeIf { it.isNotBlank() && it != "null" },
                        image = c.optString("image").takeIf { it.isNotBlank() && it != "null" }
                    )
                )
            }
        }
        val detailsMap = linkedMapOf<String, String>()
        val detailsObj = obj.optJSONObject("additionalDetails")
        if (detailsObj != null) {
            for (k in detailsObj.keys()) {
                val v = detailsObj.optString(k)
                if (v.isNotBlank()) detailsMap[k] = v
            }
        }
        val genres = parseTagsArray(obj.optJSONArray("genres") ?: JSONArray())
        val propsArr = obj.optJSONArray("properties") ?: JSONArray()
        val properties = buildList {
            for (i in 0 until propsArr.length()) {
                val p = propsArr.optJSONObject(i) ?: continue
                add(
                    SuwatteTagSection(
                        id = p.optString("id"),
                        title = p.optString("title"),
                        subtitle = p.optString("subtitle").takeIf { it.isNotBlank() && it != "null" },
                        tags = parseTagsArray(p.optJSONArray("tags") ?: JSONArray())
                    )
                )
            }
        }
        val collArr = obj.optJSONArray("collections") ?: JSONArray()
        val collections = buildList {
            for (i in 0 until collArr.length()) {
                val c = collArr.optJSONObject(i) ?: continue
                add(
                    SuwatteItemCollection(
                        id = c.optString("id"),
                        title = c.optString("title"),
                        subtitle = c.optString("subtitle").takeIf { it.isNotBlank() && it != "null" },
                        items = parseItemsArray(c.optJSONArray("items") ?: JSONArray())
                    )
                )
            }
        }
        val links = parseLinksArray(obj.optJSONArray("links") ?: JSONArray())
        val chapters = parseChapters(obj.optJSONArray("chapters") ?: JSONArray())

        return SuwatteContent(
            title = obj.optString("title"),
            coverImage = obj.optString("coverImage", ""),
            bannerImage = obj.optString("bannerImage").takeIf { it.isNotBlank() && it != "null" },
            artworks = obj.optJSONArray("artworks").toStringList(),
            webUrl = obj.optString("webUrl").takeIf { it.isNotBlank() && it != "null" },
            rating = SuwatteContentRating.fromCode(if (obj.has("rating") && !obj.isNull("rating")) obj.optInt("rating") else null),
            status = if (obj.has("status") && !obj.isNull("status")) SuwatteContentStatus.fromCode(obj.optInt("status")) else null,
            contentType = if (obj.has("contentType") && !obj.isNull("contentType")) SuwatteContentType.fromCode(obj.optInt("contentType")) else null,
            readingMode = if (obj.has("readingMode") && !obj.isNull("readingMode")) SuwatteReadingMode.fromCode(obj.optInt("readingMode")) else null,
            isStandalone = if (obj.has("isStandalone") && !obj.isNull("isStandalone")) obj.optBoolean("isStandalone") else null,
            statistics = obj.optJSONObject("statistics")?.let { parseStatistics(it) },
            credits = credits,
            summary = obj.optString("summary").takeIf { it.isNotBlank() && it != "null" },
            additionalTitles = obj.optJSONArray("additionalTitles").toStringList(),
            additionalDetails = detailsMap,
            genres = genres,
            properties = properties,
            collections = collections,
            links = links,
            chapters = chapters,
            contextJson = obj.optJSONObject("context")?.toString()
        )
    }

    private fun parseChapters(arr: JSONArray): List<SuwatteChapter> = buildList {
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val provArr = obj.optJSONArray("providers") ?: JSONArray()
            val providers = buildList {
                for (p in 0 until provArr.length()) {
                    val po = provArr.optJSONObject(p) ?: continue
                    add(
                        SuwatteChapterProvider(
                            id = po.optString("id"),
                            name = po.optString("name"),
                            links = parseLinksArray(po.optJSONArray("links") ?: JSONArray())
                        )
                    )
                }
            }
            add(
                SuwatteChapter(
                    id = obj.optString("id"),
                    index = obj.optInt("index", i),
                    number = obj.optDouble("number", -1.0),
                    volume = if (obj.has("volume") && !obj.isNull("volume")) obj.optDouble("volume") else null,
                    language = obj.optString("language").takeIf { it.isNotBlank() && it != "null" },
                    title = obj.optString("title").takeIf { it.isNotBlank() && it != "null" },
                    dateIso = obj.optString("date").takeIf { it.isNotBlank() && it != "null" },
                    webUrl = obj.optString("webUrl").takeIf { it.isNotBlank() && it != "null" },
                    coverImage = obj.optString("coverImage").takeIf { it.isNotBlank() && it != "null" },
                    isSpecial = obj.optBoolean("isSpecial", false),
                    isLocked = obj.optBoolean("isLocked", false),
                    providers = providers,
                    dataJson = obj.optJSONObject("data")?.toString()
                )
            )
        }
    }

    private fun parseSortOptions(raw: String): SuwatteSortOptions {
        val obj = JSONObject(raw)
        val arr = obj.optJSONArray("options") ?: JSONArray()
        return SuwatteSortOptions(
            options = parseLabeledOptions(arr),
            disableOrdering = obj.optBoolean("disableOrdering", false)
        )
    }

    private fun parseSearchFilters(raw: String): List<SuwatteSearchFilter> {
        val arr = JSONArray(raw)
        return buildList {
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val kindStr = obj.optString("kind", "text")
                val kind = when (kindStr) {
                    "toggle" -> SuwatteFilterKind.TOGGLE
                    "picker" -> SuwatteFilterKind.PICKER
                    "select" -> SuwatteFilterKind.SELECT
                    else -> SuwatteFilterKind.TEXT
                }
                add(
                    SuwatteSearchFilter(
                        id = obj.optString("id"),
                        title = obj.optString("title"),
                        subtitle = obj.optString("subtitle").takeIf { it.isNotBlank() && it != "null" },
                        kind = kind,
                        options = parseLabeledOptions(obj.optJSONArray("options") ?: JSONArray()),
                        exclude = obj.optBoolean("exclude", false)
                    )
                )
            }
        }
    }

    private fun parseLabeledOptions(arr: JSONArray): List<SuwatteLabeledOption> = buildList {
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            add(SuwatteLabeledOption(id = o.optString("id"), title = o.optString("title")))
        }
    }

    private fun parseTagsArray(arr: JSONArray): List<SuwatteTag> = buildList {
        for (i in 0 until arr.length()) {
            val t = arr.optJSONObject(i) ?: continue
            add(
                SuwatteTag(
                    id = t.optString("id"),
                    title = t.optString("title"),
                    rating = if (t.has("rating") && !t.isNull("rating")) SuwatteContentRating.fromCode(t.optInt("rating")) else null
                )
            )
        }
    }

    private fun parseLinksArray(arr: JSONArray): List<SuwatteWebLink> = buildList {
        for (i in 0 until arr.length()) {
            val l = arr.optJSONObject(i) ?: continue
            add(SuwatteWebLink(title = l.optString("title"), url = l.optString("url")))
        }
    }

    private fun parseStatistics(obj: JSONObject): SuwatteStatistics = SuwatteStatistics(
        rating = if (obj.has("rating") && !obj.isNull("rating")) obj.optDouble("rating") else null,
        favorites = if (obj.has("favorites") && !obj.isNull("favorites")) obj.optInt("favorites") else null,
        bookmarks = if (obj.has("bookmarks") && !obj.isNull("bookmarks")) obj.optInt("bookmarks") else null,
        views = if (obj.has("views") && !obj.isNull("views")) obj.optInt("views") else null
    )

    private fun JSONArray?.toStringList(): List<String> {
        if (this == null) return emptyList()
        return buildList {
            for (i in 0 until length()) {
                val s = optString(i)
                if (s.isNotBlank() && s != "null") add(s)
            }
        }
    }

    companion object {
        const val DEFAULT_CALL_TIMEOUT_MS = 60_000L
        const val DEFAULT_USER_AGENT =
            "Mozilla/5.0 (iPhone; CPU iPhone OS 17_5 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/17.5 Mobile/15E148 Safari/604.1"

        val defaultHttpClient: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .connectTimeout(30, TimeUnit.SECONDS)
                .readTimeout(30, TimeUnit.SECONDS)
                .followRedirects(true)
                .build()
        }

        private val RUNTIME_POLYFILLS_JS = """
            var global = globalThis;
            var window = globalThis;
            var self = globalThis;

            var console = {
                log: function() { __sk_log(Array.prototype.slice.call(arguments).join(' ')); },
                info: function() { __sk_log(Array.prototype.slice.call(arguments).join(' ')); },
                warn: function() { __sk_log(Array.prototype.slice.call(arguments).join(' ')); },
                error: function() { __sk_log(Array.prototype.slice.call(arguments).join(' ')); },
                debug: function() { __sk_log(Array.prototype.slice.call(arguments).join(' ')); }
            };

            function __sk_bytesToBase64(bytes) {
                var u8 = bytes instanceof Uint8Array ? bytes : new Uint8Array(bytes);
                var bin = '';
                for (var i = 0; i < u8.length; i++) {
                    bin += String.fromCharCode(u8[i]);
                }
                return __sk_b64EncodeLatin1(bin);
            }

            function __sk_base64ToBytes(b64) {
                var bin = __sk_b64DecodeLatin1(b64 || '');
                var u8 = new Uint8Array(bin.length);
                for (var i = 0; i < bin.length; i++) {
                    u8[i] = bin.charCodeAt(i);
                }
                return u8;
            }

            function atob(str) { return __sk_b64DecodeLatin1(String(str)); }
            function btoa(str) { return __sk_b64EncodeLatin1(String(str)); }

            // Lightweight moment.js shim for legacy STTPackage bundles
            function __sk_Moment(input) {
                if (input instanceof Date) {
                    this._d = new Date(input.getTime());
                } else if (typeof input === 'number') {
                    this._d = new Date(input);
                } else if (typeof input === 'string' && input.trim()) {
                    var parsed = Date.parse(input.trim());
                    this._d = isNaN(parsed) ? new Date(NaN) : new Date(parsed);
                } else {
                    this._d = new Date();
                }
            }
            __sk_Moment.prototype.isValid = function() { return !isNaN(this._d.getTime()); };
            __sk_Moment.prototype.toDate = function() { return this.isValid() ? new Date(this._d.getTime()) : new Date(); };
            __sk_Moment.prototype.valueOf = function() { return this._d.getTime(); };
            __sk_Moment.prototype.unix = function() { return Math.floor(this._d.getTime() / 1000); };
            __sk_Moment.prototype.toISOString = function() { return this.isValid() ? this._d.toISOString() : ''; };
            __sk_Moment.prototype.format = function() { return this.toISOString(); };
            __sk_Moment.prototype.subtract = function(amount, unit) {
                var n = Number(amount) || 0;
                var u = String(unit || '').toLowerCase();
                var d = new Date(this._d.getTime());
                if (u.indexOf('sec') === 0 || u === 's') d.setSeconds(d.getSeconds() - n);
                else if (u.indexOf('min') === 0 || u === 'm') d.setMinutes(d.getMinutes() - n);
                else if (u.indexOf('hour') === 0 || u === 'h') d.setHours(d.getHours() - n);
                else if (u.indexOf('day') === 0 || u === 'd') d.setDate(d.getDate() - n);
                else if (u.indexOf('week') === 0 || u === 'w') d.setDate(d.getDate() - n * 7);
                else if (u.indexOf('month') === 0 || u === 'M') d.setMonth(d.getMonth() - n);
                else if (u.indexOf('year') === 0 || u === 'y') d.setFullYear(d.getFullYear() - n);
                this._d = d;
                return this;
            };
            __sk_Moment.prototype.add = function(amount, unit) {
                return this.subtract(-(Number(amount) || 0), unit);
            };
            function moment(input) { return new __sk_Moment(input); }
            moment.utc = function(input) { return new __sk_Moment(input); };
            moment.unix = function(sec) { return new __sk_Moment((Number(sec) || 0) * 1000); };

            function __sk_WordArray(bytes) {
                this._bytes = bytes instanceof Uint8Array ? bytes : new Uint8Array(bytes || 0);
            }
            __sk_WordArray.prototype.toString = function(encoder) {
                if (encoder === __sk_CryptoJS.enc.Base64) return __sk_bytesToBase64(this._bytes);
                if (encoder === __sk_CryptoJS.enc.Utf8) return new TextDecoder().decode(this._bytes);
                var hex = '';
                for (var i = 0; i < this._bytes.length; i++) {
                    var h = this._bytes[i].toString(16);
                    hex += (h.length === 1 ? '0' : '') + h;
                }
                return hex;
            };
            var __sk_CryptoJS = {
                enc: {
                    Utf8: {
                        parse: function(s) { return new __sk_WordArray(new TextEncoder().encode(String(s || ''))); },
                        stringify: function(wa) { return new TextDecoder().decode(wa._bytes || new Uint8Array(0)); }
                    },
                    Base64: {
                        parse: function(s) { return new __sk_WordArray(__sk_base64ToBytes(String(s || ''))); },
                        stringify: function(wa) { return __sk_bytesToBase64(wa._bytes || new Uint8Array(0)); }
                    },
                    Hex: {
                        parse: function(s) {
                            var str = String(s || '');
                            var out = new Uint8Array(str.length / 2);
                            for (var i = 0; i < out.length; i++) out[i] = parseInt(str.substr(i * 2, 2), 16);
                            return new __sk_WordArray(out);
                        },
                        stringify: function(wa) { return wa.toString(); }
                    }
                },
                MD5: function(data) {
                    var b = (data && data._bytes) ? data._bytes : String(data || '');
                    return new __sk_WordArray(Crypto.md5(b));
                },
                SHA256: function(data) {
                    var b = (data && data._bytes) ? data._bytes : String(data || '');
                    return new __sk_WordArray(Crypto.sha256(b));
                },
                AES: {
                    decrypt: function(cipherInput, keyInput, cfg) {
                        var cipherBytes = (typeof cipherInput === 'string')
                            ? __sk_base64ToBytes(cipherInput)
                            : ((cipherInput && cipherInput.ciphertext && cipherInput.ciphertext._bytes) ? cipherInput.ciphertext._bytes : new Uint8Array(0));
                        var keyBytes, ivBytes;
                        if (typeof keyInput === 'string') {
                            var passBytes = new TextEncoder().encode(keyInput);
                            var salt = new Uint8Array(0);
                            if (cipherBytes.length >= 16 &&
                                cipherBytes[0] === 0x53 && cipherBytes[1] === 0x61 && cipherBytes[2] === 0x6c &&
                                cipherBytes[3] === 0x74 && cipherBytes[4] === 0x65 && cipherBytes[5] === 0x64 &&
                                cipherBytes[6] === 0x5f && cipherBytes[7] === 0x5f) {
                                salt = cipherBytes.slice(8, 16);
                                cipherBytes = cipherBytes.slice(16);
                            }
                            // EVP_BytesToKey (MD5, 32-byte key + 16-byte IV)
                            var derived = [];
                            var prev = new Uint8Array(0);
                            while (derived.length < 48) {
                                var combined = new Uint8Array(prev.length + passBytes.length + salt.length);
                                combined.set(prev, 0);
                                combined.set(passBytes, prev.length);
                                combined.set(salt, prev.length + passBytes.length);
                                prev = Crypto.md5(combined);
                                for (var k = 0; k < prev.length; k++) derived.push(prev[k]);
                            }
                            keyBytes = new Uint8Array(derived.slice(0, 32));
                            ivBytes = new Uint8Array(derived.slice(32, 48));
                        } else {
                            keyBytes = (keyInput && keyInput._bytes) ? keyInput._bytes : new Uint8Array(16);
                            ivBytes = (cfg && cfg.iv && cfg.iv._bytes) ? cfg.iv._bytes : new Uint8Array(16);
                        }
                        return new __sk_WordArray(Crypto.aesDecrypt(cipherBytes, keyBytes, ivBytes));
                    }
                }
            };

            function require(name) {
                if (name === 'cheerio') return globalThis.cheerio;
                if (name === 'moment') return globalThis.moment;
                if (name === 'he') return {
                    decode: function(s) { return __sk_decodeHtmlEntities(String(s || '')); },
                    unescape: function(s) { return __sk_decodeHtmlEntities(String(s || '')); },
                    encode: function(s) { return String(s || ''); }
                };
                if (name === 'crypto-js') return __sk_CryptoJS;
                if (name === '@suwatte/daisuke') return {};
                throw new Error("Cannot find module '" + name + "'");
            }

            var __sk_timers = {};
            var __sk_nextTimerId = 1;
            function setTimeout(fn, ms) {
                var id = __sk_nextTimerId++;
                var args = Array.prototype.slice.call(arguments, 2);
                __sk_timers[id] = true;
                __sk_sleep(ms || 0).then(function() {
                    if (__sk_timers[id]) {
                        delete __sk_timers[id];
                        if (typeof fn === 'function') fn.apply(null, args);
                    }
                });
                return id;
            }
            function clearTimeout(id) { delete __sk_timers[id]; }
            function setInterval(fn, ms) { return setTimeout(fn, ms); }
            function clearInterval(id) { clearTimeout(id); }

            function TextEncoder() {}
            TextEncoder.prototype.encode = function(str) {
                return __sk_base64ToBytes(__sk_b64EncodeUtf8(String(str || '')));
            };
            function TextDecoder() {}
            TextDecoder.prototype.decode = function(bytes) {
                if (!bytes) return '';
                var u8 = bytes instanceof Uint8Array ? bytes : new Uint8Array(bytes);
                return __sk_b64DecodeUtf8(__sk_bytesToBase64(u8));
            };

            function URLSearchParams(init) {
                this._entries = [];
                if (typeof init === 'string') {
                    var q = init.charAt(0) === '?' ? init.slice(1) : init;
                    if (q) {
                        var parts = q.split('&');
                        for (var i = 0; i < parts.length; i++) {
                            var eq = parts[i].indexOf('=');
                            var k = eq >= 0 ? decodeURIComponent(parts[i].slice(0, eq).replace(/\+/g, ' ')) : decodeURIComponent(parts[i].replace(/\+/g, ' '));
                            var v = eq >= 0 ? decodeURIComponent(parts[i].slice(eq + 1).replace(/\+/g, ' ')) : '';
                            this._entries.push([k, v]);
                        }
                    }
                } else if (init && typeof init === 'object') {
                    var keys = Object.keys(init);
                    for (var j = 0; j < keys.length; j++) {
                        this._entries.push([keys[j], String(init[keys[j]])]);
                    }
                }
            }
            URLSearchParams.prototype.append = function(k, v) { this._entries.push([String(k), String(v)]); };
            URLSearchParams.prototype.set = function(k, v) {
                this.delete(k);
                this._entries.push([String(k), String(v)]);
            };
            URLSearchParams.prototype.delete = function(k) {
                var key = String(k);
                this._entries = this._entries.filter(function(e) { return e[0] !== key; });
            };
            URLSearchParams.prototype.get = function(k) {
                var key = String(k);
                for (var i = 0; i < this._entries.length; i++) {
                    if (this._entries[i][0] === key) return this._entries[i][1];
                }
                return null;
            };
            URLSearchParams.prototype.getAll = function(k) {
                var key = String(k);
                return this._entries.filter(function(e) { return e[0] === key; }).map(function(e) { return e[1]; });
            };
            URLSearchParams.prototype.has = function(k) { return this.get(k) !== null; };
            URLSearchParams.prototype.toString = function() {
                return this._entries.map(function(e) {
                    return encodeURIComponent(e[0]) + '=' + encodeURIComponent(e[1]);
                }).join('&');
            };

            function URL(urlStr, base) {
                var s = String(urlStr);
                if (base !== undefined && !/^[a-zA-Z][a-zA-Z0-9+.-]*:/.test(s)) {
                    var b = String(base);
                    var bm = b.match(/^([a-zA-Z][a-zA-Z0-9+.-]*:\/\/[^\/?#]+)/);
                    if (s.indexOf('//') === 0 && bm) {
                        var proto = bm[1].split('//')[0];
                        s = proto + s;
                    } else if (s.charAt(0) === '/' && bm) {
                        s = bm[1] + s;
                    } else if (bm) {
                        var baseNoQuery = b.split('?')[0].split('#')[0];
                        var dir = baseNoQuery.slice(0, baseNoQuery.lastIndexOf('/') + 1);
                        s = dir + s;
                    }
                }
                var m = s.match(/^([a-zA-Z][a-zA-Z0-9+.-]*:)\/\/([^\/?#]*)([^?#]*)(\?[^#]*)?(#.*)?$/);
                if (!m) throw new TypeError('Invalid URL: ' + s);
                this.protocol = m[1];
                this.host = m[2];
                var colonIdx = this.host.lastIndexOf(':');
                this.hostname = colonIdx >= 0 ? this.host.slice(0, colonIdx) : this.host;
                this.port = colonIdx >= 0 ? this.host.slice(colonIdx + 1) : '';
                this.origin = this.protocol + '//' + this.host;
                this.pathname = m[3] || '/';
                this.search = m[4] || '';
                this.hash = m[5] || '';
                this.searchParams = new URLSearchParams(this.search);
                var selfUrl = this;
                this.toString = function() {
                    var q = selfUrl.searchParams.toString();
                    return selfUrl.origin + selfUrl.pathname + (q ? '?' + q : '') + selfUrl.hash;
                };
            }
            Object.defineProperty(URL.prototype, 'href', {
                get: function() { return this.toString(); }
            });

            // ---- Suwatte ObjectStore / SecureStore ----
            function STTStore(name) { this._name = name; }
            STTStore.prototype.get = async function(k) {
                var raw = __sk_storeGet(this._name, String(k));
                return raw != null ? JSON.parse(raw) : null;
            };
            STTStore.prototype.set = async function(k, v) {
                __sk_storeSet(this._name, String(k), JSON.stringify(v));
            };
            STTStore.prototype.remove = async function(k) {
                __sk_storeRemove(this._name, String(k));
            };
            STTStore.prototype.string = async function(k) {
                var v = await this.get(k);
                if (v === null) return null;
                if (typeof v !== 'string') throw new Error('ObjectStore: value is not a string');
                return v;
            };
            STTStore.prototype.boolean = async function(k) {
                var v = await this.get(k);
                if (v === null) return null;
                if (typeof v !== 'boolean') throw new Error('ObjectStore: value is not a boolean');
                return v;
            };
            STTStore.prototype.number = async function(k) {
                var v = await this.get(k);
                if (v === null) return null;
                if (typeof v !== 'number') throw new Error('ObjectStore: value is not a number');
                return v;
            };
            STTStore.prototype.stringArray = async function(k) {
                var v = await this.get(k);
                if (v === null) return null;
                if (!Array.isArray(v)) throw new Error('ObjectStore: value is not an array');
                return v;
            };
            STTStore.prototype.object = async function(k) {
                var v = await this.get(k);
                if (v === null) return null;
                if (typeof v !== 'object' || Array.isArray(v)) throw new Error('ObjectStore: value is not an object');
                return v;
            };
            var ObjectStore = new STTStore('os');
            var SecureStore = new STTStore('ss');

            // ---- Suwatte Application ----
            var Application = {
                getContentIntent: async function() {
                    return { isSafeModeEnabled: !!__sk_isSafeMode() };
                },
                getAppInfo: async function() {
                    return {
                        version: '7.2.1',
                        build: 12,
                        platform: 'iOS',
                        deviceClass: 'phone',
                        features: ['contentIntent', 'setupState', 'searchScopes', 'appInfo', 'preferredLanguages', 'networkState', 'sourceErrors']
                    };
                },
                supports: async function(feature) {
                    var info = await this.getAppInfo();
                    return info.features.indexOf(feature) >= 0;
                },
                getPreferredLanguages: async function() { return ['en']; },
                getNetworkState: async function() { return { isConstrained: false, isExpensive: false }; }
            };

            // ---- Suwatte Errors ----
            function SourceError(kind, message) {
                var err = new Error(message || kind);
                err.name = 'SourceError';
                err.kind = kind;
                return err;
            }
            function ChapterUnavailableError(message) {
                var err = new Error(message || 'Chapter unavailable');
                err.name = 'ChapterUnavailableError';
                return err;
            }
            function ChapterLockedError(message) {
                var err = new Error(message || 'Chapter locked');
                err.name = 'ChapterLockedError';
                return err;
            }
            function CloudflareError(resolutionURL) {
                var err = new Error('The requested resource is cloudflare protected');
                err.name = 'CloudflareError';
                err.resolutionURL = resolutionURL;
                return err;
            }
            function NetworkError(name, message, req, res) {
                var err = new Error(message || name);
                err.name = name || 'NetworkError';
                err.req = req;
                err.res = res;
                return err;
            }

            // ---- Suwatte Native Crypto ----
            function __sk_toBytes(data) {
                if (typeof data === 'string') {
                    return __sk_b64EncodeUtf8(data);
                }
                return __sk_bytesToBase64(data);
            }
            var Crypto = {
                md5: function(data) {
                    return __sk_base64ToBytes(__sk_cryptoHash('MD5', __sk_toBytes(data)));
                },
                sha256: function(data) {
                    return __sk_base64ToBytes(__sk_cryptoHash('SHA-256', __sk_toBytes(data)));
                },
                aesDecrypt: function(data, key, iv) {
                    return __sk_base64ToBytes(__sk_cryptoAesDecrypt(
                        __sk_bytesToBase64(data),
                        __sk_bytesToBase64(key),
                        __sk_bytesToBase64(iv)
                    ));
                },
                xorKeystream: function(data, options) {
                    return __sk_base64ToBytes(__sk_cryptoXorKeystream(
                        __sk_bytesToBase64(data),
                        JSON.stringify(options || {})
                    ));
                }
            };

            // ---- Suwatte HttpClient / HttpHeaders / HttpRequest / HttpResponse ----
            function HttpHeaders(init) {
                this._map = {};
                if (init && typeof init === 'object') {
                    var keys = Object.keys(init);
                    for (var i = 0; i < keys.length; i++) {
                        if (init[keys[i]] != null) {
                            this.set(keys[i], String(init[keys[i]]));
                        }
                    }
                }
            }
            HttpHeaders.prototype._findKey = function(name) {
                var lower = String(name).toLowerCase();
                var keys = Object.keys(this._map);
                for (var i = 0; i < keys.length; i++) {
                    if (keys[i].toLowerCase() === lower) return keys[i];
                }
                return null;
            };
            HttpHeaders.prototype.get = function(name) {
                var k = this._findKey(name);
                return k ? this._map[k] : null;
            };
            HttpHeaders.prototype.has = function(name) { return this._findKey(name) !== null; };
            HttpHeaders.prototype.set = function(name, value) {
                var existing = this._findKey(name);
                if (existing && existing !== name) delete this._map[existing];
                this._map[String(name)] = String(value);
            };
            HttpHeaders.prototype.delete = function(name) {
                var k = this._findKey(name);
                if (k) delete this._map[k];
            };
            HttpHeaders.prototype.entries = function() {
                var selfH = this;
                return Object.keys(this._map).map(function(k) { return [k, selfH._map[k]]; });
            };
            HttpHeaders.prototype.toJSON = function() {
                return Object.assign({}, this._map);
            };

            function HttpRequest(input, clientConfig) {
                var cfg = clientConfig || {};
                var rawUrl = String(input.url || '');
                if (cfg.baseUrl && !/^https?:\/\//i.test(rawUrl)) {
                    var base = cfg.baseUrl.replace(/\/+$/, '');
                    var path = rawUrl.charAt(0) === '/' ? rawUrl : '/' + rawUrl;
                    rawUrl = base + path;
                }
                this.url = rawUrl;
                this.method = String(input.method || 'GET').toUpperCase();
                this.headers = new HttpHeaders(Object.assign({}, cfg.headers || {}, input.headers || {}));
                this.params = Object.assign({}, cfg.params || {}, input.params || {});
                this.cookies = (cfg.cookies || []).concat(input.cookies || []);
                this.body = input.body;
                this.timeout = input.timeout !== undefined ? input.timeout : cfg.timeout;
                this.validateStatus = input.validateStatus || cfg.validateStatus;
                this.cloudflareResolutionURL = cfg.cloudflareResolutionURL;
                this.context = input.context;
            }

            function HttpResponse(rawBytes, request, meta) {
                this._bytes = rawBytes instanceof Uint8Array ? rawBytes : new Uint8Array(rawBytes || 0);
                this.request = request;
                this.status = meta.status;
                this.url = meta.url;
                this.headers = meta.headers instanceof HttpHeaders ? meta.headers : new HttpHeaders(meta.headers || {});
                this.ok = this.status >= 200 && this.status < 300;
            }
            HttpResponse.prototype.bytes = async function() { return this._bytes; };
            HttpResponse.prototype.arrayBuffer = async function() { return this._bytes.buffer; };
            HttpResponse.prototype.text = async function() { return new TextDecoder().decode(this._bytes); };
            HttpResponse.prototype.json = async function() { return JSON.parse(await this.text()); };
            HttpResponse.prototype.replaceBody = function(body) {
                var bytes = typeof body === 'string' ? new TextEncoder().encode(body) : new Uint8Array(body);
                return new HttpResponse(bytes, this.request, { status: this.status, url: this.url, headers: this.headers });
            };
            HttpResponse.prototype.deferImageTransform = function() { return this; };
            HttpResponse.prototype.rebuild = function(patch) {
                var p = patch || {};
                var bytes = p.body !== undefined
                    ? (typeof p.body === 'string' ? new TextEncoder().encode(p.body) : new Uint8Array(p.body))
                    : this._bytes;
                return new HttpResponse(bytes, this.request, {
                    status: p.status !== undefined ? p.status : this.status,
                    url: this.url,
                    headers: p.headers !== undefined ? new HttpHeaders(p.headers) : this.headers
                });
            };

            function HttpError(request, response) {
                var err = new Error('HTTP ' + (response ? response.status : 'Error') + ' ' + request.url);
                err.name = 'HttpError';
                err.request = request;
                err.response = response;
                return err;
            }

            function HttpClient(config) {
                this.config = config || {};
                this._reqInterceptors = [];
                this._resInterceptors = [];
                var selfClient = this;
                this.interceptors = {
                    request: { use: function(fn) { selfClient._reqInterceptors.push(fn); } },
                    response: { use: function(fn) { selfClient._resInterceptors.push(fn); } }
                };
            }
            HttpClient.prototype.get = function(url, cfg) { return this.request(Object.assign({}, cfg || {}, { url: url, method: 'GET' })); };
            HttpClient.prototype.delete = function(url, cfg) { return this.request(Object.assign({}, cfg || {}, { url: url, method: 'DELETE' })); };
            HttpClient.prototype.head = function(url, cfg) { return this.request(Object.assign({}, cfg || {}, { url: url, method: 'HEAD' })); };
            HttpClient.prototype.post = function(url, body, cfg) { return this.request(Object.assign({}, cfg || {}, { url: url, method: 'POST', body: body })); };
            HttpClient.prototype.put = function(url, body, cfg) { return this.request(Object.assign({}, cfg || {}, { url: url, method: 'PUT', body: body })); };
            HttpClient.prototype.patch = function(url, body, cfg) { return this.request(Object.assign({}, cfg || {}, { url: url, method: 'PATCH', body: body })); };
            HttpClient.prototype.request = async function(input) {
                var req = new HttpRequest(input, this.config);
                for (var i = 0; i < this._reqInterceptors.length; i++) {
                    req = await this._reqInterceptors[i](req);
                }
                var payload = {
                    url: req.url,
                    method: req.method,
                    headers: req.headers.toJSON(),
                    params: req.params,
                    cookies: req.cookies,
                    timeout: req.timeout
                };
                if (req.body !== undefined && req.body !== null) {
                    if (req.body instanceof Uint8Array) {
                        payload.bodyB64 = __sk_bytesToBase64(req.body);
                    } else if (typeof req.body === 'string') {
                        payload.bodyText = req.body;
                    } else {
                        payload.bodyText = JSON.stringify(req.body);
                        if (!req.headers.has('Content-Type')) {
                            payload.headers['Content-Type'] = 'application/json';
                        }
                    }
                }
                var rawResp = JSON.parse(await __sk_http(JSON.stringify(payload)));
                var respBytes = __sk_base64ToBytes(rawResp.bodyB64 || '');
                var res = new HttpResponse(respBytes, req, {
                    status: rawResp.status,
                    url: rawResp.url || req.url,
                    headers: new HttpHeaders(rawResp.headers || {})
                });
                for (var j = 0; j < this._resInterceptors.length; j++) {
                    res = await this._resInterceptors[j](res);
                }
                var validate = req.validateStatus || function(s) { return s >= 200 && s < 300; };
                if (!validate(res.status)) {
                    throw new HttpError(req, res);
                }
                return res;
            };

            function NetworkClient(builder) {
                var b = builder || {};
                this._headers = Object.assign({}, b.headers || {});
                this._cookies = Array.isArray(b.cookies) ? b.cookies.slice() : [];
                this._timeout = b.timeout;
                this._statusValidator = typeof b.statusValidator === 'function' ? b.statusValidator : null;
                this._reqTransformers = Array.isArray(b.requestTransformers) ? b.requestTransformers.slice() : [];
                this._resTransformers = Array.isArray(b.responseTransformers) ? b.responseTransformers.slice() : [];
                this._client = new HttpClient({
                    headers: this._headers,
                    cookies: this._cookies,
                    timeout: this._timeout,
                    validateStatus: function() { return true; }
                });
            }
            NetworkClient.prototype.request = async function(reqInput) {
                var req = Object.assign({}, reqInput || {});
                req.headers = Object.assign({}, this._headers, req.headers || {});
                req.cookies = this._cookies.concat(req.cookies || []);
                if (req.timeout === undefined && this._timeout !== undefined) req.timeout = this._timeout;
                for (var i = 0; i < this._reqTransformers.length; i++) {
                    req = await this._reqTransformers[i](req);
                }
                var httpRes = await this._client.request({
                    url: req.url,
                    method: req.method || 'GET',
                    headers: req.headers,
                    params: req.params,
                    cookies: req.cookies,
                    body: req.body,
                    timeout: req.timeout
                });
                var netRes = {
                    data: await httpRes.text(),
                    status: httpRes.status,
                    headers: httpRes.headers.toJSON(),
                    request: req
                };
                for (var j = 0; j < this._resTransformers.length; j++) {
                    netRes = await this._resTransformers[j](netRes);
                }
                var ok = this._statusValidator
                    ? this._statusValidator(netRes.status)
                    : (netRes.status >= 200 && netRes.status < 300);
                if (!ok) {
                    throw new NetworkError('NetworkError', 'Request failed with status ' + netRes.status, req, netRes);
                }
                return netRes;
            };
            NetworkClient.prototype.get = function(url, cfg) {
                return this.request(Object.assign({}, cfg || {}, { url: url, method: 'GET' }));
            };
            NetworkClient.prototype.post = function(url, cfg) {
                return this.request(Object.assign({}, cfg || {}, { url: url, method: 'POST' }));
            };

            if (__sk_wvHasBridge()) {
                globalThis.WebView = {
                    load: async function(opts) {
                        await __sk_wvLoad(JSON.stringify(opts || {}));
                    },
                    evaluate: async function(opts) {
                        var res = await __sk_wvEval(JSON.stringify(opts || {}));
                        if (res === undefined || res === null) return null;
                        try { return JSON.parse(res); } catch (_) { return res; }
                    },
                    request: async function(opts) {
                        var raw = await __sk_wvRequest(JSON.stringify(opts || {}));
                        return JSON.parse(raw);
                    },
                    invalidate: async function(sessionId) {
                        await __sk_wvInvalidate(String(sessionId || 'default'));
                    }
                };
            }
        """.trimIndent()

        private val DELEGATE_BOOTSTRAP_JS = """
            function __sk_createLegacyAdapter(target) {
                return {
                    getConfiguration: function() {
                        return (typeof target.getConfiguration === 'function') ? target.getConfiguration() : {};
                    },
                    getHomePage: async function() {
                        if (typeof target.getHomePage === 'function') {
                            return await target.getHomePage();
                        }
                        if (typeof target.getSectionsForPage === 'function') {
                            var secs = await target.getSectionsForPage({ id: 'home' });
                            return {
                                feeds: (secs || []).map(function(s) {
                                    return {
                                        id: String(s.id || ''),
                                        title: String(s.title || ''),
                                        content: { list: { key: String(s.id || '') } }
                                    };
                                })
                            };
                        }
                        if (typeof target.getDirectory === 'function') {
                            return {
                                feeds: [
                                    { id: 'template_popular_list', title: 'Popular', content: { list: { key: 'template_popular_list' } } },
                                    { id: 'template_latest_list', title: 'Latest', content: { list: { key: 'template_latest_list' } } }
                                ]
                            };
                        }
                        return { feeds: [] };
                    },
                    getItemList: async function(req, page) {
                        if (typeof target.getDirectory === 'function') {
                            var res = await target.getDirectory({
                                page: page || 1,
                                listId: req && req.key ? req.key : undefined,
                                sort: req && req.sort ? { id: req.sort.key, ascending: req.sort.ascending } : undefined
                            });
                            return {
                                isLastPage: res && typeof res.isLastPage === 'boolean' ? res.isLastPage : true,
                                items: (res && Array.isArray(res.results) ? res.results : []).map(function(it) {
                                    return Object.assign({}, it, { coverImage: it.coverImage || it.cover });
                                })
                            };
                        }
                        return { items: [], isLastPage: true };
                    },
                    getSearchResults: async function(req, page) {
                        if (typeof target.getDirectory === 'function') {
                            var res = await target.getDirectory({
                                page: page || 1,
                                query: req && req.query ? req.query : undefined,
                                sort: req && req.sort ? { id: req.sort.key, ascending: req.sort.ascending } : undefined,
                                filters: req && req.filters ? req.filters : undefined
                            });
                            return {
                                isLastPage: res && typeof res.isLastPage === 'boolean' ? res.isLastPage : true,
                                items: (res && Array.isArray(res.results) ? res.results : []).map(function(it) {
                                    return Object.assign({}, it, { coverImage: it.coverImage || it.cover });
                                })
                            };
                        }
                        return { items: [], isLastPage: true };
                    },
                    getSearchFilters: async function() {
                        if (typeof target.getDirectoryConfig === 'function') {
                            var cfg = await target.getDirectoryConfig();
                            return (cfg && cfg.filters) ? cfg.filters : [];
                        }
                        return [];
                    },
                    getSortOptions: async function() {
                        if (typeof target.getDirectoryConfig === 'function') {
                            var cfg = await target.getDirectoryConfig();
                            var sort = cfg && cfg.sort ? cfg.sort : null;
                            if (sort && Array.isArray(sort.options)) {
                                return { options: sort.options, disableOrdering: !sort.canChangeOrder };
                            }
                        }
                        return { options: [] };
                    },
                    getContent: async function(contentId) {
                        var c = await target.getContent(contentId);
                        if (!c) return { title: '' };
                        var genres = Array.isArray(c.genres) ? c.genres.map(function(g) {
                            return typeof g === 'string' ? { id: g, title: g } : g;
                        }) : [];
                        var credits = Array.isArray(c.credits) ? c.credits : (
                            Array.isArray(c.creators) ? c.creators.map(function(name) {
                                return typeof name === 'string' ? { name: name } : name;
                            }) : []
                        );
                        var chapters = Array.isArray(c.chapters) ? c.chapters.map(function(ch) {
                            return Object.assign({}, ch, { id: ch.id || ch.chapterId });
                        }) : [];
                        var statusMap = { UNKNOWN: 0, ONGOING: 1, COMPLETED: 2, CANCELLED: 3, HIATUS: 4 };
                        var status = typeof c.status === 'number' ? c.status : (statusMap[String(c.status || '').toUpperCase()] || 0);
                        return Object.assign({}, c, {
                            coverImage: c.coverImage || c.cover || '',
                            genres: genres,
                            credits: credits,
                            chapters: chapters,
                            status: status
                        });
                    },
                    getChapters: async function(contentId) {
                        if (typeof target.getChapters !== 'function') return [];
                        var list = await target.getChapters(contentId);
                        return (list || []).map(function(ch) {
                            return Object.assign({}, ch, { id: ch.id || ch.chapterId });
                        });
                    },
                    getChapterPages: async function(contentId, chapterId) {
                        if (typeof target.getChapterData !== 'function') return [];
                        var data = await target.getChapterData(contentId, chapterId);
                        return (data && Array.isArray(data.pages)) ? data.pages : [];
                    },
                    getChapterText: async function(contentId, chapterId) {
                        if (typeof target.getChapterData !== 'function') return { format: 'plainText', body: '' };
                        var data = await target.getChapterData(contentId, chapterId);
                        return { format: 'html', body: (data && data.text) ? String(data.text) : '' };
                    },
                    willRequestImage: async function(req) {
                        if (typeof target.willRequestImage === 'function') {
                            var r = await target.willRequestImage(req.url);
                            if (typeof r === 'string') return { url: r, headers: req.headers || {} };
                            if (r && typeof r === 'object') {
                                return {
                                    url: r.url || req.url,
                                    headers: Object.assign({}, req.headers || {}, r.headers || {})
                                };
                            }
                        }
                        return req;
                    }
                };
            }

            var __sk_delegate = (typeof SourcePackage !== 'undefined' && typeof SourcePackage.bootstrap === 'function')
                ? SourcePackage.bootstrap()
                : ((typeof STTPackage !== 'undefined' && STTPackage.Target)
                    ? __sk_createLegacyAdapter(STTPackage.Target)
                    : {});

            function __sk_normalizeItem(it) {
                if (!it) return { id: '', title: '' };
                return {
                    id: String(it.id || ''),
                    title: String(it.title || ''),
                    subtitle: it.subtitle != null ? String(it.subtitle) : null,
                    coverImage: it.coverImage != null ? String(it.coverImage) : null,
                    bannerImage: it.bannerImage != null ? String(it.bannerImage) : null,
                    webUrl: it.webUrl != null ? String(it.webUrl) : null,
                    statistics: it.statistics || null,
                    rating: typeof it.rating === 'number' ? it.rating : 3,
                    isStandalone: typeof it.isStandalone === 'boolean' ? it.isStandalone : null,
                    context: it.context || null
                };
            }

            function __sk_normalizePagedItemList(res) {
                if (!res) return { items: [], isLastPage: true };
                return {
                    total: typeof res.total === 'number' ? res.total : null,
                    isLastPage: typeof res.isLastPage === 'boolean' ? res.isLastPage : true,
                    items: Array.isArray(res.items) ? res.items.map(__sk_normalizeItem) : []
                };
            }

            function __sk_normalizeChapter(c, idx) {
                if (!c) return { id: String(idx), index: idx, number: -1 };
                var dateVal = c.date;
                var dateIso = null;
                if (dateVal instanceof Date && !isNaN(dateVal.getTime())) {
                    dateIso = dateVal.toISOString();
                } else if (typeof dateVal === 'string' && dateVal) {
                    dateIso = dateVal;
                }
                return {
                    id: String(c.id || ''),
                    index: typeof c.index === 'number' ? c.index : idx,
                    number: typeof c.number === 'number' ? c.number : -1,
                    volume: typeof c.volume === 'number' ? c.volume : null,
                    language: c.language != null ? String(c.language) : null,
                    title: c.title != null ? String(c.title) : null,
                    date: dateIso,
                    webUrl: c.webUrl != null ? String(c.webUrl) : null,
                    coverImage: c.coverImage != null ? String(c.coverImage) : null,
                    isSpecial: !!c.isSpecial,
                    isLocked: !!c.isLocked,
                    providers: Array.isArray(c.providers) ? c.providers : [],
                    data: c.data || null
                };
            }

            function __sk_normalizeContent(c) {
                if (!c) return { title: '' };
                return {
                    title: String(c.title || ''),
                    coverImage: String(c.coverImage || ''),
                    bannerImage: c.bannerImage != null ? String(c.bannerImage) : null,
                    artworks: Array.isArray(c.artworks) ? c.artworks : [],
                    webUrl: c.webUrl != null ? String(c.webUrl) : null,
                    rating: typeof c.rating === 'number' ? c.rating : 3,
                    status: typeof c.status === 'number' ? c.status : null,
                    contentType: typeof c.contentType === 'number' ? c.contentType : null,
                    readingMode: typeof c.readingMode === 'number' ? c.readingMode : null,
                    isStandalone: typeof c.isStandalone === 'boolean' ? c.isStandalone : null,
                    statistics: c.statistics || null,
                    credits: Array.isArray(c.credits) ? c.credits : [],
                    summary: c.summary != null ? String(c.summary) : null,
                    additionalTitles: Array.isArray(c.additionalTitles) ? c.additionalTitles : [],
                    additionalDetails: c.additionalDetails || {},
                    genres: Array.isArray(c.genres) ? c.genres : [],
                    properties: Array.isArray(c.properties) ? c.properties : [],
                    collections: Array.isArray(c.collections) ? c.collections.map(function(col) {
                        return {
                            id: String(col.id || ''),
                            title: String(col.title || ''),
                            subtitle: col.subtitle != null ? String(col.subtitle) : null,
                            items: Array.isArray(col.items) ? col.items.map(__sk_normalizeItem) : []
                        };
                    }) : [],
                    links: Array.isArray(c.links) ? c.links : [],
                    chapters: Array.isArray(c.chapters) ? c.chapters.map(__sk_normalizeChapter) : [],
                    context: c.context || null
                };
            }

            function __sk_normalizeChapterPage(p) {
                if (!p) return {};
                return {
                    url: p.url != null ? String(p.url) : null,
                    b64: p.b64 != null ? String(p.b64) : (p.raw ? __sk_bytesToBase64(new Uint8Array(p.raw)) : null),
                    context: p.context || null
                };
            }

            function __sk_normalizeFilters(filters) {
                return (filters || []).map(function(f) {
                    var kindObj = f.kind || {};
                    var kindType = 'text';
                    var options = [];
                    var exclude = false;

                    if (kindObj.select) {
                        kindType = 'select';
                        var sp = kindObj.select.props || {};
                        options = sp.options || [];
                        exclude = !!sp.exclude;
                    } else if (kindObj.picker) {
                        kindType = 'picker';
                        var pp = kindObj.picker.props;
                        options = Array.isArray(pp) ? pp : [];
                    } else if (kindObj.toggle) {
                        kindType = 'toggle';
                    } else if (kindObj.text) {
                        kindType = 'text';
                    } else if (kindObj.type) {
                        kindType = kindObj.type;
                        if (kindType === 'picker' && Array.isArray(kindObj.props)) {
                            options = kindObj.props;
                        } else if (kindType === 'select' && kindObj.props) {
                            options = kindObj.props.options || [];
                            exclude = !!kindObj.props.exclude;
                        }
                    }

                    return {
                        id: String(f.id || ''),
                        title: String(f.title || ''),
                        subtitle: f.subtitle != null ? String(f.subtitle) : null,
                        kind: kindType,
                        options: options,
                        exclude: exclude
                    };
                });
            }
        """.trimIndent()
    }
}
