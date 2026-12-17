package io.github.artcraftandroid.capcraft.engine

import android.Manifest
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.provider.MediaStore
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

enum class ExportMediaKind {
    VIDEO,
    GIF,
    JPEG,
    PNG,
}

data class MediaTargetSpec(
    val relativePath: String,
    val dcimSubPath: String,
    val mimeType: String,
    val extension: String,
    val isVideo: Boolean,
)

class InsufficientStorageException(message: String) : IllegalStateException(message)

/**
 * Publishes exported videos and images/GIFs into the public gallery folders:
 * - Videos: `DCIM/Camera/Flarecut/videos`
 * - Pictures & GIFs: `DCIM/Camera/Flarecut/pictures`
 *
 * File names follow `Flarecut_yyyymmdd_[n]_hhmm.<ext>` (or `<sanitized_project_name>_hhmm.<ext>`),
 * appending `_1`, `_2`, ... only on collision within the same minute.
 */
object PublicMediaSaver {
    private const val TAG = "PublicMediaSaver"
    const val RELATIVE_VIDEOS = "DCIM/Camera/Flarecut/videos"
    const val RELATIVE_PICTURES = "DCIM/Camera/Flarecut/pictures"
    private const val SUBDIR_VIDEOS = "Camera/Flarecut/videos"
    private const val SUBDIR_PICTURES = "Camera/Flarecut/pictures"
    private const val COPY_BUFFER_BYTES = 64 * 1024
    const val DEFAULT_FREE_SPACE_MARGIN_BYTES = 16L * 1024L * 1024L

    sealed interface SaveResult {
        data class Success(
            val uri: Uri,
            val displayName: String,
            val relativePath: String,
            val bytesWritten: Long,
            val mimeType: String,
            val isVideo: Boolean,
        ) : SaveResult {
            val savedPathLabel: String
                get() = "$relativePath/$displayName"
        }

        data class Failure(
            val reason: String,
            val pendingFile: File?,
            val pendingShareUri: Uri?,
            val displayName: String,
            val kind: ExportMediaKind,
            val mimeType: String,
            val isVideo: Boolean,
            val needsStoragePermission: Boolean = false,
        ) : SaveResult
    }

    fun targetSpecFor(kind: ExportMediaKind): MediaTargetSpec = when (kind) {
        ExportMediaKind.VIDEO -> MediaTargetSpec(
            relativePath = RELATIVE_VIDEOS,
            dcimSubPath = SUBDIR_VIDEOS,
            mimeType = "video/mp4",
            extension = "mp4",
            isVideo = true,
        )
        ExportMediaKind.GIF -> MediaTargetSpec(
            relativePath = RELATIVE_PICTURES,
            dcimSubPath = SUBDIR_PICTURES,
            mimeType = "image/gif",
            extension = "gif",
            isVideo = false,
        )
        ExportMediaKind.JPEG -> MediaTargetSpec(
            relativePath = RELATIVE_PICTURES,
            dcimSubPath = SUBDIR_PICTURES,
            mimeType = "image/jpeg",
            extension = "jpg",
            isVideo = false,
        )
        ExportMediaKind.PNG -> MediaTargetSpec(
            relativePath = RELATIVE_PICTURES,
            dcimSubPath = SUBDIR_PICTURES,
            mimeType = "image/png",
            extension = "png",
            isVideo = false,
        )
    }

    fun isLegacyExternalStorageApi(sdkInt: Int = Build.VERSION.SDK_INT): Boolean = sdkInt < Build.VERSION_CODES.Q

    fun needsLegacyWritePermission(context: Context): Boolean {
        if (!isLegacyExternalStorageApi()) return false
        return ContextCompat.checkSelfPermission(context, Manifest.permission.WRITE_EXTERNAL_STORAGE) !=
            PackageManager.PERMISSION_GRANTED
    }

    fun sanitizeBaseName(projectName: String?): String {
        val trimmed = projectName?.trim().orEmpty()
        if (
            trimmed.isEmpty() ||
            trimmed.equals("Untitled", ignoreCase = true) ||
            trimmed.equals("CapCraft", ignoreCase = true) ||
            trimmed.equals("Flarecut", ignoreCase = true)
        ) {
            return "Flarecut"
        }
        val bracketMatch = Regex("^Flarecut_(\\d{8})_?\\[(\\d+)]$").find(trimmed)
        if (bracketMatch != null) {
            return "Flarecut_${bracketMatch.groupValues[1]}_${bracketMatch.groupValues[2]}"
        }
        val cleaned = trimmed
            .replace(Regex("[^A-Za-z0-9_-]+"), "_")
            .replace(Regex("_+"), "_")
            .trim('_', '-')
        return if (cleaned.isEmpty()) "Flarecut" else cleaned.take(40)
    }

