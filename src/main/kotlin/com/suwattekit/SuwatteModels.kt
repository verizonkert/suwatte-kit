package com.suwattekit

import kotlinx.serialization.Serializable
import java.io.File

/**
 * Content rating declared by a Suwatte source or title.
 * Matches `@suwatte/toolchain` `ContentRating` enum.
 */
enum class SuwatteContentRating(val code: Int) {
    EVERYONE(0),
    SUGGESTIVE(1),
    MATURE(2),
    UNKNOWN(3);

    companion object {
        fun fromCode(code: Int?): SuwatteContentRating = when (code) {
            0 -> EVERYONE
            1 -> SUGGESTIVE
            2 -> MATURE
            else -> UNKNOWN
        }
    }
}

/**
 * Publication status of a title.
 * Matches `@suwatte/toolchain` `ContentStatus` enum.
 */
enum class SuwatteContentStatus(val code: Int) {
    UNKNOWN(0),
    ONGOING(1),
    COMPLETED(2),
    CANCELLED(3),
    HIATUS(4);

    companion object {
        fun fromCode(code: Int?): SuwatteContentStatus = when (code) {
            1 -> ONGOING
            2 -> COMPLETED
            3 -> CANCELLED
            4 -> HIATUS
            else -> UNKNOWN
        }
    }
}

/**
 * Media type of a title.
 * Matches `@suwatte/toolchain` `ContentType` enum.
 */
enum class SuwatteContentType(val code: Int) {
    MANGA(0),
    MANHUA(1),
    MANHWA(2),
    COMIC(3),
    NOVEL(4);

    companion object {
        fun fromCode(code: Int?): SuwatteContentType = when (code) {
            1 -> MANHUA
            2 -> MANHWA
            3 -> COMIC
            4 -> NOVEL
            else -> MANGA
        }
    }
}

/**
 * Preferred reading direction/mode.
 * Matches `@suwatte/toolchain` `ReadingMode` enum.
 */
enum class SuwatteReadingMode(val code: Int) {
    PAGED_MANGA(0),
    PAGED_COMIC(1),
    PAGED_VERTICAL(2),
    VERTICAL(3);

    companion object {
        fun fromCode(code: Int?): SuwatteReadingMode = when (code) {
            1 -> PAGED_COMIC
            2 -> PAGED_VERTICAL
            3 -> VERTICAL
            else -> PAGED_MANGA
        }
    }
}

/**
 * Source-level configuration returned by `getConfiguration()` or embedded in `sources.json`.
 */
@Serializable
data class SuwatteSourceConfiguration(
    val imageReferer: String? = null,
    val endpoint: List<String> = emptyList(),
    val useClientForImageRequests: Boolean = false,
    val urlHosts: List<String> = emptyList()
)

/**
 * Metadata for a single source entry in a Suwatte catalog (`sources.json`).
 */
@Serializable
data class SuwatteCatalogSource(
    val id: String,
    val name: String,
    val version: String,
    val website: String = "",
    val languages: List<String> = emptyList(),
    val rating: SuwatteContentRating = SuwatteContentRating.UNKNOWN,
    val thumbnail: String = "",
    val thumbnailUrl: String = "",
    val path: String = "",
    val scriptUrl: String = "",
    val variantId: String = id,
    val sourceId: String = id,
    val environment: String = "jsc",
    val capabilities: List<String> = emptyList(),
    val config: SuwatteSourceConfiguration? = null,
    val repoBaseUrl: String = ""
) {
    /**
     * Returns `true` if this catalog entry targets an execution environment supported by `suwatte-kit`
     * (`jsc`, `source`, or `webkit`/`webview` when [allowWebView] is `true`) and has a valid ID & script URL.
     */
    fun isSupported(allowWebView: Boolean = true): Boolean {
        if (id.isBlank() || scriptUrl.isBlank()) return false
        val env = environment.trim().lowercase()
        return when (env) {
            "", "jsc", "source", "js" -> true
            "webkit", "webview", "browser" -> allowWebView
            else -> false
        }
    }
}

/**
 * Parsed Suwatte repository catalog (`sources.json`).
 */
