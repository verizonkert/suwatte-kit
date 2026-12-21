package com.suwattekit

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.io.Closeable
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

enum class SuwatteDownloadTaskState {
    QUEUED,
    DOWNLOADING,
    PAUSED,
    COMPLETED,
    FAILED,
    CANCELLED
}

data class SuwatteDownloadTask(
    val id: String,
    val sourceId: String,
    val contentId: String,
    val chapterId: String,
    val outputDir: File,
    val isNovel: Boolean = false,
    val state: SuwatteDownloadTaskState = SuwatteDownloadTaskState.QUEUED,
    val downloadedPages: Int = 0,
    val totalPages: Int = 0,
    val progress: Float = 0f,
    val errorMessage: String? = null
)

/**
 * Multi-chapter download queue with bounded concurrency, pause/resume, cancel, retry, and reactive [tasks] state.
 */
class SuwatteDownloadQueue(
    private val downloader: SuwatteChapterDownloader = SuwatteChapterDownloader(),
    maxConcurrentDownloads: Int = 2,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
) : Closeable {

    private val semaphore = Semaphore(maxConcurrentDownloads.coerceAtLeast(1))
    private val _tasks = MutableStateFlow<List<SuwatteDownloadTask>>(emptyList())
    val tasks: StateFlow<List<SuwatteDownloadTask>> = _tasks.asStateFlow()

    private val runtimeMap = ConcurrentHashMap<String, SuwatteJsRuntime>()
    private val activeJobs = ConcurrentHashMap<String, Job>()

    fun enqueue(
        runtime: SuwatteJsRuntime,
        contentId: String,
        chapterId: String,
        outputDir: File,
        isNovel: Boolean = false,
        id: String = UUID.randomUUID().toString()
    ): SuwatteDownloadTask {
        val task = SuwatteDownloadTask(
            id = id,
            sourceId = runtime.sourceInfo.id,
            contentId = contentId,
            chapterId = chapterId,
            outputDir = outputDir,
            isNovel = isNovel
        )
        runtimeMap[id] = runtime
        _tasks.update { it + task }
        launchTask(id, resume = false)
        return task
    }

    fun pause(taskId: String) {
        val current = _tasks.value.firstOrNull { it.id == taskId } ?: return
        if (current.state != SuwatteDownloadTaskState.QUEUED && current.state != SuwatteDownloadTaskState.DOWNLOADING) {
            return
        }
        activeJobs.remove(taskId)?.cancel(PauseSignal())
        updateTask(taskId) { it.copy(state = SuwatteDownloadTaskState.PAUSED) }
    }

    fun resume(taskId: String) {
        val current = _tasks.value.firstOrNull { it.id == taskId } ?: return
        if (current.state != SuwatteDownloadTaskState.PAUSED) return
        updateTask(taskId) { it.copy(state = SuwatteDownloadTaskState.QUEUED, errorMessage = null) }
        launchTask(taskId, resume = true)
    }

    fun retry(taskId: String) {
        val current = _tasks.value.firstOrNull { it.id == taskId } ?: return
        if (current.state != SuwatteDownloadTaskState.FAILED && current.state != SuwatteDownloadTaskState.CANCELLED) {
            return
        }
        updateTask(taskId) { it.copy(state = SuwatteDownloadTaskState.QUEUED, errorMessage = null) }
        launchTask(taskId, resume = true)
    }

    fun cancel(taskId: String) {
        activeJobs.remove(taskId)?.cancel(CancelSignal())
        updateTask(taskId) { it.copy(state = SuwatteDownloadTaskState.CANCELLED) }
    }

    fun clearCompleted() {
        _tasks.update { list ->
            list.filterNot {
                it.state == SuwatteDownloadTaskState.COMPLETED || it.state == SuwatteDownloadTaskState.CANCELLED
            }
        }
    }

    override fun close() {
        activeJobs.values.forEach { it.cancel() }
        activeJobs.clear()
        runtimeMap.clear()
        scope.cancel()
    }

    private fun launchTask(taskId: String, resume: Boolean) {
        val runtime = runtimeMap[taskId] ?: return
        val job = scope.launch {
            semaphore.withPermit {
                val task = _tasks.value.firstOrNull { it.id == taskId } ?: return@withPermit
                if (task.state == SuwatteDownloadTaskState.PAUSED || task.state == SuwatteDownloadTaskState.CANCELLED) {
                    return@withPermit
                }
                updateTask(taskId) { it.copy(state = SuwatteDownloadTaskState.DOWNLOADING, errorMessage = null) }

                val flow = if (task.isNovel) {
                    downloader.downloadChapterText(runtime, task.contentId, task.chapterId, task.outputDir)
                } else {
                    downloader.downloadChapterPages(runtime, task.contentId, task.chapterId, task.outputDir, resume = resume)
                }

                flow.collect { status ->
                    when (status) {
                        is SuwatteDownloadStatus.Downloading -> updateTask(taskId) {
                            it.copy(
                                state = SuwatteDownloadTaskState.DOWNLOADING,
                                downloadedPages = status.downloadedPages,
                                totalPages = status.totalPages,
                                progress = status.progress
                            )
                        }
                        is SuwatteDownloadStatus.Completed -> updateTask(taskId) {
                            it.copy(
                                state = SuwatteDownloadTaskState.COMPLETED,
                                downloadedPages = status.totalPages,
                                totalPages = status.totalPages,
                                progress = 1f,
                                errorMessage = null
                            )
                        }
                        is SuwatteDownloadStatus.Error -> updateTask(taskId) {
                            it.copy(
                                state = SuwatteDownloadTaskState.FAILED,
                                errorMessage = status.cause.message ?: status.cause::class.simpleName
                            )
                        }
                    }
                }
            }
        }
        job.invokeOnCompletion { cause ->
            activeJobs.remove(taskId)
            when (cause) {
                is PauseSignal -> updateTask(taskId) { it.copy(state = SuwatteDownloadTaskState.PAUSED) }
                is CancelSignal -> updateTask(taskId) { it.copy(state = SuwatteDownloadTaskState.CANCELLED) }
            }
        }
        activeJobs[taskId] = job
    }

    private fun updateTask(taskId: String, transform: (SuwatteDownloadTask) -> SuwatteDownloadTask) {
        _tasks.update { list ->
            list.map { if (it.id == taskId) transform(it) else it }
        }
    }

    private class PauseSignal : CancellationException("Download paused")
    private class CancelSignal : CancellationException("Download cancelled")
}