    fun resolveProjectStem(projectName: String?, ymd: String): String {
        val sanitized = sanitizeBaseName(projectName)
        return if (sanitized == "Flarecut") "Flarecut_${ymd}_1" else sanitized
    }

    fun buildUniqueDisplayName(
        projectName: String?,
        extension: String,
        nowMs: Long = System.currentTimeMillis(),
        existingNames: Set<String> = emptySet(),
    ): String {
        val ext = extension.trim().trimStart('.').lowercase(Locale.US).ifEmpty { "mp4" }
        val date = Date(nowMs)
        val ymd = SimpleDateFormat("yyyyMMdd", Locale.US).format(date)
        val hhmm = SimpleDateFormat("HHmm", Locale.US).format(date)
        val stem = resolveProjectStem(projectName, ymd)
        val base = "${stem}_$hhmm"
        val first = "$base.$ext"
        if (first !in existingNames) return first
        var suffix = 1
        while (true) {
            val candidate = "${base}_$suffix.$ext"
            if (candidate !in existingNames) return candidate
            suffix++
        }
    }

    fun ensureUniqueDisplayName(
        desiredDisplayName: String,
        existingNames: Set<String>,
    ): String {
        if (desiredDisplayName !in existingNames) return desiredDisplayName
        val dot = desiredDisplayName.lastIndexOf('.')
        val stem = if (dot > 0) desiredDisplayName.substring(0, dot) else desiredDisplayName
        val ext = if (dot > 0) desiredDisplayName.substring(dot + 1) else ""
        var suffix = 1
        while (true) {
            val candidate = if (ext.isNotEmpty()) "${stem}_$suffix.$ext" else "${stem}_$suffix"
            if (candidate !in existingNames) return candidate
            suffix++
        }
    }

    fun normalizeRelativePath(path: String?): String =
        path.orEmpty().trim().replace('\\', '/').trimEnd('/')

    fun checkFreeSpaceBytes(
        availableBytes: Long,
        requiredBytes: Long,
        safetyMarginBytes: Long = DEFAULT_FREE_SPACE_MARGIN_BYTES,
    ) {
        val needed = requiredBytes.coerceAtLeast(0L) + safetyMarginBytes.coerceAtLeast(0L)
        if (availableBytes < needed) {
            val availMb = (availableBytes / (1024.0 * 1024.0)).toInt()
            val neededMb = ((needed + 1024L * 1024L - 1L) / (1024L * 1024L)).toInt()
            throw InsufficientStorageException(
                "Not enough storage space (${availMb}MB free, need at least ${neededMb}MB).",
            )
        }
    }

    fun checkDirectoryFreeSpace(
        directory: File,
        requiredBytes: Long,
        safetyMarginBytes: Long = DEFAULT_FREE_SPACE_MARGIN_BYTES,
    ) {
        val probe = existingAncestor(directory) ?: return
        val available = runCatching { StatFs(probe.absolutePath).availableBytes }.getOrNull() ?: return
        checkFreeSpaceBytes(available, requiredBytes, safetyMarginBytes)
    }

    private fun existingAncestor(file: File): File? {
        var cur: File? = file
        while (cur != null && !cur.exists()) {
            cur = cur.parentFile
        }
        return cur
    }

    fun pendingExportsDir(context: Context): File =
        File(context.cacheDir, "exports/pending").apply { mkdirs() }

    fun shareUriForPendingFile(context: Context, pendingFile: File): Uri? = runCatching {
        FileProvider.getUriForFile(context, "${context.packageName}.files", pendingFile)
    }.getOrNull()

    fun estimateVideoExportBytes(bitrateKbps: Int, durationUs: Long): Long {
        val durationSec = (durationUs.coerceAtLeast(1_000_000L) / 1_000_000.0)
        val rawBytes = ((bitrateKbps.coerceAtLeast(500) * 1000.0) / 8.0 * durationSec).toLong()
        return rawBytes.coerceAtLeast(8L * 1024L * 1024L)
    }

