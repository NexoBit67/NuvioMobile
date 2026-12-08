package com.nuvio.app.features.aisubtitles

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class AiSubtitleSettings(
    val enabled: Boolean = false,
    val cloudUploadEnabled: Boolean = true,
    val provider: AiProvider = AiProvider.GEMINI,
    val modelId: String = AiSubtitleModels.defaultModelFor(AiProvider.GEMINI),
    val customBaseUrl: String = "",
    val targetLanguage: String = AiSubtitleModels.AUTO_LANGUAGE,
    val mode: AiTranslationMode = AiTranslationMode.FULL,
    val providersWithKey: Set<AiProvider> = emptySet(),
    val favoriteModels: List<String> = emptyList(),
    val liveModels: List<AiModelPreset> = emptyList(),
) {
    val hasKeyForProvider: Boolean get() = provider in providersWithKey
    val isReady: Boolean
        get() = enabled && provider in providersWithKey && modelId.isNotBlank() &&
            (provider != AiProvider.CUSTOM || customBaseUrl.isNotBlank())
}

/** Platform storage callbacks injected on Android & iOS (device-local, never cloud-synced). */
internal interface AiSubtitlePlatformStorage {
    fun getBoolean(key: String, default: Boolean): Boolean
    fun putBoolean(key: String, value: Boolean)
    fun getString(key: String): String?
    fun putString(key: String, value: String?)
    fun getSecret(key: String): String?
    fun putSecret(key: String, value: String?)
    fun hasSecret(key: String): Boolean
    fun readCacheFile(name: String): String?
    fun writeCacheFile(name: String, content: String)
    fun clearCacheFiles(): Int
    /** Writes a temporary UTF-8 .srt file and returns its `file://` URI for the player engine. */
    fun writeTempSubtitleFile(name: String, srtContent: String): String?
}

/**
 * Device-local AI subtitle settings repository.
 * Kept outside PlayerSettingsRepository & ProfileSettingsSync so API keys never leave the device
 * and survive Nuvio account sign-out.
 */
internal object AiSubtitlePreferencesRepository {
    private const val KEY_ENABLED = "ai_sub_enabled"
    private const val KEY_CLOUD_UPLOAD = "ai_sub_cloud_upload_enabled"
    private const val KEY_PROVIDER = "ai_sub_provider"
    private const val KEY_MODEL_PREFIX = "ai_sub_model_"
    private const val KEY_CUSTOM_BASE_URL = "ai_sub_custom_base_url"
    private const val KEY_TARGET_LANGUAGE = "ai_sub_target_language"
    private const val KEY_MODE = "ai_sub_mode"
    private const val KEY_SECRET_PREFIX = "ai_sub_key_"
    private const val KEY_FAVORITES_PREFIX = "ai_sub_favorites_"
    private const val KEY_LIVE_MODELS_PREFIX = "ai_sub_live_models_"

    private var storage: AiSubtitlePlatformStorage? = null
    private var loaded = false

    private val _settings = MutableStateFlow(AiSubtitleSettings())
    val settings: StateFlow<AiSubtitleSettings> = _settings.asStateFlow()

    fun installStorage(platformStorage: AiSubtitlePlatformStorage) {
        storage = platformStorage
        loaded = false
        ensureLoaded()
    }

    internal fun platformStorage(): AiSubtitlePlatformStorage? = storage

    fun ensureLoaded() {
        if (loaded) return
        loaded = true
        reload()
    }

