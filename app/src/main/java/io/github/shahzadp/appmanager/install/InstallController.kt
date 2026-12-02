package io.github.shahzadp.appmanager.install

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageInfo
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import io.github.shahzadp.appmanager.BuildConfig
import io.github.shahzadp.appmanager.data.CatalogItem
import io.github.shahzadp.appmanager.data.CatalogRepository
import io.github.shahzadp.appmanager.data.IconRepository
import io.github.shahzadp.appmanager.data.InstalledApps
import io.github.shahzadp.appmanager.data.Release
import io.github.shahzadp.appmanager.data.ReleaseAsset
import io.github.shahzadp.appmanager.data.ReleaseRepository
import io.github.shahzadp.appmanager.R
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

sealed interface InstallState {
    data class Downloading(
        val received: Long,
        val total: Long,
        val bytesPerSecond: Long,
    ) : InstallState {
        val progress: Float
            get() = if (total > 0) (received.toFloat() / total).coerceIn(0f, 1f) else 0f
    }

    data object Verifying : InstallState
    data class NeedsPermission(val apkPath: String) : InstallState
    data object Installing : InstallState
    data object Installed : InstallState
    data class Failed(val message: String) : InstallState
}

/**
 * Downloads a release asset into app-private storage and hands it to the
 * package installer. This is the part that replaces "open GitHub in a browser,
 * find the APK, download it, tap it": everything happens in-app.
 */
