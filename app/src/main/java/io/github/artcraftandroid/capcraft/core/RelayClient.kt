package io.github.artcraftandroid.capcraft.core

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import android.util.Base64
import io.github.artcraftandroid.capcraft.engine.Media
import io.github.artcraftandroid.capcraft.ui.themeEntropy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

enum class AiFeature(val label: String) {
    IMAGES("AI Images"),
    TRANSCRIBE("Transcribe"),
    SPEECH("Text to Speech"),
}

data class RelayVoice(
    val id: String,
    val description: String,
) {
    val displayName: String
        get() = id.replaceFirstChar { it.uppercase() }
}

object RelayVoices {
    val ALL: List<RelayVoice> = listOf(
        RelayVoice("eve", "energetic, British · default"),
        RelayVoice("altair", "elegant, premium"),
        RelayVoice("ara", "warm, friendly"),
        RelayVoice("atlas", "commanding, reassuring"),
        RelayVoice("aurora", "serene, steady"),
        RelayVoice("carina", "soft, soothing"),
        RelayVoice("castor", "easygoing"),
        RelayVoice("celeste", "compassionate"),
        RelayVoice("cosmo", "bright, curious"),
        RelayVoice("helios", "upbeat"),
        RelayVoice("helix", "bold, dynamic"),
        RelayVoice("iris", "friendly, charming"),
        RelayVoice("kepler", "inventive"),
        RelayVoice("leo", "authoritative, British"),
        RelayVoice("liora", "calm, grounded"),
        RelayVoice("lumen", "warm, articulate"),
        RelayVoice("luna", "gentle, patient"),
        RelayVoice("lux", "calm, wise"),
        RelayVoice("naksh", "warm, Indian accent"),
        RelayVoice("orion", "rich, cinematic"),
        RelayVoice("perseus", "strong, trustworthy"),
        RelayVoice("rex", "confident, clear"),
        RelayVoice("rigel", "precise, Australian accent"),
        RelayVoice("sal", "smooth, balanced"),
        RelayVoice("sirius", "playful, quick-witted"),
        RelayVoice("ursa", "friendly, steadfast"),
        RelayVoice("zagan", "powerful, dramatic"),
        RelayVoice("zenith", "sharp, driven"),
    )

    val DEFAULT: RelayVoice = ALL.first()

    fun find(id: String): RelayVoice = ALL.firstOrNull { it.id == id } ?: DEFAULT
}

data class RelayImageResult(
    val file: File,
    val prompt: String,
    val aspectRatio: String,
)

data class RelayWord(
    val text: String,
    val startSec: Double,
    val endSec: Double,
)

data class RelayTranscribeResult(
    val text: String,
    val language: String,
    val durationSec: Double,
    val words: List<RelayWord>,
    val vtt: String,
    val srt: String,
)

data class RelaySpeechResult(
    val file: File,
    val voiceId: String,
    val language: String,
    val contentType: String,
)

class RelayException(message: String, cause: Throwable? = null) : Exception(message, cause)

class RelayCallHandle {
    private val cancelled = AtomicBoolean(false)
    private val activeConn = AtomicReference<HttpURLConnection?>(null)

    fun attach(conn: HttpURLConnection) {
        activeConn.set(conn)
        if (cancelled.get()) {
            runCatching { conn.disconnect() }
        }
    }

    fun clear(conn: HttpURLConnection) {
        activeConn.compareAndSet(conn, null)
    }

    fun cancel() {
        cancelled.set(true)
        runCatching { activeConn.getAndSet(null)?.disconnect() }
    }

    fun isCancelled(): Boolean = cancelled.get()
}

/**
 * Single client for all Relay AI requests.
 * Decrypted endpoint URL lives ONLY in short-lived local byte/string variables inside [openEndpoint],
 * never stored in fields, BuildConfig, resources, or logs.
 *
 * Security note: client-side obfuscation + AES-GCM + shard splitting raises the static-analysis bar,
 * but because an app on an untrusted device must decrypt the endpoint to connect, obfuscation is
 * only a deterrent and never provides cryptographic secrecy.
 */
internal object RelayClient {
    const val MAX_UPLOAD_BYTES: Long = 4L * 1024L * 1024L
    const val COOLDOWN_MS: Long = 3_000L

    private val inFlight = AtomicBoolean(false)
    private val lastCompletedAt = ConcurrentHashMap<AiFeature, Long>()

    val SUPPORTED_RATIOS: List<String> = listOf("1:1", "16:9", "9:16", "4:3", "3:4", "3:2", "2:3", "2:1")

    fun isInFlight(): Boolean = inFlight.get()

