package io.github.shahzadp.appmanager.install

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update

/** Where a download currently sits. Terminal phases end the service's job. */
enum class DownloadPhase {
    DOWNLOADING,
    RETRYING,
    DONE,
    FAILED,
    CANCELLED,
}

data class DownloadStatus(
    val appId: String,
    val phase: DownloadPhase,
    val received: Long = 0L,
    val total: Long = 0L,
    val bytesPerSecond: Long = 0L,
    val attempt: Int = 0,
    val message: String? = null,
    val label: String = "",
)

/**
 * The foreground service and the UI live in the same process, so a small
 * in-memory bus is enough to carry progress and the final result. It also lets
 * the install pipeline keep waiting even if the activity is recreated.
 */
object DownloadStatusBus {

    private val _statuses = MutableStateFlow<Map<String, DownloadStatus>>(emptyMap())
    val statuses = _statuses.asStateFlow()

    fun publish(status: DownloadStatus) {
        _statuses.update { current -> current + (status.appId to status) }
    }

    fun clear(appId: String) {
        _statuses.update { current -> current - appId }
    }

    suspend fun waitForTerminal(appId: String): DownloadStatus =
        statuses
            .map { it[appId] }
            .filterNotNull()
            .filter {
                it.phase == DownloadPhase.DONE ||
                    it.phase == DownloadPhase.FAILED ||
                    it.phase == DownloadPhase.CANCELLED
            }
            .first()
}
