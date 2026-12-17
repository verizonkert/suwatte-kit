# suwatte-kit

[![License](https://img.shields.io/badge/License-Apache%202.0-blue.svg)](https://opensource.org/licenses/Apache-2.0)
[![Kotlin](https://img.shields.io/badge/Kotlin-2.1%2B-purple.svg)](https://kotlinlang.org)
[![Platform](https://img.shields.io/badge/Platform-Android%20%7C%20JVM-green.svg)](https://developer.android.com)

A lightweight Kotlin/JVM library for loading and executing **Suwatte `.stt` JavaScript extensions** (built with `@suwatte/toolchain`) in any Android or JVM application using **QuickJS** and **OkHttp**.

## Features

- **Suwatte `.stt` Runtime (`SuwatteJsRuntime`)**: Executes `SourcePackage.bootstrap()` behind a clean Kotlin `suspend` API covering `Delegate` methods (`getHomePage`, `getItemList`, `getItemPage`, `getSearchResults`, `getSearchFilters`, `getSortOptions`, `getSearchScopes`, `getSearchOptions`, `getContent`, `getChapters`, `getChapterPages`, `getChapterText`, `willRequestImage`).
- **Native Bridges**: Provides `HttpClient` / `HttpHeaders` / `HttpRequest` / `HttpResponse` (with request & response interceptors), `ObjectStore` & `SecureStore`, `Application`, and `Crypto` (`md5`, `sha256`, `aesDecrypt`, `xorKeystream`) backed by OkHttp and JVM cryptography.
- **Repository Catalog Parser (`SuwatteRepoParser`)**: Fetches and parses `sources.json` from any Suwatte repository (e.g. [`ld3z/suwatte-sources`](https://github.com/ld3z/suwatte-sources)).
- **Extension Manager (`SuwatteKitManager`)**: Installs, caches, lists, loads, and uninstalls `.stt` extensions in any `java.io.File` directory.
- **Offline Chapter Downloader (`SuwatteChapterDownloader`)**: Downloads chapter pages (with `willRequestImage` and `imageReferer` header injection) or novel chapter text with reactive `Flow<SuwatteDownloadStatus>` progress.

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
