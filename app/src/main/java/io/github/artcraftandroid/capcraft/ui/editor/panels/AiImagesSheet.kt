package io.github.artcraftandroid.capcraft.ui.editor.panels

import android.Manifest
import android.content.Context
import android.graphics.BitmapFactory
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.artcraftandroid.capcraft.core.AiFeature
import io.github.artcraftandroid.capcraft.core.RelayCallHandle
import io.github.artcraftandroid.capcraft.core.RelayClient
import io.github.artcraftandroid.capcraft.core.mediaFolder
import io.github.artcraftandroid.capcraft.engine.ExportMediaKind
import io.github.artcraftandroid.capcraft.engine.PublicMediaSaver
import io.github.artcraftandroid.capcraft.engine.Threads
import io.github.artcraftandroid.capcraft.engine.userMessage
import kotlinx.coroutines.CompletableDeferred
import io.github.artcraftandroid.capcraft.ui.Glyph
import io.github.artcraftandroid.capcraft.ui.LucideIcons
import io.github.artcraftandroid.capcraft.ui.Palette
import io.github.artcraftandroid.capcraft.ui.Type
import io.github.artcraftandroid.capcraft.ui.editor.EditorViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

private const val EXTRA_AI_IMAGES = "capcraftAiImages"

data class AiImageRecord(
    val id: String,
    val prompt: String,
    val aspectRatio: String,
    val mediaPath: String,
    val mediaId: String,
    val createdAt: Long,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("prompt", prompt)
        .put("aspectRatio", aspectRatio)
        .put("mediaPath", mediaPath)
        .put("mediaId", mediaId)
        .put("createdAt", createdAt)

    companion object {
        fun fromJson(o: JSONObject): AiImageRecord? {
            val path = o.optString("mediaPath")
            if (path.isBlank()) return null
            return AiImageRecord(
                id = o.optString("id").ifBlank { UUID.randomUUID().toString() },
                prompt = o.optString("prompt"),
                aspectRatio = o.optString("aspectRatio", "1:1"),
                mediaPath = path,
                mediaId = o.optString("mediaId"),
                createdAt = o.optLong("createdAt", 0L),
            )
        }
    }
}

private fun readProjectAiImages(vm: EditorViewModel): List<AiImageRecord> {
    val arr = vm.session?.extraJsonArray(EXTRA_AI_IMAGES) ?: return emptyList()
    val out = ArrayList<AiImageRecord>(arr.length())
    for (i in 0 until arr.length()) {
        val obj = arr.optJSONObject(i) ?: continue
        AiImageRecord.fromJson(obj)?.let { rec ->
            if (File(rec.mediaPath).isFile) out.add(rec)
        }
    }
    return out.sortedByDescending { it.createdAt }
}

