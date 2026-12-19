package com.nuvio.app.features.aisubtitles

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class AiSubtitleTranslationTest {

    @Test
    fun costEstimator_calculatesTokensAndFormatsUsd() {
        val lines = List(500) { "Hello there, how are you doing today?" }
        val est = AiCostEstimator.estimate(lines, AiProvider.GEMINI, "gemini-2.5-flash-lite", "he")
        assertEquals(500, est.cueCount)
        assertTrue(est.inputTokens > 5_000)
        assertTrue(est.outputTokens > est.inputTokens)
        assertTrue(est.costUsd > 0.0 && est.costUsd < 0.05)
        assertEquals("$0.00", AiCostEstimator.formatUsd(0.0))
        assertEquals("< $0.01", AiCostEstimator.formatUsd(0.003))
        assertEquals("$0.12", AiCostEstimator.formatUsd(0.123))
    }

    @Test
    fun rtlFormatter_prefixesHebrewLinesOnly() {
        assertEquals("\u200Fשלום!\n\u200Fמה קורה?", AiRtlFormatter.format("שלום!\nמה קורה?", "he"))
        assertEquals("Hello!", AiRtlFormatter.format("Hello!", "en"))
    }

    @Test
    fun batchPlanner_prioritizesPlayheadAndRespectsWindowedMode() {
        val cues = List(80) { i ->
            AiSourceCue(startMs = i * 5_000L, endMs = i * 5_000L + 4_000L, text = "Line $i")
        }
        val full = AiBatchPlanner.plan(cues, isDone = { false }, positionMs = 200_000L, mode = AiTranslationMode.FULL)
        assertEquals(39, full.first().indices.first())
        assertEquals(AiBatchPlanner.FIRST_BATCH_SIZE, full.first().indices.size)
        assertEquals(listOf(36, 37, 38), full.first().contextIndices)
        assertEquals(80, full.sumOf { it.indices.size })

        val windowed = AiBatchPlanner.plan(
            cues,
            isDone = { false },
            positionMs = 200_000L,
            mode = AiTranslationMode.WINDOWED,
            windowMs = 60_000L,
        )
        assertTrue(windowed.all { b -> b.indices.all { cues[it].startMs <= 260_000L } })
        assertFalse(windowed.any { b -> b.indices.any { it < 39 } })
    }

    @Test
    fun parallelGroups_prioritizePlaybackAndDoNotRepeatTheStartupBatch() = runTest {
        val cues = List(500) { AiSourceCue(it * 2000L, it * 2000L + 1800, "Line $it") }
        val committed = mutableListOf<Int>()
        val sizes = mutableListOf<Int>()
        var active = 0
        var peak = 0
        while (committed.size < cues.size) {
            val batches = AiBatchPlanner.plan(cues, { it in committed }, 0, AiTranslationMode.FULL)
            assertTrue(batches.isNotEmpty())
            AiBatchPlanner.translateNextGroup(
                batches, concurrency = 10,
                translate = { batch ->
                    active++
                    peak = maxOf(peak, active)
                    delay(1000L - batch.indices.first()) // Later chunks finish earlier.
                    active--
                    batch.indices.map { "Translation $it" }
                },
                commit = { batch, lines ->
                    assertEquals(batch.indices.map { "Translation $it" }, lines)
                    sizes += batch.indices.size
                    committed += batch.indices
                }
            )
        }
        assertEquals(4, peak)
        assertEquals(cues.indices.toList(), committed)
        assertEquals(AiBatchPlanner.FIRST_BATCH_SIZE, sizes.first())
        assertTrue(sizes.drop(1).dropLast(1).all { it == AiBatchPlanner.BATCH_SIZE })
        assertEquals(12, sizes.size)
    }

    @Test
    fun failedGroup_preservesSuccessfulTranslationsAndSkipsThemOnRetry() = runTest {
        val cues = List(90) { AiSourceCue(it * 1000L, it * 1000L + 900, "Line $it") }
        val done = mutableSetOf<Int>()
        fun plan() = AiBatchPlanner.plan(cues, { it in done }, 0, AiTranslationMode.FULL)
        val first = plan().first()
        val error = runCatching {
            AiBatchPlanner.translateNextGroup(
                plan(), concurrency = 4,
                translate = { batch ->
                    if (batch == first) throw AiTranslationException("Rate limited", 429)
                    batch.indices.map { "Translation $it" }
                },
                commit = { batch, _ -> done.addAll(batch.indices) }
            )
        }.exceptionOrNull()
        assertEquals(429, (error as AiTranslationException).httpCode)
        assertEquals(listOf(first), plan())
    }

    @Test
    fun incompleteReplies_areNotPaddedWithSourceDialogue() = runTest {
        var calls = 0
        val engine = MockEngine {
            calls++
            respond(
                """{"choices":[{"message":{"content":"[\"Only one\"]"}}]}""",
                HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json")
            )
        }
        val http = HttpClient(engine)
        try {
            val request = AiTranslationRequest(
                listOf("A", "B"), listOf("Before"), AiSubtitleModels.resolveTargetLanguage("he", null),
                "en", null, listOf("After")
            )
            val config = AiClientConfig(AiProvider.OPENAI, "test", "test", "https://mock.local/v1")
            assertFailsWith<AiTranslationException> { AiTranslationClient(http).translate(config, request) }
            assertEquals(3, calls)
            val body = AiTranslationClient.buildUserPrompt(request)
            assertTrue(body.contains("Before") && body.contains("After"))
        } finally {
            http.close()
        }
    }

    @Test
    fun parseTranslationArray_handlesFencedAndWrappedJson() {
        assertEquals(
            listOf("שלום", "עולם"),
            AiTranslationClient.parseTranslationArray("```json\n[\"שלום\", \"עולם\"]\n```")
        )
        assertEquals(
            listOf("אחד", "שתיים"),
            AiTranslationClient.parseTranslationArray("""{"translations":["אחד","שתיים"]}""")
        )
    }

    @Test
    fun translationClient_supportsGeminiOpenAiAndAnthropic() = runTest {
        val seenPaths = mutableListOf<String>()
        val engine = MockEngine { req ->
            seenPaths += req.url.encodedPath
            val body = when {
                req.url.encodedPath.contains("generateContent") ->
                    """{"candidates":[{"content":{"parts":[{"text":"[\"שלום\",\"להתראות\"]"}]}}]}"""
                req.url.encodedPath.endsWith("/messages") ->
                    """{"content":[{"type":"text","text":"[\"שלום\",\"להתראות\"]"}]}"""
                else ->
                    """{"choices":[{"message":{"content":"[\"שלום\",\"להתראות\"]"}}]}"""
            }
            respond(body, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
        }
        val client = AiTranslationClient(HttpClient(engine))
        val target = AiSubtitleModels.resolveTargetLanguage("he", null)
        val req = AiTranslationRequest(
            lines = listOf("Hello", "Goodbye"),
            contextLines = listOf("Earlier"),
            targetLanguage = target,
            sourceLanguageHint = "en",
            titleHint = "Test Movie",
        )

        assertEquals(
            listOf("שלום", "להתראות"),
            client.translate(AiClientConfig(AiProvider.GEMINI, "k1", "gemini-2.5-flash-lite", "https://mock.local/v1"), req)
        )
        assertEquals(
            listOf("שלום", "להתראות"),
            client.translate(AiClientConfig(AiProvider.OPENAI, "k2", "gpt-4o-mini", "https://mock.local/v1"), req)
        )
        assertEquals(
            listOf("שלום", "להתראות"),
            client.translate(AiClientConfig(AiProvider.ANTHROPIC, "k3", "claude-3-5-haiku-latest", "https://mock.local/v1"), req)
        )
        assertEquals(3, seenPaths.size)
    }

    @OptIn(ExperimentalEncodingApi::class)
    @Test
    fun encryptedVault_roundtripAndInvalidIvRejection() {
        val payload = """{"v":1,"provider":"gemini","apiKeys":{"gemini":"secret-key-123"}}"""
        val envelope = AiSubtitleEncryptedVault.encryptEnvelopePure(payload, "my-pin-2026")
        val decrypted = AiSubtitleEncryptedVault.decryptEnvelopePure(envelope, "my-pin-2026")
        assertEquals(payload, decrypted)

        // Wrong PIN fails authentication tag check
        assertFailsWith<IllegalStateException> {
            AiSubtitleEncryptedVault.decryptEnvelopePure(envelope, "wrong-pin")
        }

        // Invalid IV length (not 12 bytes) is rejected
        val badIvEnvelope = buildJsonObject {
            envelope.forEach { (k, v) -> put(k, v) }
            put("iv", Base64.encode(ByteArray(8) { 1 }))
        }
        assertFailsWith<IllegalArgumentException> {
            AiSubtitleEncryptedVault.decryptEnvelopePure(badIvEnvelope, "my-pin-2026")
        }

        // Unsupported algorithm is rejected
        val badAlgEnvelope = buildJsonObject {
            envelope.forEach { (k, v) -> put(k, v) }
            put("alg", "AES-128-CBC")
        }
        assertFailsWith<IllegalArgumentException> {
            AiSubtitleEncryptedVault.decryptEnvelopePure(badAlgEnvelope, "my-pin-2026")
        }
    }

    @Test
    fun selectTopLatestModels_rejectsNegativeOpenRouterPricesAndKeepsBareOSeries() {
        val openRouterJson = """
            {
              "data": [
                {"id": "vendor/dynamic-model", "name": "Dynamic", "created": 200, "pricing": {"prompt": "-1", "completion": "-1"}},
                {"id": "vendor/free-model", "name": "Free", "created": 100, "pricing": {"prompt": "0", "completion": "0"}}
              ]
            }
        """.trimIndent()
        val orModels = AiSubtitleModels.selectTopLatestModels(AiProvider.OPENROUTER, openRouterJson, limit = 10)
        assertEquals(2, orModels.size)
        assertTrue(orModels[0].inputPerMillion >= 0.0)
        assertTrue(orModels[0].outputPerMillion >= 0.0)
        assertEquals(0.50, orModels[0].inputPerMillion)
        assertEquals(2.0, orModels[0].outputPerMillion)
        assertEquals(0.0, orModels[1].inputPerMillion)
        assertEquals(0.0, orModels[1].outputPerMillion)

        val openAiJson = """
            {
              "data": [
                {"id": "o1", "created": 100},
                {"id": "o3", "created": 200},
                {"id": "o4", "created": 300},
                {"id": "o4-mini", "created": 400},
                {"id": "omni-moderation-latest", "created": 500}
              ]
            }
        """.trimIndent()
        val oaModels = AiSubtitleModels.selectTopLatestModels(AiProvider.OPENAI, openAiJson, limit = 10)
        val oaIds = oaModels.map { it.id }.toSet()
        assertTrue("o1" in oaIds)
        assertTrue("o3" in oaIds)
        assertTrue("o4" in oaIds)
        assertTrue("o4-mini" in oaIds)
        assertFalse("omni-moderation-latest" in oaIds)
    }

    @Test
    fun simultaneousCues_preserveDistinctKeys() {
        val cueA = AiSourceCue(startMs = 10_000L, endMs = 12_000L, text = "Speaker A")
        val cueB = AiSourceCue(startMs = 10_000L, endMs = 12_000L, text = "Speaker B")
        assertNotEquals(cueA.key, cueB.key)

        val translated = mapOf(
            cueA.key to "דובר א",
            cueB.key to "דובר ב",
        )
        val srt = AiBatchPlanner.buildSrt(listOf(cueA, cueB), translated)
        assertTrue(srt.contains("דובר א"))
        assertTrue(srt.contains("דובר ב"))
    }

    @Test
    fun subtitleModels_normalizesIso6392AndDetectsRtl() {
        assertEquals("fa", AiSubtitleModels.normalizeLanguageCode("fas"))
        assertEquals("fa", AiSubtitleModels.normalizeLanguageCode("per"))
        assertEquals("es", AiSubtitleModels.normalizeLanguageCode("spa"))
        assertEquals("de", AiSubtitleModels.normalizeLanguageCode("deu"))
        assertEquals("de", AiSubtitleModels.normalizeLanguageCode("ger"))
        assertEquals("fr", AiSubtitleModels.normalizeLanguageCode("fra"))
        assertEquals("fr", AiSubtitleModels.normalizeLanguageCode("fre"))
        assertEquals("ur", AiSubtitleModels.normalizeLanguageCode("urd"))
        assertEquals("yi", AiSubtitleModels.normalizeLanguageCode("yid"))
        assertEquals("ja", AiSubtitleModels.normalizeLanguageCode("jpn"))
        assertEquals("ko", AiSubtitleModels.normalizeLanguageCode("kor"))
        assertEquals("zh", AiSubtitleModels.normalizeLanguageCode("zho"))

        assertTrue(AiSubtitleModels.isRtl("fas"))
        assertTrue(AiSubtitleModels.isRtl("per"))
        assertTrue(AiSubtitleModels.isRtl("urd"))
        assertTrue(AiSubtitleModels.isRtl("yid"))
        assertTrue(AiSubtitleModels.isRtl("heb"))
        assertFalse(AiSubtitleModels.isRtl("spa"))
        assertFalse(AiSubtitleModels.isRtl("deu"))
    }

    @Test
    fun parseTranslationArray_ignoresLeadingBracketedProse() {
        val reply = "Note [1]: translated subtitles:\n[\"שלום\", \"עולם\"]"
        assertEquals(listOf("שלום", "עולם"), AiTranslationClient.parseTranslationArray(reply))
    }

    @Test
    fun translationClient_skipsGeminiThoughtsAndDisablesJsonMimeOnTestConnection() = runTest {
        var lastBody = ""
        var lastPath = ""
        val engine = MockEngine { req ->
            lastPath = req.url.encodedPath
            lastBody = req.body.toByteArray().decodeToString()
            val body = if (lastBody.contains("Say OK")) {
                """{"candidates":[{"content":{"parts":[{"thought":true,"text":"thinking..."},{"text":"OK"}]}}]}"""
            } else {
                """{"candidates":[{"content":{"parts":[{"thought":true,"text":"[\"wrong\"]"},{"text":"[\"שלום\"]"}]}}]}"""
            }
            respond(body, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
        }
        val client = AiTranslationClient(HttpClient(engine))
        val cfg = AiClientConfig(AiProvider.GEMINI, "k1", "models/gemini-2.5-flash", "https://mock.local/v1beta")

        val testRes = client.testConnection(cfg)
        assertTrue(testRes.isSuccess)
        assertEquals("OK", testRes.getOrNull())
        assertFalse(lastBody.contains("responseMimeType"))
        assertEquals("/v1beta/models/gemini-2.5-flash:generateContent", lastPath)

        val target = AiSubtitleModels.resolveTargetLanguage("he", null)
        val req = AiTranslationRequest(listOf("Hello"), emptyList(), target, "en", null)
        assertEquals(listOf("שלום"), client.translate(cfg, req))
        assertTrue(lastBody.contains("responseMimeType"))
        assertFalse(AiTranslationClient.supportsCustomTemperature("gpt-6-mini"))
    }
}
