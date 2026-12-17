package com.suwattekit

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Test
import java.io.File

class AllSourcesSmokeTest {

    private val distDir = File(
        "C:\\Users\\ASUS\\.gemini\\antigravity\\brain\\81938c27-7b4e-4221-970f-d36c4370d16c\\scratch\\suwatte-sources\\dist"
    )

    @Test
    fun `smoke test all compiled stt sources`() = runBlocking {
        val sourcesJsonFile = File(distDir, "sources.json")
        if (!sourcesJsonFile.exists()) {
            println("Skipping AllSourcesSmokeTest: ${sourcesJsonFile.absolutePath} not found")
            return@runBlocking
        }

        val catalog = SuwatteRepoParser.parseSourcesJson(sourcesJsonFile.readText(Charsets.UTF_8), "https://example.com")
        println("Total catalog entries: ${catalog.sources.size}")

        // 1. Bootstrap & getConfiguration & getSetupState for ALL 147 .stt files
        var bootstrapOk = 0
        val bootstrapFailures = mutableListOf<String>()

        for (src in catalog.sources) {
            val sttFile = File(distDir, "sources/${src.path}.stt")
            if (!sttFile.exists()) {
                bootstrapFailures.add("${src.id}: missing file ${sttFile.name}")
                continue
            }
            val res = runCatching {
                SuwatteJsRuntime(src, sttFile.readText(Charsets.UTF_8)).use { rt ->
                    rt.getConfiguration()
                    rt.getSetupState()
                }
            }
            if (res.isSuccess) {
                bootstrapOk++
            } else {
                val msg = res.exceptionOrNull()?.message?.lineSequence()?.firstOrNull() ?: "Unknown error"
                bootstrapFailures.add("${src.id} (${src.path}.stt): $msg")
            }
        }

        println("Bootstrap results: $bootstrapOk / ${catalog.sources.size} succeeded")
        if (bootstrapFailures.isNotEmpty()) {
            println("Bootstrap failures:")
            bootstrapFailures.forEach { println("  FAIL: $it") }
        }

        // 2. Live delegate test for one representative per unique sourceId
        val representatives = catalog.sources.distinctBy { it.sourceId }
        println("\nTesting ${representatives.size} unique sourceIds (home/list/search/content/chapters):")

        val liveResults = mutableListOf<String>()
        for (src in representatives) {
            val sttFile = File(distDir, "sources/${src.path}.stt")
            if (!sttFile.exists()) continue

            val report = StringBuilder("${src.sourceId} (${src.name}): ")
            SuwatteJsRuntime(src, sttFile.readText(Charsets.UTF_8)).use { rt ->
                val setup = runCatching { rt.getSetupState() }.getOrNull()
                if (setup != null && !setup.ready) {
                    report.append("SETUP_REQUIRED(${setup.message})")
                    liveResults.add(report.toString())
                    return@use
                }

                // Try HomePage + ItemList
                var firstItem: SuwatteItem? = null
                val homeRes = runCatching { rt.getHomePage() }
                if (homeRes.isSuccess) {
                    val feeds = homeRes.getOrThrow().feeds
                    report.append("home=${feeds.size} ")
                    val firstListFeed = feeds.firstOrNull { it.list != null }
                    if (firstListFeed != null) {
                        val listRes = runCatching { rt.getItemList(firstListFeed.list!!, 1) }
                        if (listRes.isSuccess) {
                            val items = listRes.getOrThrow().items
                            report.append("list=${items.size} ")
                            firstItem = items.firstOrNull()
                        } else {
                            report.append("listERR(${shortErr(listRes.exceptionOrNull())}) ")
                        }
                    }
                } else {
                    report.append("homeERR(${shortErr(homeRes.exceptionOrNull())}) ")
                }

                // Try Search
                val searchRes = runCatching { rt.search("a", 1) }
                if (searchRes.isSuccess) {
                    val items = searchRes.getOrThrow().items
                    report.append("search=${items.size} ")
                    if (firstItem == null) firstItem = items.firstOrNull()
                } else {
                    report.append("searchERR(${shortErr(searchRes.exceptionOrNull())}) ")
                }

                // Try SortOptions, SearchFilters, SearchScopes
                val sortRes = runCatching { rt.getSortOptions() }
                if (sortRes.isFailure) {
                    report.append("sortERR(${shortErr(sortRes.exceptionOrNull())}) ")
                } else {
                    val opts = sortRes.getOrThrow().options
                    if (opts.isNotEmpty()) report.append("sorts=${opts.size}[${opts.joinToString(",") { it.title }}] ")
                }
                val filterRes = runCatching { rt.getSearchFilters() }
                if (filterRes.isFailure) {
                    report.append("filterERR(${shortErr(filterRes.exceptionOrNull())}) ")
                } else {
                    val filters = filterRes.getOrThrow()
                    if (filters.isNotEmpty()) {
                        report.append("filters=${filters.size}[${filters.joinToString(",") { "${it.title}:${it.kind.name.lowercase()}(${it.options.size})" }}] ")
                    }
                }
                val scopeRes = runCatching { rt.getSearchScopes() }
                if (scopeRes.isFailure) {
                    report.append("scopeERR(${shortErr(scopeRes.exceptionOrNull())}) ")
                } else {
                    val scopes = scopeRes.getOrThrow()?.scopes.orEmpty()
                    if (scopes.isNotEmpty()) {
                        report.append("scopes=${scopes.size}[${scopes.joinToString(",") { it.title }}] ")
                    }
                }

                // Try Content + Chapters + Pages/Text if we got an item
                if (firstItem != null) {
                    val contentRes = runCatching { rt.getContent(firstItem.id) }
                    if (contentRes.isSuccess) {
                        val content = contentRes.getOrThrow()
                        report.append("content=OK ")
                        val chapters = if (content.chapters.isNotEmpty()) {
                            content.chapters
                        } else {
                            runCatching { rt.getChapters(firstItem.id) }.getOrElse { emptyList() }
                        }
                        report.append("chapters=${chapters.size} ")
                        val firstCh = chapters.firstOrNull()
                        if (firstCh != null) {
                            if (content.contentType == SuwatteContentType.NOVEL || src.capabilities.contains("novels")) {
                                val txtRes = runCatching { rt.getChapterText(firstItem.id, firstCh.id) }
                                if (txtRes.isSuccess) {
                                    report.append("textLen=${txtRes.getOrThrow().body.length}")
                                } else {
                                    report.append("textERR(${shortErr(txtRes.exceptionOrNull())})")
                                }
                            } else {
                                val pagesRes = runCatching { rt.getChapterPages(firstItem.id, firstCh.id) }
                                if (pagesRes.isSuccess) {
                                    report.append("pages=${pagesRes.getOrThrow().size}")
                                } else {
                                    report.append("pagesERR(${shortErr(pagesRes.exceptionOrNull())})")
                                }
                            }
                        }
                    } else {
                        report.append("contentERR(${shortErr(contentRes.exceptionOrNull())})")
                    }
                }
            }
            val line = report.toString()
            println("  $line")
            liveResults.add(line)
        }

        // Fail test only if any bundle failed to bootstrap
        assert(bootstrapFailures.isEmpty()) {
            "Some .stt bundles failed to bootstrap:\n${bootstrapFailures.joinToString("\n")}"
        }
    }

