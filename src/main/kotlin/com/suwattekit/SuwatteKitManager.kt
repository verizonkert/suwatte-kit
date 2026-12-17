package com.suwattekit

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * High-level manager for installing, caching, loading, and uninstalling
 * Suwatte `.stt` extensions in a local directory.
 */
class SuwatteKitManager(
    private val extensionsDir: File,
    private val httpClient: OkHttpClient = SuwatteJsRuntime.defaultHttpClient,
    private val isSafeModeEnabled: Boolean = false,
    private val webViewBridge: SuwatteWebViewBridge? = null
) {
    private val json = Json {
        ignoreUnknownKeys = true
        prettyPrint = true
    }

    private val runtimeCache = ConcurrentHashMap<String, SuwatteJsRuntime>()
    private val objectStores = ConcurrentHashMap<String, ConcurrentHashMap<String, String>>()
    private val secureStores = ConcurrentHashMap<String, ConcurrentHashMap<String, String>>()

    init {
        if (!extensionsDir.exists()) {
            extensionsDir.mkdirs()
        }
    }

    /**
     * Downloads and installs a Suwatte `.stt` source bundle from its remote catalog entry.
     */
    suspend fun installFromRemote(source: SuwatteCatalogSource): SuwatteInstalledExtension =
        withContext(Dispatchers.IO) {
            val scriptContent = SuwatteRepoParser.executeGet(source.scriptUrl, httpClient)
            installFromScript(source, scriptContent)
        }

    /**
     * Installs a Suwatte source from an already-fetched `.stt` bundle string.
     */
    fun installFromScript(
        source: SuwatteCatalogSource,
        scriptContent: String
    ): SuwatteInstalledExtension {
        val extDir = extensionDir(source.id)
        if (!extDir.exists()) extDir.mkdirs()

        val scriptFile = File(extDir, SCRIPT_FILE_NAME)
        scriptFile.writeText(scriptContent, Charsets.UTF_8)

        val metaFile = File(extDir, META_FILE_NAME)
        metaFile.writeText(json.encodeToString(source), Charsets.UTF_8)

        runtimeCache.remove(source.id)?.close()
        return SuwatteInstalledExtension(
            source = source,
            scriptFile = scriptFile,
            installedAtMillis = scriptFile.lastModified()
        )
    }

    /**
     * Lists all locally installed Suwatte extensions.
     */
    fun listInstalled(): List<SuwatteInstalledExtension> {
        val dirs = extensionsDir.listFiles { file -> file.isDirectory } ?: return emptyList()
        return dirs.mapNotNull { dir ->
            val metaFile = File(dir, META_FILE_NAME)
            if (!metaFile.exists()) return@mapNotNull null
            val source = runCatching {
                json.decodeFromString<SuwatteCatalogSource>(metaFile.readText(Charsets.UTF_8))
            }.getOrNull() ?: return@mapNotNull null

            val scriptFile = File(dir, SCRIPT_FILE_NAME).takeIf { it.exists() } ?: return@mapNotNull null

            SuwatteInstalledExtension(
                source = source,
                scriptFile = scriptFile,
                installedAtMillis = scriptFile.lastModified()
            )
        }.sortedBy { it.source.name.lowercase() }
    }

    /**
     * Returns a cached or newly-created [SuwatteJsRuntime] for an installed extension.
     */
    fun getOrLoadSource(installed: SuwatteInstalledExtension): SuwatteJsRuntime {
        return runtimeCache.computeIfAbsent(installed.source.id) {
            val script = installed.scriptFile.readText(Charsets.UTF_8)
            val objStore = objectStores.computeIfAbsent(installed.source.id) { ConcurrentHashMap() }
            val secStore = secureStores.computeIfAbsent(installed.source.id) { ConcurrentHashMap() }
            SuwatteJsRuntime(
                sourceInfo = installed.source,
                scriptContent = script,
                httpClient = httpClient,
                objectStore = objStore,
                secureStore = secStore,
                isSafeModeEnabled = isSafeModeEnabled,
                webViewBridge = webViewBridge
            )
        }
    }

    /**
     * Looks up an installed extension by [sourceId] and returns its [SuwatteJsRuntime].
     */
    fun getOrLoadSource(sourceId: String): SuwatteJsRuntime? {
        runtimeCache[sourceId]?.let { return it }
        val installed = listInstalled().firstOrNull { it.source.id == sourceId } ?: return null
        return getOrLoadSource(installed)
    }

    /**
     * Uninstalls a locally cached extension by [sourceId].
     */
    fun uninstall(sourceId: String): Boolean {
        runtimeCache.remove(sourceId)?.close()
        objectStores.remove(sourceId)
        secureStores.remove(sourceId)
        val dir = extensionDir(sourceId)
        return if (dir.exists()) dir.deleteRecursively() else false
    }

    /**
     * Closes all cached QuickJS runtimes.
     */
    fun closeAll() {
        runtimeCache.values.forEach { runCatching { it.close() } }
        runtimeCache.clear()
    }

    private fun extensionDir(sourceId: String): File {
        val safeId = sourceId.replace(Regex("[^a-zA-Z0-9._-]"), "_")
        return File(extensionsDir, safeId)
    }

    companion object {
        private const val SCRIPT_FILE_NAME = "source.stt"
        private const val META_FILE_NAME = "metadata.json"
    }
}