    fun cooldownRemainingMs(feature: AiFeature): Long {
        val last = lastCompletedAt[feature] ?: return 0L
        val elapsed = SystemClock.elapsedRealtime() - last
        return (COOLDOWN_MS - elapsed).coerceAtLeast(0L)
    }

    fun closestAspectRatio(canvasW: Int, canvasH: Int): String {
        if (canvasW <= 0 || canvasH <= 0) return "1:1"
        val target = canvasW.toDouble() / canvasH.toDouble()
        return SUPPORTED_RATIOS.minByOrNull { r ->
            val parts = r.split(':')
            val rw = parts[0].toDouble()
            val rh = parts[1].toDouble()
            kotlin.math.abs((rw / rh) - target)
        } ?: "1:1"
    }

    suspend fun generateImage(
        context: Context,
        prompt: String,
        aspectRatio: String,
        destDir: File,
        handle: RelayCallHandle = RelayCallHandle(),
    ): RelayImageResult = withContext(Dispatchers.IO) {
        val cleanPrompt = prompt.trim()
        if (cleanPrompt.isEmpty()) throw RelayException("Enter a prompt first.")
        if (cleanPrompt.length > 600) throw RelayException("Prompt must be 600 characters or fewer.")
        val ratio = if (aspectRatio in SUPPORTED_RATIOS) aspectRatio else "1:1"

        val body = JSONObject()
            .put("prompt", cleanPrompt)
            .put("aspect_ratio", ratio)
            .toString()
            .toByteArray(Charsets.UTF_8)

        val respJson = executeJsonPost(context, AiFeature.IMAGES, "/api/images", body, handle)
        val url = respJson.optString("url").trim()
        if (url.isEmpty() || !url.startsWith("https://", ignoreCase = true)) {
            throw RelayException("Image generator did not return a valid download link.")
        }

        val outFile = Media.uniqueFile(destDir.apply { mkdirs() }, "ai_img_${System.currentTimeMillis()}.png")
        downloadBinaryToFile(url, outFile, handle)
        RelayImageResult(
            file = outFile,
            prompt = respJson.optString("prompt", cleanPrompt),
            aspectRatio = respJson.optString("aspect_ratio", ratio),
        )
    }

    suspend fun transcribeFile(
        context: Context,
        audioFile: File,
        mimeType: String,
        language: String?,
        handle: RelayCallHandle = RelayCallHandle(),
    ): RelayTranscribeResult = withContext(Dispatchers.IO) {
        if (!audioFile.isFile || audioFile.length() <= 0L) {
            throw RelayException("Prepared audio file is missing.")
        }
        if (audioFile.length() > MAX_UPLOAD_BYTES) {
            throw RelayException("Audio chunk exceeds 4 MB upload limit.")
        }

        val respJson = executeMultipartPost(
            context = context,
            feature = AiFeature.TRANSCRIBE,
            path = "/api/transcribe",
            audioFile = audioFile,
            mimeType = mimeType,
            language = language?.trim()?.takeIf { it.isNotEmpty() },
            handle = handle,
        )
        parseTranscribeResponse(respJson)
    }

    suspend fun transcribeUrl(
        context: Context,
        publicUrl: String,
        language: String?,
        handle: RelayCallHandle = RelayCallHandle(),
    ): RelayTranscribeResult = withContext(Dispatchers.IO) {
        val cleanUrl = publicUrl.trim()
        if (!cleanUrl.startsWith("https://", ignoreCase = true) && !cleanUrl.startsWith("http://", ignoreCase = true)) {
            throw RelayException("Enter a valid http/https audio URL.")
        }
        val payload = JSONObject().put("url", cleanUrl)
        language?.trim()?.takeIf { it.isNotEmpty() }?.let { payload.put("language", it) }
        val respJson = executeJsonPost(
            context = context,
            feature = AiFeature.TRANSCRIBE,
            path = "/api/transcribe",
            bodyBytes = payload.toString().toByteArray(Charsets.UTF_8),
            handle = handle,
        )
        parseTranscribeResponse(respJson)
    }