    fun saveBitmapToPublic(
        context: Context,
        bitmap: Bitmap,
        kind: ExportMediaKind = ExportMediaKind.JPEG,
        projectName: String? = null,
        onProgress: (Float) -> Unit = {},
    ): SaveResult {
        val spec = targetSpecFor(kind)
        val tempDir = File(context.cacheDir, "exports").apply { mkdirs() }
        val displayName = buildUniqueDisplayName(projectName, spec.extension)
        val tempFile = File(tempDir, displayName)
        return try {
            checkDirectoryFreeSpace(tempDir, 8L * 1024L * 1024L)
            onProgress(0.15f)
            val format = if (kind == ExportMediaKind.PNG) Bitmap.CompressFormat.PNG else Bitmap.CompressFormat.JPEG
            tempFile.outputStream().use { out ->
                if (!bitmap.compress(format, 95, out)) {
                    error("Failed to encode image.")
                }
            }
            if (!tempFile.isFile || tempFile.length() <= 0L) {
                error("Encoded image was empty.")
            }
            onProgress(0.45f)
            saveFileToPublic(
                context = context,
                sourceFile = tempFile,
                kind = kind,
                projectName = projectName,
                preferredDisplayName = displayName,
                deleteSourceOnSuccess = true,
                onProgress = { copyFrac -> onProgress(0.45f + 0.55f * copyFrac) },
            )
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to encode/save bitmap", t)
            val pending = retainPendingFile(context, tempFile, displayName)
            SaveResult.Failure(
                reason = t.message?.takeIf { it.isNotBlank() } ?: "Could not save picture.",
                pendingFile = pending,
                pendingShareUri = pending?.let { shareUriForPendingFile(context, it) },
                displayName = displayName,
                kind = kind,
                mimeType = spec.mimeType,
                isVideo = false,
                needsStoragePermission = t is SecurityException,
            )
        }
    }

    fun saveFileToPublic(
        context: Context,
        sourceFile: File,
        kind: ExportMediaKind,
        projectName: String? = null,
        preferredDisplayName: String? = null,
        deleteSourceOnSuccess: Boolean = true,
        onProgress: (Float) -> Unit = {},
    ): SaveResult {
        val spec = targetSpecFor(kind)
        val expectedBytes = if (sourceFile.isFile) sourceFile.length() else 0L
        val fallbackName = preferredDisplayName?.takeIf { it.isNotBlank() }
            ?: buildUniqueDisplayName(projectName, spec.extension)

        if (!sourceFile.isFile || expectedBytes <= 0L) {
            return SaveResult.Failure(
                reason = "Exported file is missing or empty.",
                pendingFile = null,
                pendingShareUri = null,
                displayName = fallbackName,
                kind = kind,
                mimeType = spec.mimeType,
                isVideo = spec.isVideo,
            )
        }

        return try {
            val saved = if (!isLegacyExternalStorageApi()) {
                checkDirectoryFreeSpace(context.cacheDir, expectedBytes)
                saveViaMediaStoreApi29Plus(
                    context = context,
                    sourceFile = sourceFile,
                    expectedBytes = expectedBytes,
                    spec = spec,
                    projectName = projectName,
                    preferredDisplayName = preferredDisplayName,
                    onProgress = onProgress,
                )
            } else {
                saveViaLegacyExternalDcim(
                    context = context,
                    sourceFile = sourceFile,
                    expectedBytes = expectedBytes,
                    spec = spec,
                    projectName = projectName,
                    preferredDisplayName = preferredDisplayName,
                    onProgress = onProgress,
                )
            }

            if (deleteSourceOnSuccess) {
                val deleted = runCatching { sourceFile.delete() }.getOrDefault(false)
                Log.i(TAG, "Verified ${saved.savedPathLabel} (${saved.bytesWritten} bytes); temp deleted=$deleted")
            } else {
                Log.i(TAG, "Verified ${saved.savedPathLabel} (${saved.bytesWritten} bytes); source retained")
            }
            saved
        } catch (t: Throwable) {
            Log.e(TAG, "Public save failed for ${sourceFile.name}: ${t.message}", t)
            val pending = retainPendingFile(context, sourceFile, fallbackName)
            val reason = when (t) {
                is InsufficientStorageException -> t.message ?: "Not enough free storage space."
                is SecurityException -> "Storage permission denied."
                else -> t.message?.takeIf { it.isNotBlank() } ?: "Could not save to ${spec.relativePath}."
            }
            SaveResult.Failure(
                reason = reason,
                pendingFile = pending,
                pendingShareUri = pending?.let { shareUriForPendingFile(context, it) },
                displayName = fallbackName,
                kind = kind,
                mimeType = spec.mimeType,
                isVideo = spec.isVideo,
                needsStoragePermission = t is SecurityException,
            )
        }
    }