    private fun reload() {
        val s = storage ?: return
        val provider = AiProvider.fromId(s.getString(KEY_PROVIDER))
        val withKey = AiProvider.entries.filter { s.hasSecret(KEY_SECRET_PREFIX + it.id) }.toSet()
        val favs = s.getString(KEY_FAVORITES_PREFIX + provider.id)
            .orEmpty()
            .split('\n')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinctBy { it.lowercase() }
        val live = s.getString(KEY_LIVE_MODELS_PREFIX + provider.id)
            .orEmpty()
            .split('\n')
            .mapNotNull { line ->
                val parts = line.split('\t')
                if (parts.size < 4 || parts[0].isBlank()) null
                else AiModelPreset(
                    provider = provider,
                    id = parts[0],
                    label = parts[1].ifBlank { parts[0] },
                    inputPerMillion = parts[2].toDoubleOrNull() ?: 0.50,
                    outputPerMillion = parts[3].toDoubleOrNull() ?: 2.0,
                )
            }
            .take(4)
        _settings.value = AiSubtitleSettings(
            enabled = s.getBoolean(KEY_ENABLED, false),
            cloudUploadEnabled = s.getBoolean(KEY_CLOUD_UPLOAD, true),
            provider = provider,
            modelId = s.getString(KEY_MODEL_PREFIX + provider.id)
                ?: AiSubtitleModels.defaultModelFor(provider),
            customBaseUrl = s.getString(KEY_CUSTOM_BASE_URL).orEmpty(),
            targetLanguage = s.getString(KEY_TARGET_LANGUAGE) ?: AiSubtitleModels.AUTO_LANGUAGE,
            mode = AiTranslationMode.fromId(s.getString(KEY_MODE)),
            providersWithKey = withKey,
            favoriteModels = favs,
            liveModels = live,
        )
    }

    fun current(): AiSubtitleSettings {
        ensureLoaded()
        return _settings.value
    }

    fun setEnabled(enabled: Boolean) {
        storage?.putBoolean(KEY_ENABLED, enabled)
        reload()
    }

    fun setCloudUploadEnabled(enabled: Boolean) {
        storage?.putBoolean(KEY_CLOUD_UPLOAD, enabled)
        reload()
    }

    fun setProvider(provider: AiProvider) {
        storage?.putString(KEY_PROVIDER, provider.id)
        reload()
    }

    fun setModel(modelId: String) {
        val provider = current().provider
        storage?.putString(KEY_MODEL_PREFIX + provider.id, modelId.trim())
        reload()
    }

    fun setCustomBaseUrl(url: String) {
        storage?.putString(KEY_CUSTOM_BASE_URL, url.trim().trimEnd('/'))
        reload()
    }

    fun setTargetLanguage(code: String) {
        storage?.putString(KEY_TARGET_LANGUAGE, code)
        reload()
    }

    fun setMode(mode: AiTranslationMode) {
        storage?.putString(KEY_MODE, mode.id)
        reload()
    }

    fun toggleFavoriteModel(modelId: String): Boolean {
        val trimmed = modelId.trim()
        if (trimmed.isEmpty()) return false
        val provider = current().provider
        val existing = current().favoriteModels
        val already = existing.any { it.equals(trimmed, ignoreCase = true) }
        val updated = if (already) {
            existing.filterNot { it.equals(trimmed, ignoreCase = true) }
        } else {
            (listOf(trimmed) + existing).take(12)
        }
        storage?.putString(KEY_FAVORITES_PREFIX + provider.id, updated.joinToString("\n"))
        reload()
        return !already
    }

    fun setLiveModels(provider: AiProvider, models: List<AiModelPreset>) {
        val encoded = models.take(4).joinToString("\n") {
            "${it.id}\t${it.label.replace('\t', ' ')}\t${it.inputPerMillion}\t${it.outputPerMillion}"
        }
        storage?.putString(KEY_LIVE_MODELS_PREFIX + provider.id, encoded)
        reload()
    }

    fun setApiKey(provider: AiProvider, apiKey: String?) {
        val trimmed = apiKey?.trim().orEmpty().ifEmpty { null }
        storage?.putSecret(KEY_SECRET_PREFIX + provider.id, trimmed)
        reload()
    }

    fun getApiKey(provider: AiProvider): String? =
        storage?.getSecret(KEY_SECRET_PREFIX + provider.id)

    fun baseUrlFor(settings: AiSubtitleSettings): String =
        if (settings.provider == AiProvider.CUSTOM) settings.customBaseUrl else settings.provider.defaultBaseUrl

    fun maskKey(key: String?): String {
        if (key.isNullOrBlank()) return ""
        return if (key.length <= 8) "••••" else key.take(4) + "••••" + key.takeLast(4)
    }
}
