package com.nuvio.app.features.aisubtitles

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class AiSubtitleSettings(
    val enabled: Boolean = false,
    val provider: AiProvider = AiProvider.GEMINI,
    val modelId: String = AiSubtitleModels.defaultModelFor(AiProvider.GEMINI),
    val customBaseUrl: String = "",
    val targetLanguage: String = AiSubtitleModels.AUTO_LANGUAGE,
    val mode: AiTranslationMode = AiTranslationMode.FULL,
    val providersWithKey: Set<AiProvider> = emptySet(),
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
    private const val KEY_PROVIDER = "ai_sub_provider"
    private const val KEY_MODEL_PREFIX = "ai_sub_model_"
    private const val KEY_CUSTOM_BASE_URL = "ai_sub_custom_base_url"
    private const val KEY_TARGET_LANGUAGE = "ai_sub_target_language"
    private const val KEY_MODE = "ai_sub_mode"
    private const val KEY_SECRET_PREFIX = "ai_sub_key_"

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
        _settings.value = AiSubtitleSettings(
            enabled = s.getBoolean(KEY_ENABLED, false),
            provider = provider,
            modelId = s.getString(KEY_MODEL_PREFIX + provider.id)
                ?: AiSubtitleModels.defaultModelFor(provider),
            customBaseUrl = s.getString(KEY_CUSTOM_BASE_URL).orEmpty(),
            targetLanguage = s.getString(KEY_TARGET_LANGUAGE) ?: AiSubtitleModels.AUTO_LANGUAGE,
            mode = AiTranslationMode.fromId(s.getString(KEY_MODE)),
            providersWithKey = withKey,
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
