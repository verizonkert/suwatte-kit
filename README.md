# suwatte-kit

[![License](https://img.shields.io/badge/License-Apache%202.0-blue.svg)](https://opensource.org/licenses/Apache-2.0)
[![Kotlin](https://img.shields.io/badge/Kotlin-2.1%2B-purple.svg)](https://kotlinlang.org)
[![Platform](https://img.shields.io/badge/Platform-Android%20%7C%20JVM-green.svg)](https://developer.android.com)

A lightweight Kotlin/JVM library for loading and executing **Suwatte `.stt` JavaScript extensions** (built with `@suwatte/toolchain`) in any Android or JVM application using **QuickJS** and **OkHttp**.

## Features

- **Suwatte `.stt` Runtime (`SuwatteJsRuntime`)**: Executes both `SourcePackage.bootstrap()` and legacy `STTPackage.Target` behind a clean Kotlin `suspend` API covering `Delegate` methods (`getHomePage`, `getItemList`, `getItemPage`, `getPageSectionItems`, `getSearchResults`, `getSearchFilters`, `getSortOptions`, `getSearchScopes`, `getSearchOptions`, `getContent`, `getChapters`, `getChapterPages`, `getChapterText`, `willRequestImage`). Includes configurable `callTimeoutMs` with automatic QuickJS VM reset on hang/timeout and structured `SuwatteRuntimeException` errors.
- **Native Bridges**: Provides `HttpClient` / `NetworkClient` / `HttpHeaders` / `HttpRequest` / `HttpResponse` (with request & response interceptors), `ObjectStore` & `SecureStore`, `Application`, `cheerio` (`JsoupCheerioBridge`), optional `SuwatteWebViewBridge`, and `Crypto` (`md5`, `sha256`, `aesDecrypt`, `xorKeystream`) backed by OkHttp, Jsoup, and JVM cryptography.
- **Repository Catalog Parser (`SuwatteRepoParser`)**: Fetches and parses `sources.json` (v7) and `runners.json` (v5/v6) from any Suwatte repository (e.g. [`ld3z/suwatte-sources`](https://github.com/ld3z/suwatte-sources)), with `isSupported()` / `supportedSources()` filtering helpers.
- **Extension Manager & Validator (`SuwatteKitManager`, `SuwatteExtensionValidator`)**: Downloads, validates (script checks, optional SHA-256 checksum & QuickJS bootstrap dry-run), installs, checks for versioned updates (`checkForUpdates`, `updateFromRemote`, `installOrUpdate`), verifies on-disk integrity (`verifyIntegrity`), caches runtimes, and uninstalls `.stt` extensions.
- **Persistent Storage & Resource Cache (`SuwatteStorage`)**: Persists `ObjectStore` (`object_store.json`) and AES-256-GCM encrypted `SecureStore` (`secure_store.enc`) per extension via `DiskSuwatteStoreProvider`, and provides TTL-based disk/HTTP caching via `SuwatteResourceCache`.
- **Offline Chapter Downloader & Queue (`SuwatteChapterDownloader`, `SuwatteDownloadQueue`)**: Downloads chapter pages (with `resume` support, `willRequestImage`, and `imageReferer` header injection) or novel chapter text via `Flow<SuwatteDownloadStatus>`, plus multi-chapter queuing with bounded concurrency, `pause`, `resume`, `retry`, `cancel`, and `StateFlow<List<SuwatteDownloadTask>>`.

## Installation

### Local Maven (`publishToMavenLocal`)
```bash
./gradlew publishToMavenLocal
```
Add `mavenLocal()` to `settings.gradle.kts` and depend on:
```kotlin
dependencies {
    implementation("com.github.verizonkert:suwatte-kit:0.1.0")
}
```

## Quick Usage

```kotlin
import com.suwattekit.SuwatteKitManager
import com.suwattekit.SuwatteRepoParser
import java.io.File

suspend fun example() {
    val manager = SuwatteKitManager(File("extensions/suwatte"))

    // 1. Fetch sources from a Suwatte repository
    val catalog = SuwatteRepoParser.fetchCatalog("https://ld3z.github.io/suwatte-sources")

    // 2. Install & load a source
    val installed = manager.installFromRemote(catalog.sources.first())
    val runtime = manager.getOrLoadSource(installed)

    // 3. Browse home feeds, search, inspect content, chapters, and pages
    val home = runtime.getHomePage()
    val searchResults = runtime.search("Solo Leveling")
    val contentId = searchResults.items.first().id

    val content = runtime.getContent(contentId)
    val chapters = runtime.getChapters(contentId)
    val pages = runtime.getChapterPages(contentId, chapters.first().id)
}
```

## License

This project is licensed under the **Apache License 2.0**. See [LICENSE](LICENSE) for details.
