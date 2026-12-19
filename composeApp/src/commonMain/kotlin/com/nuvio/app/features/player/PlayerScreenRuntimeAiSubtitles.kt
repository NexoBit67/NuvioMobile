package com.nuvio.app.features.player

import com.nuvio.app.features.addons.httpGetTextWithHeaders
import com.nuvio.app.features.aisubtitles.AiBatchPlanner
import com.nuvio.app.features.aisubtitles.AiClientConfig
import com.nuvio.app.features.aisubtitles.AiCostEstimator
import com.nuvio.app.features.aisubtitles.AiProvider
import com.nuvio.app.features.aisubtitles.AiRtlFormatter
import com.nuvio.app.features.aisubtitles.AiSourceCue
import com.nuvio.app.features.aisubtitles.AiSubtitleCache
import com.nuvio.app.features.aisubtitles.AiSubtitleCloudUploader
import com.nuvio.app.features.aisubtitles.AiSubtitleModels
import com.nuvio.app.features.aisubtitles.AiSubtitlePreferencesRepository
import com.nuvio.app.features.aisubtitles.AiTargetLanguage
import com.nuvio.app.features.aisubtitles.AiTranslationClient
import com.nuvio.app.features.aisubtitles.AiTranslationException
import com.nuvio.app.features.aisubtitles.AiTranslationMode
import com.nuvio.app.features.aisubtitles.AiTranslationRequest
import com.nuvio.app.features.autosync.EmbeddedSubtitleCueStore
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** What the user long-pressed in the mobile subtitle modal. */
sealed class AiSubtitleSource {
    data class Addon(val subtitle: AddonSubtitle) : AiSubtitleSource()
    data class BuiltIn(val track: SubtitleTrack) : AiSubtitleSource()

    val identity: String
        get() = when (this) {
            is Addon -> "addon:${subtitle.url}"
            is BuiltIn -> "internal:${track.id}:${track.language}:${track.label}"
        }

    val languageHint: String?
        get() = when (this) {
            is Addon -> subtitle.language
            is BuiltIn -> track.language
        }
}

internal data class AiTranslationPlan(
    val source: AiSubtitleSource,
    val sourceIdentity: String,
    val cues: List<AiSourceCue>,
    val isLiveEmbedded: Boolean,
    val target: AiTargetLanguage,
    val provider: AiProvider,
    val modelId: String,
    val mode: AiTranslationMode,
    val cacheKey: String,
    val totalCues: Int,
    val cachedCues: Int,
    val estimate: AiCostEstimator.Estimate,
    val isApproximate: Boolean,
    val mediaId: String?,
    val contentType: String?,
    val seasonNumber: Int?,
    val episodeNumber: Int?,
    val episodeTitle: String?,
    val playbackKey: PlaybackKey,
)

internal sealed class AiAnalyzeResult {
    data class Ready(val plan: AiTranslationPlan) : AiAnalyzeResult()
    data object NotConfigured : AiAnalyzeResult()
    data object BitmapUnsupported : AiAnalyzeResult()
    data object EmbeddedNotReady : AiAnalyzeResult()
    data class Failed(val message: String) : AiAnalyzeResult()
}

internal data class AiSubtitleStatus(
    val sourceIdentity: String,
    val translated: Int,
    val total: Int,
    val running: Boolean,
    val error: String? = null,
)

/** Single active AI translation session for the mobile player. */
internal object AiSubtitleSession {
    private val cleanupScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val stateLock = SynchronizedObject()
    private val _status = MutableStateFlow<AiSubtitleStatus?>(null)
    val status: StateFlow<AiSubtitleStatus?> = _status.asStateFlow()

    internal var job: Job? = null
    internal var activeSessionId: Int = 0
    internal var activeSyntheticSelectionKey: String? = null
    internal var activeTempFileName: String? = null

    fun nextSessionId(): Int = synchronized(stateLock) { ++activeSessionId }

    fun setActiveTempFileName(fileName: String?) = synchronized(stateLock) {
        activeTempFileName = fileName
    }

    fun update(transform: (AiSubtitleStatus?) -> AiSubtitleStatus?) = _status.update(transform)

    fun stop(clearTempFiles: Boolean = true) {
        val hadActive = synchronized(stateLock) {
            val active = job != null || activeSyntheticSelectionKey != null || activeTempFileName != null
            job?.cancel()
            job = null
            activeSyntheticSelectionKey = null
            activeTempFileName = null
            active
        }
        _status.value = null
        if (clearTempFiles && hadActive) {
            cleanupScope.launch {
                val keep = synchronized(stateLock) { activeTempFileName }
                AiSubtitlePreferencesRepository.platformStorage()?.clearTempSubtitleFiles(keepFileName = keep)
            }
        }
    }
}

