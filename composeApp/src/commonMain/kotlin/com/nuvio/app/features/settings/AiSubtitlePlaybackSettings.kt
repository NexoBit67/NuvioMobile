package com.nuvio.app.features.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.nuvio.app.core.ui.DialogButton
import com.nuvio.app.core.ui.DialogButtonStyle
import com.nuvio.app.core.ui.DialogButtons
import com.nuvio.app.core.ui.DialogOption
import com.nuvio.app.core.ui.DialogSurface
import com.nuvio.app.features.aisubtitles.AiClientConfig
import com.nuvio.app.features.aisubtitles.AiProvider
import com.nuvio.app.features.aisubtitles.AiSubtitleCache
import com.nuvio.app.features.aisubtitles.AiSubtitleModels
import com.nuvio.app.features.aisubtitles.AiSubtitlePreferencesRepository
import com.nuvio.app.features.aisubtitles.AiTranslationClient
import com.nuvio.app.features.aisubtitles.AiTranslationMode
import kotlinx.coroutines.launch
import nuvio.composeapp.generated.resources.*
import org.jetbrains.compose.resources.stringResource

private enum class MobileAiSettingsDialog {
    PROVIDER,
    API_KEY,
    CUSTOM_BASE_URL,
    MODEL,
    CUSTOM_MODEL,
    TARGET_LANGUAGE,
    MODE,
}

/**
 * Self-contained AI subtitle translation settings section hooked into PlaybackSubtitleSettings.
 * Keeps API keys device-local and outside PlayerSettingsRepository / cloud sync.
 */