    @Test
    fun `inspect filters and sort options across sources`() = runBlocking {
        val sourcesJsonFile = File(distDir, "sources.json")
        if (!sourcesJsonFile.exists()) return@runBlocking
        val catalog = SuwatteRepoParser.parseSourcesJson(sourcesJsonFile.readText(Charsets.UTF_8), "https://example.com")
        val representatives = catalog.sources.distinctBy { it.sourceId }
        println("Inspecting filters/sorts/scopes for ${representatives.size} unique sources:")
        for (src in representatives) {
            val sttFile = File(distDir, "sources/${src.path}.stt")
            if (!sttFile.exists()) continue
            SuwatteJsRuntime(src, sttFile.readText(Charsets.UTF_8)).use { rt ->
                val sorts = runCatching { rt.getSortOptions().options }.getOrElse { emptyList() }
                val filters = runCatching { rt.getSearchFilters() }.getOrElse { emptyList() }
                val scopes = runCatching { rt.getSearchScopes()?.scopes.orEmpty() }.getOrElse { emptyList() }
                val sortStr = if (sorts.isEmpty()) "none" else "${sorts.size} (${sorts.joinToString(", ") { it.title }})"
                val filterStr = if (filters.isEmpty()) "none" else "${filters.size} (${filters.joinToString(", ") { "${it.title}:${it.kind.name.lowercase()}[${it.options.size}]" }})"
                val scopeStr = if (scopes.isEmpty()) "none" else "${scopes.size} (${scopes.joinToString(", ") { it.title }})"
                println("  ${src.sourceId}: sorts=$sortStr | filters=$filterStr | scopes=$scopeStr")
            }
        }
    }

