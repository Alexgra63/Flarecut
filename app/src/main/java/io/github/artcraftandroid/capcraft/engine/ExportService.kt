package io.github.artcraftandroid.capcraft.engine

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import io.github.artcraftandroid.capcraft.core.CoreEnv
import io.github.artcraftandroid.capcraft.core.ExportListener
import io.github.artcraftandroid.capcraft.core.ExportSettings
import io.github.artcraftandroid.capcraft.core.GifSettings
import io.github.artcraftandroid.capcraft.core.MobileSession
import io.github.artcraftandroid.capcraft.core.Motion
import io.github.artcraftandroid.capcraft.core.TimelineView
import io.github.artcraftandroid.capcraft.core.cancelExport
import io.github.artcraftandroid.capcraft.core.exportPath
import io.github.artcraftandroid.capcraft.core.exportSize
import io.github.artcraftandroid.capcraft.core.startExport
import io.github.artcraftandroid.capcraft.core.startGifExport
import java.io.File
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

sealed interface ExportJobState {
    data object Idle : ExportJobState
    data class Running(
        val jobId: Long,
        val fraction: Float,
        val publishing: Boolean,
        val isGif: Boolean,
        val isPhoto: Boolean,
    ) : ExportJobState

    data class Done(
        val jobId: Long,
        val saved: PublicMediaSaver.SaveResult.Success,
        val isGif: Boolean,
        val isPhoto: Boolean,
    ) : ExportJobState

    data class SaveFailed(
        val jobId: Long,
        val failure: PublicMediaSaver.SaveResult.Failure,
        val isGif: Boolean,
        val isPhoto: Boolean,
    ) : ExportJobState

    data class Failed(
        val jobId: Long,
        val message: String,
    ) : ExportJobState

    data class Cancelled(
        val jobId: Long,
    ) : ExportJobState
}

/**
 * Foreground service that runs export + public gallery publishing (`DCIM/Camera/Flarecut/...`) so
 * backgrounding or navigating away mid-export still finishes, verifies, and publishes the file.
 */