    private fun saveViaMediaStoreApi29Plus(
        context: Context,
        sourceFile: File,
        expectedBytes: Long,
        spec: MediaTargetSpec,
        projectName: String?,
        preferredDisplayName: String?,
        onProgress: (Float) -> Unit,
    ): SaveResult.Success {
        val resolver = context.contentResolver
        val collection = if (spec.isVideo) {
            MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        } else {
            MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        }

        val existingNames = queryExistingMediaStoreNames(context, collection, spec.relativePath)
        val displayName = if (!preferredDisplayName.isNullOrBlank()) {
            ensureUniqueDisplayName(preferredDisplayName, existingNames)
        } else {
            buildUniqueDisplayName(projectName, spec.extension, existingNames = existingNames)
        }

        val nowMs = System.currentTimeMillis()
        val nowSec = nowMs / 1000L
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
            put(MediaStore.MediaColumns.MIME_TYPE, spec.mimeType)
            put(MediaStore.MediaColumns.DATE_TAKEN, nowMs)
            put(MediaStore.MediaColumns.DATE_ADDED, nowSec)
            put(MediaStore.MediaColumns.RELATIVE_PATH, spec.relativePath)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }

        val uri = resolver.insert(collection, values)
            ?: error("MediaStore refused to create entry in ${spec.relativePath}.")

