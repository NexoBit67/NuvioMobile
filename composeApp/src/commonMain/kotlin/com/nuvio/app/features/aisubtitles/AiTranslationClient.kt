package com.nuvio.app.features.aisubtitles

import com.nuvio.app.core.network.createAiHttpClient
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

class AiTranslationException(message: String, val httpCode: Int? = null, cause: Throwable? = null) :
    Exception(message, cause)

data class AiClientConfig(
    val provider: AiProvider,
    val apiKey: String,
    val modelId: String,
    val baseUrl: String,
)

data class AiTranslationRequest(
    val lines: List<String>,
    val contextLines: List<String>,
    val targetLanguage: AiTargetLanguage,
    val sourceLanguageHint: String?,
    val titleHint: String?,
    val followingContext: List<String> = emptyList(),
)

/** Multi-provider Ktor client shared across Android and iOS. */
class AiTranslationClient(
    private val httpClient: HttpClient = sharedHttpClient,
) {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    suspend fun translate(config: AiClientConfig, request: AiTranslationRequest): List<String> {
        if (request.lines.isEmpty()) return emptyList()
        val system = buildSystemPrompt(request)
        val user = buildUserPrompt(request)
        var lastError: Exception? = null
        repeat(MAX_ATTEMPTS) { attempt ->
            try {
                val raw = complete(config, system, user, expectJson = true)
                val parsed = parseTranslationArray(raw)
                if (parsed.size == request.lines.size && parsed.none { it.isBlank() }) return parsed
                // Never pad or truncate. A single missing line would shift the remaining dialogue.
                lastError = AiTranslationException("Expected " + request.lines.size + " non-empty translations, got " + parsed.count { it.isNotBlank() })
            } catch (e: AiTranslationException) {
                lastError = e
                val retryable = e.httpCode == null || e.httpCode in RETRYABLE_CODES
                if (!retryable) throw e
            }
            if (attempt < MAX_ATTEMPTS - 1) {
                delay(RETRY_DELAY_MS * (attempt + 1))
            }
        }
        throw lastError ?: AiTranslationException("Translation failed")
    }

    suspend fun testConnection(config: AiClientConfig): Result<String> = try {
        val reply = complete(
            config = config,
            system = "Reply with the single word OK.",
            user = "Say OK",
            expectJson = false,
        ).trim().take(40)
        Result.success(reply)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) {
        Result.failure(e)
    }

    suspend fun fetchLatestModels(config: AiClientConfig, limit: Int = 4): Result<List<AiModelPreset>> = try {
        val base = config.baseUrl.trimEnd('/')
        val url = if (config.provider == AiProvider.GEMINI) "$base/models?pageSize=1000" else "$base/models"
        val response = httpClient.get(url) {
            when (config.provider) {
                AiProvider.GEMINI -> header("x-goog-api-key", config.apiKey)
                AiProvider.ANTHROPIC -> {
                    header("x-api-key", config.apiKey)
                    header("anthropic-version", "2023-06-01")
                }
                else -> header("Authorization", "Bearer ${config.apiKey}")
            }
        }
        val body = response.bodyAsText()
        if (!response.status.isSuccess()) {
            throw AiTranslationException(
                "HTTP ${response.status.value}: ${extractErrorMessage(body)}",
                httpCode = response.status.value
            )
        }
        val models = AiSubtitleModels.selectTopLatestModels(config.provider, body, limit)
        if (models.isEmpty()) throw AiTranslationException("No compatible text models returned")
        Result.success(models)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) {
        Result.failure(e)
    }

    private suspend fun complete(
        config: AiClientConfig,
        system: String,
        user: String,
        expectJson: Boolean = true,
    ): String {
        val useTemperature = supportsCustomTemperature(config.modelId)
        return try {
            executeComplete(config, system, user, includeTemperature = useTemperature, expectJson = expectJson)
        } catch (e: AiTranslationException) {
            if (useTemperature && isUnsupportedTemperatureError(e)) {
                executeComplete(config, system, user, includeTemperature = false, expectJson = expectJson)
            } else {
                throw e
            }
        }
    }

    private suspend fun executeComplete(
        config: AiClientConfig,
        system: String,
        user: String,
        includeTemperature: Boolean,
        expectJson: Boolean,
    ): String {
        val base = config.baseUrl.trimEnd('/')
        val (statusCode, isSuccess, body) = try {
            val response = when (config.provider) {
                AiProvider.GEMINI -> {
                    val modelId = config.modelId.trim().removePrefix("models/")
                    val payload = buildJsonObject {
                        putJsonObject("systemInstruction") {
                            putJsonArray("parts") { add(buildJsonObject { put("text", system) }) }
                        }
                        putJsonArray("contents") {
                            add(buildJsonObject {
                                put("role", "user")
                                putJsonArray("parts") { add(buildJsonObject { put("text", user) }) }
                            })
                        }
                        putJsonObject("generationConfig") {
                            if (includeTemperature) put("temperature", 0.2)
                            if (expectJson) put("responseMimeType", "application/json")
                        }
                    }
                    httpClient.post("$base/models/$modelId:generateContent") {
                        header("x-goog-api-key", config.apiKey)
                        contentType(ContentType.Application.Json)
                        setBody(payload.toString())
                    }
                }
                AiProvider.ANTHROPIC -> {
                    val payload = buildJsonObject {
                        put("model", config.modelId)
                        put("max_tokens", 8192)
                        if (includeTemperature) put("temperature", 0.2)
                        put("system", system)
                        putJsonArray("messages") {
                            add(buildJsonObject { put("role", "user"); put("content", user) })
                        }
                    }
                    httpClient.post("$base/messages") {
                        header("x-api-key", config.apiKey)
                        header("anthropic-version", "2023-06-01")
                        contentType(ContentType.Application.Json)
                        setBody(payload.toString())
                    }
                }
                AiProvider.OPENAI, AiProvider.OPENROUTER, AiProvider.CUSTOM -> {
                    val payload = buildJsonObject {
                        put("model", config.modelId)
                        if (includeTemperature) put("temperature", 0.2)
                        putJsonArray("messages") {
                            add(buildJsonObject { put("role", "system"); put("content", system) })
                            add(buildJsonObject { put("role", "user"); put("content", user) })
                        }
                    }
                    httpClient.post("$base/chat/completions") {
                        header("Authorization", "Bearer ${config.apiKey}")
                        if (config.provider == AiProvider.OPENROUTER) {
                            header("HTTP-Referer", "https://nuvio.tv")
                            header("X-Title", "Nuvio")
                        }
                        contentType(ContentType.Application.Json)
                        setBody(payload.toString())
                    }
                }
            }
            Triple(response.status.value, response.status.isSuccess(), response.bodyAsText())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw AiTranslationException("Network error: ${e.message}", cause = e)
        }
        if (!isSuccess) {
            throw AiTranslationException(
                "HTTP $statusCode: ${extractErrorMessage(body)}",
                httpCode = statusCode
            )
        }
        return extractReplyText(config.provider, body)
    }

    private fun extractReplyText(provider: AiProvider, body: String): String {
        val root = try {
            json.parseToJsonElement(body).jsonObject
        } catch (e: Exception) {
            throw AiTranslationException("Invalid response from provider", cause = e)
        }
        val text = try {
            when (provider) {
                AiProvider.GEMINI -> root["candidates"]!!.jsonArray[0].jsonObject["content"]!!
                    .jsonObject["parts"]!!.jsonArray
                    .filter { it.jsonObject["thought"]?.jsonPrimitive?.booleanOrNull != true }
                    .joinToString("") { it.jsonObject["text"]?.jsonPrimitive?.contentOrNull.orEmpty() }
                AiProvider.ANTHROPIC -> root["content"]!!.jsonArray
                    .filter { it.jsonObject["type"]?.jsonPrimitive?.contentOrNull == "text" }
                    .joinToString("") { it.jsonObject["text"]?.jsonPrimitive?.contentOrNull.orEmpty() }
                else -> root["choices"]!!.jsonArray[0].jsonObject["message"]!!
                    .jsonObject["content"]?.jsonPrimitive?.contentOrNull.orEmpty()
            }
        } catch (e: Exception) {
            throw AiTranslationException("Unexpected response format", cause = e)
        }
        if (text.isBlank()) throw AiTranslationException("Empty reply from model")
        return text
    }

    private fun extractErrorMessage(body: String): String = runCatching {
        val root = json.parseToJsonElement(body)
        val error = (root as? JsonObject)?.get("error")
        when (error) {
            is JsonObject -> error["message"]?.jsonPrimitive?.contentOrNull
            is JsonPrimitive -> error.contentOrNull
            else -> null
        } ?: body.take(200)
    }.getOrDefault(body.take(200))

    companion object {
        private const val MAX_ATTEMPTS = 3
        private const val RETRY_DELAY_MS = 1_200L
        private val RETRYABLE_CODES = setOf(408, 429, 500, 502, 503, 504, 529)
        private val FIXED_TEMPERATURE_PREFIXES = listOf("gpt-5", "gpt-6", "o1", "o3", "o4")

        internal fun supportsCustomTemperature(modelId: String): Boolean {
            val normalized = modelId.trim().lowercase()
            if (normalized.isEmpty()) return true
            val bare = normalized.substringAfterLast('/')
            return FIXED_TEMPERATURE_PREFIXES.none { prefix ->
                bare == prefix ||
                    (bare.startsWith(prefix) && bare[prefix.length] in charArrayOf('.', '-', '_'))
            }
        }

        internal fun isUnsupportedTemperatureError(error: AiTranslationException): Boolean =
            error.httpCode == 400 && error.message?.contains("temperature", ignoreCase = true) == true

        private val sharedHttpClient: HttpClient by lazy { createAiHttpClient() }

        internal fun buildSystemPrompt(request: AiTranslationRequest): String = buildString {
            append("You are a professional subtitle translator. Translate each subtitle line into ")
            append(request.targetLanguage.englishName)
            append(". Keep the meaning, tone, slang and names natural for viewers; keep lines short and readable. ")
            append("Preserve line breaks (\\n) inside a line. Do not merge, split, reorder or skip lines. ")
            append("Use the surrounding dialogue for consistent names, gender and tone. Do not translate context lines. ")
            append("Reply ONLY with a JSON array of strings, exactly one translated string per input line, in order.")
        }

        internal fun buildUserPrompt(request: AiTranslationRequest): String {
            val payload = buildJsonObject {
                request.titleHint?.takeIf { it.isNotBlank() }?.let { put("title", it) }
                request.sourceLanguageHint?.takeIf { it.isNotBlank() }?.let { put("source_language", it) }
                put("target_language", request.targetLanguage.englishName)
                if (request.contextLines.isNotEmpty()) {
                    put("previous_context_do_not_translate", JsonArray(request.contextLines.map(::JsonPrimitive)))
                }
                if (request.followingContext.isNotEmpty()) {
                    put("following_context_do_not_translate", JsonArray(request.followingContext.map(::JsonPrimitive)))
                }
                put("count", request.lines.size)
                put("lines", JsonArray(request.lines.map(::JsonPrimitive)))
            }
            return payload.toString()
        }

        internal fun parseTranslationArray(raw: String): List<String> {
            val json = Json { isLenient = true }
            var text = raw.trim()
            val fence = Regex("```(?:json)?\\s*([\\s\\S]*?)```").find(text)
            if (fence != null) text = fence.groupValues[1].trim()

            fun extractArray(element: JsonElement): JsonArray? = when (element) {
                is JsonArray -> element
                is JsonObject -> element.values.firstOrNull { it is JsonArray } as? JsonArray
                else -> null
            }

            fun tryParseArray(candidate: String): JsonArray? = runCatching {
                extractArray(json.parseToJsonElement(candidate))
            }.getOrNull()

            val array: JsonArray = tryParseArray(text)
                ?: extractBalancedJsonCandidates(text).asReversed().firstNotNullOfOrNull(::tryParseArray)
                ?: run {
                    val lastClose = text.lastIndexOf(']')
                    if (lastClose <= 0) {
                        null
                    } else {
                        var found: JsonArray? = null
                        var idx = text.lastIndexOf('[', lastClose)
                        while (idx >= 0 && found == null) {
                            found = tryParseArray(text.substring(idx, lastClose + 1))
                            idx = text.lastIndexOf('[', idx - 1)
                        }
                        found
                    }
                }
                ?: throw AiTranslationException("Model reply is not JSON")

            return array.map { item ->
                when (item) {
                    is JsonPrimitive -> item.contentOrNull.orEmpty()
                    is JsonObject -> (item["text"] ?: item["translation"])
                        ?.let { (it as? JsonPrimitive)?.contentOrNull }.orEmpty()
                    else -> ""
                }
            }
        }

        private fun extractBalancedJsonCandidates(text: String): List<String> {
            val results = mutableListOf<String>()
            var depth = 0
            var start = -1
            var inString = false
            var escaped = false
            for (i in text.indices) {
                val c = text[i]
                if (inString) {
                    if (escaped) {
                        escaped = false
                    } else if (c == '\\') {
                        escaped = true
                    } else if (c == '"') {
                        inString = false
                    }
                    continue
                }
                when (c) {
                    '"' -> if (depth > 0) inString = true
                    '[', '{' -> {
                        if (depth == 0) start = i
                        depth++
                    }
                    ']', '}' -> {
                        if (depth > 0) {
                            depth--
                            if (depth == 0 && start >= 0) {
                                results += text.substring(start, i + 1)
                                start = -1
                            }
                        }
                    }
                }
            }
            return results
        }
    }
}
