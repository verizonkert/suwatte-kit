package com.suwattekit

import okhttp3.Cache
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Factory interface for supplying per-extension `ObjectStore` and `SecureStore` maps.
 */
interface SuwatteStoreProvider {
    fun openObjectStore(sourceId: String): MutableMap<String, String>
    fun openSecureStore(sourceId: String): MutableMap<String, String>
    fun clearStores(sourceId: String)
}

/**
 * Default disk-backed [SuwatteStoreProvider] storing:
 * - `object_store.json` as plain JSON per extension
 * - `secure_store.enc` encrypted with AES-256-GCM per extension
 */
class DiskSuwatteStoreProvider(
    private val baseDir: File,
    masterKey: SecretKey? = null
) : SuwatteStoreProvider {

    private val objectStores = ConcurrentHashMap<String, DiskBackedKeyValueMap>()
    private val secureStores = ConcurrentHashMap<String, DiskBackedKeyValueMap>()
    private val resolvedKey: SecretKey by lazy {
        masterKey ?: loadOrCreateMasterKey(File(baseDir, ".suwatte_keystore"))
    }

    init {
        if (!baseDir.exists()) baseDir.mkdirs()
    }

    override fun openObjectStore(sourceId: String): MutableMap<String, String> =
        objectStores.computeIfAbsent(sourceId) {
            val file = File(extensionDir(sourceId), "object_store.json")
            DiskBackedKeyValueMap(file = file, cipherKey = null)
        }

    override fun openSecureStore(sourceId: String): MutableMap<String, String> =
        secureStores.computeIfAbsent(sourceId) {
            val file = File(extensionDir(sourceId), "secure_store.enc")
            DiskBackedKeyValueMap(file = file, cipherKey = resolvedKey)
        }

    override fun clearStores(sourceId: String) {
        objectStores.remove(sourceId)?.clear()
        secureStores.remove(sourceId)?.clear()
    }

    private fun extensionDir(sourceId: String): File {
        val safeId = sourceId.replace(Regex("[^a-zA-Z0-9._-]"), "_")
        return File(baseDir, safeId).apply { if (!exists()) mkdirs() }
    }

    companion object {
        private fun loadOrCreateMasterKey(keyFile: File): SecretKey {
            if (keyFile.exists()) {
                val raw = runCatching { Base64.getDecoder().decode(keyFile.readText(Charsets.UTF_8).trim()) }.getOrNull()
                if (raw != null && raw.size == 32) {
                    return SecretKeySpec(raw, "AES")
                }
            }
            val keyGen = KeyGenerator.getInstance("AES").apply { init(256) }
            val key = keyGen.generateKey()
            keyFile.parentFile?.mkdirs()
            keyFile.writeText(Base64.getEncoder().encodeToString(key.encoded), Charsets.UTF_8)
            return key
        }
    }
}

/**
 * Thread-safe [MutableMap] that persists entries to disk on every mutation,
 * optionally encrypted with AES-256-GCM.
 */
