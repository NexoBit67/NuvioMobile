package com.nuvio.app.features.aisubtitles

import com.nuvio.app.core.network.createApiHttpClient
import com.nuvio.app.features.home.MetaPreview
import com.nuvio.app.features.library.LibraryRepository
import com.nuvio.app.features.watched.WatchedRepository
import io.ktor.client.HttpClient
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.time.TimeSource

internal object JevRecommendationService {
    private const val ENDPOINT = "https://api.typesafe.ai/v1/systemone"
    private const val MODEL = "jev-latest"
    private const val MAX_CANDIDATES = 45
    private const val TOP_RESULTS = 20
    private const val MAX_CACHE_ENTRIES = 24

    private val SCORE_CRITERIA = listOf(
        "Poor fit — mismatches this viewer's taste, tone, or quality bar",
        "Weak fit — unlikely to interest this viewer",
        "Decent fit — somewhat aligned with their interests",
        "Strong fit — closely matches what they love watching",
        "Must-watch — near-perfect match for this viewer's exact taste",
    )

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val httpClient: HttpClient by lazy { createApiHttpClient() }
    private val cacheLock = SynchronizedObject()
    private val cache = LinkedHashMap<String, List<MetaPreview>>()

    fun clearCache() {
        synchronized(cacheLock) {
            cache.clear()
        }
    }

    fun isConfigured(): Boolean {
        val settings = AiSubtitlePreferencesRepository.current()
        return settings.jevRecommendationsEnabled && settings.hasJevKey
    }

    private fun normalizeTitleKey(raw: String?): String = buildString {
        for (ch in raw.orEmpty().trim().lowercase()) {
            if (ch.isLetterOrDigit()) append(ch)
        }
    }

    private suspend fun postSystemOne(apiKey: String, payloadJson: String): String {
        val response = httpClient.post(ENDPOINT) {
            contentType(ContentType.Application.Json)
            header("Authorization", "Bearer ${apiKey.trim()}")
            setBody(payloadJson)
        }
        val body = response.bodyAsText()
        if (!response.status.isSuccess()) {
            val msg = runCatching {
                val obj = json.parseToJsonElement(body).jsonObject
                when (val err = obj["error"]) {
                    is JsonObject -> err["message"]?.jsonPrimitive?.contentOrNull
                    is JsonPrimitive -> err.contentOrNull
                    else -> null
                } ?: obj["message"]?.jsonPrimitive?.contentOrNull
            }.getOrNull()
            error(msg ?: "HTTP ${response.status.value}")
        }
        return body
    }

    suspend fun testConnection(apiKey: String): Result<Pair<Long, Int>> = try {
        val clean = apiKey.trim()
        require(clean.isNotEmpty()) { "TypeSafe Jev API key is empty" }
        val mark = TimeSource.Monotonic.markNow()
        val payload = buildJsonObject {
            put("model", MODEL)
            put("state", buildJsonObject {
                put("viewer_likes", JsonArray(listOf("Inception", "Dark", "Severance").map(::JsonPrimitive)))
                put("candidate", buildJsonObject {
                    put("title", "Interstellar")
                    put("year", "2014")
                })
            })
            put("questions", buildJsonObject {
                put("fit", buildJsonObject {
                    put("type", "score")
                    put("instructions", "How strongly does Interstellar match this viewer?")
                    put("criteria", JsonArray(SCORE_CRITERIA.map(::JsonPrimitive)))
                })
            })
        }
        val body = postSystemOne(clean, payload.toString())
        val root = json.parseToJsonElement(body).jsonObject
        val score = root["answers"]?.jsonObject?.get("fit")?.jsonObject?.get("score")?.jsonPrimitive?.doubleOrNull
            ?: error("Unexpected Jev response")
        val pct = ((score / (SCORE_CRITERIA.size - 1)).coerceIn(0.0, 1.0) * 100.0).toInt()
        Result.success(mark.elapsedNow().inWholeMilliseconds to pct)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) {
        Result.failure(e)
    }

