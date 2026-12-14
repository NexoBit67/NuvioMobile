package com.nuvio.app.features.aisubtitles

import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class AiSubtitleSettings(
    val enabled: Boolean = false,
    val cloudUploadEnabled: Boolean = true,
    val jevRecommendationsEnabled: Boolean = true,
    val hasJevKey: Boolean = false,
    val provider: AiProvider = AiProvider.GEMINI,
    val modelId: String = AiSubtitleModels.defaultModelFor(AiProvider.GEMINI),
    val customBaseUrl: String = "",
    val targetLanguage: String = AiSubtitleModels.AUTO_LANGUAGE,
    val mode: AiTranslationMode = AiTranslationMode.FULL,
    val providersWithKey: Set<AiProvider> = emptySet(),
    val favoriteModels: List<String> = emptyList(),
    val liveModels: List<AiModelPreset> = emptyList(),
    val customPrices: Map<String, Pair<Double, Double>> = emptyMap(),
) {
    val hasKeyForProvider: Boolean get() = provider in providersWithKey
    val isReady: Boolean
        get() = enabled && provider in providersWithKey && modelId.isNotBlank() &&
            (provider != AiProvider.CUSTOM || customBaseUrl.isNotBlank())
}

internal expect fun platformSecureRandomBytes(size: Int): ByteArray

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
    /** Deletes temporary `ai_*.srt` live subtitle files except [keepFileName]. */
    fun clearTempSubtitleFiles(keepFileName: String? = null) {}
    /** Cryptographically secure random bytes backed by the platform CSPRNG. */
    fun secureRandomBytes(size: Int): ByteArray = platformSecureRandomBytes(size)
    /** Optional hardware-accelerated PBKDF2+AES-256-GCM vault envelope encryption/decryption. */
    fun encryptVaultEnvelope(plaintext: String, passphrase: String): String? = null
    fun decryptVaultEnvelope(envelopeJson: String, passphrase: String): String? = null
}

/**
 * Device-local AI subtitle settings repository.
 * Kept outside PlayerSettingsRepository & ProfileSettingsSync so API keys never leave the device
 * and survive Nuvio account sign-out.
 */
internal object AiSubtitlePreferencesRepository {
    private const val KEY_ENABLED = "ai_sub_enabled"
    private const val KEY_CLOUD_UPLOAD = "ai_sub_cloud_upload_enabled"
    private const val KEY_JEV_ENABLED = "jev_recommendations_enabled"
    private const val KEY_JEV_SECRET = "ai_sub_key_typesafe_jev"
    private const val KEY_PROVIDER = "ai_sub_provider"
    private const val KEY_MODEL_PREFIX = "ai_sub_model_"
    private const val KEY_CUSTOM_BASE_URL = "ai_sub_custom_base_url"
    private const val KEY_TARGET_LANGUAGE = "ai_sub_target_language"
    private const val KEY_MODE = "ai_sub_mode"
    private const val KEY_SECRET_PREFIX = "ai_sub_key_"
    private const val KEY_FAVORITES_PREFIX = "ai_sub_favorites_"
    private const val KEY_LIVE_MODELS_PREFIX = "ai_sub_live_models_"
    private const val KEY_CUSTOM_PRICES = "ai_sub_custom_prices"

    private val lock = SynchronizedObject()
    private var storage: AiSubtitlePlatformStorage? = null
    private var loaded = false

    private val _settings = MutableStateFlow(AiSubtitleSettings())
    val settings: StateFlow<AiSubtitleSettings> = _settings.asStateFlow()

    init {
        AiSubtitleModels.customPriceResolver = { provider, modelId ->
            _settings.value.customPrices[priceKey(provider, modelId)]
        }
        AiSubtitleModels.livePriceResolver = { provider, modelId ->
            val snap = _settings.value
            val liveList = if (snap.provider == provider) {
                snap.liveModels
            } else {
                synchronized(lock) { parseLiveModels(storage, provider) }
            }
            liveList.firstOrNull { it.id.equals(modelId, ignoreCase = true) }
                ?.let { it.inputPerMillion to it.outputPerMillion }
        }
    }