internal class DiskBackedKeyValueMap(
    private val file: File,
    private val cipherKey: SecretKey?
) : AbstractMutableMap<String, String>() {

    private val lock = Any()
    private val backing = ConcurrentHashMap<String, String>()

    init {
        loadFromDisk()
    }

    override val entries: MutableSet<MutableMap.MutableEntry<String, String>>
        get() = backing.entries

    override fun get(key: String): String? = backing[key]

    override fun put(key: String, value: String): String? {
        synchronized(lock) {
            val prev = backing.put(key, value)
            saveToDisk()
            return prev
        }
    }

    override fun remove(key: String): String? {
        synchronized(lock) {
            val prev = backing.remove(key)
            if (prev != null) saveToDisk()
            return prev
        }
    }

    override fun clear() {
        synchronized(lock) {
            backing.clear()
            if (file.exists()) file.delete()
        }
    }

    private fun loadFromDisk() {
        if (!file.exists()) return
        runCatching {
            val jsonText = if (cipherKey != null) {
                decryptBytes(file.readBytes(), cipherKey).toString(Charsets.UTF_8)
            } else {
                file.readText(Charsets.UTF_8)
            }
            val obj = JSONObject(jsonText)
            for (k in obj.keys()) {
                backing[k] = obj.optString(k)
            }
        }
    }

    private fun saveToDisk() {
        file.parentFile?.mkdirs()
        val obj = JSONObject()
        for ((k, v) in backing) {
            obj.put(k, v)
        }
        val bytes = obj.toString().toByteArray(Charsets.UTF_8)
        val outBytes = if (cipherKey != null) encryptBytes(bytes, cipherKey) else bytes
        val tmp = File(file.parentFile, "${file.name}.tmp")
        tmp.writeBytes(outBytes)
        if (!tmp.renameTo(file)) {
            file.writeBytes(outBytes)
            tmp.delete()
        }
    }

    companion object {
        private const val GCM_IV_LEN = 12
        private const val GCM_TAG_BITS = 128
        private val rng = SecureRandom()

        private fun encryptBytes(plain: ByteArray, key: SecretKey): ByteArray {
            val iv = ByteArray(GCM_IV_LEN).also { rng.nextBytes(it) }
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
            val encrypted = cipher.doFinal(plain)
            return ByteArray(iv.size + encrypted.size).apply {
                System.arraycopy(iv, 0, this, 0, iv.size)
                System.arraycopy(encrypted, 0, this, iv.size, encrypted.size)
            }
        }

        private fun decryptBytes(payload: ByteArray, key: SecretKey): ByteArray {
            require(payload.size > GCM_IV_LEN) { "Corrupted encrypted store" }
            val iv = payload.copyOfRange(0, GCM_IV_LEN)
            val cipherText = payload.copyOfRange(GCM_IV_LEN, payload.size)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
            return cipher.doFinal(cipherText)
        }
    }
}

/**
 * Simple disk-backed resource & metadata cache with TTL expiration and size tracking.
 */
class SuwatteResourceCache(
    val cacheDir: File,
    private val defaultTtlMillis: Long = 15 * 60 * 1000L
) {
    init {
        if (!cacheDir.exists()) cacheDir.mkdirs()
    }

    fun get(key: String, ttlMillis: Long = defaultTtlMillis): String? {
        val file = entryFile(key)
        if (!file.exists()) return null
        val age = System.currentTimeMillis() - file.lastModified()
        if (ttlMillis > 0 && age > ttlMillis) {
            file.delete()
            return null
        }
        return runCatching { file.readText(Charsets.UTF_8) }.getOrNull()
    }

    fun put(key: String, value: String) {
        if (!cacheDir.exists()) cacheDir.mkdirs()
        val file = entryFile(key)
        val tmp = File(cacheDir, "${file.name}.tmp")
        tmp.writeText(value, Charsets.UTF_8)
        if (!tmp.renameTo(file)) {
            file.writeText(value, Charsets.UTF_8)
            tmp.delete()
        }
    }

    fun remove(key: String): Boolean = entryFile(key).delete()

    fun clear() {
        cacheDir.listFiles()?.forEach { it.deleteRecursively() }
    }

    fun sizeBytes(): Long {
        return cacheDir.walkTopDown()
            .filter { it.isFile }
            .sumOf { it.length() }
    }

    /**
     * Creates an OkHttp [Cache] rooted inside [cacheDir]/http.
     */
    fun createHttpCache(maxSizeBytes: Long = 50L * 1024L * 1024L): Cache {
        val httpDir = File(cacheDir, "http").apply { if (!exists()) mkdirs() }
        return Cache(httpDir, maxSizeBytes)
    }

    private fun entryFile(key: String): File {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(key.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        return File(cacheDir, "$digest.cache")
    }
}
