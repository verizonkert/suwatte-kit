package com.suwattekit

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Fetches and parses Suwatte extension repository catalogs (`sources.json`).
 */
object SuwatteRepoParser {

    val defaultHttpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()
    }

    /**
     * Fetches and parses a Suwatte repository's `sources.json` (v7) or `runners.json` (v5/v6).
     * Accepts either a base repo URL (e.g. `https://ld3z.github.io/suwatte-sources` or `https://aegir.mantton.com`)
     * or a direct URL to `sources.json` / `runners.json`.
     */
    suspend fun fetchCatalog(
        repoUrl: String,
        httpClient: OkHttpClient = defaultHttpClient
    ): SuwatteCatalog = withContext(Dispatchers.IO) {
        val trimmed = repoUrl.trim().trimEnd('/')
        if (trimmed.endsWith(".json", ignoreCase = true)) {
            val baseUrl = trimmed.substringBeforeLast('/')
            val body = executeGet(trimmed, httpClient)
            return@withContext parseSourcesJson(body, baseUrl)
        }

        val sourcesUrl = "$trimmed/sources.json"
        val runnersUrl = "$trimmed/runners.json"
        val body = runCatching { executeGet(sourcesUrl, httpClient) }
            .getOrElse { executeGet(runnersUrl, httpClient) }
        parseSourcesJson(body, trimmed)
    }

    /**
     * Parses raw `sources.json` (v7) or `runners.json` (v5/v6) text into a [SuwatteCatalog].
     */
    fun parseSourcesJson(jsonText: String, baseUrl: String = ""): SuwatteCatalog {
        val cleanBase = baseUrl.trimEnd('/')
        val root = JSONObject(jsonText)

        if (root.has("runners") && !root.has("sources")) {
            return parseRunnersJson(root, cleanBase)
        }

        val catalogVersion = root.optInt("catalogVersion", 2)
        val generatedAt = root.optString("generatedAt", "")
        val listName = root.optString("listName", "")
            .ifBlank { cleanBase.substringAfter("://").substringBefore("/") }

        val sourcesArr = root.optJSONArray("sources") ?: JSONArray()
        val sources = buildList {
            for (i in 0 until sourcesArr.length()) {
                val obj = sourcesArr.optJSONObject(i) ?: continue
                val id = obj.optString("id").takeIf { it.isNotBlank() } ?: continue
                val name = obj.optString("name").ifBlank { id }
                val version = obj.opt("version")?.toString()?.takeIf { it.isNotBlank() } ?: "1.0"
                val path = obj.optString("path").ifBlank { id }
                val thumbnail = obj.optString("thumbnail", "")

                val scriptUrl = if (cleanBase.isNotBlank()) {
                    "$cleanBase/sources/$path.stt"
                } else {
                    "sources/$path.stt"
                }

                val thumbnailUrl = when {
                    thumbnail.isBlank() -> ""
                    thumbnail.startsWith("http://") || thumbnail.startsWith("https://") -> thumbnail
                    cleanBase.isNotBlank() -> "$cleanBase/assets/$thumbnail"
                    else -> "assets/$thumbnail"
                }

                val languages = obj.optJSONArray("languages").toStringList()
                val capabilities = obj.optJSONArray("capabilities").toStringList()
                val configObj = obj.optJSONObject("config")
                val config = configObj?.let { cfg ->
                    SuwatteSourceConfiguration(
                        imageReferer = cfg.optString("imageReferer").takeIf { it.isNotBlank() },
                        endpoint = cfg.optJSONArray("endpoint").toStringList(),
                        useClientForImageRequests = cfg.optBoolean("useClientForImageRequests", false),
                        urlHosts = cfg.optJSONArray("urlHosts").toStringList()
                    )
                }

                add(
                    SuwatteCatalogSource(
                        id = id,
                        name = name,
                        version = version,
                        website = obj.optString("website", ""),
                        languages = languages,
                        rating = SuwatteContentRating.fromCode(obj.optInt("rating", 3)),
                        thumbnail = thumbnail,
                        thumbnailUrl = thumbnailUrl,
                        path = path,
                        scriptUrl = scriptUrl,
                        variantId = obj.optString("variantId").ifBlank { id },
                        sourceId = obj.optString("sourceId").ifBlank { id },
                        environment = obj.optString("environment").ifBlank { "jsc" },
                        capabilities = capabilities,
                        config = config,
                        repoBaseUrl = cleanBase
                    )
                )
            }
        }

        return SuwatteCatalog(
            catalogVersion = catalogVersion,
            generatedAt = generatedAt,
            listName = listName,
            baseUrl = cleanBase,
            sources = sources
        )
    }

    private fun parseRunnersJson(root: JSONObject, cleanBase: String): SuwatteCatalog {
        val listName = root.optString("listName", "")
            .ifBlank { cleanBase.substringAfter("://").substringBefore("/") }
        val runnersArr = root.optJSONArray("runners") ?: JSONArray()
        val sources = buildList {
            for (i in 0 until runnersArr.length()) {
                val obj = runnersArr.optJSONObject(i) ?: continue
                val id = obj.optString("id").takeIf { it.isNotBlank() } ?: continue
                val name = obj.optString("name").ifBlank { id }
                val version = obj.opt("version")?.toString()?.takeIf { it.isNotBlank() } ?: "1.0"
                val path = obj.optString("path").ifBlank { id }
                val thumbnail = obj.optString("thumbnail", "")

                val scriptUrl = if (cleanBase.isNotBlank()) {
                    "$cleanBase/runners/$path.stt"
                } else {
                    "runners/$path.stt"
                }

                val thumbnailUrl = when {
                    thumbnail.isBlank() -> ""
                    thumbnail.startsWith("http://") || thumbnail.startsWith("https://") -> thumbnail
                    cleanBase.isNotBlank() -> "$cleanBase/assets/$thumbnail"
                    else -> "assets/$thumbnail"
                }

                val languages = obj.optJSONArray("supportedLanguages").toStringList()
                    .ifEmpty { obj.optJSONArray("languages").toStringList() }

                add(
                    SuwatteCatalogSource(
                        id = id,
                        name = name,
                        version = version,
                        website = obj.optString("website", ""),
                        languages = languages,
                        rating = SuwatteContentRating.fromCode(if (obj.has("rating")) obj.optInt("rating", 3) else 3),
                        thumbnail = thumbnail,
                        thumbnailUrl = thumbnailUrl,
                        path = path,
                        scriptUrl = scriptUrl,
                        variantId = id,
                        sourceId = id,
                        environment = obj.optString("environment").ifBlank { "source" },
                        capabilities = emptyList(),
                        config = null,
                        repoBaseUrl = cleanBase
                    )
                )
            }
        }
        return SuwatteCatalog(
            catalogVersion = 1,
            generatedAt = root.optString("generatedAt", ""),
            listName = listName,
            baseUrl = cleanBase,
            sources = sources
        )
    }

    internal fun executeGet(url: String, httpClient: OkHttpClient): String {
        val request = Request.Builder()
            .url(url)
            .get()
            .header("User-Agent", "suwatte-kit/0.1.0")
            .build()

        httpClient.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                throw IOException("HTTP ${response.code} fetching $url")
            }
            return response.body?.string() ?: throw IOException("Empty body from $url")
        }
    }

    private fun JSONArray?.toStringList(): List<String> {
        if (this == null) return emptyList()
        return buildList {
            for (i in 0 until length()) {
                val item = optString(i)
                if (item.isNotBlank()) add(item)
            }
        }
    }
}