class ExportService : Service() {
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val current = _state.value
        val initialFrac = (current as? ExportJobState.Running)?.fraction ?: 0f
        val publishing = (current as? ExportJobState.Running)?.publishing == true
        val notification = runningNotification(this, initialFrac, publishing)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(ID, notification)
        }
        drainPendingWork()
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        super.onDestroy()
        serviceScope.cancel()
    }

    private fun drainPendingWork() {
        val work = synchronized(workLock) {
            val next = pendingWork
            pendingWork = null
            next
        } ?: return
        activeWorkJob?.cancel()
        activeWorkJob = serviceScope.launch {
            executeWork(applicationContext, work)
        }
    }

    private sealed interface PendingWork {
        val jobId: Long

        data class VideoOrGif(
            override val jobId: Long,
            val session: MobileSession,
            val timeline: TimelineView,
            val resolution: Int,
            val fps: Int,
            val bitrateKbps: Int,
            val isGif: Boolean,
            val gifSize: Int,
            val gifFps: Int,
        ) : PendingWork

        data class Photo(
            override val jobId: Long,
            val session: MobileSession,
            val timeline: TimelineView,
            val resolution: Int,
            val playheadUs: Long,
            val onCoverReady: (Bitmap?) -> Unit,
        ) : PendingWork

        data class RetryPending(
            override val jobId: Long,
            val failure: PublicMediaSaver.SaveResult.Failure,
            val projectName: String?,
            val isGif: Boolean,
            val isPhoto: Boolean,
        ) : PendingWork
    }

    companion object {
        private const val TAG = "ExportService"
        private const val ID = 41
        private const val DONE_ID = 42
        private const val CHANNEL = "export"

        private val nextJobId = AtomicLong(0L)
        private val workLock = Any()
        private var pendingWork: PendingWork? = null
        private var activeWorkJob: Job? = null

        private val _state = MutableStateFlow<ExportJobState>(ExportJobState.Idle)
        val state: StateFlow<ExportJobState> = _state.asStateFlow()

        @Volatile
        private var shown = -1

        fun launchVideoOrGifExport(
            context: Context,
            session: MobileSession,
            timeline: TimelineView,
            resolution: Int,
            fps: Int,
            bitrateKbps: Int,
            isGif: Boolean,
            gifSize: Int,
            gifFps: Int,
        ): Long {
            val appCtx = context.applicationContext
            val jobId = nextJobId.incrementAndGet()
            shown = -1
            _state.value = ExportJobState.Running(
                jobId = jobId,
                fraction = 0f,
                publishing = false,
                isGif = isGif,
                isPhoto = false,
            )
            synchronized(workLock) {
                pendingWork = PendingWork.VideoOrGif(
                    jobId = jobId,
                    session = session,
                    timeline = timeline,
                    resolution = resolution,
                    fps = fps,
                    bitrateKbps = bitrateKbps,
                    isGif = isGif,
                    gifSize = gifSize,
                    gifFps = gifFps,
                )
            }
            startForegroundInternal(appCtx)
            return jobId
        }

        fun launchPhotoExport(
            context: Context,
            session: MobileSession,
            timeline: TimelineView,
            resolution: Int,
            playheadUs: Long,
            onCoverReady: (Bitmap?) -> Unit = {},
        ): Long {
            val appCtx = context.applicationContext
            val jobId = nextJobId.incrementAndGet()
            shown = -1
            _state.value = ExportJobState.Running(
                jobId = jobId,
                fraction = 0f,
                publishing = false,
                isGif = false,
                isPhoto = true,
            )
            synchronized(workLock) {
                pendingWork = PendingWork.Photo(
                    jobId = jobId,
                    session = session,
                    timeline = timeline,
                    resolution = resolution,
                    playheadUs = playheadUs,
                    onCoverReady = onCoverReady,
                )
            }
            startForegroundInternal(appCtx)
            return jobId
        }

        fun retryPendingSave(
            context: Context,
            failure: PublicMediaSaver.SaveResult.Failure,
            projectName: String?,
            isGif: Boolean,
            isPhoto: Boolean,
        ): Long {
            val appCtx = context.applicationContext
            val jobId = nextJobId.incrementAndGet()
            shown = -1
            _state.value = ExportJobState.Running(
                jobId = jobId,
                fraction = 0.9f,
                publishing = true,
                isGif = isGif,
                isPhoto = isPhoto,
            )
            synchronized(workLock) {
                pendingWork = PendingWork.RetryPending(
                    jobId = jobId,
                    failure = failure,
                    projectName = projectName,
                    isGif = isGif,
                    isPhoto = isPhoto,
                )
            }
            startForegroundInternal(appCtx)
            return jobId
        }

        fun cancelActiveExport() {
            runCatching { cancelExport() }
        }

        fun clearTerminalState(jobId: Long) {
            val cur = _state.value
            val matches = when (cur) {
                is ExportJobState.Done -> cur.jobId == jobId
                is ExportJobState.SaveFailed -> cur.jobId == jobId
                is ExportJobState.Failed -> cur.jobId == jobId
                is ExportJobState.Cancelled -> cur.jobId == jobId
                else -> false
            }
            if (matches) {
                _state.value = ExportJobState.Idle
            }
        }

        private fun startForegroundInternal(appContext: Context) {
            runCatching {
                ContextCompat.startForegroundService(appContext, Intent(appContext, ExportService::class.java))
            }.onFailure { err ->
                Log.w(TAG, "startForegroundService failed; draining in background scope", err)
                val fallback = synchronized(workLock) {
                    val next = pendingWork
                    pendingWork = null
                    next
                }
                if (fallback != null) {
                    CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
                        executeWork(appContext, fallback)
                    }
                }
            }
        }

        private suspend fun executeWork(appContext: Context, work: PendingWork) {
            when (work) {
                is PendingWork.VideoOrGif -> executeVideoOrGif(appContext, work)
                is PendingWork.Photo -> executePhoto(appContext, work)
                is PendingWork.RetryPending -> executeRetryPending(appContext, work)
            }
        }

        private suspend fun executeVideoOrGif(appContext: Context, work: PendingWork.VideoOrGif) {
            val kind = if (work.isGif) ExportMediaKind.GIF else ExportMediaKind.VIDEO
            val displayName = PublicMediaSaver.buildUniqueDisplayName(
                projectName = work.timeline.name,
                extension = PublicMediaSaver.targetSpecFor(kind).extension,
            )
            try {
                val estimatedBytes = if (work.isGif) {
                    12L * 1024L * 1024L
                } else {
                    PublicMediaSaver.estimateVideoExportBytes(work.bitrateKbps, work.timeline.durationUs)
                }
                // Reserve space for both cache encode + final public MediaStore copy before deletion.
                PublicMediaSaver.checkDirectoryFreeSpace(CoreEnv.exportsDir, estimatedBytes * 2L)
            } catch (t: Throwable) {
                val msg = t.message ?: t.userMessage
                _state.value = ExportJobState.Failed(work.jobId, msg)
                finish(appContext, "Export failed")
                return
            }

            val outPath = withContext(Threads.commands) { exportPath(displayName) }
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val listener = object : ExportListener {
                override fun onProgress(fraction: Float) {
                    val mapped = (fraction.coerceIn(0f, 1f) * 0.90f)
                    _state.value = ExportJobState.Running(
                        jobId = work.jobId,
                        fraction = mapped,
                        publishing = false,
                        isGif = work.isGif,
                        isPhoto = false,
                    )
                    progress(appContext, mapped, publishing = false)
                }

                override fun onDone(path: String) {
                    scope.launch {
                        publishRenderedFile(
                            appContext = appContext,
                            jobId = work.jobId,
                            sourceFile = File(path),
                            kind = kind,
                            projectName = work.timeline.name,
                            preferredDisplayName = displayName,
                            isGif = work.isGif,
                            isPhoto = false,
                        )
                    }
                }

                override fun onFailed(message: String, cancelled: Boolean) {
                    if (cancelled) {
                        _state.value = ExportJobState.Cancelled(work.jobId)
                        finish(appContext, null)
                    } else {
                        _state.value = ExportJobState.Failed(work.jobId, message)
                        finish(appContext, "Export failed")
                    }
                }
            }

            val started = withContext(Threads.commands) {
                runCatching {
                    if (work.isGif) {
                        startGifExport(
                            work.session,
                            GifSettings(outPath, work.gifSize.toUInt(), work.gifFps.toUInt()),
                            listener,
                        )
                    } else {
                        startExport(
                            work.session,
                            ExportSettings(work.resolution.toUInt(), work.fps.toUInt(), work.bitrateKbps.toUInt(), false, outPath),
                            listener,
                        )
                    }
                }
            }
            started.onFailure {
                _state.value = ExportJobState.Failed(work.jobId, it.userMessage)
                finish(appContext, "Export failed")
            }
        }

        private suspend fun executePhoto(appContext: Context, work: PendingWork.Photo) {
            try {
                val t = work.timeline
                val size = exportSize(t.width, t.height, work.resolution.toUInt())
                val at = work.playheadUs.coerceIn(0L, (t.durationUs - 1L).coerceAtLeast(0L))
                val bitmap = withContext(Threads.preview) {
                    runCatching { work.session.frame(at, size[0], size[1], Motion.STILL).intoBitmap(null) }.getOrNull()
                }
                work.onCoverReady(bitmap)
                if (bitmap == null) {
                    _state.value = ExportJobState.Failed(work.jobId, "The frame could not be rendered.")
                    finish(appContext, "Export failed")
                    return
                }

                _state.value = ExportJobState.Running(work.jobId, 0.5f, publishing = true, isGif = false, isPhoto = true)
                progress(appContext, 0.5f, publishing = true)

                val result = PublicMediaSaver.saveBitmapToPublic(
                    context = appContext,
                    bitmap = bitmap,
                    kind = ExportMediaKind.JPEG,
                    projectName = t.name,
                    onProgress = { frac ->
                        val mapped = (0.5f + 0.5f * frac).coerceIn(0f, 1f)
                        _state.value = ExportJobState.Running(work.jobId, mapped, publishing = true, isGif = false, isPhoto = true)
                        progress(appContext, mapped, publishing = true)
                    },
                )
                handleSaveResult(appContext, work.jobId, result, isGif = false, isPhoto = true)
            } catch (t: Throwable) {
                _state.value = ExportJobState.Failed(work.jobId, t.userMessage)
                finish(appContext, "Export failed")
            }
        }

        private suspend fun executeRetryPending(appContext: Context, work: PendingWork.RetryPending) {
            val pending = work.failure.pendingFile
            if (pending == null || !pending.isFile) {
                _state.value = ExportJobState.Failed(work.jobId, "Pending export file is no longer available.")
                finish(appContext, "Save failed")
                return
            }
            publishRenderedFile(
                appContext = appContext,
                jobId = work.jobId,
                sourceFile = pending,
                kind = work.failure.kind,
                projectName = work.projectName,
                preferredDisplayName = work.failure.displayName,
                isGif = work.isGif,
                isPhoto = work.isPhoto,
            )
        }

        private fun publishRenderedFile(
            appContext: Context,
            jobId: Long,
            sourceFile: File,
            kind: ExportMediaKind,
            projectName: String?,
            preferredDisplayName: String?,
            isGif: Boolean,
            isPhoto: Boolean,
        ) {
            _state.value = ExportJobState.Running(jobId, 0.90f, publishing = true, isGif = isGif, isPhoto = isPhoto)
            progress(appContext, 0.90f, publishing = true)
            val result = PublicMediaSaver.saveFileToPublic(
                context = appContext,
                sourceFile = sourceFile,
                kind = kind,
                projectName = projectName,
                preferredDisplayName = preferredDisplayName,
                deleteSourceOnSuccess = true,
                onProgress = { copyFrac ->
                    val mapped = (0.90f + 0.10f * copyFrac).coerceIn(0f, 1f)
                    _state.value = ExportJobState.Running(jobId, mapped, publishing = true, isGif = isGif, isPhoto = isPhoto)
                    progress(appContext, mapped, publishing = true)
                },
            )
            handleSaveResult(appContext, jobId, result, isGif = isGif, isPhoto = isPhoto)
        }

        private fun handleSaveResult(
            appContext: Context,
            jobId: Long,
            result: PublicMediaSaver.SaveResult,
            isGif: Boolean,
            isPhoto: Boolean,
        ) {
            when (result) {
                is PublicMediaSaver.SaveResult.Success -> {
                    _state.value = ExportJobState.Done(jobId, result, isGif = isGif, isPhoto = isPhoto)
                    finish(appContext, "Saved to ${result.savedPathLabel}")
                }
                is PublicMediaSaver.SaveResult.Failure -> {
                    _state.value = ExportJobState.SaveFailed(jobId, result, isGif = isGif, isPhoto = isPhoto)
                    finish(appContext, "Save failed: ${result.reason}")
                }
            }
        }

        private fun channel(context: Context) {
            val manager = context.getSystemService(NotificationManager::class.java) ?: return
            if (manager.getNotificationChannel(CHANNEL) == null) {
                manager.createNotificationChannel(
                    NotificationChannel(CHANNEL, "Exports", NotificationManager.IMPORTANCE_LOW),
                )
            }
        }

        private fun opening(context: Context): PendingIntent? {
            val launch = context.packageManager.getLaunchIntentForPackage(context.packageName) ?: return null
            launch.flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED
            return PendingIntent.getActivity(
                context,
                0,
                launch,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
        }

        private fun runningNotification(context: Context, fraction: Float, publishing: Boolean) =
            NotificationCompat.Builder(context, CHANNEL.also { channel(context) })
                .setSmallIcon(android.R.drawable.stat_sys_upload)
                .setContentTitle(if (publishing) "Saving to DCIM/Camera/Flarecut" else "Exporting")
                .setContentText("${(fraction * 100).toInt()}%")
                .setProgress(100, (fraction * 100).toInt(), false)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setContentIntent(opening(context))
                .build()

        fun start(context: Context) {
            shown = -1
            runCatching {
                ContextCompat.startForegroundService(context, Intent(context, ExportService::class.java))
            }
        }

        fun progress(context: Context, fraction: Float, publishing: Boolean = false) {
            val percent = (fraction * 100).toInt()
            if (percent < shown + 2 && percent < 100 && !publishing) return
            shown = percent
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
                ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
                PackageManager.PERMISSION_GRANTED
            ) {
                runCatching {
                    NotificationManagerCompat.from(context).notify(
                        ID,
                        runningNotification(context, fraction, publishing),
                    )
                }
            }
        }

        fun finish(context: Context, message: String?) {
            runCatching { context.stopService(Intent(context, ExportService::class.java)) }
            if (message == null) return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
                PackageManager.PERMISSION_GRANTED
            ) return
            runCatching {
                channel(context)
                val done = NotificationCompat.Builder(context, CHANNEL)
                    .setSmallIcon(android.R.drawable.stat_sys_upload_done)
                    .setContentTitle(message)
                    .setAutoCancel(true)
                    .setContentIntent(opening(context))
                    .build()
                NotificationManagerCompat.from(context).notify(DONE_ID, done)
            }
        }
    }
}