    suspend fun synthesizeSpeech(
        context: Context,
        text: String,
        voiceId: String,
        language: String,
        speed: Double,
        destDir: File,
        handle: RelayCallHandle = RelayCallHandle(),
    ): RelaySpeechResult = withContext(Dispatchers.IO) {
        val cleanText = text.trim()
        if (cleanText.isEmpty()) throw RelayException("Enter text to speak.")
        if (cleanText.length > 600) throw RelayException("Text must be 600 characters or fewer.")
        val safeVoice = RelayVoices.find(voiceId).id
        val safeSpeed = speed.coerceIn(0.7, 1.5)
        val safeLang = language.trim().ifEmpty { "en" }

        val payload = JSONObject()
            .put("text", cleanText)
            .put("voice_id", safeVoice)
            .put("language", safeLang)
            .put("speed", safeSpeed)
            .toString()
            .toByteArray(Charsets.UTF_8)

        val respJson = executeJsonPost(context, AiFeature.SPEECH, "/api/speech", payload, handle)
        val b64 = respJson.optString("audio_base64").trim()
        if (b64.isEmpty()) throw RelayException("Speech response contained no audio data.")

        val decoded = runCatching { Base64.decode(b64, Base64.DEFAULT) }
            .getOrElse { throw RelayException("Could not decode speech audio.", it) }
        if (decoded.isEmpty()) throw RelayException("Speech audio was empty.")

        val contentType = respJson.optString("content_type", "audio/mpeg")
        val ext = if (contentType.contains("wav", ignoreCase = true)) "wav" else "mp3"
        val outFile = Media.uniqueFile(destDir.apply { mkdirs() }, "voice_${safeVoice}_${System.currentTimeMillis()}.$ext")
        val tmp = File(outFile.parentFile, "${outFile.name}.tmp")
        FileOutputStream(tmp).use { it.write(decoded) }
        if (!tmp.renameTo(outFile)) {
            outFile.writeBytes(decoded)
            tmp.delete()
        }
        RelaySpeechResult(
            file = outFile,
            voiceId = respJson.optString("voice_id", safeVoice),
            language = respJson.optString("language", safeLang),
            contentType = contentType,
        )
    }

    private fun parseTranscribeResponse(json: JSONObject): RelayTranscribeResult {
        val text = json.optString("text")
        val lang = json.optString("language")
        val dur = json.optDouble("duration", 0.0)
        val arr = json.optJSONArray("words") ?: JSONArray()
        val words = ArrayList<RelayWord>(arr.length())
        for (i in 0 until arr.length()) {
            val w = arr.optJSONObject(i) ?: continue
            val wt = w.optString("text")
            if (wt.isEmpty()) continue
            val s = w.optDouble("start", 0.0).coerceAtLeast(0.0)
            val e = w.optDouble("end", s + 0.1).coerceAtLeast(s + 0.02)
            words.add(RelayWord(wt, s, e))
        }
        return RelayTranscribeResult(
            text = text,
            language = lang,
            durationSec = dur,
            words = words,
            vtt = json.optString("vtt"),
            srt = json.optString("srt"),
        )
    }

    private fun preflight(context: Context, feature: AiFeature, handle: RelayCallHandle) {
        if (handle.isCancelled()) throw CancellationException("Cancelled")
        val rem = cooldownRemainingMs(feature)
        if (rem > 0L) {
            val sec = ((rem + 999L) / 1000L).toInt().coerceAtLeast(1)
            throw RelayException("Please wait ${sec}s before sending another ${feature.label} request.")
        }
        if (!inFlight.compareAndSet(false, true)) {
            throw RelayException("Another AI request is already running. Wait for it to finish or cancel it.")
        }
        val (allowed, reason) = AppSettings.tryConsumeAiQuota(context.applicationContext)
        if (!allowed) {
            inFlight.set(false)
            throw RelayException(reason ?: "Daily AI limit reached.")
        }
    }

    private fun executeJsonPost(
        context: Context,
        feature: AiFeature,
        path: String,
        bodyBytes: ByteArray,
        handle: RelayCallHandle,
    ): JSONObject {
        preflight(context, feature, handle)
        var conn: HttpURLConnection? = null
        try {
            conn = openEndpoint(context, path).apply {
                requestMethod = "POST"
                doOutput = true
                connectTimeout = 20_000
                readTimeout = 90_000
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
                setRequestProperty("Accept", "application/json")
            }
            handle.attach(conn)
            conn.outputStream.use { it.write(bodyBytes) }
            if (handle.isCancelled()) throw CancellationException("Cancelled")
            return readRelayJsonResponse(conn)
        } catch (e: CancellationException) {
            throw e
        } catch (e: RelayException) {
            throw e
        } catch (t: Throwable) {
            if (handle.isCancelled()) throw CancellationException("Cancelled")
            throw RelayException(sanitizeNetworkError(t), t)
        } finally {
            conn?.let {
                handle.clear(it)
                runCatching { it.disconnect() }
            }
            lastCompletedAt[feature] = SystemClock.elapsedRealtime()
            inFlight.set(false)
        }
    }