private fun writeProjectAiImages(vm: EditorViewModel, records: List<AiImageRecord>) {
    val arr = JSONArray()
    records.forEach { arr.put(it.toJson()) }
    vm.command(
        JSONObject()
            .put("op", "setTimelineExtra")
            .put("key", EXTRA_AI_IMAGES)
            .put("value", if (arr.length() == 0) JSONObject.NULL else arr),
    )
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun AiImagesSheet(vm: EditorViewModel) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val tl = vm.timeline
    val defaultRatio = remember(tl?.width, tl?.height) {
        RelayClient.closestAspectRatio(tl?.width?.toInt() ?: 1080, tl?.height?.toInt() ?: 1920)
    }
    var prompt by remember { mutableStateOf("") }
    var aspectRatio by remember(defaultRatio) { mutableStateOf(defaultRatio) }
    var running by remember { mutableStateOf(false) }
    var activeHandle by remember { mutableStateOf<RelayCallHandle?>(null) }
    var activeJob by remember { mutableStateOf<Job?>(null) }
    var errorText by remember { mutableStateOf<String?>(null) }
    var cooldownMs by remember { mutableLongStateOf(RelayClient.cooldownRemainingMs(AiFeature.IMAGES)) }
    var history by remember(vm.timeline?.revision) { mutableStateOf(readProjectAiImages(vm)) }
    var currentResult by remember { mutableStateOf<AiImageRecord?>(null) }
    var deleteCandidate by remember { mutableStateOf<AiImageRecord?>(null) }

    LaunchedEffect(running, cooldownMs) {
        while (cooldownMs > 0L || RelayClient.cooldownRemainingMs(AiFeature.IMAGES) > 0L) {
            cooldownMs = RelayClient.cooldownRemainingMs(AiFeature.IMAGES)
            if (cooldownMs <= 0L) break
            delay(250L)
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            activeHandle?.cancel()
            activeJob?.cancel()
        }
    }

    fun triggerGenerate(promptText: String = prompt, ratioText: String = aspectRatio) {
        if (running || RelayClient.isInFlight()) return
        val clean = promptText.trim()
        if (clean.isEmpty() || clean.length > 600) return
        val s = vm.session ?: return
        errorText = null
        val handle = RelayCallHandle()
        activeHandle = handle
        running = true
        activeJob = scope.launch {
            try {
                val res = RelayClient.generateImage(
                    context = context,
                    prompt = clean,
                    aspectRatio = ratioText,
                    destDir = File(mediaFolder(vm.path)),
                    handle = handle,
                )
                val imported = withContext(Threads.commands) {
                    s.import(res.file.absolutePath)
                }
                val record = AiImageRecord(
                    id = "ai_${System.currentTimeMillis()}",
                    prompt = res.prompt.ifBlank { clean },
                    aspectRatio = res.aspectRatio,
                    mediaPath = res.file.absolutePath,
                    mediaId = imported.id,
                    createdAt = System.currentTimeMillis(),
                )
                val updated = listOf(record) + readProjectAiImages(vm).filter { it.mediaPath != record.mediaPath }
                writeProjectAiImages(vm, updated)
                history = updated
                currentResult = record
            } catch (_: CancellationException) {
                errorText = "Cancelled"
            } catch (t: Throwable) {
                errorText = t.message ?: t.userMessage
            } finally {
                running = false
                activeHandle = null
                activeJob = null
                cooldownMs = RelayClient.cooldownRemainingMs(AiFeature.IMAGES)
            }
        }
    }

    fun addAsOverlay(rec: AiImageRecord) {
        val s = vm.session ?: return
        val at = vm.playhead
        vm.edit(select = { it.createdId.ifEmpty { null } }) {
            val mid = rec.mediaId.ifEmpty { import(rec.mediaPath).id }
            addOverlayCustom(mid, atUs = at, durationUs = 5_000_000L, scale = 1.0, forceNewTrack = true)
        }
        vm.panel = null
        vm.message = "Added to overlay track"
    }

    fun addToMain(rec: AiImageRecord) {
        val s = vm.session ?: return
        val at = vm.playhead
        vm.edit(select = { it.createdId.ifEmpty { null } }) {
            val mid = rec.mediaId.ifEmpty { import(rec.mediaPath).id }
            addToMain(listOf(mid), at)
        }
        vm.panel = null
        vm.message = "Added to main track"
    }

    var pendingStorageDeferred by remember { mutableStateOf<CompletableDeferred<Boolean>?>(null) }
    val storagePermission = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        pendingStorageDeferred?.complete(granted)
        pendingStorageDeferred = null
    }

    suspend fun ensureLegacyStoragePermission(): Boolean {
        if (!PublicMediaSaver.needsLegacyWritePermission(context)) return true
        val deferred = CompletableDeferred<Boolean>()
        pendingStorageDeferred = deferred
        storagePermission.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        return deferred.await()
    }

    fun saveToGallery(rec: AiImageRecord) {
        scope.launch {
            ensureLegacyStoragePermission()
            val result = withContext(Threads.commands) {
                PublicMediaSaver.saveFileToPublic(
                    context = context,
                    sourceFile = File(rec.mediaPath),
                    kind = ExportMediaKind.PNG,
                    projectName = vm.timeline?.name,
                    deleteSourceOnSuccess = false,
                )
            }
            vm.message = when (result) {
                is PublicMediaSaver.SaveResult.Success -> "Saved to ${result.savedPathLabel}"
                is PublicMediaSaver.SaveResult.Failure -> "Save failed: ${result.reason}"
            }
        }
    }

    Box(Modifier.fillMaxSize()) {
        Box(
            Modifier
                .fillMaxSize()
                .background(Color(0x99000000))
                .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) {
                    if (!running) vm.panel = null
                },
        )
        io.github.artcraftandroid.capcraft.ui.glass.GlassSurface(
            shape = io.github.artcraftandroid.capcraft.ui.glass.GlassDefaults.DockShape,
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .fillMaxHeight(0.84f)
                .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) {},
            darkTheme = true,
            blurRadius = 28.dp,
        ) {
            Column(
                Modifier
                    .fillMaxSize()
                    .navigationBarsPadding()
                    .imePadding()
                    .padding(horizontal = 16.dp)
                    .padding(bottom = 14.dp),
            ) {
            Row(
                Modifier.fillMaxWidth().height(54.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Glyph(LucideIcons.Sparkles, Palette.Accent, size = 20.dp)
                Spacer(Modifier.width(8.dp))
                Text("AI Images", style = Type.BodyStrong.copy(fontSize = 17.sp, color = Palette.Text), modifier = Modifier.weight(1f))
                Box(
                    Modifier
                        .clip(RoundedCornerShape(12.dp))
                        .background(Color(0xFF333333))
                        .padding(horizontal = 8.dp, vertical = 4.dp),
                ) {
                    Text("Uses AI credits", style = Type.Tiny.copy(color = Palette.Accent, fontWeight = FontWeight.Medium))
                }
                Spacer(Modifier.width(6.dp))
                Box(
                    Modifier
                        .size(44.dp)
                        .clickable {
                            if (running) {
                                activeHandle?.cancel()
                                activeJob?.cancel()
                            } else {
                                vm.panel = null
                            }
                        },
                    contentAlignment = Alignment.CenterEnd,
                ) {
                    Glyph(LucideIcons.X, Palette.Text, size = 22.dp, description = "Close")
                }
            }

            Column(
                Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .verticalScroll(rememberScrollState()),
            ) {
                val overLimit = prompt.length > 600
                Column(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(Color(0xFF2E2E2E))
                        .padding(12.dp),
                ) {
                    BasicTextField(
                        value = prompt,
                        onValueChange = { prompt = it },
                        textStyle = Type.Body.copy(color = Palette.Text, fontSize = 15.sp),
                        cursorBrush = SolidColor(Palette.Accent),
                        decorationBox = { inner ->
                            Box(Modifier.fillMaxWidth().height(76.dp)) {
                                if (prompt.isEmpty()) {
                                    Text(
                                        "Describe the image to create...",
                                        style = Type.Body.copy(color = Palette.TextSecondary),
                                    )
                                }
                                inner()
                            }
                        },
                        modifier = Modifier.fillMaxWidth().testTag("ai_image_prompt_input"),
                    )
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            if (overLimit) "Prompt exceeds 600 characters" else "Saved directly into this project",
                            style = Type.Tiny.copy(color = if (overLimit) Palette.Danger else Palette.TextSecondary),
                        )
                        Text(
                            "${prompt.length}/600",
                            style = Type.Small.copy(color = if (overLimit) Palette.Danger else Palette.TextSecondary, fontWeight = FontWeight.Medium),
                        )
                    }
                }

                Spacer(Modifier.height(12.dp))
                Text("Aspect ratio", style = Type.Small.copy(color = Palette.TextSecondary))
                Spacer(Modifier.height(8.dp))
                Row(
                    Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    RelayClient.SUPPORTED_RATIOS.forEach { ratio ->
                        val picked = ratio == aspectRatio
                        Box(
                            Modifier
                                .height(34.dp)
                                .clip(RoundedCornerShape(17.dp))
                                .background(if (picked) Palette.Accent else Color(0xFF333333))
                                .clickable(enabled = !running) { aspectRatio = ratio }
                                .padding(horizontal = 14.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                ratio,
                                style = Type.Small.copy(
                                    color = if (picked) Palette.OnAccent else Palette.Text,
                                    fontWeight = if (picked) FontWeight.SemiBold else FontWeight.Medium,
                                ),
                            )
                        }
                    }
                }

                Spacer(Modifier.height(12.dp))
                if (running) {
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .height(48.dp)
                            .clip(RoundedCornerShape(10.dp))
                            .background(Color(0xFF333333))
                            .padding(horizontal = 14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        CircularProgressIndicator(color = Palette.Accent, modifier = Modifier.size(20.dp), strokeWidth = 2.5.dp)
                        Spacer(Modifier.width(12.dp))
                        Text("Generating image...", style = Type.BodyStrong, modifier = Modifier.weight(1f))
                        Text(
                            "Cancel",
                            style = Type.BodyStrong.copy(color = Palette.Danger),
                            modifier = Modifier
                                .clickable {
                                    activeHandle?.cancel()
                                    activeJob?.cancel()
                                }
                                .padding(8.dp),
                        )
                    }
                } else {
                    val cooldownSec = ((cooldownMs + 999L) / 1000L).toInt()
                    val canGenerate = prompt.isNotBlank() && !overLimit && cooldownMs <= 0L && !RelayClient.isInFlight()
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .height(48.dp)
                            .clip(RoundedCornerShape(10.dp))
                            .background(if (canGenerate) Palette.AccentGradient else SolidColor(Color(0xFF383838)))
                            .testTag("ai_image_generate_button")
                            .clickable(enabled = canGenerate) { triggerGenerate() },
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            if (cooldownSec > 0) "Wait ${cooldownSec}s..." else "Generate",
                            style = Type.BodyStrong.copy(
                                fontSize = 15.5.sp,
                                color = if (canGenerate) Palette.OnAccent else Palette.TextSecondary,
                            ),
                        )
                    }
                }

                errorText?.let { err ->
                    Spacer(Modifier.height(10.dp))
                    Text(
                        err,
                        style = Type.Small.copy(color = Palette.Danger),
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(8.dp))
                            .background(Color(0x26FF4D4F))
                            .padding(10.dp),
                    )
                }

                currentResult?.let { rec ->
                    Spacer(Modifier.height(14.dp))
                    ResultPreviewCard(
                        record = rec,
                        cooldownMs = cooldownMs,
                        running = running,
                        onAddOverlay = { addAsOverlay(rec) },
                        onAddMain = { addToMain(rec) },
                        onRegenerate = {
                            prompt = rec.prompt
                            aspectRatio = rec.aspectRatio
                            triggerGenerate(rec.prompt, rec.aspectRatio)
                        },
                        onSaveGallery = { saveToGallery(rec) },
                    )
                }

                Spacer(Modifier.height(16.dp))
                Text(
                    "This project (${history.size})",
                    style = Type.BodyStrong.copy(fontSize = 14.sp, color = Palette.Text),
                )
                Spacer(Modifier.height(8.dp))
                if (history.isEmpty()) {
                    Text(
                        "Generated images saved in this project will appear here. Long-press any item to remove.",
                        style = Type.Small.copy(color = Palette.TextSecondary),
                        modifier = Modifier.padding(vertical = 8.dp),
                    )
                } else {
                    val rows = history.chunked(3)
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        rows.forEach { rowItems ->
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                rowItems.forEach { item ->
                                    HistoryImageTile(
                                        record = item,
                                        selected = currentResult?.id == item.id,
                                        onClick = { currentResult = item },
                                        onLongClick = { deleteCandidate = item },
                                        modifier = Modifier.weight(1f),
                                    )
                                }
                                repeat(3 - rowItems.size) { Spacer(Modifier.weight(1f)) }
                            }
                        }
                    }
                }
                Spacer(Modifier.height(12.dp))
            }
            }
        }

        deleteCandidate?.let { target ->
            Box(
                Modifier
                    .fillMaxSize()
                    .background(Color(0x88000000))
                    .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) { deleteCandidate = null },
                contentAlignment = Alignment.Center,
            ) {
                io.github.artcraftandroid.capcraft.ui.glass.GlassSurface(
                    shape = io.github.artcraftandroid.capcraft.ui.glass.GlassDefaults.PopupShape,
                    modifier = Modifier
                        .padding(horizontal = 32.dp)
                        .fillMaxWidth(),
                    darkTheme = true,
                    tintOnly = true,
                ) {
                    Column(Modifier.padding(18.dp)) {
                    Text("Remove from project history?", style = Type.BodyStrong)
                    Spacer(Modifier.height(6.dp))
                    Text(target.prompt, style = Type.Small, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Spacer(Modifier.height(16.dp))
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Box(
                            Modifier.weight(1f).height(42.dp).clip(RoundedCornerShape(8.dp)).background(Palette.Card)
                                .clickable { deleteCandidate = null },
                            contentAlignment = Alignment.Center,
                        ) { Text("Cancel", style = Type.Body) }
                        Box(
                            Modifier.weight(1f).height(42.dp).clip(RoundedCornerShape(8.dp)).background(Palette.Danger)
                                .clickable {
                                    val updated = history.filter { it.id != target.id }
                                    writeProjectAiImages(vm, updated)
                                    history = updated
                                    if (currentResult?.id == target.id) currentResult = null
                                    deleteCandidate = null
                                },
                            contentAlignment = Alignment.Center,
                        ) { Text("Delete", style = Type.BodyStrong.copy(color = Color.White)) }
                    }
                    }
                }
            }
        }
    }
}

