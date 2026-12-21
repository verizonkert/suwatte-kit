package com.suwattekit

import kotlinx.coroutines.runBlocking
import java.io.File
import java.security.MessageDigest

/**
 * Exception thrown when a `.stt` extension package fails validation or integrity checks.
 */
class SuwatteValidationException(
    message: String,
    val errors: List<String> = listOf(message)
) : IllegalArgumentException(message)

/**
 * Validates `.stt` extension scripts, computes SHA-256 checksums, and compares extension versions.
 */
object SuwatteExtensionValidator {

    private const val MAX_SCRIPT_BYTES = 16 * 1024 * 1024 // 16 MB safety limit

    /**
     * Computes the lowercase hex SHA-256 digest of [content].
     */
    fun sha256(content: String): String = sha256(content.toByteArray(Charsets.UTF_8))

    /**
     * Computes the lowercase hex SHA-256 digest of [bytes].
     */
    fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256")
            .digest(bytes)
            .joinToString("") { "%02x".format(it) }

    /**
     * Validates a `.stt` script bundle statically, optionally checking [expectedSha256]
     * and optionally performing a QuickJS bootstrap dry-run ([verifyRuntimeBootstrap]).
     */
    fun validateScript(
        source: SuwatteCatalogSource,
        scriptContent: String,
        expectedSha256: String? = null,
        verifyRuntimeBootstrap: Boolean = false
    ): SuwatteValidationResult {
        val errors = mutableListOf<String>()
        val warnings = mutableListOf<String>()

        if (source.id.isBlank()) {
            errors += "Extension source.id must not be blank."
        }
        if (scriptContent.isBlank()) {
            errors += "Extension script is empty."
        }

        val byteCount = scriptContent.toByteArray(Charsets.UTF_8).size
        if (byteCount > MAX_SCRIPT_BYTES) {
            errors += "Extension script exceeds maximum allowed size ($byteCount > $MAX_SCRIPT_BYTES bytes)."
        }

        val actualHash = sha256(scriptContent)
        if (!expectedSha256.isNullOrBlank() && !actualHash.equals(expectedSha256.trim(), ignoreCase = true)) {
            errors += "SHA-256 checksum mismatch: expected $expectedSha256, got $actualHash."
        }

        val hasPackageSymbol = scriptContent.contains("SourcePackage") || scriptContent.contains("STTPackage")
        if (!hasPackageSymbol) {
            warnings += "Script does not reference SourcePackage or STTPackage."
        }

        if (!source.isSupported(allowWebView = true)) {
            warnings += "Extension environment '${source.environment}' may not be supported."
        }

        if (errors.isEmpty() && verifyRuntimeBootstrap) {
            val bootstrapError = runCatching {
                runBlocking {
                    SuwatteJsRuntime(source, scriptContent).use { rt ->
                        rt.getConfiguration()
                    }
                }
            }.exceptionOrNull()
            if (bootstrapError != null) {
                errors += "QuickJS bootstrap failed: ${bootstrapError.message ?: bootstrapError::class.simpleName}"
            }
        }

        return SuwatteValidationResult(
            isValid = errors.isEmpty(),
            errors = errors,
            warnings = warnings,
            sha256 = actualHash
        )
    }

    /**
     * Verifies that an installed [SuwatteInstalledExtension]'s `.stt` file on disk
     * still exists, is non-empty, and matches its recorded [SuwatteInstalledExtension.sha256] (if present).
     */
    fun verifyInstalled(installed: SuwatteInstalledExtension): Boolean {
        if (!installed.scriptFile.exists() || !installed.scriptFile.isFile) return false
        val bytes = runCatching { installed.scriptFile.readBytes() }.getOrNull() ?: return false
        if (bytes.isEmpty()) return false
        val expected = installed.sha256?.takeIf { it.isNotBlank() } ?: return true
        return sha256(bytes).equals(expected, ignoreCase = true)
    }

    /**
     * Compares two dotted/numeric version strings (e.g. `"1.10"` vs `"1.2"` or `"2.0.1-beta"`).
     * Returns `< 0` if `v1 < v2`, `0` if equal, `> 0` if `v1 > v2`.
     */
    fun compareVersions(v1: String, v2: String): Int {
        val parts1 = tokenizeVersion(v1)
        val parts2 = tokenizeVersion(v2)
        val maxLen = maxOf(parts1.size, parts2.size)
        for (i in 0 until maxLen) {
            val p1 = parts1.getOrElse(i) { 0 }
            val p2 = parts2.getOrElse(i) { 0 }
            if (p1 != p2) return p1.compareTo(p2)
        }
        return 0
    }

    private fun tokenizeVersion(version: String): List<Int> {
        val cleaned = version.trim().removePrefix("v").removePrefix("V")
        if (cleaned.isEmpty()) return emptyList()
        return Regex("\\d+").findAll(cleaned).mapNotNull { it.value.toIntOrNull() }.toList()
    }
}