        try {
            val copied = resolver.openOutputStream(uri, "w")?.use { out ->
                copyWithProgress(sourceFile, out, expectedBytes, onProgress)
            } ?: error("Could not open MediaStore output stream.")

            if (copied != expectedBytes) {
                error("Copied $copied bytes, expected $expectedBytes bytes.")
            }

            val publishValues = ContentValues().apply {
                put(MediaStore.MediaColumns.IS_PENDING, 0)
            }
            val updated = resolver.update(uri, publishValues, null, null)
            if (updated <= 0) {
                error("Failed to clear IS_PENDING flag.")
            }

            val (verifiedSize, verifiedRelPath, verifiedName) = verifyMediaStoreEntry(resolver, uri)
            val normRel = normalizeRelativePath(verifiedRelPath)
            if (verifiedSize != expectedBytes || verifiedSize <= 0L) {
                error("Saved file size mismatch ($verifiedSize vs $expectedBytes bytes).")
            }
            if (normRel.isNotEmpty() && !normRel.equals(spec.relativePath, ignoreCase = true) && !normRel.startsWith(spec.relativePath, ignoreCase = true)) {
                error("Unexpected MediaStore relative path '$verifiedRelPath'.")
            }

            return SaveResult.Success(
                uri = uri,
                displayName = verifiedName.ifEmpty { displayName },
                relativePath = normRel.ifEmpty { spec.relativePath },
                bytesWritten = verifiedSize,
                mimeType = spec.mimeType,
                isVideo = spec.isVideo,
            )
        } catch (t: Throwable) {
            runCatching { resolver.delete(uri, null, null) }
            throw t
        }
    }

    private fun queryExistingMediaStoreNames(
        context: Context,
        collection: Uri,
        relativePath: String,
    ): Set<String> {
        val names = HashSet<String>()
        runCatching {
            val projection = arrayOf(MediaStore.MediaColumns.DISPLAY_NAME)
            val selection = "${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ?"
            val args = arrayOf("$relativePath%")
            context.contentResolver.query(collection, projection, selection, args, null)?.use { cursor ->
                val idx = cursor.getColumnIndex(MediaStore.MediaColumns.DISPLAY_NAME)
                if (idx >= 0) {
                    while (cursor.moveToNext()) {
                        cursor.getString(idx)?.let(names::add)
                    }
                }
            }
        }
        return names
    }

    private fun verifyMediaStoreEntry(
        resolver: android.content.ContentResolver,
        uri: Uri,
    ): Triple<Long, String, String> {
        val projection = arrayOf(
            MediaStore.MediaColumns.SIZE,
            MediaStore.MediaColumns.RELATIVE_PATH,
            MediaStore.MediaColumns.DISPLAY_NAME,
        )
        resolver.query(uri, projection, null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                val sizeIdx = cursor.getColumnIndex(MediaStore.MediaColumns.SIZE)
                val relIdx = cursor.getColumnIndex(MediaStore.MediaColumns.RELATIVE_PATH)
                val nameIdx = cursor.getColumnIndex(MediaStore.MediaColumns.DISPLAY_NAME)
                val size = if (sizeIdx >= 0) cursor.getLong(sizeIdx) else 0L
                val rel = if (relIdx >= 0) cursor.getString(relIdx).orEmpty() else ""
                val name = if (nameIdx >= 0) cursor.getString(nameIdx).orEmpty() else ""
                return Triple(size, rel, name)
            }
        }
        error("MediaStore entry missing after insert.")
    }

    @Suppress("DEPRECATION")
    private fun saveViaLegacyExternalDcim(
        context: Context,
        sourceFile: File,
        expectedBytes: Long,
        spec: MediaTargetSpec,
        projectName: String?,
        preferredDisplayName: String?,
        onProgress: (Float) -> Unit,
    ): SaveResult.Success {
        if (needsLegacyWritePermission(context)) {
            throw SecurityException("Storage permission is required to save exports to ${spec.relativePath}.")
        }
        val dcimRoot = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DCIM)
        val targetDir = File(dcimRoot, spec.dcimSubPath)
        checkDirectoryFreeSpace(targetDir, expectedBytes)
        if (!targetDir.exists() && !targetDir.mkdirs()) {
            error("Could not create ${spec.relativePath}.")
        }
        val existing = targetDir.list().orEmpty().toSet()
        val displayName = if (!preferredDisplayName.isNullOrBlank()) {
            ensureUniqueDisplayName(preferredDisplayName, existing)
        } else {
            buildUniqueDisplayName(projectName, spec.extension, existingNames = existing)
        }
        val dst = File(targetDir, displayName)
        try {
            val copied = dst.outputStream().use { out ->
                copyWithProgress(sourceFile, out, expectedBytes, onProgress)
            }
            if (copied != expectedBytes || !dst.isFile || dst.length() != expectedBytes) {
                error("Saved file verification failed (${dst.length()} vs $expectedBytes bytes).")
            }
        } catch (t: Throwable) {
            runCatching { dst.delete() }
            throw t
        }

        val scannedUri = scanFileAndGetUri(context, dst, spec.mimeType)
            ?: FileProvider.getUriForFile(context, "${context.packageName}.files", dst)
        return SaveResult.Success(
            uri = scannedUri,
            displayName = displayName,
            relativePath = spec.relativePath,
            bytesWritten = dst.length(),
            mimeType = spec.mimeType,
            isVideo = spec.isVideo,
        )
    }

    private fun scanFileAndGetUri(context: Context, file: File, mimeType: String): Uri? {
        val result = AtomicReference<Uri?>(null)
        val latch = CountDownLatch(1)
        runCatching {
            MediaScannerConnection.scanFile(
                context.applicationContext,
                arrayOf(file.absolutePath),
                arrayOf(mimeType),
            ) { _, uri ->
                result.set(uri)
                latch.countDown()
            }
        }.onFailure { latch.countDown() }
        runCatching { latch.await(2500L, TimeUnit.MILLISECONDS) }
        return result.get()
    }

    private fun copyWithProgress(
        sourceFile: File,
        out: java.io.OutputStream,
        totalBytes: Long,
        onProgress: (Float) -> Unit,
    ): Long {
        val buffer = ByteArray(COPY_BUFFER_BYTES)
        var total = 0L
        var lastReported = -1f
        sourceFile.inputStream().use { input ->
            while (true) {
                val read = input.read(buffer)
                if (read <= 0) break
                out.write(buffer, 0, read)
                total += read
                if (totalBytes > 0L) {
                    val frac = (total.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f)
                    if (frac - lastReported >= 0.02f || frac >= 1f) {
                        lastReported = frac
                        onProgress(frac)
                    }
                }
            }
        }
        out.flush()
        return total
    }

    private fun retainPendingFile(context: Context, sourceFile: File, displayName: String): File? {
        if (!sourceFile.isFile || sourceFile.length() <= 0L) return null
        val pendingDir = pendingExportsDir(context)
        if (sourceFile.parentFile?.canonicalFile == pendingDir.canonicalFile) {
            return sourceFile
        }
        val dst = File(pendingDir, ensureUniqueDisplayName(displayName, pendingDir.list().orEmpty().toSet()))
        return runCatching {
            sourceFile.copyTo(dst, overwrite = true)
            if (dst.isFile && dst.length() == sourceFile.length()) {
                sourceFile.delete()
                dst
            } else {
                dst.delete()
                sourceFile
            }
        }.getOrElse {
            sourceFile
        }
    }
}
