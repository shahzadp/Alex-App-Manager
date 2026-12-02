package io.github.shahzadp.appmanager.install

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import io.github.shahzadp.appmanager.BuildConfig
import io.github.shahzadp.appmanager.MainActivity
import io.github.shahzadp.appmanager.R
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ConcurrentHashMap

/**
 * Owns APK downloads for as long as they take.
 *
 * Android 15 caps `dataSync` foreground services at six hours per day, so on
 * Android 14+ this service starts as `specialUse` (declared and justified in the
 * manifest) and is therefore not subject to that cap. A partial wake lock and a
 * high-performance Wi-Fi lock keep the CPU and radio awake, and every few
 * seconds the byte count is checkpointed. If the process is killed, START_STICKY
 * — or the manager on next launch — resumes the file with an HTTP Range request
 * instead of throwing away hours of progress.
 */
class ForegroundDownloadService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val checkpoints by lazy { DownloadCheckpointStore(applicationContext) }
    private val jobs = ConcurrentHashMap<String, Job>()

    @Volatile
    private var primaryAppId: String? = null
    private var foregroundStarted = false
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
        acquireLocks()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                val checkpoint = DownloadCheckpoint(
                    appId = intent.getStringExtra(EXTRA_APP_ID) ?: return START_NOT_STICKY,
                    url = intent.getStringExtra(EXTRA_URL) ?: return START_NOT_STICKY,
                    path = intent.getStringExtra(EXTRA_PATH) ?: return START_NOT_STICKY,
                    label = intent.getStringExtra(EXTRA_LABEL).orEmpty(),
                    total = intent.getLongExtra(EXTRA_TOTAL, 0L),
                )
                checkpoints.save(checkpoint)
                begin(checkpoint)
            }

            ACTION_RESUME -> {
                val appId = intent.getStringExtra(EXTRA_APP_ID)
                val checkpoint = appId?.let(checkpoints::load) ?: checkpoints.all().firstOrNull()
                if (checkpoint != null) begin(checkpoint) else stopSelf()
            }

            ACTION_CANCEL -> {
                val appId = intent.getStringExtra(EXTRA_APP_ID)
                if (appId != null) {
                    val checkpoint = checkpoints.load(appId)
                    jobs.remove(appId)?.cancel()
                    DownloadStatusBus.publish(
                        DownloadStatus(appId, DownloadPhase.CANCELLED, label = checkpoint?.label.orEmpty()),
                    )
                    checkpoint?.let { File(it.path + PART_SUFFIX).delete() }
                    checkpoints.remove(appId)
                }
                if (jobs.isEmpty()) finish()
            }

            else -> {
                // START_STICKY delivers a null intent when Android recreates us.
                // Pick up the checkpoint we were writing before the kill.
                val checkpoint = checkpoints.all().firstOrNull()
                if (checkpoint != null) begin(checkpoint) else stopSelf()
            }
        }
        return START_STICKY
    }

    /** Called on Android 15+ if a dataSync service ever exhausts its quota. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        super.onTimeout(startId, fgsType)
        jobs.keys.toList().forEach { appId ->
            checkpoints.load(appId)?.let { checkpoint ->
                val part = File(checkpoint.path + PART_SUFFIX)
                if (part.isFile) {
                    checkpoints.save(checkpoint.copy(received = part.length()))
                }
            }
            DownloadStatusBus.publish(
                DownloadStatus(
                    appId = appId,
                    phase = DownloadPhase.FAILED,
                    message = "Android paused the download. Tap Retry to continue where it stopped.",
                ),
            )
        }
        stopSelf()
    }

    override fun onDestroy() {
        jobs.values.forEach { it.cancel() }
        jobs.clear()
        releaseLocks()
        scope.cancel()
        super.onDestroy()
    }

    private fun begin(checkpoint: DownloadCheckpoint) {
        if (jobs[checkpoint.appId]?.isActive == true) return
        primaryAppId = checkpoint.appId
        ensureForeground(
            DownloadStatus(
                appId = checkpoint.appId,
                phase = DownloadPhase.DOWNLOADING,
                total = checkpoint.total,
                label = checkpoint.label,
            ),
        )
        val job = scope.launch { performDownload(checkpoint) }
        jobs[checkpoint.appId] = job
        job.invokeOnCompletion {
            jobs.remove(checkpoint.appId)
            if (jobs.isEmpty()) finish()
        }
    }

    private fun ensureForeground(status: DownloadStatus) {
        val notification = buildNotification(status)
        if (!foregroundStarted) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                // specialUse has no six-hour daily cap on Android 15+.
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
                )
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
            foregroundStarted = true
        } else {
            tryNotify(notification)
        }
    }

    /** Progress is best-effort: the download keeps going without POST_NOTIFICATIONS. */
    private fun tryNotify(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            !NotificationManagerCompat.from(this).areNotificationsEnabled()
        ) {
            return
        }
        try {
            NotificationManagerCompat.from(this).notify(NOTIFICATION_ID, notification)
        } catch (_: SecurityException) {
            // Notifications are optional; a denial must not stop the download.
        }
    }

    private fun buildNotification(status: DownloadStatus): Notification {
        val openApp = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val cancel = PendingIntent.getService(
            this,
            status.appId.hashCode(),
            Intent(this, ForegroundDownloadService::class.java).apply {
                action = ACTION_CANCEL
                putExtra(EXTRA_APP_ID, status.appId)
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val battery = PendingIntent.getActivity(
            this,
            BATTERY_REQUEST_CODE,
            Intent(
                Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                Uri.parse("package:$packageName"),
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val title = if (status.label.isBlank()) {
            "Downloading an app"
        } else {
            "Downloading ${status.label}"
        }
        val detail = when (status.phase) {
            DownloadPhase.RETRYING -> status.message ?: "Reconnecting…"
            else -> buildString {
                append("${formatBytes(status.received)} of ${formatBytes(status.total)}")
                val speed = formatSpeed(status.bytesPerSecond)
                if (speed.isNotEmpty()) append("  ·  $speed")
            }
        }

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_download)
            .setContentTitle(title)
            .setContentText(detail)
            .setContentIntent(openApp)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(Notification.CATEGORY_PROGRESS)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setProgress(
                status.total.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
                status.received.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
                status.total <= 0L,
            )
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Cancel", cancel)
            .addAction(android.R.drawable.ic_dialog_info, "Keep awake", battery)
            .build()
    }

    private fun postProgress(status: DownloadStatus) {
        DownloadStatusBus.publish(status)
        if (status.appId == primaryAppId) {
            tryNotify(buildNotification(status))
        }
    }

    private suspend fun performDownload(checkpoint: DownloadCheckpoint) =
        withContext(Dispatchers.IO) {
            val destination = File(checkpoint.path)
            val part = File(destination.parentFile, destination.name + PART_SUFFIX)
            var received = if (part.isFile) part.length() else 0L
            var attempt = 0
            var lastTick = SystemClock.elapsedRealtime()
            var lastBytes = received
            var lastEmit = 0L
            var lastCheckpoint = 0L
            var failure: String? = null

            while (attempt < MAX_ATTEMPTS && isActive) {
                var connection: HttpURLConnection? = null
                try {
                    connection = (URL(checkpoint.url).openConnection() as HttpURLConnection).apply {
                        requestMethod = "GET"
                        connectTimeout = 20_000
                        readTimeout = 45_000
                        instanceFollowRedirects = true
                        setRequestProperty(
                            "User-Agent",
                            "AlexApps/${BuildConfig.VERSION_NAME} (+https://github.com/shahzadp)",
                        )
                        setRequestProperty("Accept", "application/octet-stream")
                    }
                    if (received > 0L) {
                        connection.setRequestProperty("Range", "bytes=$received-")
                        checkpoint.eTag?.takeIf { it.isNotBlank() }?.let {
                            connection.setRequestProperty("If-Range", it)
                        }
                    }

                    val code = connection.responseCode
                    if (code !in 200..299) {
                        if (code in 400..499 && code != 408 && code != 429) {
                            throw IOException("Download failed (HTTP $code).")
                        }
                        throw IOException("Temporary server error (HTTP $code).")
                    }

                    val appending = code == 206 && received > 0L
                    if (!appending) {
                        received = 0L
                        if (part.exists() && !part.delete()) {
                            throw IOException("Could not reset the partial file.")
                        }
                    }

                    val contentLength = connection.contentLengthLong
                    val total = if (appending && contentLength > 0L) {
                        received + contentLength
                    } else {
                        contentLength.takeIf { it > 0L } ?: checkpoint.total
                    }
                    val eTag = connection.getHeaderField("ETag")

                    val output = if (appending) FileOutputStream(part, true) else FileOutputStream(part)
                    connection.inputStream.use { input ->
                        output.buffered().use { out ->
                            val buffer = ByteArray(64 * 1024)
                            while (true) {
                                val read = input.read(buffer)
                                if (read < 0) break
                                out.write(buffer, 0, read)
                                received += read

                                val now = SystemClock.elapsedRealtime()
                                if (now - lastEmit >= 250L) {
                                    val speed = if (now > lastTick) {
                                        (received - lastBytes) * 1000L / (now - lastTick)
                                    } else {
                                        0L
                                    }
                                    postProgress(
                                        DownloadStatus(
                                            checkpoint.appId,
                                            DownloadPhase.DOWNLOADING,
                                            received,
                                            total,
                                            speed,
                                            attempt,
                                            label = checkpoint.label,
                                        ),
                                    )
                                    lastEmit = now
                                    lastTick = now
                                    lastBytes = received
                                }
                                if (now - lastCheckpoint >= 2_000L) {
                                    checkpoints.save(
                                        checkpoint.copy(
                                            total = total,
                                            received = received,
                                            eTag = eTag ?: checkpoint.eTag,
                                        ),
                                    )
                                    lastCheckpoint = now
                                }
                            }
                        }
                    }

                    if (total > 0L && part.length() != total) {
                        throw IOException("The download stopped early. Resuming…")
                    }
                    if (destination.exists() && !destination.delete()) {
                        throw IOException("Could not replace the old APK.")
                    }
                    if (!part.renameTo(destination)) {
                        part.copyTo(destination, overwrite = true)
                        part.delete()
                    }

                    DownloadStatusBus.publish(
                        DownloadStatus(
                            checkpoint.appId,
                            DownloadPhase.DONE,
                            received,
                            total,
                            label = checkpoint.label,
                        ),
                    )
                    return@withContext
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: IOException) {
                    failure = error.message?.takeIf { it.isNotBlank() } ?: "Network error."
                    attempt++
                    if (part.isFile) {
                        checkpoints.save(checkpoint.copy(received = part.length()))
                    }
                    if (attempt >= MAX_ATTEMPTS) break
                    postProgress(
                        DownloadStatus(
                            checkpoint.appId,
                            DownloadPhase.RETRYING,
                            received,
                            checkpoint.total,
                            attempt = attempt,
                            message = "Retrying in a moment · ${failure}",
                            label = checkpoint.label,
                        ),
                    )
                    delay(minOf(30_000L, 1_500L shl (attempt - 1)))
                } catch (error: Throwable) {
                    failure = error.message?.takeIf { it.isNotBlank() } ?: "Download failed."
                    break
                } finally {
                    connection?.disconnect()
                }
            }

            checkpoints.remove(checkpoint.appId)
            DownloadStatusBus.publish(
                DownloadStatus(
                    checkpoint.appId,
                    DownloadPhase.FAILED,
                    message = failure ?: "Download failed.",
                    label = checkpoint.label,
                ),
            )
        }

    private fun acquireLocks() {
        val power = getSystemService(Context.POWER_SERVICE) as? PowerManager
        wakeLock = power?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKE_TAG)
            ?.apply {
                setReferenceCounted(false)
                acquire()
            }

        val wifi = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        wifiLock = wifi?.let { manager ->
            @Suppress("DEPRECATION")
            val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                WifiManager.WIFI_MODE_FULL_HIGH_PERF
            } else {
                WifiManager.WIFI_MODE_FULL
            }
            @Suppress("DEPRECATION")
            manager.createWifiLock(mode, WAKE_TAG).apply {
                setReferenceCounted(false)
                acquire()
            }
        }
    }

    private fun releaseLocks() {
        runCatching { if (wakeLock?.isHeld == true) wakeLock?.release() }
        runCatching { if (wifiLock?.isHeld == true) wifiLock?.release() }
        wakeLock = null
        wifiLock = null
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            "App downloads",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "Progress for APK downloads that continue in the background"
            setSound(null, null)
            enableVibration(false)
        }
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    private fun finish() {
        if (foregroundStarted) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            foregroundStarted = false
        }
        stopSelf()
    }

    private fun formatBytes(bytes: Long): String = when {
        bytes <= 0L -> "0 B"
        bytes < 1024L -> "$bytes B"
        bytes < 1024L * 1024L -> "${bytes / 1024L} KB"
        else -> String.format("%.1f MB", bytes / (1024.0 * 1024.0))
    }

    private fun formatSpeed(bytesPerSecond: Long): String = when {
        bytesPerSecond <= 0L -> ""
        bytesPerSecond < 1024L -> "$bytesPerSecond B/s"
        bytesPerSecond < 1024L * 1024L -> "${bytesPerSecond / 1024L} KB/s"
        else -> String.format("%.1f MB/s", bytesPerSecond / (1024.0 * 1024.0))
    }

    companion object {
        const val ACTION_START = "io.github.shahzadp.appmanager.DOWNLOAD_START"
        const val ACTION_RESUME = "io.github.shahzadp.appmanager.DOWNLOAD_RESUME"
        const val ACTION_CANCEL = "io.github.shahzadp.appmanager.DOWNLOAD_CANCEL"

        const val EXTRA_APP_ID = "appId"
        const val EXTRA_URL = "url"
        const val EXTRA_PATH = "path"
        const val EXTRA_LABEL = "label"
        const val EXTRA_TOTAL = "total"

        private const val CHANNEL_ID = "apk_downloads"
        private const val NOTIFICATION_ID = 4102
        private const val BATTERY_REQUEST_CODE = 4103
        private const val WAKE_TAG = "AlexApps::ApkDownload"
        private const val PART_SUFFIX = ".part"
        private const val MAX_ATTEMPTS = 100
    }
}
