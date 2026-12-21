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
    private val webViewBridge: SuwatteWebViewBridge? = null,
    private val persistStores: Boolean = true,
    private val storeProvider: SuwatteStoreProvider? = null,
    private val callTimeoutMs: Long = SuwatteJsRuntime.DEFAULT_CALL_TIMEOUT_MS
) {
    private val json = Json {
        ignoreUnknownKeys = true
        prettyPrint = true
    }

    private val runtimeCache = ConcurrentHashMap<String, SuwatteJsRuntime>()
    private val memoryObjectStores = ConcurrentHashMap<String, ConcurrentHashMap<String, String>>()
    private val memorySecureStores = ConcurrentHashMap<String, ConcurrentHashMap<String, String>>()
    private val resolvedStoreProvider: SuwatteStoreProvider? = storeProvider ?: if (persistStores) {
        DiskSuwatteStoreProvider(extensionsDir)
    } else {
        null
    }

    /**
     * Disk-backed resource cache rooted in `<extensionsDir>/cache`.
     */
    val resourceCache: SuwatteResourceCache by lazy {
        SuwatteResourceCache(File(extensionsDir, "cache"))
    }

    init {
        if (!extensionsDir.exists()) {
            extensionsDir.mkdirs()
        }
    }

    /**
     * Downloads, validates, and installs a Suwatte `.stt` source bundle from its remote catalog entry.
     */
    suspend fun installFromRemote(
        source: SuwatteCatalogSource,
        expectedSha256: String? = null,
        verifyRuntimeBootstrap: Boolean = false
    ): SuwatteInstalledExtension = withContext(Dispatchers.IO) {
        val scriptContent = SuwatteRepoParser.executeGet(source.scriptUrl, httpClient)
        installFromScript(
            source = source,
            scriptContent = scriptContent,
            expectedSha256 = expectedSha256,
            verifyRuntimeBootstrap = verifyRuntimeBootstrap
        )
    }

    /**
     * Installs a Suwatte source from an already-fetched `.stt` bundle string after validation.
     *
     * @throws SuwatteValidationException if validation or [expectedSha256] check fails.
     */
    fun installFromScript(
        source: SuwatteCatalogSource,
        scriptContent: String,
        expectedSha256: String? = null,
        verifyRuntimeBootstrap: Boolean = false
    ): SuwatteInstalledExtension {
        val validation = SuwatteExtensionValidator.validateScript(
            source = source,
            scriptContent = scriptContent,
            expectedSha256 = expectedSha256,
            verifyRuntimeBootstrap = verifyRuntimeBootstrap
        )
        if (!validation.isValid) {
            throw SuwatteValidationException(
                message = validation.errors.joinToString("; "),
                errors = validation.errors
            )
        }

        val extDir = extensionDir(source.id)
        if (!extDir.exists()) extDir.mkdirs()

        val scriptFile = File(extDir, SCRIPT_FILE_NAME)
        scriptFile.writeText(scriptContent, Charsets.UTF_8)

        val metaFile = File(extDir, META_FILE_NAME)
        metaFile.writeText(json.encodeToString(source), Charsets.UTF_8)

        val shaFile = File(extDir, SHA256_FILE_NAME)
        shaFile.writeText(validation.sha256, Charsets.UTF_8)

        runtimeCache.remove(source.id)?.close()
        return SuwatteInstalledExtension(
            source = source,
            scriptFile = scriptFile,
            installedAtMillis = scriptFile.lastModified(),
            sha256 = validation.sha256
        )
    }

    /**
     * Returns `true` if [remote] has a higher version than [installed].
     */
    fun isUpdateAvailable(
        installed: SuwatteInstalledExtension,
        remote: SuwatteCatalogSource
    ): Boolean = SuwatteExtensionValidator.compareVersions(remote.version, installed.source.version) > 0

    /**
     * Compares locally installed extensions against [catalog] and returns any available updates.
     */
    fun checkForUpdates(catalog: SuwatteCatalog): List<SuwatteExtensionUpdate> {
        val remoteById = catalog.sources.associateBy { it.id }
        return listInstalled().mapNotNull { installed ->
            val remote = remoteById[installed.source.id] ?: return@mapNotNull null
            if (isUpdateAvailable(installed, remote)) {
                SuwatteExtensionUpdate(installed = installed, remote = remote)
            } else {
                null
            }
        }
    }

    /**
     * Downloads and installs [remote] as an update (preserving existing persistent `ObjectStore`/`SecureStore` data).
     */
    suspend fun updateFromRemote(
        remote: SuwatteCatalogSource,
        expectedSha256: String? = null,
        verifyRuntimeBootstrap: Boolean = false
    ): SuwatteInstalledExtension = installFromRemote(remote, expectedSha256, verifyRuntimeBootstrap)

    /**
     * Installs [source] if not yet installed, or updates it if [source] has a newer version.
     */
    suspend fun installOrUpdate(
        source: SuwatteCatalogSource,
        expectedSha256: String? = null,
        verifyRuntimeBootstrap: Boolean = false
    ): SuwatteInstalledExtension {
        val existing = listInstalled().firstOrNull { it.source.id == source.id }
        if (existing != null && !isUpdateAvailable(existing, source)) {
            return existing
        }
        return installFromRemote(source, expectedSha256, verifyRuntimeBootstrap)
    }

    /**
     * Verifies the on-disk integrity of [installed] against its recorded SHA-256 digest.
     */
    fun verifyIntegrity(installed: SuwatteInstalledExtension): Boolean =
        SuwatteExtensionValidator.verifyInstalled(installed)

    /**
     * Lists all locally installed Suwatte extensions.
     */
    fun listInstalled(): List<SuwatteInstalledExtension> {
        val dirs = extensionsDir.listFiles { file -> file.isDirectory && file.name != "cache" } ?: return emptyList()
        return dirs.mapNotNull { dir ->
            val metaFile = File(dir, META_FILE_NAME)
            if (!metaFile.exists()) return@mapNotNull null
            val source = runCatching {
                json.decodeFromString<SuwatteCatalogSource>(metaFile.readText(Charsets.UTF_8))
            }.getOrNull() ?: return@mapNotNull null

            val scriptFile = File(dir, SCRIPT_FILE_NAME).takeIf { it.exists() } ?: return@mapNotNull null
            val shaFile = File(dir, SHA256_FILE_NAME)
            val sha256 = if (shaFile.exists()) {
                runCatching { shaFile.readText(Charsets.UTF_8).trim() }.getOrNull()?.takeIf { it.isNotBlank() }
            } else {
                null
            }

            SuwatteInstalledExtension(
                source = source,
                scriptFile = scriptFile,
                installedAtMillis = scriptFile.lastModified(),
                sha256 = sha256
            )
        }.sortedBy { it.source.name.lowercase() }
    }

    /**
     * Returns a cached or newly-created [SuwatteJsRuntime] for an installed extension.
     */
    fun getOrLoadSource(installed: SuwatteInstalledExtension): SuwatteJsRuntime {
        return runtimeCache.computeIfAbsent(installed.source.id) {
            val script = installed.scriptFile.readText(Charsets.UTF_8)
            val objStore = resolvedStoreProvider?.openObjectStore(installed.source.id)
                ?: memoryObjectStores.computeIfAbsent(installed.source.id) { ConcurrentHashMap() }
            val secStore = resolvedStoreProvider?.openSecureStore(installed.source.id)
                ?: memorySecureStores.computeIfAbsent(installed.source.id) { ConcurrentHashMap() }
            SuwatteJsRuntime(
                sourceInfo = installed.source,
                scriptContent = script,
                httpClient = httpClient,
                objectStore = objStore,
                secureStore = secStore,
                isSafeModeEnabled = isSafeModeEnabled,
                webViewBridge = webViewBridge,
                callTimeoutMs = callTimeoutMs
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
        resolvedStoreProvider?.clearStores(sourceId)
        memoryObjectStores.remove(sourceId)
        memorySecureStores.remove(sourceId)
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
        private const val SHA256_FILE_NAME = "source.sha256"
    }
}