    private fun executeMultipartPost(
        context: Context,
        feature: AiFeature,
        path: String,
        audioFile: File,
        mimeType: String,
        language: String?,
        handle: RelayCallHandle,
    ): JSONObject {
        preflight(context, feature, handle)
        var conn: HttpURLConnection? = null
        try {
            val boundary = "----CapCraftBoundary${UUID.randomUUID().toString().replace("-", "")}"
            val crlf = "\r\n"
            val prefixBytes = buildString {
                if (!language.isNullOrEmpty()) {
                    append("--").append(boundary).append(crlf)
                    append("Content-Disposition: form-data; name=\"language\"").append(crlf)
                    append(crlf)
                    append(language).append(crlf)
                }
                append("--").append(boundary).append(crlf)
                append("Content-Disposition: form-data; name=\"file\"; filename=\"").append(audioFile.name).append("\"").append(crlf)
                append("Content-Type: ").append(mimeType).append(crlf)
                append(crlf)
            }.toByteArray(Charsets.UTF_8)
            val suffixBytes = "\r\n--$boundary--\r\n".toByteArray(Charsets.UTF_8)
            val totalLen = prefixBytes.size + audioFile.length() + suffixBytes.size

            conn = openEndpoint(context, path).apply {
                requestMethod = "POST"
                doOutput = true
                connectTimeout = 20_000
                readTimeout = 120_000
                setFixedLengthStreamingMode(totalLen)
                setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
                setRequestProperty("Accept", "application/json")
            }
            handle.attach(conn)
            conn.outputStream.use { out ->
                out.write(prefixBytes)
                FileInputStream(audioFile).use { input ->
                    val buf = ByteArray(16 * 1024)
                    while (true) {
                        if (handle.isCancelled()) throw CancellationException("Cancelled")
                        val n = input.read(buf)
                        if (n <= 0) break
                        out.write(buf, 0, n)
                    }
                }
                out.write(suffixBytes)
                out.flush()
            }
            if (handle.isCancelled()) throw CancellationException("Cancelled")
            return readRelayJsonResponse(conn)
        } catch (e: CancellationException) {
            throw e
        } catch (e: RelayException) {
            throw e
        } catch (t: Throwable) {
            if (handle.isCancelled()) throw CancellationException("Cancelled")
            throw RelayException(sanitizeNetworkError(t), t)
        } finally {
            conn?.let {
                handle.clear(it)
                runCatching { it.disconnect() }
            }
            lastCompletedAt[feature] = SystemClock.elapsedRealtime()
            inFlight.set(false)
        }
    }

    private fun readRelayJsonResponse(conn: HttpURLConnection): JSONObject {
        val code = conn.responseCode
        val stream = if (code in 200..299) conn.inputStream else (conn.errorStream ?: conn.inputStream)
        val raw = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
        val parsed = runCatching { JSONObject(raw) }.getOrNull()
        if (parsed != null) {
            if (!parsed.optBoolean("ok", code in 200..299)) {
                val err = parsed.optString("error").trim().ifEmpty { "Request failed (HTTP $code)" }
                throw RelayException(err)
            }
            if (code !in 200..299) {
                val err = parsed.optString("error").trim().ifEmpty { "Request failed (HTTP $code)" }
                throw RelayException(err)
            }
            return parsed
        }
        if (code !in 200..299) {
            throw RelayException("Request failed (HTTP $code)")
        }
        throw RelayException("Unexpected response from AI service.")
    }