    private fun sanitizeTsvField(value: String): String =
        value.replace('\r', ' ').replace('\n', ' ').replace('\t', ' ').trim()

    fun priceKey(provider: AiProvider, modelId: String): String =
        "${provider.id}:${sanitizeTsvField(modelId).lowercase()}"

    fun installStorage(platformStorage: AiSubtitlePlatformStorage) {
        synchronized(lock) {
            storage = platformStorage
            loaded = false
            ensureLoadedLocked()
        }
    }

    internal fun platformStorage(): AiSubtitlePlatformStorage? = synchronized(lock) { storage }

    fun ensureLoaded() {
        synchronized(lock) {
            ensureLoadedLocked()
        }
    }

    private fun ensureLoadedLocked() {
        if (loaded) return
        loaded = true
        reloadLocked()
    }

    private fun parseLiveModels(s: AiSubtitlePlatformStorage?, provider: AiProvider): List<AiModelPreset> {
        if (s == null) return emptyList()
        return s.getString(KEY_LIVE_MODELS_PREFIX + provider.id)
            .orEmpty()
            .split('\n')
            .mapNotNull { line ->
                val parts = line.split('\t')
                if (parts.size < 4 || parts[0].isBlank()) null
                else AiModelPreset(
                    provider = provider,
                    id = parts[0],
                    label = parts[1].ifBlank { parts[0] },
                    inputPerMillion = parts[2].toDoubleOrNull()?.takeIf { it >= 0.0 } ?: 0.50,
                    outputPerMillion = parts[3].toDoubleOrNull()?.takeIf { it >= 0.0 } ?: 2.0,
                )
            }
            .take(40)
    }

    private fun reloadLocked() {
        val s = storage ?: return
        val provider = AiProvider.fromId(s.getString(KEY_PROVIDER))
        val withKey = AiProvider.entries.filter { s.hasSecret(KEY_SECRET_PREFIX + it.id) }.toSet()
        val favs = s.getString(KEY_FAVORITES_PREFIX + provider.id)
            .orEmpty()
            .split('\n')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinctBy { it.lowercase() }
        val live = parseLiveModels(s, provider)
        val prices = buildMap<String, Pair<Double, Double>> {
            s.getString(KEY_CUSTOM_PRICES).orEmpty().split('\n').forEach { line ->
                val parts = line.split('\t')
                if (parts.size >= 3 && parts[0].isNotBlank()) {
                    val inP = parts[1].toDoubleOrNull()
                    val outP = parts[2].toDoubleOrNull()
                    if (inP != null && outP != null && inP >= 0.0 && outP >= 0.0) {
                        put(parts[0].trim().lowercase(), inP to outP)
                    }
                }
            }
        }
        _settings.value = AiSubtitleSettings(
            enabled = s.getBoolean(KEY_ENABLED, false),
            cloudUploadEnabled = s.getBoolean(KEY_CLOUD_UPLOAD, true),
            jevRecommendationsEnabled = s.getBoolean(KEY_JEV_ENABLED, true),
            hasJevKey = s.hasSecret(KEY_JEV_SECRET),
            provider = provider,
            modelId = s.getString(KEY_MODEL_PREFIX + provider.id)
                ?: AiSubtitleModels.defaultModelFor(provider),
            customBaseUrl = s.getString(KEY_CUSTOM_BASE_URL).orEmpty(),
            targetLanguage = s.getString(KEY_TARGET_LANGUAGE) ?: AiSubtitleModels.AUTO_LANGUAGE,
            mode = AiTranslationMode.fromId(s.getString(KEY_MODE)),
            providersWithKey = withKey,
            favoriteModels = favs,
            liveModels = live,
            customPrices = prices,
        )
    }

    fun current(): AiSubtitleSettings {
        ensureLoaded()
        return _settings.value
    }

    fun setEnabled(enabled: Boolean) = synchronized(lock) {
        storage?.putBoolean(KEY_ENABLED, enabled)
        reloadLocked()
    }

    fun setCloudUploadEnabled(enabled: Boolean) = synchronized(lock) {
        storage?.putBoolean(KEY_CLOUD_UPLOAD, enabled)
        reloadLocked()
    }