@Serializable
data class SuwatteCatalog(
    val catalogVersion: Int = 2,
    val generatedAt: String = "",
    val listName: String = "",
    val baseUrl: String = "",
    val sources: List<SuwatteCatalogSource> = emptyList()
) {
    /**
     * Returns only the sources in this catalog that are supported by `suwatte-kit`.
     */
    fun supportedSources(allowWebView: Boolean = true): List<SuwatteCatalogSource> =
        sources.filter { it.isSupported(allowWebView) }
}

/**
 * Represents a locally installed Suwatte `.stt` extension on disk.
 */
data class SuwatteInstalledExtension(
    val source: SuwatteCatalogSource,
    val scriptFile: File,
    val installedAtMillis: Long,
    val sha256: String? = null
)

/**
 * Represents an available update for an installed extension.
 */
data class SuwatteExtensionUpdate(
    val installed: SuwatteInstalledExtension,
    val remote: SuwatteCatalogSource
)

/**
 * Result of validating a `.stt` extension package before or after installation.
 */
data class SuwatteValidationResult(
    val isValid: Boolean,
    val errors: List<String> = emptyList(),
    val warnings: List<String> = emptyList(),
    val sha256: String = ""
)

/**
 * Setup readiness state reported by `getSetupState()`.
 */
@Serializable
data class SuwatteSetupState(
    val ready: Boolean = true,
    val message: String? = null
)

@Serializable
data class SuwatteStatistics(
    val rating: Double? = null,
    val favorites: Int? = null,
    val bookmarks: Int? = null,
    val views: Int? = null
)

@Serializable
data class SuwatteCredit(
    val name: String,
    val role: String? = null,
    val image: String? = null
)

@Serializable
data class SuwatteWebLink(
    val title: String,
    val url: String
)

@Serializable
data class SuwatteTag(
    val id: String,
    val title: String,
    val rating: SuwatteContentRating? = null
)

@Serializable
data class SuwatteTagSection(
    val id: String,
    val title: String,
    val subtitle: String? = null,
    val tags: List<SuwatteTag> = emptyList()
)

/**
 * Lightweight item returned in home feeds, item lists, and search results.
 */
@Serializable
data class SuwatteItem(
    val id: String,
    val title: String,
    val subtitle: String? = null,
    val coverImage: String? = null,
    val bannerImage: String? = null,
    val webUrl: String? = null,
    val statistics: SuwatteStatistics? = null,
    val rating: SuwatteContentRating = SuwatteContentRating.UNKNOWN,
    val isStandalone: Boolean? = null,
    val contextJson: String? = null
)

@Serializable
data class SuwatteItemCollection(
    val id: String,
    val title: String,
    val subtitle: String? = null,
    val items: List<SuwatteItem> = emptyList()
)

/**
 * Paged list of items returned by `getItemList` and `getSearchResults`.
 */
@Serializable
data class SuwattePagedItemList(
    val total: Int? = null,
    val isLastPage: Boolean = true,
    val items: List<SuwatteItem> = emptyList()
)

/**
 * Full title details returned by `getContent(contentId)`.
 */
@Serializable
data class SuwatteContent(
    val title: String,
    val coverImage: String = "",
    val bannerImage: String? = null,
    val artworks: List<String> = emptyList(),
    val webUrl: String? = null,
    val rating: SuwatteContentRating = SuwatteContentRating.UNKNOWN,
    val status: SuwatteContentStatus? = null,
    val contentType: SuwatteContentType? = null,
    val readingMode: SuwatteReadingMode? = null,
    val isStandalone: Boolean? = null,
    val statistics: SuwatteStatistics? = null,
    val credits: List<SuwatteCredit> = emptyList(),
    val summary: String? = null,
    val additionalTitles: List<String> = emptyList(),
    val additionalDetails: Map<String, String> = emptyMap(),
    val genres: List<SuwatteTag> = emptyList(),
    val properties: List<SuwatteTagSection> = emptyList(),
    val collections: List<SuwatteItemCollection> = emptyList(),
    val links: List<SuwatteWebLink> = emptyList(),
    val chapters: List<SuwatteChapter> = emptyList(),
    val contextJson: String? = null
)

@Serializable
data class SuwatteChapterProvider(
    val id: String,
    val name: String,
    val links: List<SuwatteWebLink> = emptyList()
)

/**
 * Single chapter entry returned by `getChapters(contentId)` or embedded in `Content.chapters`.
 */