    private fun downloadBinaryToFile(fileUrl: String, destFile: File, handle: RelayCallHandle) {
        var conn: HttpURLConnection? = null
        try {
            val u = URL(fileUrl)
            if (!u.protocol.equals("https", ignoreCase = true)) {
                throw RelayException("Refused non-HTTPS image download.")
            }
            conn = (u.openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 20_000
                readTimeout = 90_000
                instanceFollowRedirects = true
            }
            handle.attach(conn)
            val code = conn.responseCode
            if (code !in 200..299) {
                throw RelayException("Could not download generated image (HTTP $code).")
            }
            val tmp = File(destFile.parentFile, "${destFile.name}.tmp")
            conn.inputStream.use { input ->
                FileOutputStream(tmp).use { output ->
                    val buf = ByteArray(16 * 1024)
                    while (true) {
                        if (handle.isCancelled()) throw CancellationException("Cancelled")
                        val n = input.read(buf)
                        if (n <= 0) break
                        output.write(buf, 0, n)
                    }
                }
            }
            if (!tmp.renameTo(destFile)) {
                tmp.copyTo(destFile, overwrite = true)
                tmp.delete()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: RelayException) {
            throw e
        } catch (t: Throwable) {
            if (handle.isCancelled()) throw CancellationException("Cancelled")
            throw RelayException("Image download failed: ${sanitizeNetworkError(t)}", t)
        } finally {
            conn?.let {
                handle.clear(it)
                runCatching { it.disconnect() }
            }
        }
    }

    private fun sanitizeNetworkError(t: Throwable): String {
        val msg = t.message.orEmpty()
        return when {
            msg.contains("timeout", ignoreCase = true) -> "Connection timed out. Check your internet and try again."
            msg.contains("UnknownHost", ignoreCase = true) || msg.contains("Unable to resolve host", ignoreCase = true) ->
                "Unable to reach AI server. Check your internet connection."
            msg.contains("SSL", ignoreCase = true) || msg.contains("CertPath", ignoreCase = true) ->
                "Secure connection failed."
            msg.isNotBlank() && !msg.contains("http", ignoreCase = true) -> msg.take(180)
            else -> "Network request failed. Check your connection and try again."
        }
    }

    private fun openEndpoint(context: Context, path: String): HttpURLConnection {
        val pkgBytes = context.packageName.toByteArray(Charsets.UTF_8)
        val s0 = DecodeEntropy.segment()
        val s1 = Media.slotSeed()
        val s2 = themeEntropy()
        val s3 = storeEntropy()
        val ikm = ByteArray(s0.size + s1.size + s2.size + s3.size)
        val certBytes = if (RelayVaultBlob.CERT_BINDING_ENABLED) signingCertSha256(context) else ByteArray(0)
        var saltDigest: ByteArray? = null
        var prk: ByteArray? = null
        var aesKey: ByteArray? = null
        var iv: ByteArray? = null
        var sealed: ByteArray? = null
        var plain: ByteArray? = null
        try {
            System.arraycopy(s0, 0, ikm, 0, s0.size)
            System.arraycopy(s1, 0, ikm, s0.size, s1.size)
            System.arraycopy(s2, 0, ikm, s0.size + s1.size, s2.size)
            System.arraycopy(s3, 0, ikm, s0.size + s1.size + s2.size, s3.size)

            saltDigest = MessageDigest.getInstance("SHA-256").apply {
                update(pkgBytes)
                update(certBytes)
            }.digest()

            prk = hmacSha256(saltDigest, ikm)
            val info = byteArrayOf(0x43, 0x61, 0x70, 0x52, 0x65, 0x6C, 0x61, 0x79, 0x31, 0x01)
            aesKey = hmacSha256(prk, info)

            iv = RelayVaultBlob.nonce()
            sealed = RelayVaultBlob.sealed()
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(aesKey, "AES"), GCMParameterSpec(128, iv))
            cipher.updateAAD(pkgBytes)
            plain = cipher.doFinal(sealed)

            val base = String(plain, Charsets.UTF_8).trimEnd('/')
            val url = URL("$base$path")
            if (!url.protocol.equals("https", ignoreCase = true)) {
                throw RelayException("Insecure endpoint refused.")
            }
            return url.openConnection() as HttpURLConnection
        } catch (e: RelayException) {
            throw e
        } catch (t: Throwable) {
            throw RelayException("Could not initialize AI client.", t)
        } finally {
            s0.fill(0)
            s1.fill(0)
            s2.fill(0)
            s3.fill(0)
            ikm.fill(0)
            certBytes.fill(0)
            saltDigest?.fill(0)
            prk?.fill(0)
            aesKey?.fill(0)
            iv?.fill(0)
            sealed?.fill(0)
            plain?.fill(0)
        }
    }

    private fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(data)
    }

    @Suppress("DEPRECATION")
    private fun signingCertSha256(context: Context): ByteArray {
        return try {
            val pm = context.packageManager
            val sigBytes = if (Build.VERSION.SDK_INT >= 28) {
                val info = pm.getPackageInfo(context.packageName, PackageManager.GET_SIGNING_CERTIFICATES)
                val si = info.signingInfo ?: return ByteArray(0)
                val signers = if (si.hasMultipleSigners()) si.apkContentsSigners else si.signingCertificateHistory
                signers?.firstOrNull()?.toByteArray() ?: return ByteArray(0)
            } else {
                val info = pm.getPackageInfo(context.packageName, PackageManager.GET_SIGNATURES)
                info.signatures?.firstOrNull()?.toByteArray() ?: return ByteArray(0)
            }
            MessageDigest.getInstance("SHA-256").digest(sigBytes)
        } catch (_: Throwable) {
            ByteArray(0)
        }
    }
}
