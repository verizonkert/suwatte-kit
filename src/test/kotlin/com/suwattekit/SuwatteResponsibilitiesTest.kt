package com.suwattekit

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.Base64

class SuwatteResponsibilitiesTest {

    private fun simpleMockScript(versionTag: String = "v1"): String = """
        var global = globalThis, SourcePackage = (function() {
            class TestSource {
                getConfiguration() {
                    return { imageReferer: "https://example.com/" };
                }
                async getHomePage() {
                    return { feeds: [{ id: "$versionTag", title: "$versionTag", content: { list: { key: "k" } } }] };
                }
                async getSearchResults(req, page) {
                    const prev = await ObjectStore.string("counter");
                    const sec = await SecureStore.string("token");
                    await ObjectStore.set("counter", (req.query || "") + ":" + (prev || ""));
                    await SecureStore.set("token", "secret-" + (req.query || ""));
                    return { isLastPage: true, items: [{ id: "1", title: (prev || "none") + "|" + (sec || "none") }] };
                }
                async getChapterPages(cid, chid) {
                    const p1 = "${Base64.getEncoder().encodeToString("page1-bytes".toByteArray())}";
                    const p2 = "${Base64.getEncoder().encodeToString("page2-bytes".toByteArray())}";
                    return [{ b64: p1 }, { b64: p2 }];
                }
                async getChapterText(cid, chid) {
                    return { format: "plainText", body: "Novel body " + chid };
                }
            }
            return {
                SourceMetadata: { id: "test.ext", name: "Test", version: 1.0 },
                bootstrap: function() { return new TestSource(); }
            };
        })();
    """.trimIndent()

    @Test
    fun `catalog filters supported extensions by environment`() {
        val catalog = SuwatteCatalog(
            sources = listOf(
                SuwatteCatalogSource(id = "a", name = "A", version = "1.0", scriptUrl = "https://x/a.stt", environment = "jsc"),
                SuwatteCatalogSource(id = "b", name = "B", version = "1.0", scriptUrl = "https://x/b.stt", environment = "webkit"),
                SuwatteCatalogSource(id = "c", name = "C", version = "1.0", scriptUrl = "https://x/c.stt", environment = "native-swift"),
                SuwatteCatalogSource(id = "d", name = "D", version = "1.0", scriptUrl = "", environment = "jsc")
            )
        )
        assertEquals(listOf("a", "b"), catalog.supportedSources(allowWebView = true).map { it.id })
        assertEquals(listOf("a"), catalog.supportedSources(allowWebView = false).map { it.id })
    }

