package io.github.artcraftandroid.capcraft.ui.export

import android.Manifest
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.artcraftandroid.capcraft.core.Motion
import io.github.artcraftandroid.capcraft.core.exportSize
import io.github.artcraftandroid.capcraft.engine.ExportJobState
import io.github.artcraftandroid.capcraft.engine.ExportService
import io.github.artcraftandroid.capcraft.engine.PublicMediaSaver
import io.github.artcraftandroid.capcraft.engine.Threads
import io.github.artcraftandroid.capcraft.engine.intoBitmap
import io.github.artcraftandroid.capcraft.ui.Glyph
import io.github.artcraftandroid.capcraft.ui.LucideIcons
import io.github.artcraftandroid.capcraft.ui.Palette
import io.github.artcraftandroid.capcraft.ui.Type
import io.github.artcraftandroid.capcraft.ui.editor.EditorViewModel
import io.github.artcraftandroid.capcraft.ui.editor.exportKbps
import io.github.artcraftandroid.capcraft.ui.editor.exportResolutionOf
import io.github.artcraftandroid.capcraft.ui.glass.GlassDefaults
import io.github.artcraftandroid.capcraft.ui.glass.GlassTopBar
import io.github.artcraftandroid.capcraft.ui.glass.SquircleShape
import kotlin.math.roundToInt
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withContext

/**
 * Exporting: displays progress while encoding and publishing to `DCIM/Camera/Flarecut/...` via
 * [ExportService], then offers Open, Share, and Done (plus Retry/Share on save failure).
 */