@Composable
internal fun AiSubtitlePlaybackSettingsSection(
    isTablet: Boolean,
    enabled: Boolean,
) {
    val scope = rememberCoroutineScope()
    val settings by remember {
        AiSubtitlePreferencesRepository.ensureLoaded()
        AiSubtitlePreferencesRepository.settings
    }.collectAsStateWithLifecycle()

    var activeDialog by remember { mutableStateOf<MobileAiSettingsDialog?>(null) }
    var testStatus by remember { mutableStateOf<String?>(null) }
    var testing by remember { mutableStateOf(false) }
    var refreshModelsStatus by remember { mutableStateOf<String?>(null) }
    var refreshingModels by remember { mutableStateOf(false) }
    var cacheStatus by remember { mutableStateOf<String?>(null) }

    SettingsSection(
        title = stringResource(Res.string.ai_sub_settings_section),
        isTablet = isTablet,
    ) {
        SettingsGroup(isTablet = isTablet) {
            SettingsSwitchRow(
                title = stringResource(Res.string.ai_sub_enable_title),
                description = stringResource(Res.string.ai_sub_enable_desc),
                checked = settings.enabled,
                enabled = enabled,
                isTablet = isTablet,
                onCheckedChange = AiSubtitlePreferencesRepository::setEnabled,
            )

            if (settings.enabled) {
                val maskedKey = remember(settings.provider, settings.providersWithKey) {
                    if (settings.hasKeyForProvider) {
                        AiSubtitlePreferencesRepository.maskKey(
                            AiSubtitlePreferencesRepository.getApiKey(settings.provider)
                        )
                    } else {
                        ""
                    }
                }
                val targetLangLabel = if (settings.targetLanguage == AiSubtitleModels.AUTO_LANGUAGE) {
                    stringResource(Res.string.ai_sub_target_auto)
                } else {
                    AiSubtitleModels.targetLanguages.firstOrNull { it.code == settings.targetLanguage }
                        ?.let { "${it.nativeName} (${it.englishName})" }
                        ?: settings.targetLanguage
                }
                val modeLabel = stringResource(
                    if (settings.mode == AiTranslationMode.FULL) Res.string.ai_sub_mode_full
                    else Res.string.ai_sub_mode_windowed
                )

                SettingsGroupDivider(isTablet = isTablet)
                SettingsNavigationRow(
                    title = stringResource(Res.string.ai_sub_provider_title),
                    description = settings.provider.displayName,
                    enabled = enabled,
                    isTablet = isTablet,
                    onClick = { activeDialog = MobileAiSettingsDialog.PROVIDER },
                )

                SettingsGroupDivider(isTablet = isTablet)
                SettingsNavigationRow(
                    title = stringResource(Res.string.ai_sub_apikey_title),
                    description = maskedKey.ifBlank { stringResource(Res.string.ai_sub_not_set) },
                    enabled = enabled,
                    isTablet = isTablet,
                    onClick = { activeDialog = MobileAiSettingsDialog.API_KEY },
                )

                if (settings.provider == AiProvider.CUSTOM) {
                    SettingsGroupDivider(isTablet = isTablet)
                    SettingsNavigationRow(
                        title = stringResource(Res.string.ai_sub_base_url_title),
                        description = settings.customBaseUrl.ifBlank { stringResource(Res.string.ai_sub_not_set) },
                        enabled = enabled,
                        isTablet = isTablet,
                        onClick = { activeDialog = MobileAiSettingsDialog.CUSTOM_BASE_URL },
                    )
                }

                val effectiveModels = settings.liveModels.ifEmpty { AiSubtitleModels.presetsFor(settings.provider) }.take(4)
                val isFav = settings.favoriteModels.any { it.equals(settings.modelId, ignoreCase = true) }
                val preset = effectiveModels.firstOrNull { it.id.equals(settings.modelId, ignoreCase = true) }
                    ?: AiSubtitleModels.findPreset(settings.provider, settings.modelId)
                val rawModelLabel = preset?.label ?: settings.modelId.ifBlank { stringResource(Res.string.ai_sub_not_set) }
                val modelLabel = if (isFav && settings.modelId.isNotBlank()) "★ $rawModelLabel" else rawModelLabel
                SettingsGroupDivider(isTablet = isTablet)
                SettingsNavigationRow(
                    title = stringResource(Res.string.ai_sub_model_title),
                    description = modelLabel,
                    enabled = enabled,
                    isTablet = isTablet,
                    onClick = {
                        activeDialog = if (effectiveModels.isEmpty() && settings.favoriteModels.isEmpty()) {
                            MobileAiSettingsDialog.CUSTOM_MODEL
                        } else {
                            MobileAiSettingsDialog.MODEL
                        }
                    },
                )

                if (settings.modelId.isNotBlank()) {
                    SettingsGroupDivider(isTablet = isTablet)
                    SettingsSwitchRow(
                        title = stringResource(Res.string.ai_sub_favorite_model_title),
                        description = stringResource(Res.string.ai_sub_favorite_model_desc),
                        checked = isFav,
                        enabled = enabled,
                        isTablet = isTablet,
                        onCheckedChange = { AiSubtitlePreferencesRepository.toggleFavoriteModel(settings.modelId) },
                    )
                }

                val refreshDescDefault = stringResource(Res.string.ai_sub_refresh_models_desc)
                val refreshingLabel = stringResource(Res.string.ai_sub_refreshing_models)
                val refreshMissing = stringResource(Res.string.ai_sub_not_configured)
                val refreshOkPrefix = stringResource(Res.string.ai_sub_refresh_models_success_prefix)
                val refreshFailPrefix = stringResource(Res.string.ai_sub_refresh_models_failed_prefix)
                SettingsGroupDivider(isTablet = isTablet)
                SettingsNavigationRow(
                    title = stringResource(Res.string.ai_sub_refresh_models_title),
                    description = when {
                        refreshingModels -> refreshingLabel
                        refreshModelsStatus != null -> refreshModelsStatus!!
                        settings.liveModels.isNotEmpty() -> stringResource(Res.string.ai_sub_models_live_badge)
                        else -> refreshDescDefault
                    },
                    enabled = enabled && !refreshingModels,
                    isTablet = isTablet,
                    onClick = {
                        val key = AiSubtitlePreferencesRepository.getApiKey(settings.provider)
                        val baseUrl = AiSubtitlePreferencesRepository.baseUrlFor(settings)
                        if (key.isNullOrBlank() || baseUrl.isBlank()) {
                            refreshModelsStatus = refreshMissing
                            return@SettingsNavigationRow
                        }
                        refreshingModels = true
                        refreshModelsStatus = null
                        scope.launch {
                            val res = AiTranslationClient().fetchLatestModels(
                                AiClientConfig(settings.provider, key, settings.modelId, baseUrl),
                                limit = 4
                            )
                            refreshingModels = false
                            refreshModelsStatus = res.fold(
                                onSuccess = { models ->
                                    AiSubtitlePreferencesRepository.setLiveModels(settings.provider, models)
                                    "$refreshOkPrefix ${models.size}"
                                },
                                onFailure = { "$refreshFailPrefix ${it.message ?: ""}".trim() }
                            )
                        }
                    },
                )

                SettingsGroupDivider(isTablet = isTablet)
                SettingsNavigationRow(
                    title = stringResource(Res.string.ai_sub_target_lang_title),
                    description = targetLangLabel,
                    enabled = enabled,
                    isTablet = isTablet,
                    onClick = { activeDialog = MobileAiSettingsDialog.TARGET_LANGUAGE },
                )

                SettingsGroupDivider(isTablet = isTablet)
                SettingsNavigationRow(
                    title = stringResource(Res.string.ai_sub_mode_title),
                    description = modeLabel,
                    enabled = enabled,
                    isTablet = isTablet,
                    onClick = { activeDialog = MobileAiSettingsDialog.MODE },
                )

                SettingsGroupDivider(isTablet = isTablet)
                SettingsSwitchRow(
                    title = stringResource(Res.string.ai_sub_cloud_upload_title),
                    description = stringResource(Res.string.ai_sub_cloud_upload_desc),
                    checked = settings.cloudUploadEnabled,
                    enabled = enabled,
                    isTablet = isTablet,
                    onCheckedChange = AiSubtitlePreferencesRepository::setCloudUploadEnabled,
                )

                val testDescDefault = stringResource(Res.string.ai_sub_test_desc)
                val testingLabel = stringResource(Res.string.ai_sub_testing)
                val testMissing = stringResource(Res.string.ai_sub_not_configured)
                val testOkLabel = stringResource(Res.string.ai_sub_test_success, settings.provider.displayName)
                val testFailPrefix = stringResource(Res.string.ai_sub_test_failed_prefix)
                SettingsGroupDivider(isTablet = isTablet)
                SettingsNavigationRow(
                    title = stringResource(Res.string.ai_sub_test_title),
                    description = when {
                        testing -> testingLabel
                        testStatus != null -> testStatus!!
                        else -> testDescDefault
                    },
                    enabled = enabled && !testing,
                    isTablet = isTablet,
                    onClick = {
                        val key = AiSubtitlePreferencesRepository.getApiKey(settings.provider)
                        val baseUrl = AiSubtitlePreferencesRepository.baseUrlFor(settings)
                        if (key.isNullOrBlank() || settings.modelId.isBlank() || baseUrl.isBlank()) {
                            testStatus = testMissing
                            return@SettingsNavigationRow
                        }
                        testing = true
                        testStatus = null
                        scope.launch {
                            val res = AiTranslationClient().testConnection(
                                AiClientConfig(settings.provider, key, settings.modelId, baseUrl)
                            )
                            testing = false
                            testStatus = res.fold(
                                onSuccess = { testOkLabel },
                                onFailure = { "$testFailPrefix ${it.message ?: ""}".trim() }
                            )
                        }
                    },
                )

                val cacheDescDefault = stringResource(Res.string.ai_sub_clear_cache_desc)
                val cacheClearedPrefix = stringResource(Res.string.ai_sub_cache_cleared_prefix)
                SettingsGroupDivider(isTablet = isTablet)
                SettingsNavigationRow(
                    title = stringResource(Res.string.ai_sub_clear_cache_title),
                    description = cacheStatus ?: cacheDescDefault,
                    enabled = enabled,
                    isTablet = isTablet,
                    onClick = {
                        val removed = AiSubtitleCache.clear()
                        cacheStatus = "$cacheClearedPrefix $removed"
                    },
                )
            }
        }
    }

    when (activeDialog) {
        MobileAiSettingsDialog.PROVIDER -> {
            DialogSurface(
                onDismissRequest = { activeDialog = null },
                title = stringResource(Res.string.ai_sub_provider_title),
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    AiProvider.entries.forEach { provider ->
                        DialogOption(
                            text = provider.displayName,
                            selected = settings.provider == provider,
                            onClick = {
                                AiSubtitlePreferencesRepository.setProvider(provider)
                                testStatus = null
                                activeDialog = null
                            },
                        )
                    }
                }
            }
        }
        MobileAiSettingsDialog.API_KEY -> {
            var keyInput by remember(settings.provider) {
                mutableStateOf(AiSubtitlePreferencesRepository.getApiKey(settings.provider).orEmpty())
            }
            DialogSurface(
                onDismissRequest = { activeDialog = null },
                title = stringResource(Res.string.ai_sub_apikey_title),
                message = stringResource(Res.string.ai_sub_apikey_dialog_subtitle, settings.provider.displayName),
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    SettingsSecretTextField(
                        value = keyInput,
                        onValueChange = { keyInput = it },
                        label = stringResource(Res.string.ai_sub_apikey_placeholder),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    DialogButtons {
                        DialogButton(
                            text = stringResource(Res.string.ai_sub_clear),
                            style = DialogButtonStyle.Destructive,
                            onClick = {
                                AiSubtitlePreferencesRepository.setApiKey(settings.provider, null)
                                testStatus = null
                                activeDialog = null
                            },
                        )
                        DialogButton(
                            text = stringResource(Res.string.ai_sub_cancel),
                            style = DialogButtonStyle.Secondary,
                            onClick = { activeDialog = null },
                        )
                        DialogButton(
                            text = stringResource(Res.string.ai_sub_save),
                            style = DialogButtonStyle.Primary,
                            onClick = {
                                AiSubtitlePreferencesRepository.setApiKey(settings.provider, keyInput)
                                testStatus = null
                                activeDialog = null
                            },
                        )
                    }
                }
            }
        }
        MobileAiSettingsDialog.CUSTOM_BASE_URL -> {
            var urlInput by remember { mutableStateOf(settings.customBaseUrl) }
            DialogSurface(
                onDismissRequest = { activeDialog = null },
                title = stringResource(Res.string.ai_sub_base_url_title),
                message = stringResource(Res.string.ai_sub_base_url_desc),
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    OutlinedTextField(
                        value = urlInput,
                        onValueChange = { urlInput = it },
                        singleLine = true,
                        label = { Text("https://api.example.com/v1") },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    DialogButtons {
                        DialogButton(
                            text = stringResource(Res.string.ai_sub_cancel),
                            style = DialogButtonStyle.Secondary,
                            onClick = { activeDialog = null },
                        )
                        DialogButton(
                            text = stringResource(Res.string.ai_sub_save),
                            style = DialogButtonStyle.Primary,
                            onClick = {
                                AiSubtitlePreferencesRepository.setCustomBaseUrl(urlInput)
                                activeDialog = null
                            },
                        )
                    }
                }
            }
        }
        MobileAiSettingsDialog.MODEL -> {
            val newestFour = settings.liveModels.ifEmpty { AiSubtitleModels.presetsFor(settings.provider) }.take(4)
            val favLower = settings.favoriteModels.map { it.lowercase() }.toSet()
            val customLabel = stringResource(Res.string.ai_sub_model_custom)
            val favBadge = stringResource(Res.string.ai_sub_favorite_badge)
            val listedLower = (settings.favoriteModels.map { it.lowercase() } + newestFour.map { it.id.lowercase() }).toSet()
            DialogSurface(
                onDismissRequest = { activeDialog = null },
                title = stringResource(Res.string.ai_sub_model_title),
            ) {
                Column(
                    modifier = Modifier.heightIn(max = 380.dp).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    settings.favoriteModels.forEach { favId ->
                        val known = newestFour.firstOrNull { it.id.equals(favId, ignoreCase = true) }
                            ?: AiSubtitleModels.findPreset(settings.provider, favId)
                        val (inP, outP) = if (known != null) known.inputPerMillion to known.outputPerMillion
                        else AiSubtitleModels.pricingFor(settings.provider, favId)
                        DialogOption(
                            text = "★ ${known?.label ?: favId}",
                            description = "$favBadge · \$${inP} / \$${outP} per 1M tokens",
                            selected = settings.modelId.equals(favId, ignoreCase = true),
                            onClick = {
                                AiSubtitlePreferencesRepository.setModel(favId)
                                activeDialog = null
                            },
                        )
                    }
                    newestFour.filterNot { it.id.lowercase() in favLower }.forEach { preset ->
                        DialogOption(
                            text = preset.label,
                            description = "\$${preset.inputPerMillion} / \$${preset.outputPerMillion} per 1M tokens",
                            selected = settings.modelId.equals(preset.id, ignoreCase = true),
                            onClick = {
                                AiSubtitlePreferencesRepository.setModel(preset.id)
                                activeDialog = null
                            },
                        )
                    }
                    DialogOption(
                        text = customLabel,
                        selected = settings.modelId.lowercase() !in listedLower,
                        onClick = { activeDialog = MobileAiSettingsDialog.CUSTOM_MODEL },
                    )
                }
            }
        }
        MobileAiSettingsDialog.CUSTOM_MODEL -> {
            var modelInput by remember { mutableStateOf(settings.modelId) }
            DialogSurface(
                onDismissRequest = { activeDialog = null },
                title = stringResource(Res.string.ai_sub_model_custom),
                message = stringResource(Res.string.ai_sub_model_desc),
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    OutlinedTextField(
                        value = modelInput,
                        onValueChange = { modelInput = it },
                        singleLine = true,
                        label = { Text("gpt-4o-mini") },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    DialogButtons {
                        DialogButton(
                            text = stringResource(Res.string.ai_sub_cancel),
                            style = DialogButtonStyle.Secondary,
                            onClick = { activeDialog = null },
                        )
                        DialogButton(
                            text = stringResource(Res.string.ai_sub_save),
                            style = DialogButtonStyle.Primary,
                            onClick = {
                                if (modelInput.isNotBlank()) AiSubtitlePreferencesRepository.setModel(modelInput)
                                activeDialog = null
                            },
                        )
                    }
                }
            }
        }
        MobileAiSettingsDialog.TARGET_LANGUAGE -> {
            DialogSurface(
                onDismissRequest = { activeDialog = null },
                title = stringResource(Res.string.ai_sub_target_lang_title),
            ) {
                Column(
                    modifier = Modifier.heightIn(max = 380.dp).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    DialogOption(
                        text = stringResource(Res.string.ai_sub_target_auto),
                        selected = settings.targetLanguage == AiSubtitleModels.AUTO_LANGUAGE,
                        onClick = {
                            AiSubtitlePreferencesRepository.setTargetLanguage(AiSubtitleModels.AUTO_LANGUAGE)
                            activeDialog = null
                        },
                    )
                    AiSubtitleModels.targetLanguages.forEach { lang ->
                        DialogOption(
                            text = "${lang.nativeName} – ${lang.englishName}",
                            selected = settings.targetLanguage == lang.code,
                            onClick = {
                                AiSubtitlePreferencesRepository.setTargetLanguage(lang.code)
                                activeDialog = null
                            },
                        )
                    }
                }
            }
        }
        MobileAiSettingsDialog.MODE -> {
            DialogSurface(
                onDismissRequest = { activeDialog = null },
                title = stringResource(Res.string.ai_sub_mode_title),
                message = stringResource(Res.string.ai_sub_mode_desc),
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    DialogOption(
                        text = stringResource(Res.string.ai_sub_mode_full),
                        selected = settings.mode == AiTranslationMode.FULL,
                        onClick = {
                            AiSubtitlePreferencesRepository.setMode(AiTranslationMode.FULL)
                            activeDialog = null
                        },
                    )
                    DialogOption(
                        text = stringResource(Res.string.ai_sub_mode_windowed),
                        selected = settings.mode == AiTranslationMode.WINDOWED,
                        onClick = {
                            AiSubtitlePreferencesRepository.setMode(AiTranslationMode.WINDOWED)
                            activeDialog = null
                        },
                    )
                }
            }
        }
        null -> Unit
    }
}
