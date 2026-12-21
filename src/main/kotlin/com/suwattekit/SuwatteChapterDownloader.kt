package com.suwattekit

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.util.Base64

/**
 * Downloads Suwatte chapter pages (or novel text) into a local directory with reactive progress.
 */
class SuwatteChapterDownloader(
    private val httpClient: OkHttpClient = SuwatteJsRuntime.defaultHttpClient
) {
    /**
     * Downloads all pages for a chapter into [outputDir].
     * Resolves image headers via `runtime.resolveImageRequest(...)` (including `willRequestImage` and `imageReferer`).
     * When [resume] is `true`, skips pages whose numbered output file already exists and is non-empty.
     */
    fun downloadChapterPages(
        runtime: SuwatteJsRuntime,
        contentId: String,
        chapterId: String,
        outputDir: File,
        resume: Boolean = false
    ): Flow<SuwatteDownloadStatus> = flow {
        try {
            val pages = runtime.getChapterPages(contentId, chapterId)
            if (pages.isEmpty()) {
                throw IOException("No pages returned for chapter $chapterId")
            }

            if (!outputDir.exists()) {
                outputDir.mkdirs()
            }

            val total = pages.size
            emit(SuwatteDownloadStatus.Downloading(0, total, 0f))

            pages.forEachIndexed { index, page ->
                if (resume && findExistingPageFile(outputDir, index) != null) {
                    val done = index + 1
                    emit(SuwatteDownloadStatus.Downloading(done, total, done.toFloat() / total.toFloat()))
                    return@forEachIndexed
                }

                val b64 = page.b64
                if (!b64.isNullOrBlank()) {
                    val bytes = Base64.getDecoder().decode(b64)
                    val outFile = File(outputDir, pageFileName(index, "bin"))
                    outFile.writeBytes(bytes)
                } else {
                    val rawUrl = page.url ?: throw IOException("Page $index has neither url nor b64")
                    val resolved = runtime.resolveImageRequest(
                        imageUrl = rawUrl,
                        contextJson = page.contextJson
                    )
                    val reqBuilder = Request.Builder().url(resolved.url).get()
                    if (resolved.headers.keys.none { it.equals("User-Agent", ignoreCase = true) }) {
                        reqBuilder.header("User-Agent", SuwatteJsRuntime.DEFAULT_USER_AGENT)
                    }
                    for ((k, v) in resolved.headers) {
                        reqBuilder.header(k, v)
                    }
                    httpClient.newCall(reqBuilder.build()).execute().use { resp ->
                        if (!resp.isSuccessful) {
                            throw IOException("HTTP ${resp.code} downloading page ${index + 1}: ${resolved.url}")
                        }
                        val ext = guessExtension(resp.header("Content-Type"), resolved.url)
                        val outFile = File(outputDir, pageFileName(index, ext))
                        val bytes = resp.body?.bytes() ?: throw IOException("Empty image body at page ${index + 1}")
                        outFile.writeBytes(bytes)
                    }
                }

                val done = index + 1
                emit(SuwatteDownloadStatus.Downloading(done, total, done.toFloat() / total.toFloat()))
            }

            emit(SuwatteDownloadStatus.Completed(outputDir, total))
        } catch (t: Throwable) {
            emit(SuwatteDownloadStatus.Error(t))
        }
    }.flowOn(Dispatchers.IO)

    /**
     * Downloads novel chapter text into [outputDir]/chapter.html (or chapter.txt).
     */
    fun downloadChapterText(
        runtime: SuwatteJsRuntime,
        contentId: String,
        chapterId: String,
        outputDir: File
    ): Flow<SuwatteDownloadStatus> = flow {
        try {
            emit(SuwatteDownloadStatus.Downloading(0, 1, 0f))
            val text = runtime.getChapterText(contentId, chapterId)
            if (!outputDir.exists()) outputDir.mkdirs()
            val ext = if (text.format.equals("html", ignoreCase = true)) "html" else "txt"
            File(outputDir, "chapter.$ext").writeText(text.body, Charsets.UTF_8)
            emit(SuwatteDownloadStatus.Downloading(1, 1, 1f))
            emit(SuwatteDownloadStatus.Completed(outputDir, 1))
        } catch (t: Throwable) {
            emit(SuwatteDownloadStatus.Error(t))
        }
    }.flowOn(Dispatchers.IO)

    private fun findExistingPageFile(outputDir: File, index: Int): File? {
        val prefix = (index + 1).toString().padStart(4, '0') + "."
        return outputDir.listFiles { f ->
            f.isFile && f.name.startsWith(prefix) && f.length() > 0L
        }?.firstOrNull()
    }

    private fun pageFileName(index: Int, ext: String): String {
        val padded = (index + 1).toString().padStart(4, '0')
        return "$padded.$ext"
    }

    private fun guessExtension(contentType: String?, url: String): String {
        val ct = contentType?.lowercase().orEmpty()
        return when {
            ct.contains("png") -> "png"
            ct.contains("webp") -> "webp"
            ct.contains("gif") -> "gif"
            ct.contains("avif") -> "avif"
            ct.contains("jpeg") || ct.contains("jpg") -> "jpg"
            else -> {
                val path = url.substringBefore('?').substringBefore('#')
                val ext = path.substringAfterLast('.', "").lowercase()
                if (ext in setOf("jpg", "jpeg", "png", "webp", "gif", "avif")) ext else "jpg"
            }
        }
    }
}