    suspend fun rankFolderItems(
        folderId: String,
        folderTitle: String,
        collectionTitle: String,
        candidates: List<MetaPreview>,
    ): List<MetaPreview> {
        val settings = AiSubtitlePreferencesRepository.current()
        if (!settings.jevRecommendationsEnabled) return emptyList()
        val apiKey = AiSubtitlePreferencesRepository.getJevApiKey()?.trim().orEmpty()
        if (apiKey.isEmpty()) return emptyList()

        WatchedRepository.ensureLoaded()
        LibraryRepository.ensureLoaded()
        val watchedItems = WatchedRepository.uiState.value.items
        val watchedKeys = WatchedRepository.uiState.value.watchedKeys
        val libraryItems = LibraryRepository.uiState.value.items

        val watchedTitles = mutableListOf<String>()
        val watchedSeen = mutableSetOf<String>()
        val libraryTitles = mutableListOf<String>()
        val librarySeen = mutableSetOf<String>()

        fun pushUnique(target: MutableList<String>, seen: MutableSet<String>, title: String?, type: String?, max: Int) {
            val clean = title?.trim().orEmpty()
            if (clean.isEmpty() || clean.matches(Regex("^tt\\d+$", RegexOption.IGNORE_CASE))) return
            val key = normalizeTitleKey(clean)
            if (key.isEmpty() || !seen.add(key) || target.size >= max) return
            target.add(if (!type.isNullOrBlank()) "$clean ($type)" else clean)
        }

        watchedItems.forEach { pushUnique(watchedTitles, watchedSeen, it.name, it.type, 40) }
        libraryItems.forEach { pushUnique(libraryTitles, librarySeen, it.name, it.type, 30) }
        if (watchedTitles.isEmpty() && libraryTitles.isEmpty()) return emptyList()

        val filtered = mutableListOf<MetaPreview>()
        val seenIds = mutableSetOf<String>()
        for (item in candidates) {
            if (filtered.size >= MAX_CANDIDATES) break
            if (item.id.isBlank()) continue
            if (!seenIds.add("${item.type}:${item.id}")) continue
            val isWatched = item.id in watchedKeys ||
                "${item.type}:${item.id}" in watchedKeys ||
                normalizeTitleKey(item.name) in watchedSeen
            if (isWatched) continue
            filtered.add(item)
        }
        if (filtered.size < 3) return emptyList()

        val fingerprint = "${watchedTitles.take(10).joinToString("|")}|${libraryTitles.take(8).joinToString("|")}"
        val candSig = filtered.take(12).joinToString(",") { it.id }
        val cacheKey = "$folderId::$fingerprint::$candSig"
        synchronized(cacheLock) {
            cache.remove(cacheKey)?.also { cache[cacheKey] = it }
        }?.let { return it }

        val payload = buildJsonObject {
            put("model", MODEL)
            put("state", buildJsonObject {
                put("viewer_taste_profile", buildJsonObject {
                    put("watched_and_completed", JsonArray(watchedTitles.map(::JsonPrimitive)))
                    put("saved_to_library", JsonArray(libraryTitles.map(::JsonPrimitive)))
                })
                put("browsing_context", listOf(collectionTitle, folderTitle).filter { it.isNotBlank() }.joinToString(" / "))
                put("candidates", buildJsonArray {
                    filtered.forEachIndexed { idx, item ->
                        add(buildJsonObject {
                            put("cid", "c$idx")
                            put("title", item.name.take(100))
                            put("year", item.releaseInfo.orEmpty().take(4))
                            put("type", item.type)
                            item.imdbRating?.toDoubleOrNull()?.let { put("rating", it) }
                            if (item.genres.isNotEmpty()) put("genres", item.genres.take(4).joinToString(", "))
                            item.description?.takeIf { it.isNotBlank() }?.let { put("overview", it.take(180)) }
                        })
                    }
                })
            })
            put("questions", buildJsonObject {
                filtered.forEachIndexed { idx, item ->
                    val cid = "c$idx"
                    put(cid, buildJsonObject {
                        put("type", "score")
                        put("instructions", "Rate how much this viewer will love candidate $cid (\"${item.name.take(80)}\") based on their watch history and library.")
                        put("criteria", JsonArray(SCORE_CRITERIA.map(::JsonPrimitive)))
                    })
                }
            })
        }

        val responseBody = try {
            postSystemOne(apiKey, payload.toString())
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            null
        } ?: return emptyList()
        val answers = runCatching {
            json.parseToJsonElement(responseBody).jsonObject["answers"]?.jsonObject
        }.getOrNull() ?: return emptyList()

        val maxIdx = (SCORE_CRITERIA.size - 1).toDouble()
        val ranked = filtered.mapIndexedNotNull { idx, item ->
            val score = answers["c$idx"]?.jsonObject?.get("score")?.jsonPrimitive?.doubleOrNull
                ?: return@mapIndexedNotNull null
            val pct = ((score / maxIdx).coerceIn(0.0, 1.0) * 100.0).toInt()
            val cleanRel = item.releaseInfo.orEmpty().replace(Regex("^★\\s*\\d+%\\s*·\\s*"), "").trim()
            val tagged = item.copy(
                releaseInfo = if (cleanRel.isNotEmpty()) "★ $pct% · $cleanRel" else "★ $pct%"
            )
            score to tagged
        }.sortedByDescending { it.first }.take(TOP_RESULTS).map { it.second }

        if (ranked.isNotEmpty()) {
            synchronized(cacheLock) {
                cache.remove(cacheKey)
                cache[cacheKey] = ranked
                while (cache.size > MAX_CACHE_ENTRIES) {
                    val oldest = cache.keys.firstOrNull() ?: break
                    cache.remove(oldest)
                }
            }
        }
        return ranked
    }
}
