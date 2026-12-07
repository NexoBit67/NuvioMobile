package com.nuvio.app.features.aisubtitles

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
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
}