private val mobileAiClient by lazy { AiTranslationClient() }

internal fun SubtitleTrack.isBitmapSubtitle(): Boolean =
    formatBadge == SubtitleFormatBadge.PGS ||
        formatBadge == SubtitleFormatBadge.VOBSUB ||
        formatBadge == SubtitleFormatBadge.DVB

internal suspend fun PlayerScreenRuntime.analyzeAiSubtitleTranslation(
    source: AiSubtitleSource,
): AiAnalyzeResult {
    val settings = AiSubtitlePreferencesRepository.current()
    if (!settings.isReady) return AiAnalyzeResult.NotConfigured

    val target = AiSubtitleModels.resolveTargetLanguage(
        settings.targetLanguage,
        playerSettingsUiState.preferredSubtitleLanguage,
    )

    val (cues, live) = try {
        when (source) {
            is AiSubtitleSource.Addon -> {
                val body = httpGetTextWithHeaders(
                    url = source.subtitle.url,
                    headers = sanitizePlaybackHeaders(activeSourceHeaders),
                )
                withContext(Dispatchers.Default) {
                    PlayerSubtitleCueParser.parse(body, source.subtitle.url).toMobileAiCues()
                } to false
            }
            is AiSubtitleSource.BuiltIn -> {
                if (source.track.isBitmapSubtitle()) return AiAnalyzeResult.BitmapUnsupported
                val embedded = loadEmbeddedMobileCues(source.track)
                if (embedded.isEmpty()) return AiAnalyzeResult.EmbeddedNotReady
                embedded to true
            }
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        return AiAnalyzeResult.Failed(e.message ?: "Error")
    }
    if (cues.isEmpty()) return AiAnalyzeResult.Failed("No text cues found")

    val sourceUrlForKey = if (live) (p2pResolvedSourceUrl ?: activeSourceUrl) else ""
    val cacheKey = AiSubtitleCache.cacheKey("${source.identity}|$sourceUrlForKey", target.code, settings.modelId)
    val cached = withContext(Dispatchers.Default) { AiSubtitleCache.load(cacheKey) }
    val pendingTexts = cues.filter { cached[it.key] == null }.map { it.text }

    var estimateTexts = pendingTexts
    var approximate = false
    var totalCues = cues.size
    if (live) {
        val durationMs = playbackSnapshot.durationMs.takeIf { it > 0L } ?: 0L
        val coveredMs = (cues.last().endMs - cues.first().startMs).coerceAtLeast(60_000L)
        if (durationMs > coveredMs) {
            val factor = durationMs.toDouble() / coveredMs
            totalCues = (cues.size * factor).toInt().coerceAtLeast(cues.size)
            val avg = pendingTexts.ifEmpty { cues.map { it.text } }
            estimateTexts = List((totalCues - cached.size).coerceAtLeast(0)) { avg[it % avg.size] }
            approximate = true
        }
    }

    val estimate = AiCostEstimator.estimate(estimateTexts, settings.provider, settings.modelId, target.code)
    val capturedMediaId = activeVideoId?.takeIf { it.isNotBlank() } ?: parentMetaId.takeIf { it.isNotBlank() }
    val capturedContentType = contentType?.takeIf { it.isNotBlank() } ?: parentMetaType.takeIf { it.isNotBlank() }
    return AiAnalyzeResult.Ready(
        AiTranslationPlan(
            source = source,
            sourceIdentity = source.identity,
            cues = cues,
            isLiveEmbedded = live,
            target = target,
            provider = settings.provider,
            modelId = settings.modelId,
            mode = settings.mode,
            cacheKey = cacheKey,
            totalCues = totalCues,
            cachedCues = cues.count { cached[it.key] != null },
            estimate = estimate,
            isApproximate = approximate,
            mediaId = capturedMediaId,
            contentType = capturedContentType,
            seasonNumber = activeSeasonNumber,
            episodeNumber = activeEpisodeNumber,
            episodeTitle = activeEpisodeTitle,
            playbackKey = activePlaybackKey,
        )
    )
}

private fun PlayerScreenRuntime.loadEmbeddedMobileCues(track: SubtitleTrack): List<AiSourceCue> {
    val sourceKey = p2pResolvedSourceUrl ?: activeSourceUrl
    val candidates = EmbeddedSubtitleCueStore.candidateTracks(sourceKey, track.language)
    if (candidates.isEmpty()) return emptyList()
    val byId = track.id.takeIf { it.isNotBlank() }?.let { id ->
        candidates.filter { it.key == "media3:$id" || it.key.endsWith(":$id") }
    }.orEmpty()
    val chosen = byId.ifEmpty {
        val lang = AiSubtitleModels.normalizeLanguageCode(track.language)
        candidates.filter { lang != null && AiSubtitleModels.normalizeLanguageCode(it.language) == lang }
    }.ifEmpty { if (candidates.map { it.key }.distinct().size == 1) candidates else emptyList() }
    val key = chosen.firstOrNull()?.key ?: return emptyList()
    return candidates.filter { it.key == key }.flatMap { it.cues }.toMobileAiCues()
}

private fun List<SubtitleSyncCue>.toMobileAiCues(): List<AiSourceCue> =
    asSequence()
        .map { AiSourceCue(it.startTimeMs, it.endTimeMs.coerceAtLeast(it.startTimeMs + 1), AiBatchPlanner.cleanCueText(it.text)) }
        .filter { it.text.isNotBlank() }
        .distinctBy { it.key + it.text }
        .sortedBy { it.startMs }
        .toList()

internal fun PlayerScreenRuntime.startAiSubtitleTranslation(plan: AiTranslationPlan) {
    AiSubtitleSession.stop(clearTempFiles = false)
    val settings = AiSubtitlePreferencesRepository.current()
    val apiKey = AiSubtitlePreferencesRepository.getApiKey(plan.provider)
    if (apiKey.isNullOrBlank()) {
        AiSubtitleSession.update {
            AiSubtitleStatus(
                sourceIdentity = plan.sourceIdentity,
                translated = 0,
                total = plan.totalCues,
                running = false,
                error = "API key unavailable — re-enter it in AI Subtitle settings",
            )
        }
        return
    }
    val storage = AiSubtitlePreferencesRepository.platformStorage() ?: return

    val config = AiClientConfig(
        provider = plan.provider,
        apiKey = apiKey,
        modelId = plan.modelId,
        baseUrl = if (plan.provider == AiProvider.CUSTOM) settings.customBaseUrl else plan.provider.defaultBaseUrl,
    )
    val sessionId = AiSubtitleSession.nextSessionId()
    val syntheticKey = "ai-subtitle-$sessionId"
    AiSubtitleSession.activeSyntheticSelectionKey = syntheticKey
    val titleHint = listOfNotNull(title.takeIf { it.isNotBlank() }, plan.episodeTitle?.takeIf { it.isNotBlank() })
        .joinToString(" – ")

    AiSubtitleSession.job = scope.launch {
        withContext(Dispatchers.Default) { storage.clearTempSubtitleFiles() }
        val translated = withContext(Dispatchers.Default) { AiSubtitleCache.load(plan.cacheKey) }
        var cues = plan.cues
        var version = 0
        var published = false
        var dirty = false
        var cloudUploadJob: Job? = null
        var lastUploadedCount = 0

        fun publishStatus(running: Boolean, error: String? = null) {
            val total = if (plan.isLiveEmbedded) plan.totalCues.coerceAtLeast(cues.size) else cues.size
            AiSubtitleSession.update {
                AiSubtitleStatus(plan.sourceIdentity, cues.count { translated[it.key] != null }, total, running, error)
            }
        }

        fun stillSelected(): Boolean =
            activePlaybackKey == plan.playbackKey &&
                AiSubtitleSession.activeSyntheticSelectionKey == syntheticKey &&
                (!published || selectedAddonSubtitleId == syntheticKey)

        suspend fun publish() {
            if (translated.isEmpty()) return
            val snapshotCues = cues
            val snapshotTranslated = translated.toMap()
            val fileName = "ai_${sessionId}_${++version}.srt"
            val fileUri = withContext(Dispatchers.Default) {
                val srt = AiBatchPlanner.buildSrt(snapshotCues, snapshotTranslated) {
                    AiRtlFormatter.format(it, plan.target.code)
                }
                if (srt.isBlank()) return@withContext null
                storage.writeTempSubtitleFile(fileName, srt)
            } ?: return
            if (!stillSelected()) return
            AiSubtitleSession.setActiveTempFileName(fileName)
            isUserExplicitSubtitleSelection = true
            selectedAddonSubtitleId = syntheticKey
            selectedSubtitleIndex = -1
            useCustomSubtitles = true
            preferredSubtitleSelectionApplied = true
            playerController?.setSubtitleUri(fileUri)
            published = true
            dirty = false
        }

        fun triggerCloudUpload() {
            val snapshotCues = cues
            val snapshotTranslated = translated.toMap()
            if (snapshotTranslated.isEmpty()) return
            val total = if (plan.isLiveEmbedded) plan.totalCues.coerceAtLeast(snapshotCues.size) else snapshotCues.size
            cloudUploadJob?.cancel()
            cloudUploadJob = scope.launch {
                AiSubtitleCloudUploader.uploadIfEnabled(
                    mediaId = plan.mediaId,
                    contentType = plan.contentType,
                    season = plan.seasonNumber,
                    episode = plan.episodeNumber,
                    targetLanguage = plan.target,
                    sourceKey = plan.cacheKey,
                    modelId = plan.modelId,
                    title = titleHint,
                    cues = snapshotCues,
                    translated = snapshotTranslated,
                    totalCount = total,
                )
            }
        }

        try {
            publishStatus(running = true)
            if (translated.isNotEmpty()) publish()

            var consecutiveErrors = 0
            var concurrency = AiBatchPlanner.MAX_CONCURRENCY
            while (isActive && stillSelected()) {
                if (plan.isLiveEmbedded) {
                    val fresh = loadEmbeddedMobileCues((plan.source as AiSubtitleSource.BuiltIn).track)
                    val existingKeys = cues.mapTo(HashSet(cues.size)) { it.key }
                    if (fresh.any { it.key !in existingKeys }) {
                        cues = (cues + fresh).distinctBy { it.key }.sortedBy { it.startMs }
                    }
                }
                val positionMs = playbackSnapshot.positionMs.coerceAtLeast(0L)
                val isDone: (Int) -> Boolean = { translated[cues[it].key] != null }
                val batches = AiBatchPlanner.plan(cues, isDone, positionMs, plan.mode)
                val nextBatch = batches.firstOrNull()
                val shouldWait = nextBatch == null || (
                    plan.mode == AiTranslationMode.WINDOWED &&
                        cues[nextBatch.indices.first()].startMs > positionMs + WINDOW_PREFETCH_MS
                    )
                if (shouldWait) {
                    if (dirty) publish()
                    if (translated.size > lastUploadedCount) {
                        lastUploadedCount = translated.size
                        triggerCloudUpload()
                    }
                    if (!plan.isLiveEmbedded && plan.mode == AiTranslationMode.FULL && nextBatch == null) {
                        publishStatus(running = false)
                        break
                    }
                    publishStatus(running = false)
                    delay(IDLE_POLL_MS)
                    continue
                }
                publishStatus(running = true)
                try {
                    val snapshot = cues
                    AiBatchPlanner.translateNextGroup(
                        batches = batches,
                        concurrency = concurrency,
                        translate = { batch ->
                            val after = batch.indices.last() + 1
                            val following = snapshot.subList(after, minOf(snapshot.size, after + AiBatchPlanner.CONTEXT_LINES))
                            mobileAiClient.translate(
                                config,
                                AiTranslationRequest(
                                    lines = batch.indices.map { snapshot[it].text },
                                    contextLines = batch.contextIndices.map { snapshot[it].text },
                                    targetLanguage = plan.target,
                                    sourceLanguageHint = plan.source.languageHint,
                                    titleHint = titleHint,
                                    followingContext = following.map { it.text },
                                )
                            )
                        },
                        commit = { batch, lines ->
                            if (!stillSelected()) throw CancellationException("Subtitle changed")
                            batch.indices.forEachIndexed { i, cueIndex ->
                                translated[snapshot[cueIndex].key] = lines[i].trim()
                            }
                            dirty = true
                            publish()
                            publishStatus(running = true)
                            withContext(Dispatchers.Default) {
                                runCatching { AiSubtitleCache.save(plan.cacheKey, plan.target.code, plan.modelId, translated) }
                            }
                        },
                    )
                    consecutiveErrors = 0
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // Back off to one request after a failed group, including provider rate limits.
                    concurrency = 1
                    val code = (e as? AiTranslationException)?.httpCode
                    val permanent = code != null && code in 400..499 && code != 408 && code != 429
                    consecutiveErrors = if (permanent) MAX_CONSECUTIVE_ERRORS else consecutiveErrors + 1
                    publishStatus(running = consecutiveErrors < MAX_CONSECUTIVE_ERRORS, error = e.message)
                    if (consecutiveErrors >= MAX_CONSECUTIVE_ERRORS) break
                    delay(ERROR_BACKOFF_MS * consecutiveErrors)
                }
            }
            if (dirty && stillSelected()) publish()
        } finally {
            if (translated.size > lastUploadedCount) {
                lastUploadedCount = translated.size
                triggerCloudUpload()
            }
        }
    }
}

private const val WINDOW_PREFETCH_MS = 75_000L
private const val IDLE_POLL_MS = 2_000L
private const val ERROR_BACKOFF_MS = 3_000L
private const val MAX_CONSECUTIVE_ERRORS = 4