    @Test
    fun `test bergelmir mantton repo`() = runBlocking {
        val catalog = SuwatteRepoParser.fetchCatalog("https://bergelmir.mantton.com/sources.json")
        println("Bergelmir catalog: ${catalog.listName}, total sources=${catalog.sources.size}")

        val representatives = catalog.sources.distinctBy { it.sourceId }
        println("Unique sourceIds: ${representatives.size}")

        val bootstrapFailures = java.util.Collections.synchronizedList(mutableListOf<String>())
        val runtimeErrors = java.util.Collections.synchronizedList(mutableListOf<String>())
        val httpOrSiteErrors = java.util.Collections.synchronizedList(mutableListOf<String>())
        val okSources = java.util.Collections.synchronizedList(mutableListOf<String>())
        val setupRequired = java.util.Collections.synchronizedList(mutableListOf<String>())

        val sem = Semaphore(10)
        coroutineScope {
            representatives.map { src ->
                async(Dispatchers.IO) {
                    sem.acquire()
                    try {
                        val scriptRes = runCatching {
                            SuwatteRepoParser.executeGet(src.scriptUrl, SuwatteRepoParser.defaultHttpClient)
                        }
                        if (scriptRes.isFailure) {
                            bootstrapFailures.add("${src.id}: download failed (${shortErr(scriptRes.exceptionOrNull())})")
                            return@async
                        }
                        val rt = SuwatteJsRuntime(src, scriptRes.getOrThrow())
                        try {
                            val bootRes = withTimeoutOrNull(15_000) {
                                runCatching {
                                    rt.getConfiguration()
                                    rt.getSetupState()
                                }
                            }
                            if (bootRes == null) {
                                bootstrapFailures.add("${src.id}: bootstrap timeout")
                                return@async
                            }
                            if (bootRes.isFailure) {
                                bootstrapFailures.add("${src.id}: bootstrap failed (${shortErr(bootRes.exceptionOrNull())})")
                                return@async
                            }

                            val setup = bootRes.getOrNull()
                            if (setup != null && !setup.ready) {
                                setupRequired.add("${src.sourceId}: ${setup.message}")
                                return@async
                            }

                            val callRes = withTimeoutOrNull(20_000) {
                                runCatching {
                                    val home = runCatching { rt.getHomePage() }
                                    val listFeed = home.getOrNull()?.feeds?.firstOrNull { it.list != null }
                                    val list = if (listFeed != null) {
                                        runCatching { rt.getItemList(listFeed.list!!, 1) }
                                    } else null
                                    val search = runCatching { rt.search("a", 1) }

                                    val err = listOfNotNull(
                                        home.exceptionOrNull(),
                                        list?.exceptionOrNull(),
                                        search.exceptionOrNull()
                                    ).firstOrNull()

                                    if (err != null) {
                                        val msg = shortErr(err)
                                        if (msg.contains("HTTP ") || msg.contains("Request failed with status") || msg.contains("Cloudflare") || msg.contains("logged out") || msg.contains("timeout", ignoreCase = true) || msg.contains("Timed out", ignoreCase = true) || msg.contains("ConnectException") || msg.contains("UnknownHost") || msg.contains("Too many follow-up")) {
                                            httpOrSiteErrors.add("${src.sourceId} (${src.name}): $msg")
                                        } else {
                                            runtimeErrors.add("${src.sourceId} (${src.name}): $msg")
                                        }
                                    } else {
                                        val hCount = home.getOrNull()?.feeds?.size ?: 0
                                        val lCount = list?.getOrNull()?.items?.size ?: -1
                                        val sCount = search.getOrNull()?.items?.size ?: 0
                                        okSources.add("${src.sourceId}: home=$hCount list=$lCount search=$sCount")
                                    }
                                }
                            }
                            if (callRes == null) {
                                httpOrSiteErrors.add("${src.sourceId} (${src.name}): timed out (20s)")
                            }
                        } finally {
                            rt.close()
                        }
                    } finally {
                        sem.release()
                    }
                }
            }.awaitAll()
        }

        println("\n=== BERGELMIR SUMMARY ===")
        println("Bootstrap failures: ${bootstrapFailures.size}")
        bootstrapFailures.forEach { println("  BOOT_FAIL: $it") }
        println("Setup required: ${setupRequired.size}")
        setupRequired.forEach { println("  SETUP: $it") }
        println("JS/Runtime errors: ${runtimeErrors.size}")
        runtimeErrors.forEach { println("  RUNTIME_ERR: $it") }
        println("HTTP/Site/Timeout errors: ${httpOrSiteErrors.size}")
        httpOrSiteErrors.forEach { println("  SITE_ERR: $it") }
        println("Working sources: ${okSources.size}")
        okSources.sorted().forEach { println("  OK: $it") }
    }

    private fun shortErr(t: Throwable?): String {
        return (t?.message ?: t?.javaClass?.simpleName ?: "unknown")
            .lineSequence()
            .firstOrNull()
            .orEmpty()
            .take(80)
    }
}