@Composable
private fun ResultPreviewCard(
    record: AiImageRecord,
    cooldownMs: Long,
    running: Boolean,
    onAddOverlay: () -> Unit,
    onAddMain: () -> Unit,
    onRegenerate: () -> Unit,
    onSaveGallery: () -> Unit,
) {
    val bmp by produceState<android.graphics.Bitmap?>(null, record.mediaPath) {
        value = withContext(Threads.thumbnails) {
            runCatching { BitmapFactory.decodeFile(record.mediaPath) }.getOrNull()
        }
    }
    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(Color(0xFF262626))
            .padding(12.dp),
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Box(
                Modifier
                    .size(92.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .background(Color(0xFF1A1A1A)),
                contentAlignment = Alignment.Center,
            ) {
                bmp?.let {
                    Image(it.asImageBitmap(), contentDescription = record.prompt, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
                }
            }
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(record.prompt, style = Type.Body.copy(fontSize = 13.5f.sp), maxLines = 3, overflow = TextOverflow.Ellipsis)
                Spacer(Modifier.height(4.dp))
                Text("Aspect ${record.aspectRatio}", style = Type.Tiny.copy(color = Palette.Accent))
            }
        }
        Spacer(Modifier.height(10.dp))
        Box(
            Modifier
                .fillMaxWidth()
                .height(42.dp)
                .clip(RoundedCornerShape(8.dp))
                .background(Palette.AccentGradient)
                .clickable(onClick = onAddOverlay),
            contentAlignment = Alignment.Center,
        ) {
            Text("Add as overlay", style = Type.BodyStrong.copy(color = Palette.OnAccent))
        }
        Spacer(Modifier.height(8.dp))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            ActionPill("Add to main", Modifier.weight(1f), onClick = onAddMain)
            ActionPill(
                if (cooldownMs > 0L) "Wait ${(cooldownMs + 999L) / 1000L}s" else "Regenerate",
                Modifier.weight(1f),
                enabled = !running && cooldownMs <= 0L,
                onClick = onRegenerate,
            )
            ActionPill("Save", Modifier.weight(0.8f), onClick = onSaveGallery)
        }
    }
}