@Composable
fun ExportScreen(vm: EditorViewModel, onClose: () -> Unit, onHome: () -> Unit) {
    val context = LocalContext.current
    val rawJobState by ExportService.state.collectAsStateWithLifecycle()
    var cover by remember { mutableStateOf<Bitmap?>(null) }
    var attempt by remember { mutableIntStateOf(0) }
    var activeJobId by remember { mutableLongStateOf(-1L) }
    val jobState = remember(rawJobState, activeJobId) {
        when (val s = rawJobState) {
            is ExportJobState.Done -> if (activeJobId > 0L && s.jobId == activeJobId) s else ExportJobState.Idle
            is ExportJobState.SaveFailed -> if (activeJobId > 0L && s.jobId == activeJobId) s else ExportJobState.Idle
            is ExportJobState.Failed -> if (activeJobId > 0L && s.jobId == activeJobId) s else ExportJobState.Idle
            is ExportJobState.Cancelled -> if (activeJobId > 0L && s.jobId == activeJobId) s else ExportJobState.Idle
            else -> s
        }
    }

    val notifyPermission = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) {}

    var pendingPermissionDeferred by remember { mutableStateOf<CompletableDeferred<Boolean>?>(null) }
    val storagePermission = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        pendingPermissionDeferred?.complete(granted)
        pendingPermissionDeferred = null
    }

    suspend fun ensureLegacyStoragePermissionIfNeeded(): Boolean {
        if (!PublicMediaSaver.needsLegacyWritePermission(context)) return true
        val deferred = CompletableDeferred<Boolean>()
        pendingPermissionDeferred = deferred
        storagePermission.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        return deferred.await()
    }

    BackHandler {
        if (jobState is ExportJobState.Running) {
            ExportService.cancelActiveExport()
        } else {
            ExportService.clearTerminalState(activeJobId)
        }
        onClose()
    }

    // Automatically close if cancelled via ExportService
    LaunchedEffect(jobState, activeJobId) {
        val cur = jobState
        if (cur is ExportJobState.Cancelled && cur.jobId == activeJobId) {
            ExportService.clearTerminalState(cur.jobId)
            onClose()
        }
    }

    LaunchedEffect(attempt) {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            runCatching { notifyPermission.launch(Manifest.permission.POST_NOTIFICATIONS) }
        }

        val current = ExportService.state.value
        if (attempt == 0 && current is ExportJobState.Running) {
            activeJobId = current.jobId
            return@LaunchedEffect
        }

        val s = vm.session ?: return@LaunchedEffect
        val t = vm.timeline ?: return@LaunchedEffect

        // Request legacy external storage permission upfront on API 26-28 before exporting.
        ensureLegacyStoragePermissionIfNeeded()

        if (vm.exportPhoto) {
            val res = exportResolutionOf(vm)
            activeJobId = ExportService.launchPhotoExport(
                context = context,
                session = s,
                timeline = t,
                resolution = res,
                playheadUs = vm.playhead,
                onCoverReady = { bmp -> cover = bmp },
            )
            return@LaunchedEffect
        }

        cover = withContext(Threads.preview) {
            runCatching {
                val w = 360
                val h = ((w * t.height.toFloat() / t.width.toFloat()).roundToInt() / 2 * 2).coerceAtLeast(2)
                vm.previewEngine.renderStill(0L, w, h)
                    ?: s.frame(0, w.toUInt(), h.toUInt(), Motion.STILL).intoBitmap(null)
            }.getOrNull()
        }

        val res = exportResolutionOf(vm)
        val size = exportSize(t.width, t.height, res.toUInt())
        val kbps = exportKbps(vm, size[0].toInt(), size[1].toInt())
        activeJobId = ExportService.launchVideoOrGifExport(
            context = context,
            session = s,
            timeline = t,
            resolution = res,
            fps = vm.exportFps,
            bitrateKbps = kbps,
            isGif = vm.exportGif,
            gifSize = vm.gifSize,
            gifFps = vm.gifFps,
        )
    }

    val isRunning = jobState is ExportJobState.Running
    val view = LocalView.current
    DisposableEffect(isRunning) {
        view.keepScreenOn = isRunning
        onDispose { view.keepScreenOn = false }
    }

    // Retry only the public MediaStore / DCIM copy using the retained cache file on SaveFailed.
    var retrySaveTrigger by remember { mutableStateOf<ExportJobState.SaveFailed?>(null) }
    LaunchedEffect(retrySaveTrigger) {
        val failedState = retrySaveTrigger ?: return@LaunchedEffect
        retrySaveTrigger = null
        ensureLegacyStoragePermissionIfNeeded()
        activeJobId = ExportService.retryPendingSave(
            context = context,
            failure = failedState.failure,
            projectName = vm.timeline?.name,
            isGif = failedState.isGif,
            isPhoto = failedState.isPhoto,
        )
    }

    val tone = remember(cover) {
        cover?.let { c ->
            val one = Bitmap.createScaledBitmap(c, 1, 1, true).getPixel(0, 0)
            Color(
                android.graphics.Color.red(one) / 255f * 0.45f,
                android.graphics.Color.green(one) / 255f * 0.45f,
                android.graphics.Color.blue(one) / 255f * 0.45f,
            )
        } ?: Color(0xFF1A1A1A)
    }
    val statusTop = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
    val topBarHeight = statusTop + GlassDefaults.TopBarContentHeight

    val isDone = jobState is ExportJobState.Done
    val progressFraction = (jobState as? ExportJobState.Running)?.fraction ?: 0f

    Box(
        Modifier.fillMaxSize()
            .background(Brush.verticalGradient(listOf(tone, Color(0xFF0D0D0D))))
            .clickable(enabled = false) {},
    ) {
        Column(
            Modifier.fillMaxSize()
                .padding(top = topBarHeight)
                .navigationBarsPadding(),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Column(Modifier.fillMaxWidth().weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
                Spacer(Modifier.height(24.dp))
                val b = cover
                val t = vm.timeline
                val aspect = if (t != null && t.height > 0u) t.width.toFloat() / t.height.toFloat() else 9f / 16f
                Box(
                    Modifier.height(300.dp).aspectRatio(aspect.coerceIn(0.4f, 2.2f)).clip(SquircleShape(14.dp)).background(Color.Black),
                    contentAlignment = Alignment.Center,
                ) {
                    val doneState = jobState as? ExportJobState.Done
                    if (doneState != null && !doneState.isGif && !doneState.isPhoto) {
                        AndroidView(
                            factory = { ctx ->
                                android.widget.VideoView(ctx).apply {
                                    setOnErrorListener { _, _, _ -> true }
                                    setOnPreparedListener { mp ->
                                        mp.isLooping = true
                                        mp.setVolume(0f, 0f)
                                        start()
                                    }
                                    setVideoURI(doneState.saved.uri)
                                }
                            },
                            onRelease = { view ->
                                runCatching { view.stopPlayback() }
                            },
                            modifier = Modifier.fillMaxSize(),
                        )
                    } else if (b != null) {
                        Image(b.asImageBitmap(), contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
                    }
                    if (isRunning) {
                        Box(Modifier.fillMaxSize().background(Color(0x99000000)), contentAlignment = Alignment.Center) {
                            Text(
                                "${(progressFraction * 100).roundToInt()}%",
                                style = Type.Title.copy(fontSize = 30.sp, fontWeight = FontWeight.Bold),
                            )
                        }
                        Box(
                            Modifier.align(Alignment.BottomStart)
                                .fillMaxWidth(progressFraction.coerceIn(0f, 1f))
                                .height(3.dp)
                                .background(Palette.AccentGradient),
                        )
                    }
                }
                Spacer(Modifier.height(28.dp))
                when (val st = jobState) {
                    is ExportJobState.Running, is ExportJobState.Idle, is ExportJobState.Cancelled -> {
                        val runningState = st as? ExportJobState.Running
                        Row(Modifier.padding(horizontal = 24.dp), verticalAlignment = Alignment.CenterVertically) {
                            Box(Modifier.weight(1f).height(1.dp).background(Color(0x33FFFFFF)))
                            Glyph(LucideIcons.Lightbulb, Palette.TextSecondary, size = 16.dp, modifier = Modifier.padding(horizontal = 8.dp))
                            Text(
                                if (runningState?.publishing == true) {
                                    "Saving to ${PublicMediaSaver.RELATIVE_VIDEOS.substringBeforeLast('/')}"
                                } else {
                                    "You can leave while the file saves"
                                },
                                style = Type.Small.copy(textAlign = TextAlign.Center),
                                modifier = Modifier.width(240.dp),
                            )
                            Box(Modifier.padding(start = 8.dp).weight(1f).height(1.dp).background(Color(0x33FFFFFF)))
                        }
                    }

                    is ExportJobState.Done -> {
                        Row(
                            modifier = Modifier.padding(horizontal = 24.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Glyph(LucideIcons.CircleCheck, Palette.Accent, size = 20.dp)
                            Spacer(Modifier.width(6.dp))
                            Text(
                                text = "Saved to ${st.saved.savedPathLabel}",
                                style = Type.BodyStrong.copy(fontSize = 15.sp),
                                modifier = Modifier.testTag("export_saved_path_text"),
                            )
                        }
                        Spacer(Modifier.height(26.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(36.dp)) {
                            ShareTarget(
                                icon = LucideIcons.Share2,
                                label = "Share",
                                testTag = "export_share_button",
                            ) {
                                share(context, st.saved.uri, st.saved.mimeType)
                            }
                            ShareTarget(
                                icon = LucideIcons.ExternalLink,
                                label = "Open",
                                testTag = "export_open_button",
                            ) {
                                open(context, st.saved.uri, st.saved.mimeType)
                            }
                        }
                    }

                    is ExportJobState.SaveFailed -> {
                        Text("Save failed", style = Type.Title)
                        Spacer(Modifier.height(8.dp))
                        Text(
                            text = "Save failed: ${st.failure.reason}",
                            style = Type.Small.copy(textAlign = TextAlign.Center),
                            modifier = Modifier.padding(horizontal = 32.dp).testTag("export_save_failed_text"),
                        )
                        Spacer(Modifier.height(20.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            Box(
                                Modifier.clip(SquircleShape(12.dp))
                                    .background(Palette.AccentGradient)
                                    .testTag("export_save_retry_button")
                                    .clickable { retrySaveTrigger = st }
                                    .padding(horizontal = 24.dp, vertical = 12.dp),
                            ) {
                                Text("Retry", style = Type.BodyStrong.copy(color = Palette.OnAccent))
                            }
                            val shareUri = st.failure.pendingShareUri
                            if (shareUri != null) {
                                Box(
                                    Modifier.clip(SquircleShape(12.dp))
                                        .background(Color(0x26FFFFFF))
                                        .testTag("export_pending_share_button")
                                        .clickable { share(context, shareUri, st.failure.mimeType) }
                                        .padding(horizontal = 24.dp, vertical = 12.dp),
                                ) {
                                    Text("Share", style = Type.BodyStrong)
                                }
                            }
                        }
                    }

                    is ExportJobState.Failed -> {
                        Text("Export failed", style = Type.Title)
                        Spacer(Modifier.height(8.dp))
                        Text(st.message, style = Type.Small.copy(textAlign = TextAlign.Center), modifier = Modifier.padding(horizontal = 32.dp))
                        Spacer(Modifier.height(20.dp))
                        Box(
                            Modifier.clip(SquircleShape(12.dp))
                                .background(Palette.AccentGradient)
                                .testTag("export_retry_button")
                                .clickable {
                                    ExportService.clearTerminalState(activeJobId)
                                    attempt++
                                }
                                .padding(horizontal = 24.dp, vertical = 12.dp),
                        ) { Text("Try again", style = Type.BodyStrong.copy(color = Palette.OnAccent)) }
                    }
                }
            }
            if (isDone) {
                Box(
                    Modifier.padding(16.dp)
                        .fillMaxWidth()
                        .height(48.dp)
                        .clip(SquircleShape(12.dp))
                        .background(Color(0x22FFFFFF))
                        .clickable {
                            ExportService.clearTerminalState(activeJobId)
                            onHome()
                        },
                    contentAlignment = Alignment.Center,
                ) { Text("New project", style = Type.BodyStrong) }
            }
        }

        // Glass top bar uses tintOnly = true so the VideoView SurfaceView is never read back.
        GlassTopBar(
            modifier = Modifier.align(Alignment.TopCenter),
            darkTheme = true,
            tintOnly = true,
            navigationContent = {
                Box(
                    Modifier.size(48.dp).clip(CircleShape).clickable {
                        if (isRunning) {
                            ExportService.cancelActiveExport()
                        } else {
                            ExportService.clearTerminalState(activeJobId)
                        }
                        onClose()
                    },
                    contentAlignment = Alignment.Center,
                ) {
                    Glyph(
                        if (isDone) LucideIcons.ChevronLeft else LucideIcons.X,
                        Palette.Text,
                        size = 24.dp,
                        description = if (isDone) "Back" else "Cancel",
                    )
                }
            },
            titleContent = {
                Text(
                    text = when (jobState) {
                        is ExportJobState.Done -> "Ready to share"
                        is ExportJobState.SaveFailed -> "Save failed"
                        is ExportJobState.Failed -> "Export failed"
                        else -> "Exporting"
                    },
                    style = Type.BodyStrong.copy(fontSize = 16.sp, fontWeight = FontWeight.SemiBold),
                )
            },
            actionsContent = {
                if (isDone) {
                    Box(
                        Modifier
                            .height(48.dp)
                            .clip(SquircleShape(12.dp))
                            .testTag("export_done_button")
                            .clickable {
                                ExportService.clearTerminalState(activeJobId)
                                onHome()
                            }
                            .padding(horizontal = 14.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text("Done", style = Type.BodyStrong)
                    }
                }
            },
        )
    }
}

@Composable
private fun ShareTarget(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    testTag: String,
    onClick: () -> Unit,
) {
    Column(Modifier.testTag(testTag).clickable(onClick = onClick), horizontalAlignment = Alignment.CenterHorizontally) {
        Box(Modifier.size(52.dp).clip(CircleShape).background(Color(0x26FFFFFF)), contentAlignment = Alignment.Center) {
            Glyph(icon, Palette.Text, size = 22.dp)
        }
        Spacer(Modifier.height(6.dp))
        Text(label, style = Type.Small.copy(color = Palette.Text))
    }
}

private fun open(context: Context, uri: Uri, mimeType: String) {
    runCatching {
        context.startActivity(
            Intent(Intent.ACTION_VIEW)
                .setDataAndType(uri, mimeType)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK),
        )
    }
}

private fun share(context: Context, uri: Uri, mimeType: String) {
    val send = Intent(Intent.ACTION_SEND).apply {
        type = context.contentResolver.getType(uri) ?: mimeType
        putExtra(Intent.EXTRA_STREAM, uri)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    context.startActivity(Intent.createChooser(send, null))
}
