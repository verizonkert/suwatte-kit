package com.suwattekit

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class SuwatteKitTest {

    @Test
    fun `parseSourcesJson parses catalog and resolves script and thumbnail urls`() {
        val json = """
            {
              "catalogVersion": 2,
              "generatedAt": "2026-12-16T15:54:54.056Z",
              "listName": "ldez's Sources",
              "sources": [
                {
                  "id": "en.ldez.mangahub",
                  "name": "MangaHub",
                  "version": 1.6,
                  "website": "https://mangahub.io",
                  "languages": ["en"],
                  "rating": 2,
                  "thumbnail": "mangahub.jxl",
                  "path": "mangahub",
                  "variantId": "en.ldez.mangahub",
                  "sourceId": "mangahub",
                  "environment": "jsc",
                  "config": {
                    "imageReferer": "https://mangahub.io/",
                    "useClientForImageRequests": true
                  }
                },
                {
                  "id": "en.ldez.atsumaru.novels",
                  "name": "Atsumaru (Novels)",
                  "version": 1.5,
                  "website": "https://atsu.moe",
                  "languages": ["en"],
                  "rating": 2,
                  "thumbnail": "atsumaru-novels.jxl",
                  "path": "atsumaru-novels",
                  "variantId": "en.ldez.atsumaru.novels",
                  "sourceId": "atsumaru-novels",
                  "environment": "jsc",
                  "capabilities": ["novels"]
                }
              ]
            }
        """.trimIndent()

        val catalog = SuwatteRepoParser.parseSourcesJson(json, "https://example.com/suwatte")
        assertEquals(2, catalog.catalogVersion)
        assertEquals("ldez's Sources", catalog.listName)
        assertEquals(2, catalog.sources.size)

        val mh = catalog.sources[0]
        assertEquals("en.ldez.mangahub", mh.id)
        assertEquals("MangaHub", mh.name)
        assertEquals("1.6", mh.version)
        assertEquals(SuwatteContentRating.MATURE, mh.rating)
        assertEquals("https://example.com/suwatte/sources/mangahub.stt", mh.scriptUrl)
        assertEquals("https://example.com/suwatte/assets/mangahub.jxl", mh.thumbnailUrl)
        assertEquals("https://mangahub.io/", mh.config?.imageReferer)
        assertTrue(mh.config?.useClientForImageRequests == true)

        val novels = catalog.sources[1]
        assertEquals(listOf("novels"), novels.capabilities)
    }

    @Test
    fun `runtime executes mock SourcePackage delegate and polyfills`() = runBlocking {
        val mockStt = """
            "use httpclient";
            var global = globalThis, SourcePackage = (function() {
                class MockSource {
                    getConfiguration() {
                        return { imageReferer: "https://example.com/", urlHosts: ["example.com"] };
                    }
                    async getSetupState() {
                        return { ready: true };
                    }
                    async getHomePage() {
                        return {
                            feeds: [{ id: "popular", title: "Popular", content: { list: { key: "popular" } } }]
                        };
                    }
                    async getItemList(req, page) {
                        return {
                            isLastPage: false,
                            items: [{ id: "m1", title: "Mock Manga " + req.key + " p" + page, rating: 0 }]
                        };
                    }
                    async getSearchFilters() {
                        return [
                            { id: "nsfw", title: "Hide NSFW", kind: { type: "toggle", props: false } },
                            { id: "genres", title: "Genres", kind: { type: "select", props: { options: [{ id: "act", title: "Action" }], exclude: true } } }
                        ];
                    }
                    async getSortOptions() {
                        return { options: [{ id: "pop", title: "Popular" }], disableOrdering: false };
                    }
                    async getSearchResults(req, page) {
                        await ObjectStore.set("lastQuery", req.query || "");
                        const saved = await ObjectStore.string("lastQuery");
                        const u = new URL("https://example.com/search");
                        u.searchParams.set("q", saved);
                        const md5 = Crypto.md5("hello");
                        return {
                            isLastPage: true,
                            items: [{ id: "s1", title: u.toString() + " md5len=" + md5.length, rating: 1 }]
                        };
                    }
                    async getContent(id) {
                        return {
                            title: "Title " + id,
                            coverImage: "https://example.com/cover.jpg",
                            rating: 0,
                            status: 1,
                            contentType: 0,
                            summary: "A test summary",
                            genres: [{ id: "act", title: "Action" }]
                        };
                    }
                    async getChapters(id) {
                        return [{ id: "ch1", index: 0, number: 1, title: "Chapter 1", date: new Date("2026-01-01T00:00:00Z") }];
                    }
                    async getChapterPages(cid, chid) {
                        return [{ url: "https://example.com/p1.jpg" }];
                    }
                    async getChapterText(cid, chid) {
                        return { format: "html", body: "<p>Hello Novel</p>" };
                    }
                }
                return {
                    SourceMetadata: { id: "test.mock", name: "Mock", version: 1.0 },
                    SourceConfiguration: null,
                    bootstrap: function() { return new MockSource(); }
                };
            })();
        """.trimIndent()

        val tempDir = Files.createTempDirectory("suwatte-kit-test").toFile()
        try {
            val manager = SuwatteKitManager(tempDir)
            val source = SuwatteCatalogSource(id = "test.mock", name = "Mock", version = "1.0")
            val installed = manager.installFromScript(source, mockStt)
            assertEquals(1, manager.listInstalled().size)

            val runtime = manager.getOrLoadSource(installed)
            val cfg = runtime.getConfiguration()
            assertEquals("https://example.com/", cfg.imageReferer)
            assertEquals(listOf("example.com"), cfg.urlHosts)

            assertTrue(runtime.getSetupState().ready)

            val home = runtime.getHomePage()
            assertEquals(1, home.feeds.size)
            assertEquals("popular", home.feeds[0].id)

            val list = runtime.getItemList(SuwatteItemListRequest(key = "popular"), page = 2)
            assertFalse(list.isLastPage)
            assertEquals("Mock Manga popular p2", list.items[0].title)

            val filters = runtime.getSearchFilters()
            assertEquals(2, filters.size)
            assertEquals(SuwatteFilterKind.TOGGLE, filters[0].kind)
            assertEquals(SuwatteFilterKind.SELECT, filters[1].kind)
            assertTrue(filters[1].exclude)

            val search = runtime.search("Solo")
            assertEquals("https://example.com/search?q=Solo md5len=16", search.items[0].title)

            val content = runtime.getContent("m1")
            assertEquals("Title m1", content.title)
            assertEquals(SuwatteContentStatus.ONGOING, content.status)

            val chapters = runtime.getChapters("m1")
            assertEquals(1, chapters.size)
            assertEquals(1.0, chapters[0].number, 0.001)
            assertEquals("2026-01-01T00:00:00.000Z", chapters[0].dateIso)

            val pages = runtime.getChapterPages("m1", "ch1")
            assertEquals("https://example.com/p1.jpg", pages[0].url)

            val resolvedImg = runtime.resolveImageRequest("https://example.com/p1.jpg")
            assertEquals("https://example.com/", resolvedImg.headers["Referer"])

            val text = runtime.getChapterText("m1", "ch1")
            assertEquals("html", text.format)
            assertEquals("<p>Hello Novel</p>", text.body)

            assertTrue(manager.uninstall("test.mock"))
            assertEquals(0, manager.listInstalled().size)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `runtime exposes WebView bridge when provided`() = runBlocking {
        val events = mutableListOf<String>()
        val mockBridge = object : SuwatteWebViewBridge {
            override suspend fun load(
                sessionId: String,
                url: String,
                persistent: Boolean,
                blockImages: Boolean,
                timeoutMs: Long,
                headers: Map<String, String>
            ) {
                events.add("load:$sessionId:$url")
            }

            override suspend fun evaluate(
                sessionId: String,
                script: String,
                argsJson: String?,
                timeoutMs: Long
            ): String {
                events.add("eval:$sessionId:$argsJson")
                return """{"ok":true,"echo":"hello"}"""
            }

            override suspend fun request(
                sessionId: String,
                url: String,
                method: String,
                headers: Map<String, String>,
                body: String?,
                timeoutMs: Long
            ): SuwatteWebViewResponse {
                events.add("req:$sessionId:$method:$url")
                return SuwatteWebViewResponse(status = 200, url = url, data = "<html>ok</html>")
            }

            override suspend fun invalidate(sessionId: String) {
                events.add("invalidate:$sessionId")
            }
        }

        val wvSource = """
            "use webkit";
            var global = globalThis, SourcePackage = (function() {
                class WvSource {
                    async getHomePage() {
                        await WebView.load({ id: "s1", url: "https://example.com/" });
                        const evalRes = await WebView.evaluate({ sessionId: "s1", script: "return 1;", args: { k: 42 } });
                        const reqRes = await WebView.request({ sessionId: "s1", url: "https://example.com/api" });
                        await WebView.invalidate("s1");
                        return {
                            feeds: [{
                                id: evalRes.echo + ":" + reqRes.status,
                                title: reqRes.data,
                                content: { list: { key: "k" } }
                            }]
                        };
                    }
                }
                return {
                    SourceMetadata: { id: "test.wv", name: "WV", version: 1.0 },
                    bootstrap: function() { return new WvSource(); }
                };
            })();
        """.trimIndent()

        val source = SuwatteCatalogSource(id = "test.wv", name = "WV", version = "1.0")
        SuwatteJsRuntime(source, wvSource, webViewBridge = mockBridge).use { rt ->
            val home = rt.getHomePage()
            assertEquals(1, home.feeds.size)
            assertEquals("hello:200", home.feeds[0].id)
            assertEquals("<html>ok</html>", home.feeds[0].title)
        }
        assertEquals(
            listOf(
                "load:s1:https://example.com/",
                "eval:s1:{\"k\":42}",
                "req:s1:GET:https://example.com/api",
                "invalidate:s1"
            ),
            events
        )
    }

    @Test
    fun `fetchCatalog parses aegir mantton runners json and runs STTPackage source`() = runBlocking {
        val catalog = SuwatteRepoParser.fetchCatalog("https://aegir.mantton.com/")
        assertTrue(catalog.sources.isNotEmpty())
        val asura = catalog.sources.firstOrNull { it.id == "asurascans" }
        assertNotNull(asura)
        assertTrue(asura!!.scriptUrl.endsWith("/runners/asurascans.stt"))

        // Verify cheerio-based STTPackage bootstraps and executes getHomePage/getItemList without JS errors
        val asuraScript = SuwatteRepoParser.executeGet(asura.scriptUrl, SuwatteRepoParser.defaultHttpClient)
        SuwatteJsRuntime(asura, asuraScript).use { rt ->
            val home = rt.getHomePage()
            assertTrue(home.feeds.isNotEmpty())
            val list = rt.getItemList(home.feeds.first().list!!, 1)
            assertNotNull(list)
        }

        // Verify Bato from aegir.mantton.com bootstraps with he + crypto-js and exposes filters/sorts
        val bato = catalog.sources.firstOrNull { it.id == "to.bato" }
        if (bato != null) {
            val batoScript = SuwatteRepoParser.executeGet(bato.scriptUrl, SuwatteRepoParser.defaultHttpClient)
            SuwatteJsRuntime(bato, batoScript).use { rt ->
                val sorts = rt.getSortOptions()
                assertNotNull(sorts)
                val filters = rt.getSearchFilters()
                assertNotNull(filters)
            }
        }
    }

    @Test
    fun `runtime bootstraps real compiled stt bundle when available`() = runBlocking {
        val sttFile = File(
            "C:\\Users\\ASUS\\.gemini\\antigravity\\brain\\81938c27-7b4e-4221-970f-d36c4370d16c\\scratch\\suwatte-sources\\dist\\sources\\mangahub.stt"
        )
        if (!sttFile.exists()) return@runBlocking

        val source = SuwatteCatalogSource(
            id = "en.ldez.mangahub",
            name = "MangaHub",
            version = "1.6"
        )
        SuwatteJsRuntime(source, sttFile.readText(Charsets.UTF_8)).use { runtime ->
            val cfg = runtime.getConfiguration()
            assertEquals("https://mangahub.io/", cfg.imageReferer)

            val home = runtime.getHomePage()
            assertTrue(home.feeds.isNotEmpty())

            val sort = runtime.getSortOptions()
            assertTrue(sort.options.isNotEmpty())
        }
    }
}