class InstallController(
    private val context: Context,
    private val installedApps: InstalledApps,
    private val icons: IconRepository,
    private val catalog: CatalogRepository,
    private val releases: ReleaseRepository,
) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _states = MutableStateFlow<Map<String, InstallState>>(emptyMap())
    val states = _states.asStateFlow()
    private val checkpoints = DownloadCheckpointStore(context)
    private val notifications = NotificationManagerCompat.from(context.applicationContext)

    /** Human-readable one-off messages for snackbars. */
    val messages = MutableSharedFlow<String>(extraBufferCapacity = 8)

    /** Emits whenever an install finishes so the catalogue can re-read versions. */
    val installEvents = MutableSharedFlow<Unit>(extraBufferCapacity = 4)

    private val jobs = ConcurrentHashMap<String, Job>()
    private val sessions = ConcurrentHashMap<String, Int>()
    private val apkDir = File(context.filesDir, "apks").apply { mkdirs() }
    private val mainHandler = Handler(Looper.getMainLooper())

    init {
        // Keep the installed-app list in step with reality: when a package is
        // removed (or added) anywhere on the device, re-read PackageManager so
        // the UI flips to Get immediately instead of waiting for a resume.
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_PACKAGE_REMOVED)
            addAction(Intent.ACTION_PACKAGE_FULLY_REMOVED)
            addAction(Intent.ACTION_PACKAGE_ADDED)
            addDataScheme("package")
        }
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                installEvents.tryEmit(Unit)
            }
        }
        if (Build.VERSION.SDK_INT >= 33) {
            context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            context.registerReceiver(receiver, filter)
        }
        resumePendingDownloads()
        createInstallChannel()
    }

    /**
     * If Android killed the manager mid-download, finish what was in flight.
     * The service itself is START_STICKY, but when the process is not restarted
     * automatically the next launch picks up from the checkpointed byte count.
     */
    private fun resumePendingDownloads() {
        checkpoints.all().forEach { checkpoint ->
            if (jobs[checkpoint.appId]?.isActive == true) return@forEach
            val item = catalog.catalog.items.firstOrNull { it.id == checkpoint.appId }
                ?: return@forEach
            jobs[checkpoint.appId] = scope.launch {
                try {
                    val destination = File(checkpoint.path)
                    val complete = destination.isFile &&
                        (checkpoint.total <= 0L || destination.length() == checkpoint.total)
                    if (!complete) {
                        setState(
                            checkpoint.appId,
                            InstallState.Downloading(checkpoint.received, checkpoint.total, 0L),
                        )
                        ContextCompat.startForegroundService(
                            context,
                            Intent(context, ForegroundDownloadService::class.java).apply {
                                action = ForegroundDownloadService.ACTION_RESUME
                                putExtra(ForegroundDownloadService.EXTRA_APP_ID, checkpoint.appId)
                            },
                        )
                        val result = awaitDownload(checkpoint.appId)
                        if (result.phase != DownloadPhase.DONE) {
                            setState(
                                checkpoint.appId,
                                InstallState.Failed(
                                    result.message ?: "Could not finish the download.",
                                ),
                            )
                            return@launch
                        }
                    }
                    val release = releases.load(item)
                    icons.extract(item, release, destination)
                    verifyAndInstall(item, destination)
                } catch (cancelled: CancellationException) {
                    _states.update { it - checkpoint.appId }
                    throw cancelled
                } catch (throwable: Throwable) {
                    setState(checkpoint.appId, InstallState.Failed(friendlyMessage(throwable)))
                } finally {
                    jobs.remove(checkpoint.appId)
                    val destination = File(checkpoint.path)
                    if (destination.isFile && destination.length() > 0L) {
                        checkpoints.remove(checkpoint.appId)
                    }
                    DownloadStatusBus.clear(checkpoint.appId)
                }
            }
        }
    }

    fun install(item: CatalogItem, release: Release) {
        if (jobs[item.id]?.isActive == true) return
        val asset = release.apk(item)
        if (asset == null) {
            setState(item.id, InstallState.Failed("This release has no APK attached."))
            return
        }
        jobs[item.id] = scope.launch {
            try {
                val destination = File(apkDir, "${item.id}-${release.version}.apk")
                if (!destination.isUsableCopyOf(asset)) {
                    download(item, asset, destination)
                }
                // Best-effort: cache the launcher icon from the APK we just had.
                icons.extract(item, release, destination)
                verifyAndInstall(item, destination)
            } catch (cancelled: CancellationException) {
                _states.update { it - item.id }
                throw cancelled
            } catch (throwable: Throwable) {
                setState(item.id, InstallState.Failed(friendlyMessage(throwable)))
            } finally {
                val destination = File(apkDir, "${item.id}-${release.version}.apk")
                if (destination.isFile && destination.length() > 0L) {
                    checkpoints.remove(item.id)
                }
                jobs.remove(item.id)
                DownloadStatusBus.clear(item.id)
            }
        }
    }

    fun cancel(item: CatalogItem) {
        jobs.remove(item.id)?.cancel()
        runCatching {
            context.startService(
                Intent(context, ForegroundDownloadService::class.java).apply {
                    action = ForegroundDownloadService.ACTION_CANCEL
                    putExtra(ForegroundDownloadService.EXTRA_APP_ID, item.id)
                },
            )
        }
        sessions.remove(item.id)?.let { sessionId ->
            runCatching { context.packageManager.packageInstaller.abandonSession(sessionId) }
        }
        apkDir.listFiles()
            ?.filter { it.name.startsWith("${item.id}-") && it.name.endsWith(".part") }
            ?.forEach { it.delete() }
        checkpoints.remove(item.id)
        DownloadStatusBus.clear(item.id)
        _states.update { it - item.id }
    }

    fun clear(item: CatalogItem) {
        _states.update { it - item.id }
    }

    fun open(item: CatalogItem): Boolean {
        val pkg = item.packageName ?: return false
        val intent = context.packageManager.getLaunchIntentForPackage(pkg) ?: return false
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return runCatching { context.startActivity(intent) }.isSuccess
    }

    fun uninstall(item: CatalogItem): Boolean {
        val pkg = item.packageName ?: return false
        // A finished download stays "Installed" long enough to be read; drop it
        // so the UI can show Get once the package is gone.
        if (jobs[item.id]?.isActive != true) {
            _states.update { it - item.id }
        }
        // ACTION_UNINSTALL_PACKAGE is what newer Android builds use to show the
        // system uninstaller; ACTION_DELETE is the older fallback.
        @Suppress("DEPRECATION")
        val actions = listOf(Intent.ACTION_UNINSTALL_PACKAGE, Intent.ACTION_DELETE)
        for (action in actions) {
            val intent = Intent(action).apply {
                data = Uri.parse("package:$pkg")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            if (runCatching { context.startActivity(intent) }.isSuccess) return true
        }
        // Last resort: the per-app details screen, which has its own uninstall button.
        val details = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
            data = Uri.parse("package:$pkg")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return runCatching { context.startActivity(details) }.isSuccess
    }

    fun openInstallPermissionSettings() {
        val intent = Intent(
            Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
            Uri.parse("package:${context.packageName}"),
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { context.startActivity(intent) }
    }

    fun canInstallPackages(): Boolean = context.packageManager.canRequestPackageInstalls()

    /**
     * Called when the user returns to the app. Anything parked on
     * [InstallState.NeedsPermission] re-checks and, once "install unknown apps"
     * is granted, re-commits automatically instead of staying stuck prompting.
     */
    fun onInstallPermissionChanged() {
        if (!canInstallPackages()) return
        val pending = _states.value.filterValues { it is InstallState.NeedsPermission }
        pending.forEach { (appId, state) ->
            val apkPath = (state as InstallState.NeedsPermission).apkPath
            val item = catalog.catalog.items.firstOrNull { it.id == appId } ?: return@forEach
            val file = File(apkPath)
            if (!file.isFile) return@forEach
            // The prompt is satisfied; clear it before retrying.
            _states.update { it - appId }
            scope.launch {
                try {
                    val release = releases.load(item)
                    icons.extract(item, release, file)
                    verifyAndInstall(item, file)
                } catch (cancelled: CancellationException) {
                    _states.update { it - appId }
                    throw cancelled
                } catch (throwable: Throwable) {
                    setState(appId, InstallState.Failed(friendlyMessage(throwable)))
                }
            }
        }
    }

    /**
     * Hands the APK to the foreground service. The service is the owner of the
     * download, so it survives the activity, configuration changes and the OS
     * killing the app process. If Android refuses a background start we fall
     * back to the original in-process download rather than failing the install.
     */
    private suspend fun download(
        item: CatalogItem,
        asset: ReleaseAsset,
        destination: File,
    ) {
        val checkpoint = DownloadCheckpoint(
            appId = item.id,
            url = asset.url,
            path = destination.absolutePath,
            label = item.name,
            total = asset.size,
        )
        checkpoints.save(checkpoint)
        DownloadStatusBus.publish(
            DownloadStatus(
                appId = item.id,
                phase = DownloadPhase.DOWNLOADING,
                total = asset.size,
                label = item.name,
            ),
        )

        val started = runCatching {
            ContextCompat.startForegroundService(
                context,
                Intent(context, ForegroundDownloadService::class.java).apply {
                    action = ForegroundDownloadService.ACTION_START
                    putExtra(ForegroundDownloadService.EXTRA_APP_ID, checkpoint.appId)
                    putExtra(ForegroundDownloadService.EXTRA_URL, checkpoint.url)
                    putExtra(ForegroundDownloadService.EXTRA_PATH, checkpoint.path)
                    putExtra(ForegroundDownloadService.EXTRA_LABEL, checkpoint.label)
                    putExtra(ForegroundDownloadService.EXTRA_TOTAL, checkpoint.total)
                },
            )
        }.onFailure { error ->
            Log.w("AlexApps", "Foreground download unavailable; using in-process download", error)
        }.isSuccess

        if (!started) {
            checkpoints.remove(item.id)
            DownloadStatusBus.clear(item.id)
            downloadInProcess(item, asset, destination)
            return
        }

        val result = awaitDownload(item.id)
        when (result.phase) {
            DownloadPhase.DONE -> Unit
            DownloadPhase.CANCELLED -> throw CancellationException("Download cancelled")
            else -> throw IOException(result.message ?: "The download failed.")
        }
    }

    /** Fallback for the rare case where Android refuses to start a foreground service. */
    private suspend fun downloadInProcess(
        item: CatalogItem,
        asset: ReleaseAsset,
        destination: File,
    ) {
        withContext(Dispatchers.IO) {
            val part = File(destination.parentFile, destination.name + ".part")
            part.delete()

            var connection: HttpURLConnection? = null
            try {
                connection = (URL(asset.url).openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = 15_000
                    readTimeout = 30_000
                    instanceFollowRedirects = true
                    setRequestProperty("User-Agent", "AlexApps/${BuildConfig.VERSION_NAME} (+https://github.com/shahzadp)")
                    setRequestProperty("Accept", "application/octet-stream")
                }

                val code = connection.responseCode
                if (code !in 200..299) {
                    throw IOException("Download failed (HTTP $code).")
                }

                val total = connection.contentLengthLong.takeIf { it > 0 } ?: asset.size
                var received = 0L
                var lastTick = SystemClock.elapsedRealtime()
                var lastBytes = 0L
                var lastEmit = 0L

                connection.inputStream.use { input ->
                    part.outputStream().buffered().use { output ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            val read = input.read(buffer)
                            if (read < 0) break
                            output.write(buffer, 0, read)
                            received += read

                            val now = SystemClock.elapsedRealtime()
                            if (now - lastEmit >= 90L) {
                                val speed = if (now - lastTick > 0) {
                                    (received - lastBytes) * 1000L / (now - lastTick)
                                } else {
                                    0L
                                }
                                setState(
                                    item.id,
                                    InstallState.Downloading(received, total, speed),
                                )
                                lastEmit = now
                                lastTick = now
                                lastBytes = received
                            }
                        }
                    }
                }

                if (total > 0 && part.length() != total) {
                    throw IOException("The download stopped early. Try again.")
                }
                if (destination.exists()) destination.delete()
                if (!part.renameTo(destination)) {
                    part.copyTo(destination, overwrite = true)
                    part.delete()
                }
                setState(item.id, InstallState.Downloading(asset.size, asset.size, 0L))
            } finally {
                connection?.disconnect()
            }
        }
    }

    private suspend fun verifyAndInstall(item: CatalogItem, file: File) {
        setState(item.id, InstallState.Verifying)
        val pkg = item.packageName ?: throw IOException("No package name configured.")

        val archive = context.packageManager.getPackageArchiveInfo(file.absolutePath, archiveFlags())
            ?: throw IOException("The downloaded file is not a valid APK.")
        if (archive.packageName != pkg) {
            throw IOException("Downloaded ${archive.packageName}, expected $pkg.")
        }

        val archiveCode = archive.longVersionCodeCompat()
        val current = installedApps.info(pkg)
        if (current != null) {
            if (archiveCode <= current.versionCode) {
                throw IOException("The installed copy is already at this version or newer.")
            }
            val archiveKeys = certificateHashes(archive)
            val installedKeys = certificateHashes(
                context.packageManager.getPackageInfo(pkg, signatureFlags()),
            )
            if (archiveKeys.isNotEmpty() &&
                installedKeys.isNotEmpty() &&
                archiveKeys != installedKeys
            ) {
                throw IOException(
                    "This build is signed with a different key than the installed app. " +
                        "Uninstall the installed copy first.",
                )
            }
        }

        if (!canInstallPackages()) {
            setState(item.id, InstallState.NeedsPermission(file.absolutePath))
            messages.tryEmit("Allow Alex App Manager to install unknown apps — it continues automatically once you return.")
            return
        }

        commitSession(item, file)
    }

    private fun commitSession(item: CatalogItem, file: File) {
        val installer = context.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(
            PackageInstaller.SessionParams.MODE_FULL_INSTALL,
        ).apply {
            setAppPackageName(item.packageName)
            if (Build.VERSION.SDK_INT >= 31) {
                setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_REQUIRED)
            }
        }

        val sessionId = installer.createSession(params)
        sessions[item.id] = sessionId
        val session = installer.openSession(sessionId)
        try {
            session.openWrite("base.apk", 0, file.length()).use { output ->
                file.inputStream().use { input ->
                    input.copyTo(output, 64 * 1024)
                }
                session.fsync(output)
            }

            val intent = Intent(context, InstallResultReceiver::class.java).apply {
                putExtra(InstallResultReceiver.EXTRA_APP_ID, item.id)
                putExtra(InstallResultReceiver.EXTRA_PACKAGE, item.packageName)
            }
            val pendingIntent = PendingIntent.getBroadcast(
                context,
                item.id.hashCode(),
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE,
            )

            setState(item.id, InstallState.Installing)
            session.commit(pendingIntent.intentSender)
        } catch (throwable: Throwable) {
            runCatching { installer.abandonSession(sessionId) }
            sessions.remove(item.id)
            throw throwable
        }
    }

    /** Called by [InstallResultReceiver] on the main thread. */
    fun onSessionResult(intent: Intent) {
        val appId = intent.getStringExtra(InstallResultReceiver.EXTRA_APP_ID) ?: return
        when (val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                val confirm = intent.getParcelableExtraCompat(Intent.EXTRA_INTENT)
                if (confirm == null) {
                    setState(appId, InstallState.Failed("The installer returned no confirmation screen."))
                    return
                }
                confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                // The session is already committed; we just have to launch the
                // system confirmation. Calling startActivity while the app is
                // backgrounded can be silently dropped on Android 12+, and a
                // wrong thread can drop it too, so try on the main thread and
                // keep the confirm intent reachable from the UI regardless.
                lastConfirm[appId] = confirm
                mainHandler.post { launchInstallConfirmation(confirm) }
                postInstallConfirmationNotification(appId, confirm)
                setState(appId, InstallState.Installing)
            }

            PackageInstaller.STATUS_SUCCESS -> {
                sessions.remove(appId)
                lastConfirm.remove(appId)
                notifications.cancel(INSTALL_NOTIFICATION_ID)
                setState(appId, InstallState.Installed)
                installEvents.tryEmit(Unit)
                scope.launch {
                    delay(5_000)
                    _states.update { states ->
                        if (states[appId] == InstallState.Installed) states - appId else states
                    }
                }
            }

            else -> {
                sessions.remove(appId)
                lastConfirm.remove(appId)
                val message = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)
                    ?.takeIf { it.isNotBlank() }
                    ?: statusMessage(status)
                setState(appId, InstallState.Failed(message))
            }
        }
    }

    /** Last pending-user-action intent per app, so the UI can re-launch the system installer. */
    private val lastConfirm = ConcurrentHashMap<String, Intent>()

    /** Re-opens the system installer confirmation for a pending session. */
    fun launchInstallConfirmation(appId: String): Boolean =
        lastConfirm[appId]?.let { launchInstallConfirmation(it) } ?: false

    fun launchInstallConfirmation(confirm: Intent): Boolean {
        confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return runCatching { context.startActivity(confirm); true }.getOrDefault(false)
    }

    /**
     * Mirrors service progress into Compose state and suspends until the service
     * reports a terminal phase. A StateFlow is used so a result posted before we
     * start collecting is still delivered.
     */
    private suspend fun awaitDownload(appId: String): DownloadStatus {
        val flow = DownloadStatusBus.statuses
            .map { it[appId] }
            .filterNotNull()
        val progress = scope.launch {
            flow.collect { status ->
                if (status.phase == DownloadPhase.DOWNLOADING ||
                    status.phase == DownloadPhase.RETRYING
                ) {
                    setState(
                        appId,
                        InstallState.Downloading(
                            status.received,
                            status.total,
                            status.bytesPerSecond,
                        ),
                    )
                }
            }
        }
        return try {
            flow.filter {
                it.phase == DownloadPhase.DONE ||
                    it.phase == DownloadPhase.FAILED ||
                    it.phase == DownloadPhase.CANCELLED
            }.first()
        } finally {
            progress.cancel()
            DownloadStatusBus.clear(appId)
        }
    }

    private fun setState(appId: String, state: InstallState) {
        _states.update { it + (appId to state) }
    }

    private fun createInstallChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val channel = NotificationChannel(
            INSTALL_CHANNEL_ID,
            "Install confirmations",
            NotificationManager.IMPORTANCE_HIGH,
        ).apply {
            description = "Tap to confirm a download in the system installer"
            setSound(null, null)
        }
        context.getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    /** Backup if the OS drops a background activity start: a tappable prompt. */
    private fun postInstallConfirmationNotification(appId: String, confirm: Intent) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !notifications.areNotificationsEnabled()) return
        val pending = PendingIntent.getActivity(
            context,
            appId.hashCode(),
            confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notification = NotificationCompat.Builder(context, INSTALL_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_download)
            .setContentTitle("Tap to confirm install")
            .setContentText("Android needs your confirmation to finish installing.")
            .setContentIntent(pending)
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .build()
        try {
            notifications.notify(INSTALL_NOTIFICATION_ID, notification)
        } catch (_: SecurityException) {
            // Notifications are optional; the in-app prompt remains.
        }
    }

    private fun friendlyMessage(throwable: Throwable): String {        if (throwable is java.net.MalformedURLException) {
            return "This release has no usable download link. Pull to refresh and try again."
        }
        val raw = throwable.message
        return if (raw.isNullOrBlank()) "Something went wrong during the install." else raw
    }

    private fun statusMessage(status: Int): String = when (status) {
        PackageInstaller.STATUS_FAILURE_BLOCKED -> "The system blocked the install."
        PackageInstaller.STATUS_FAILURE_ABORTED -> "Install cancelled."
        PackageInstaller.STATUS_FAILURE_INVALID -> "The APK was rejected as invalid."
        PackageInstaller.STATUS_FAILURE_CONFLICT ->
            "The package conflicts with an app that is already installed."
        PackageInstaller.STATUS_FAILURE_STORAGE -> "There is not enough free storage."
        PackageInstaller.STATUS_FAILURE_INCOMPATIBLE -> "This build is incompatible with this device."
        else -> "Install failed (status $status)."
    }

    private fun archiveFlags(): Int =
        if (Build.VERSION.SDK_INT >= 28) {
            PackageManager.GET_SIGNING_CERTIFICATES
        } else {
            @Suppress("DEPRECATION")
            PackageManager.GET_SIGNATURES
        }

    private fun signatureFlags(): Int = archiveFlags()

    private companion object {
        const val INSTALL_CHANNEL_ID = "install_confirmations"
        const val INSTALL_NOTIFICATION_ID = 4104
    }

    @Suppress("DEPRECATION")
    private fun certificateHashes(info: PackageInfo): Set<String> {
        val signatures = if (Build.VERSION.SDK_INT >= 28) {
            info.signingInfo?.apkContentsSigners.orEmpty()
        } else {
            info.signatures.orEmpty()
        }
        val digest = MessageDigest.getInstance("SHA-256")
        return signatures.mapTo(mutableSetOf()) { signature ->
            digest.digest(signature.toByteArray()).joinToString("") { byte ->
                "%02x".format(byte)
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun PackageInfo.longVersionCodeCompat(): Long =
        if (Build.VERSION.SDK_INT >= 28) longVersionCode else versionCode.toLong()

    @Suppress("DEPRECATION")
    private fun Intent.getParcelableExtraCompat(name: String): Intent? =
        if (Build.VERSION.SDK_INT >= 33) {
            getParcelableExtra(name, Intent::class.java)
        } else {
            getParcelableExtra(name)
        }

    private fun File.isUsableCopyOf(asset: ReleaseAsset): Boolean =
        exists() && length() > 0 && (asset.size <= 0 || length() == asset.size)
}