@Serializable
data class SuwatteChapter(
    val id: String,
    val index: Int = 0,
    val number: Double = -1.0,
    val volume: Double? = null,
    val language: String? = null,
    val title: String? = null,
    val dateIso: String? = null,
    val webUrl: String? = null,
    val coverImage: String? = null,
    val isSpecial: Boolean = false,
    val isLocked: Boolean = false,
    val providers: List<SuwatteChapterProvider> = emptyList(),
    val dataJson: String? = null
)

/**
 * Single image page within a chapter returned by `getChapterPages`.
 */
@Serializable
data class SuwatteChapterPage(
    val url: String? = null,
    val b64: String? = null,
    val contextJson: String? = null
)

/**
 * Novel chapter text returned by `getChapterText`.
 */
@Serializable
data class SuwatteChapterText(
    val format: String = "html",
    val body: String = ""
)

@Serializable
data class SuwatteItemListRequest(
    val key: String? = null,
    val sort: SuwatteSortSelection? = null,
    val disableSorting: Boolean? = null
)

@Serializable
data class SuwatteHomePageFeed(
    val id: String,
    val title: String,
    val page: String? = null,
    val list: SuwatteItemListRequest? = null
)

@Serializable
data class SuwatteHomePage(
    val feeds: List<SuwatteHomePageFeed> = emptyList()
)

@Serializable
data class SuwatteItemPageSection(
    val id: String,
    val title: String,
    val subtitle: String? = null,
    val style: Int? = null,
    val items: List<SuwatteItem> = emptyList()
)

@Serializable
data class SuwatteItemPageResponse(
    val sections: List<SuwatteItemPageSection> = emptyList(),
    val isLastPage: Boolean = true
)

@Serializable
data class SuwatteLabeledOption(
    val id: String,
    val title: String
)

@Serializable
data class SuwatteSortSelection(
    val key: String,
    val ascending: Boolean? = null
)

@Serializable
data class SuwatteSortOptions(
    val options: List<SuwatteLabeledOption> = emptyList(),
    val disableOrdering: Boolean = false
)

enum class SuwatteFilterKind {
    TOGGLE,
    PICKER,
    SELECT,
    TEXT
}

@Serializable
data class SuwatteSearchFilter(
    val id: String,
    val title: String,
    val subtitle: String? = null,
    val kind: SuwatteFilterKind,
    val options: List<SuwatteLabeledOption> = emptyList(),
    val exclude: Boolean = false
)

@Serializable
data class SuwatteSearchScope(
    val id: String,
    val title: String,
    val supportsQuery: Boolean = true,
    val setupState: SuwatteSetupState? = null
)

@Serializable
data class SuwatteSearchScopes(
    val defaultScopeId: String,
    val scopes: List<SuwatteSearchScope> = emptyList()
)

@Serializable
data class SuwatteSearchOptions(
    val filters: List<SuwatteSearchFilter> = emptyList(),
    val sortOptions: SuwatteSortOptions? = null
)

/**
 * Filter value passed into `SuwatteSearchRequest`.
 */
sealed class SuwatteFilterValue {
    data class Toggle(val value: Boolean) : SuwatteFilterValue()
    data class Picker(val optionId: String) : SuwatteFilterValue()
    data class Select(val include: List<String> = emptyList(), val exclude: List<String> = emptyList()) : SuwatteFilterValue()
    data class Text(val value: String) : SuwatteFilterValue()
}

data class SuwatteSearchRequest(
    val query: String? = null,
    val sort: SuwatteSortSelection? = null,
    val filters: Map<String, SuwatteFilterValue> = emptyMap(),
    val scopeId: String? = null
)

/**
 * Resolved image request produced by `willRequestImage` or source configuration.
 */
data class SuwatteResolvedImageRequest(
    val url: String,
    val headers: Map<String, String> = emptyMap()
)

/**
 * Progress states emitted by [SuwatteChapterDownloader].
 */
sealed class SuwatteDownloadStatus {
    data class Downloading(
        val downloadedPages: Int,
        val totalPages: Int,
        val progress: Float
    ) : SuwatteDownloadStatus()

    data class Completed(
        val outputDir: File,
        val totalPages: Int
    ) : SuwatteDownloadStatus()

    data class Error(
        val cause: Throwable
    ) : SuwatteDownloadStatus()
}