    @Test
    fun `validation checksum integrity and version updates work end to end`() = runBlocking {
        val tempDir = Files.createTempDirectory("suwatte-val-test").toFile()
        try {
            val manager = SuwatteKitManager(tempDir)
            val v1Source = SuwatteCatalogSource(id = "test.ext", name = "Test", version = "1.2", scriptUrl = "https://x/a.stt")
            val scriptV1 = simpleMockScript("v1")
            val expectedHash = SuwatteExtensionValidator.sha256(scriptV1)

            // Wrong checksum fails
            try {
                manager.installFromScript(v1Source, scriptV1, expectedSha256 = "deadbeef")
                fail("Expected SuwatteValidationException")
            } catch (e: SuwatteValidationException) {
                assertTrue(e.message!!.contains("SHA-256"))
            }

            // Correct checksum + bootstrap verification succeeds
            val installed = manager.installFromScript(
                source = v1Source,
                scriptContent = scriptV1,
                expectedSha256 = expectedHash,
                verifyRuntimeBootstrap = true
            )
            assertEquals(expectedHash, installed.sha256)
            assertTrue(manager.verifyIntegrity(installed))

            // Tampering on disk fails integrity check
            installed.scriptFile.appendText("\n// tampered")
            assertFalse(manager.verifyIntegrity(installed))

            // Re-install clean v1 and check for updates against v1.10 (numeric compare: 1.10 > 1.2)
            manager.installFromScript(v1Source, scriptV1)
            val v2Source = v1Source.copy(version = "1.10")
            val updates = manager.checkForUpdates(SuwatteCatalog(sources = listOf(v2Source)))
            assertEquals(1, updates.size)
            assertEquals("1.10", updates[0].remote.version)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `object store and encrypted secure store persist across manager restarts`() = runBlocking {
        val tempDir = Files.createTempDirectory("suwatte-store-test").toFile()
        try {
            val source = SuwatteCatalogSource(id = "test.ext", name = "Test", version = "1.0", scriptUrl = "https://x/a.stt")
            val script = simpleMockScript()

            val m1 = SuwatteKitManager(tempDir, persistStores = true)
            val installed1 = m1.installFromScript(source, script)
            val rt1 = m1.getOrLoadSource(installed1)
            val r1 = rt1.search("hello")
            assertEquals("none|none", r1.items[0].title)
            m1.closeAll()

            // Verify encrypted secure store is not plaintext on disk
            val secFile = File(tempDir, "test.ext/secure_store.enc")
            assertTrue(secFile.exists())
            assertFalse(secFile.readBytes().toString(Charsets.UTF_8).contains("secret-hello"))

            // New manager instance reads persisted stores
            val m2 = SuwatteKitManager(tempDir, persistStores = true)
            val rt2 = m2.getOrLoadSource("test.ext")
            assertNotNull(rt2)
            val r2 = rt2!!.search("world")
            assertEquals("hello:|secret-hello", r2.items[0].title)
            m2.closeAll()
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `resource cache respects TTL and clears cleanly`() {
        val tempDir = Files.createTempDirectory("suwatte-cache-test").toFile()
        try {
            val cache = SuwatteResourceCache(tempDir, defaultTtlMillis = 5000L)
            cache.put("catalog:main", """{"sources":[]}""")
            assertEquals("""{"sources":[]}""", cache.get("catalog:main"))
            assertTrue(cache.sizeBytes() > 0L)

            // Expired TTL returns null
            Thread.sleep(20)
            assertNull(cache.get("catalog:main", ttlMillis = 1L))

            cache.put("k2", "v2")
            cache.clear()
            assertEquals(0L, cache.sizeBytes())
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `runtime enforces callTimeoutMs on hung JS and recovers on next call`() = runBlocking {
        val hungScript = """
            var global = globalThis, SourcePackage = (function() {
                class HungSource {
                    async getHomePage() {
                        while (true) {}
                    }
                    async getSetupState() {
                        return { ready: true, message: "recovered" };
                    }
                }
                return { bootstrap: function() { return new HungSource(); } };
            })();
        """.trimIndent()

        val source = SuwatteCatalogSource(id = "test.hung", name = "Hung", version = "1.0")
        SuwatteJsRuntime(source, hungScript, callTimeoutMs = 150L).use { rt ->
            try {
                rt.getHomePage()
                fail("Expected timeout SuwatteRuntimeException")
            } catch (e: SuwatteRuntimeException) {
                assertEquals("test.hung", e.sourceId)
                assertTrue(e.message!!.contains("timed out"))
            }

            // VM should be reset and able to serve subsequent calls
            val state = rt.getSetupState()
            assertTrue(state.ready)
            assertEquals("recovered", state.message)
        }
    }

    @Test
    fun `download queue processes multiple chapters and supports resume`() = runBlocking {
        val tempDir = Files.createTempDirectory("suwatte-dl-test").toFile()
        try {
            val source = SuwatteCatalogSource(id = "test.ext", name = "Test", version = "1.0")
            SuwatteJsRuntime(source, simpleMockScript()).use { rt ->
                val queue = SuwatteDownloadQueue(maxConcurrentDownloads = 2)
                try {
                    val ch1Dir = File(tempDir, "ch1")
                    val ch2Dir = File(tempDir, "ch2")
                    val t1 = queue.enqueue(rt, "c1", "ch1", ch1Dir, isNovel = false)
                    val t2 = queue.enqueue(rt, "c1", "ch2", ch2Dir, isNovel = true)

                    val finalTasks = queue.tasks.first { list ->
                        list.size == 2 && list.all { it.state == SuwatteDownloadTaskState.COMPLETED }
                    }
                    assertEquals(2, finalTasks.first { it.id == t1.id }.totalPages)
                    assertEquals(1, finalTasks.first { it.id == t2.id }.totalPages)
                    assertTrue(File(ch1Dir, "0001.bin").exists())
                    assertTrue(File(ch1Dir, "0002.bin").exists())
                    assertEquals("Novel body ch2", File(ch2Dir, "chapter.txt").readText(Charsets.UTF_8))
                } finally {
                    queue.close()
                }
            }
        } finally {
            tempDir.deleteRecursively()
        }
    }
}