    fun setJevRecommendationsEnabled(enabled: Boolean) = synchronized(lock) {
        storage?.putBoolean(KEY_JEV_ENABLED, enabled)
        reloadLocked()
    }

    fun setJevApiKey(apiKey: String?) = synchronized(lock) {
        val trimmed = apiKey?.trim().orEmpty().ifEmpty { null }
        storage?.putSecret(KEY_JEV_SECRET, trimmed)
        reloadLocked()
    }

    fun getJevApiKey(): String? = synchronized(lock) {
        storage?.getSecret(KEY_JEV_SECRET)
    }

    fun setProvider(provider: AiProvider) = synchronized(lock) {
        storage?.putString(KEY_PROVIDER, provider.id)
        reloadLocked()
    }

    fun setModel(modelId: String) = synchronized(lock) {
        ensureLoadedLocked()
        val provider = _settings.value.provider
        storage?.putString(KEY_MODEL_PREFIX + provider.id, sanitizeTsvField(modelId))
        reloadLocked()
    }

    fun setCustomBaseUrl(url: String) = synchronized(lock) {
        storage?.putString(KEY_CUSTOM_BASE_URL, url.trim().trimEnd('/'))
        reloadLocked()
    }

    fun setTargetLanguage(code: String) = synchronized(lock) {
        storage?.putString(KEY_TARGET_LANGUAGE, code)
        reloadLocked()
    }

    fun setMode(mode: AiTranslationMode) = synchronized(lock) {
        storage?.putString(KEY_MODE, mode.id)
        reloadLocked()
    }

    fun toggleFavoriteModel(modelId: String): Boolean = synchronized(lock) {
        ensureLoadedLocked()
        val trimmed = sanitizeTsvField(modelId)
        if (trimmed.isEmpty()) return@synchronized false
        val provider = _settings.value.provider
        val existing = _settings.value.favoriteModels
        val already = existing.any { it.equals(trimmed, ignoreCase = true) }
        val updated = if (already) {
            existing.filterNot { it.equals(trimmed, ignoreCase = true) }
        } else {
            (listOf(trimmed) + existing).take(12)
        }
        storage?.putString(KEY_FAVORITES_PREFIX + provider.id, updated.joinToString("\n"))
        reloadLocked()
        !already
    }

    fun setLiveModels(provider: AiProvider, models: List<AiModelPreset>) = synchronized(lock) {
        val encoded = models.take(40).mapNotNull { model ->
            val id = sanitizeTsvField(model.id)
            if (id.isEmpty()) return@mapNotNull null
            val label = sanitizeTsvField(model.label).ifEmpty { id }
            "$id\t$label\t${model.inputPerMillion}\t${model.outputPerMillion}"
        }.joinToString("\n")
        storage?.putString(KEY_LIVE_MODELS_PREFIX + provider.id, encoded)
        reloadLocked()
    }

    fun getModelForProvider(provider: AiProvider): String = synchronized(lock) {
        storage?.getString(KEY_MODEL_PREFIX + provider.id) ?: AiSubtitleModels.defaultModelFor(provider)
    }

    fun getFavoritesForProvider(provider: AiProvider): List<String> = synchronized(lock) {
        storage?.getString(KEY_FAVORITES_PREFIX + provider.id)
            .orEmpty()
            .split('\n')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinctBy { it.lowercase() }
    }

    fun setCustomPrice(provider: AiProvider, modelId: String, inPrice: Double, outPrice: Double) = synchronized(lock) {
        if (inPrice < 0.0 || outPrice < 0.0) return@synchronized
        ensureLoadedLocked()
        val updated = _settings.value.customPrices.toMutableMap()
        updated[priceKey(provider, modelId)] = inPrice to outPrice
        saveCustomPricesLocked(updated)
    }

    fun clearCustomPrice(provider: AiProvider, modelId: String) = synchronized(lock) {
        ensureLoadedLocked()
        val updated = _settings.value.customPrices.toMutableMap()
        updated.remove(priceKey(provider, modelId))
        saveCustomPricesLocked(updated)
    }

