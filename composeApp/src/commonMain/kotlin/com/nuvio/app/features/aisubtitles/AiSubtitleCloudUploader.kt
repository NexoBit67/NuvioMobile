package com.nuvio.app.features.aisubtitles

import co.touchlab.kermit.Logger
import com.nuvio.app.core.auth.AuthRepository
import com.nuvio.app.core.auth.AuthState
import com.nuvio.app.core.network.SupabaseProvider
import io.github.jan.supabase.postgrest.postgrest
import io.github.jan.supabase.postgrest.rpc
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal object AiSubtitleCloudUploader {
    private val log = Logger.withTag("AiSubtitleCloud")
    private val EPISODE_ID_REGEX = Regex("^(.+):(\\d+):(\\d+)$")

    suspend fun uploadIfEnabled(
        mediaId: String?,
        contentType: String?,
        season: Int?,
        episode: Int?,
        targetLanguage: AiTargetLanguage,
        sourceKey: String,
        modelId: String,
        title: String,
        cues: List<AiSourceCue>,
        translated: Map<String, String>,
        totalCount: Int,
    ): Boolean = withContext(Dispatchers.Default) {
        if (!AiSubtitlePreferencesRepository.current().cloudUploadEnabled) return@withContext false
        if (translated.isEmpty() || cues.isEmpty()) return@withContext false
        val authState = AuthRepository.state.value
        if (authState !is AuthState.Authenticated || authState.isAnonymous) return@withContext false

        val rawId = mediaId?.trim().orEmpty()
        if (rawId.isEmpty()) return@withContext false
        val normalized = normalizeTarget(rawId, contentType, season, episode)
        if (normalized.mediaId.isEmpty()) return@withContext false

        val srt = AiBatchPlanner.buildSrt(cues, translated) { AiRtlFormatter.format(it, targetLanguage.code) }
        if (srt.isBlank()) return@withContext false

        try {
            val label = buildString {
                append("AI · ")
                append(targetLanguage.englishName)
                if (modelId.isNotBlank()) append(" (").append(modelId).append(')')
            }
            val params = buildJsonObject {
                put("p_media_id", normalized.mediaId)
                put("p_content_type", normalized.contentType)
                put("p_season", normalized.season)
                put("p_episode", normalized.episode)
                put("p_target_lang", targetLanguage.code.lowercase())
                put("p_source_hash", hashKey(sourceKey))
                put("p_label", label)
                put("p_model_id", modelId)
                put("p_title", title)
                put("p_translated_count", translated.size)
                put("p_total_count", maxOf(totalCount, cues.size, translated.size))
                put("p_srt_content", srt)
            }
            SupabaseProvider.client.postgrest.rpc("upsert_ai_cloud_subtitle", params)
            true
        } catch (e: CancellationException) {
            throw e
        } catch (err: Throwable) {
            log.w { "Cloud subtitle upload skipped: ${err.message}" }
            false
        }
    }

    private data class NormalizedTarget(
        val mediaId: String,
        val contentType: String,
        val season: Int,
        val episode: Int,
    )

    private fun normalizeTarget(
        rawId: String,
        contentType: String?,
        season: Int?,
        episode: Int?,
    ): NormalizedTarget {
        var id = rawId.trim()
        var s = (season ?: 0).coerceAtLeast(0)
        var e = (episode ?: 0).coerceAtLeast(0)
        var type = contentType?.trim()?.lowercase().orEmpty()

        val match = EPISODE_ID_REGEX.matchEntire(id)
        if (match != null) {
            id = match.groupValues[1].trim()
            if (s == 0 && e == 0) {
                s = match.groupValues[2].toIntOrNull()?.coerceAtLeast(0) ?: 0
                e = match.groupValues[3].toIntOrNull()?.coerceAtLeast(0) ?: 0
            }
            type = "series"
        }

        type = when {
            type in setOf("series", "tv", "show", "episode") -> "series"
            s > 0 && e > 0 -> "series"
            else -> "movie"
        }

        return NormalizedTarget(
            mediaId = id.lowercase(),
            contentType = type,
            season = if (type == "series") s else 0,
            episode = if (type == "series") e else 0,
        )
    }

    private fun hashKey(input: String): String {
        var h1 = 0x811c9dc5u
        var h2 = 0x811c9dc5u
        for (i in input.indices) {
            val c = input[i].code.toUInt()
            h1 = (h1 xor c) * 16777619u
            h2 = (h2 xor (c + i.toUInt())) * 16777619u
        }
        return h1.toString(16).padStart(8, '0') + h2.toString(16).padStart(8, '0')
    }
}
