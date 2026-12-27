package com.pczumbel.navigator.data

import com.google.android.gms.tasks.Task
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.common.model.RemoteModelManager
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.TranslateRemoteModel
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.TranslatorOptions
import com.pczumbel.navigator.R
import com.pczumbel.navigator.str
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Translates cave descriptions into the app's language.
 *
 * Default: Google Translate's lightweight web endpoint (no API key, no bundled models), with
 * every result cached on disk so translated descriptions remain readable offline.
 *
 * Optional: on-device ML Kit translation models (~30 MB per language), downloaded only when the
 * user switches on Offline translation under More.
 */
object Translator {

    private const val ENDPOINT = "https://translate.googleapis.com/translate_a/single"
    private const val USER_AGENT = "Mozilla/5.0"
    private const val MAX_CHUNK_CHARS = 1400

    /** Language models needed for offline translation between Italian, Hungarian and English. */
    private val OFFLINE_LANGUAGES = listOf(TranslateLanguage.ITALIAN, TranslateLanguage.HUNGARIAN)

    @Volatile private var cacheDir: File? = null

    fun init(dir: File) {
        cacheDir = dir.also { it.mkdirs() }
    }

    /** Previously translated text for this exact input and language pair, readable offline. */
    fun cached(text: String, sourceLang: String, targetLang: String): String? =
        cacheFile(text, sourceLang, targetLang)?.takeIf { it.isFile }?.readText()

    /**
     * Translates [text] from [sourceLang] to [targetLang]. Checks the disk cache first; then uses
     * on-device ML Kit when [preferOffline] or [offlineOnly] is enabled (if models are installed),
     * otherwise calls Google Translate online and caches the result.
     */
    suspend fun translate(
        text: String,
        sourceLang: String,
        targetLang: String,
        preferOffline: Boolean,
        offlineOnly: Boolean,
    ): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            if (text.isBlank() || sourceLang == targetLang) return@runCatching text
            cached(text, sourceLang, targetLang)?.let { return@runCatching it }

            val translated = if (preferOffline || offlineOnly) {
                val ready = offlineModelsReady()
                when {
                    ready -> translateOffline(text, sourceLang, targetLang)
                    offlineOnly -> error(str(R.string.translate_offline_missing))
                    else -> translateOnline(text, sourceLang, targetLang)
                }
            } else {
                translateOnline(text, sourceLang, targetLang)
            }