    private fun saveCustomPricesLocked(map: Map<String, Pair<Double, Double>>) {
        val encoded = map.entries.joinToString("\n") { (k, v) ->
            "${sanitizeTsvField(k).lowercase()}\t${v.first}\t${v.second}"
        }
        storage?.putString(KEY_CUSTOM_PRICES, encoded)
        reloadLocked()
    }

    fun applyVaultSnapshot(
        provider: AiProvider?,
        apiKeys: Map<AiProvider, String>,
        models: Map<AiProvider, String>,
        favorites: Map<AiProvider, List<String>>,
        customPrices: Map<String, Pair<Double, Double>>,
        customBaseUrl: String?,
        targetLanguage: String?,
        mode: AiTranslationMode?,
        cloudUploadEnabled: Boolean?,
        typesafeJevApiKey: String? = null,
        jevRecommendationsEnabled: Boolean? = null,
    ) = synchronized(lock) {
        val s = storage ?: return@synchronized
        ensureLoadedLocked()
        if (apiKeys.isNotEmpty()) {
            s.putBoolean(KEY_ENABLED, true)
        }
        if (provider != null) s.putString(KEY_PROVIDER, provider.id)
        for ((p, m) in models) {
            val cleanModel = sanitizeTsvField(m)
            if (cleanModel.isNotEmpty()) s.putString(KEY_MODEL_PREFIX + p.id, cleanModel)
        }
        for ((p, favs) in favorites) {
            val cleanFavs = favs.map(::sanitizeTsvField).filter { it.isNotEmpty() }.distinctBy { it.lowercase() }.take(12)
            s.putString(KEY_FAVORITES_PREFIX + p.id, cleanFavs.joinToString("\n"))
        }
        if (customBaseUrl != null) s.putString(KEY_CUSTOM_BASE_URL, customBaseUrl.trim().trimEnd('/'))
        if (targetLanguage != null) s.putString(KEY_TARGET_LANGUAGE, targetLanguage)
        if (mode != null) s.putString(KEY_MODE, mode.id)
        if (cloudUploadEnabled != null) s.putBoolean(KEY_CLOUD_UPLOAD, cloudUploadEnabled)
        if (jevRecommendationsEnabled != null) s.putBoolean(KEY_JEV_ENABLED, jevRecommendationsEnabled)
        if (customPrices.isNotEmpty()) {
            val merged = _settings.value.customPrices.toMutableMap().apply {
                for ((k, v) in customPrices) {
                    val cleanKey = sanitizeTsvField(k).lowercase()
                    if (cleanKey.isNotEmpty() && v.first >= 0.0 && v.second >= 0.0) {
                        put(cleanKey, v)
                    }
                }
            }
            s.putString(
                KEY_CUSTOM_PRICES,
                merged.entries.joinToString("\n") { (k, v) -> "${sanitizeTsvField(k).lowercase()}\t${v.first}\t${v.second}" },
            )
        }
        for ((p, key) in apiKeys) {
            s.putSecret(KEY_SECRET_PREFIX + p.id, key.trim().ifEmpty { null })
        }
        if (!typesafeJevApiKey.isNullOrBlank()) {
            s.putSecret(KEY_JEV_SECRET, typesafeJevApiKey.trim())
        }
        reloadLocked()
    }

    fun setApiKey(provider: AiProvider, apiKey: String?) = synchronized(lock) {
        val trimmed = apiKey?.trim().orEmpty().ifEmpty { null }
        storage?.putSecret(KEY_SECRET_PREFIX + provider.id, trimmed)
        reloadLocked()
    }

    fun getApiKey(provider: AiProvider): String? = synchronized(lock) {
        storage?.getSecret(KEY_SECRET_PREFIX + provider.id)
    }

    fun baseUrlFor(settings: AiSubtitleSettings): String =
        if (settings.provider == AiProvider.CUSTOM) settings.customBaseUrl else settings.provider.defaultBaseUrl

    fun maskKey(key: String?): String {
        if (key.isNullOrBlank()) return ""
        return if (key.length <= 8) "••••" else key.take(4) + "••••" + key.takeLast(4)
    }
}
