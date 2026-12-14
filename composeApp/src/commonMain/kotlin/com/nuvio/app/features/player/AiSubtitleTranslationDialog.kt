package com.nuvio.app.features.player

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.nuvio.app.core.ui.DialogButton
import com.nuvio.app.core.ui.DialogButtonStyle
import com.nuvio.app.core.ui.DialogButtons
import com.nuvio.app.core.ui.DialogSurface
import com.nuvio.app.features.aisubtitles.AiCostEstimator
import com.nuvio.app.features.aisubtitles.AiTranslationMode
import kotlinx.coroutines.delay
import nuvio.composeapp.generated.resources.*
import org.jetbrains.compose.resources.stringResource

@Composable
internal fun AiSubtitleTranslationDialog(
    source: AiSubtitleSource,
    isSelected: Boolean,
    analyze: suspend (AiSubtitleSource) -> AiAnalyzeResult,
    onConfirm: (AiTranslationPlan) -> Unit,
    onDisableSubtitles: () -> Unit,
    onDismiss: () -> Unit,
) {
    var result by remember(source) { mutableStateOf<AiAnalyzeResult?>(null) }
    LaunchedEffect(source) { result = analyze(source) }

    DialogSurface(
        onDismissRequest = onDismiss,
        title = stringResource(Res.string.ai_sub_dialog_title),
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            when (val r = result) {
                null -> InfoMessage(stringResource(Res.string.ai_sub_analyzing))
                is AiAnalyzeResult.NotConfigured -> InfoMessage(stringResource(Res.string.ai_sub_not_configured))
                is AiAnalyzeResult.BitmapUnsupported -> InfoMessage(stringResource(Res.string.ai_sub_bitmap_unsupported))
                is AiAnalyzeResult.EmbeddedNotReady -> InfoMessage(stringResource(Res.string.ai_sub_embedded_not_ready))
                is AiAnalyzeResult.Failed -> InfoMessage(stringResource(Res.string.ai_sub_failed, r.message))
                is AiAnalyzeResult.Ready -> PlanSummary(r.plan)
            }

            DialogButtons {
                if (isSelected) {
                    DialogButton(
                        text = stringResource(Res.string.ai_sub_disable_subtitles),
                        style = DialogButtonStyle.Destructive,
                        onClick = { onDisableSubtitles(); onDismiss() },
                    )
                }
                DialogButton(
                    text = stringResource(Res.string.ai_sub_cancel),
                    style = DialogButtonStyle.Secondary,
                    onClick = onDismiss,
                )
                val ready = result as? AiAnalyzeResult.Ready
                if (ready != null) {
                    DialogButton(
                        text = stringResource(Res.string.ai_sub_translate_now),
                        style = DialogButtonStyle.Primary,
                        onClick = { onConfirm(ready.plan); onDismiss() },
                    )
                }
            }
        }
    }
}

@Composable
private fun InfoMessage(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
private fun PlanSummary(plan: AiTranslationPlan) {
    val pending = (plan.totalCues - plan.cachedCues).coerceAtLeast(0)
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        SummaryRow(stringResource(Res.string.ai_sub_detail_language), "${plan.source.languageHint ?: "?"} → ${plan.target.nativeName}")
        SummaryRow(stringResource(Res.string.ai_sub_detail_model), "${plan.provider.displayName} · ${plan.modelId}")
        SummaryRow(
            stringResource(Res.string.ai_sub_detail_mode),
            stringResource(
                if (plan.mode == AiTranslationMode.FULL) Res.string.ai_sub_mode_full
                else Res.string.ai_sub_mode_windowed
            )
        )
        SummaryRow(
            stringResource(Res.string.ai_sub_detail_lines),
            stringResource(Res.string.ai_sub_lines_value, plan.totalCues, plan.cachedCues)
        )
        SummaryRow(
            stringResource(Res.string.ai_sub_detail_tokens),
            "~${plan.estimate.inputTokens + plan.estimate.outputTokens}"
        )
        val cost = if (pending == 0) {
            stringResource(Res.string.ai_sub_cost_cached)
        } else {
            (if (plan.isApproximate) "~" else "") + AiCostEstimator.formatUsd(plan.estimate.costUsd)
        }
        SummaryRow(stringResource(Res.string.ai_sub_detail_cost), cost, highlight = true)
        if (plan.mode == AiTranslationMode.WINDOWED && pending > 0) {
            InfoMessage(stringResource(Res.string.ai_sub_windowed_note))
        }
        if (plan.isLiveEmbedded) InfoMessage(stringResource(Res.string.ai_sub_embedded_note))
    }
}

@Composable
private fun SummaryRow(label: String, value: String, highlight: Boolean = false) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            text = value,
            style = if (highlight) MaterialTheme.typography.titleMedium else MaterialTheme.typography.bodyMedium,
            color = if (highlight) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
        )
    }
}

@Composable
internal fun AiSubtitleStatusPill(modifier: Modifier = Modifier) {
    val status by AiSubtitleSession.status.collectAsStateWithLifecycle()
    val s = status ?: return
    var visible by remember(s.sourceIdentity, s.running, s.error, s.translated) { mutableStateOf(true) }
    LaunchedEffect(s.sourceIdentity, s.running, s.error, s.translated) {
        if (!s.running) { delay(5_000); visible = false }
    }
    if (!visible) return
    val text = when {
        s.error != null && !s.running -> stringResource(Res.string.ai_sub_status_error, s.error)
        s.running -> stringResource(Res.string.ai_sub_status_running, s.translated, s.total)
        else -> stringResource(Res.string.ai_sub_status_done, s.translated)
    }
    Row(
        modifier = modifier
            .background(Color(0xCC111116), RoundedCornerShape(16.dp))
            .padding(horizontal = 12.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier.size(8.dp).background(
                if (s.error != null) Color(0xFFFF6B6B) else MaterialTheme.colorScheme.primary,
                RoundedCornerShape(4.dp)
            )
        )
        Spacer(Modifier.width(8.dp))
        Text(text = text, style = MaterialTheme.typography.labelMedium, color = Color.White, maxLines = 1)
    }
}
