package com.nuvio.app.features.aisubtitles

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** One source subtitle cue. */
data class AiSourceCue(val startMs: Long, val endMs: Long, val text: String) {
    val key: String get() = "$startMs:$endMs:${text.hashCode()}"
}

@Serializable
private data class AiCacheFile(
    val version: Int = 1,
    val target: String,
    val model: String,
    val translations: Map<String, String> = emptyMap(),
)

/** Cross-platform translation cache backed by [AiSubtitlePlatformStorage]. */
internal object AiSubtitleCache {
    private val json = Json { ignoreUnknownKeys = true }

    fun cacheKey(sourceIdentity: String, targetLanguage: String, modelId: String): String {
        val raw = "$sourceIdentity|$targetLanguage|$modelId"
        // Deterministic 128-bit FNV-1a-style hex fingerprint (pure Kotlin, no platform crypto needed).
        var h1 = -0x340d631b7bdddcdbL
        var h2 = 0x6c62272e07bb0142L
        for (ch in raw) {
            val c = ch.code.toLong()
            h1 = (h1 xor c) * 0x100000001b3L
            h2 = (h2 xor (c * 31L)) * 0x100000001b3L
        }
        return "${h1.toULong().toString(16).padStart(16, '0')}${h2.toULong().toString(16).padStart(16, '0')}"
    }

    fun load(key: String, storage: AiSubtitlePlatformStorage? = AiSubtitlePreferencesRepository.platformStorage()): MutableMap<String, String> {
        val raw = storage?.readCacheFile("$key.json") ?: return mutableMapOf()
        return runCatching {
            json.decodeFromString(AiCacheFile.serializer(), raw).translations.toMutableMap()
        }.getOrElse { mutableMapOf() }
    }

    fun save(
        key: String,
        target: String,
        model: String,
        translations: Map<String, String>,
        storage: AiSubtitlePlatformStorage? = AiSubtitlePreferencesRepository.platformStorage(),
    ) {
        if (translations.isEmpty() || storage == null) return
        val encoded = json.encodeToString(AiCacheFile.serializer(), AiCacheFile(1, target, model, translations))
        storage.writeCacheFile("$key.json", encoded)
    }

    fun clear(storage: AiSubtitlePlatformStorage? = AiSubtitlePreferencesRepository.platformStorage()): Int =
        storage?.clearCacheFiles() ?: 0
}

/** Pure batch-ordering logic shared by full and windowed modes. */
object AiBatchPlanner {
    const val FIRST_BATCH_SIZE = 8
    const val BATCH_SIZE = 48
    const val MAX_CONCURRENCY = 4
    const val CONTEXT_LINES = 3
    const val LOOKBACK_MS = 2_000L
    const val WINDOW_MS = 3 * 60_000L

    data class Batch(val indices: List<Int>, val contextIndices: List<Int>)

    fun plan(
        cues: List<AiSourceCue>,
        isDone: (Int) -> Boolean,
        positionMs: Long,
        mode: AiTranslationMode,
        windowMs: Long = WINDOW_MS,
    ): List<Batch> {
        if (cues.isEmpty()) return emptyList()
        val startIndex = cues.indexOfFirst { it.endMs >= positionMs - LOOKBACK_MS }.let { if (it < 0) cues.size else it }
        val forward = (startIndex until cues.size).filter { i ->
            mode == AiTranslationMode.FULL || cues[i].startMs <= positionMs + windowMs
        }
        val backward = if (mode == AiTranslationMode.FULL) (0 until startIndex).toList() else emptyList()
        val ordered = (forward + backward).filterNot(isDone).filter { cues[it].text.isNotBlank() }
        if (ordered.isEmpty()) return emptyList()

        val batches = mutableListOf<Batch>()
        var cursor = 0
        // Replanning after each group must not turn every batch into a startup batch.
        // A seek into untranslated dialogue gets a quick start again.
        var first = ordered.first() == startIndex
        while (cursor < ordered.size) {
            val size = if (first) FIRST_BATCH_SIZE else BATCH_SIZE
            val chunk = mutableListOf<Int>()
            while (cursor < ordered.size && chunk.size < size) {
                val next = ordered[cursor]
                if (chunk.isNotEmpty() && next != chunk.last() + 1) break
                chunk += next
                cursor++
            }
            val firstIndex = chunk.first()
            val context = ((firstIndex - CONTEXT_LINES).coerceAtLeast(0) until firstIndex).toList()
            batches += Batch(chunk, context)
            first = false
        }
        return batches
    }

    /**
     * Start a bounded group concurrently. Commit in playhead order on the caller coroutine
     * so only one writer touches the cache and player, even if replies arrive out of order.
     * Keep successful work if another request fails, then replan from the new playhead.
     */
    internal suspend fun translateNextGroup(
        batches: List<Batch>,
        concurrency: Int,
        translate: suspend (Batch) -> List<String>,
        commit: suspend (Batch, List<String>) -> Unit,
    ) = coroutineScope {
        val requests = batches.take(concurrency.coerceIn(1, MAX_CONCURRENCY)).map { batch ->
            batch to async {
                try {
                    Result.success(translate(batch))
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Result.failure(e)
                }
            }
        }
        var failure: Throwable? = null
        for ((batch, request) in requests) {
            val result = request.await()
            val lines = result.getOrNull()
            if (lines != null) commit(batch, lines)
            else if (failure == null) failure = result.exceptionOrNull()
        }
        failure?.let { throw it }
        Unit
    }

    fun buildSrt(
        cues: List<AiSourceCue>,
        translated: Map<String, String>,
        includeUntranslated: Boolean = false,
        transform: (String) -> String = { it },
    ): String {
        val sb = StringBuilder()
        var n = 1
        for (cue in cues) {
            val text = translated[cue.key] ?: if (includeUntranslated) cue.text else null
            if (text.isNullOrBlank()) continue
            sb.append(n++).append('\n')
                .append(srtTime(cue.startMs)).append(" --> ").append(srtTime(cue.endMs)).append('\n')
                .append(transform(text).trim()).append("\n\n")
        }
        return sb.toString()
    }

    fun srtTime(ms: Long): String {
        val v = ms.coerceAtLeast(0)
        val h = (v / 3_600_000).toString().padStart(2, '0')
        val m = (v / 60_000 % 60).toString().padStart(2, '0')
        val s = (v / 1_000 % 60).toString().padStart(2, '0')
        val millis = (v % 1_000).toString().padStart(3, '0')
        return "$h:$m:$s,$millis"
    }

    fun cleanCueText(raw: String): String = raw
        .replace(Regex("\\{\\\\[^}]*\\}"), "")
        .replace(Regex("</?(i|b|u|font)[^>]*>", RegexOption.IGNORE_CASE), "")
        .replace("\\N", "\n").replace("\\n", "\n")
        .replace("\r", "")
        .lines().joinToString("\n") { it.trim() }
        .trim()
}