            cacheFile(text, sourceLang, targetLang)?.writeText(translated)
            translated
        }
    }

    // ---- online (Google Translate web endpoint) --------------------------------------------

    private fun translateOnline(text: String, sourceLang: String, targetLang: String): String =
        chunkText(text).joinToString("\n\n") { chunk ->
            val q = URLEncoder.encode(chunk, "UTF-8")
            val url = "$ENDPOINT?client=gtx&sl=$sourceLang&tl=$targetLang&dt=t&q=$q"
            val connection = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 15_000
                readTimeout = 20_000
                setRequestProperty("User-Agent", USER_AGENT)
            }
            val body = try {
                if (connection.responseCode != HttpURLConnection.HTTP_OK) {
                    error(str(R.string.translate_status, connection.responseCode))
                }
                connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            } finally {
                connection.disconnect()
            }
            parseGoogleResponse(body) ?: error(str(R.string.translate_unreadable))
        }

    /** Splits long descriptions along paragraph boundaries so each request stays well under URL limits. */
    internal fun chunkText(text: String, maxChars: Int = MAX_CHUNK_CHARS): List<String> {
        val paragraphs = text.split(Regex("\n{2,}")).map { it.trim() }.filter { it.isNotEmpty() }
        val chunks = mutableListOf<String>()
        val current = StringBuilder()
        for (p in paragraphs) {
            if (current.isNotEmpty() && current.length + p.length + 2 > maxChars) {
                chunks += current.toString()
                current.clear()
            }
            if (p.length <= maxChars) {
                if (current.isNotEmpty()) current.append("\n\n")
                current.append(p)
            } else {
                if (current.isNotEmpty()) {
                    chunks += current.toString()
                    current.clear()
                }
                var start = 0
                while (start < p.length) {
                    val end = (start + maxChars).coerceAtMost(p.length)
                    val splitAt = if (end < p.length) {
                        p.lastIndexOf(' ', end).takeIf { it > start + maxChars / 2 } ?: end
                    } else {
                        end
                    }
                    chunks += p.substring(start, splitAt).trim()
                    start = splitAt
                    while (start < p.length && p[start] == ' ') start++
                }
            }
        }
        if (current.isNotEmpty()) chunks += current.toString()
        return chunks
    }

    /** Parses `[[["translated","original",...],...],...]` from translate.googleapis.com. */
    internal fun parseGoogleResponse(body: String): String? {
        val root = runCatching { Json.parseToJsonElement(body) as? JsonArray }.getOrNull() ?: return null
        val sentences = root.firstOrNull() as? JsonArray ?: return null
        val out = StringBuilder()
        for (item in sentences) {
            val pair = item as? JsonArray ?: continue
            val piece = (pair.firstOrNull() as? JsonPrimitive)?.contentOrNull ?: continue
            out.append(piece)
        }
        return out.toString().takeIf { it.isNotBlank() }
    }

    // ---- offline (on-device ML Kit) --------------------------------------------------------

    private fun mlKitLang(code: String): String? = when (code) {
        "en" -> TranslateLanguage.ENGLISH
        "hu" -> TranslateLanguage.HUNGARIAN
        "it" -> TranslateLanguage.ITALIAN
        else -> null
    }

    suspend fun offlineModelsReady(): Boolean = withContext(Dispatchers.IO) {
        runCatching {
            val installed = RemoteModelManager.getInstance()
                .getDownloadedModels(TranslateRemoteModel::class.java)
                .await()
                .map { it.language }
                .toSet()
            OFFLINE_LANGUAGES.all { it in installed }
        }.getOrDefault(false)
    }

    suspend fun downloadOfflineModels(): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val manager = RemoteModelManager.getInstance()
            val conditions = DownloadConditions.Builder().build()
            for (lang in OFFLINE_LANGUAGES) {
                val model = TranslateRemoteModel.Builder(lang).build()
                manager.download(model, conditions).await()
            }
        }
    }

    suspend fun deleteOfflineModels(): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val manager = RemoteModelManager.getInstance()
            for (lang in OFFLINE_LANGUAGES) {
                val model = TranslateRemoteModel.Builder(lang).build()
                manager.deleteDownloadedModel(model).await()
            }
        }
    }

    private suspend fun translateOffline(text: String, sourceLang: String, targetLang: String): String {
        val src = mlKitLang(sourceLang) ?: error(str(R.string.translate_unsupported, sourceLang))
        val dst = mlKitLang(targetLang) ?: error(str(R.string.translate_unsupported, targetLang))
        val client = Translation.getClient(
            TranslatorOptions.Builder()
                .setSourceLanguage(src)
                .setTargetLanguage(dst)
                .build(),
        )
        return try {
            val paragraphs = text.split(Regex("\n{2,}")).map { it.trim() }.filter { it.isNotEmpty() }
            paragraphs.map { p -> client.translate(p).await() }.joinToString("\n\n")
        } finally {
            client.close()
        }
    }

    private fun cacheFile(text: String, sourceLang: String, targetLang: String): File? {
        val dir = cacheDir ?: return null
        val digest = MessageDigest.getInstance("SHA-256")
            .digest("$sourceLang|$targetLang|$text".toByteArray(Charsets.UTF_8))
        val hex = digest.joinToString("") { "%02x".format(it) }
        return File(dir, "$hex.txt")
    }
}

private suspend fun <T> Task<T>.await(): T = suspendCancellableCoroutine { cont ->
    addOnSuccessListener { result -> cont.resume(result) }
    addOnFailureListener { e -> cont.resumeWithException(e) }
    addOnCanceledListener { cont.cancel() }
}