@Composable
private fun ActionPill(label: String, modifier: Modifier = Modifier, enabled: Boolean = true, onClick: () -> Unit) {
    Box(
        modifier
            .height(36.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(Color(0xFF353535))
            .clickable(enabled = enabled, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            label,
            style = Type.Small.copy(color = if (enabled) Palette.Text else Palette.TextSecondary, fontWeight = FontWeight.Medium),
            maxLines = 1,
            textAlign = TextAlign.Center,
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun HistoryImageTile(
    record: AiImageRecord,
    selected: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val bmp by produceState<android.graphics.Bitmap?>(null, record.mediaPath) {
        value = withContext(Threads.thumbnails) {
            val opts = BitmapFactory.Options().apply { inSampleSize = 2 }
            runCatching { BitmapFactory.decodeFile(record.mediaPath, opts) }.getOrNull()
        }
    }
    Column(
        modifier
            .clip(RoundedCornerShape(8.dp))
            .background(Color(0xFF2B2B2B))
            .then(if (selected) Modifier.border(2.dp, Palette.Accent, RoundedCornerShape(8.dp)) else Modifier)
            .combinedClickable(onClick = onClick, onLongClick = onLongClick)
            .padding(4.dp),
    ) {
        Box(
            Modifier.fillMaxWidth().aspectRatio(1f).clip(RoundedCornerShape(6.dp)).background(Color(0xFF1F1F1F)),
            contentAlignment = Alignment.Center,
        ) {
            bmp?.let {
                Image(it.asImageBitmap(), contentDescription = record.prompt, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
            }
            Box(
                Modifier
                    .align(Alignment.BottomEnd)
                    .padding(4.dp)
                    .clip(RoundedCornerShape(4.dp))
                    .background(Color(0x99000000))
                    .padding(horizontal = 4.dp, vertical = 1.dp),
            ) {
                Text(record.aspectRatio, style = Type.Tiny.copy(fontSize = 9.sp, color = Color.White))
            }
        }
        Spacer(Modifier.height(4.dp))
        Text(record.prompt, style = Type.Tiny.copy(color = Palette.TextSecondary), maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}
