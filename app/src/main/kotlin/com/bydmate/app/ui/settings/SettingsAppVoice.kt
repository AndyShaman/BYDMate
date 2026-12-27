@file:Suppress("MatchingDeclarationName")

package com.bydmate.app.ui.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.bydmate.app.R
import com.bydmate.app.agent.LlmConnectionResolver
import com.bydmate.app.data.remote.OpenRouterModel
import com.bydmate.app.diagnostics.Trace
import com.bydmate.app.diagnostics.TraceArea
import com.bydmate.app.ui.components.BydModalHeader
import com.bydmate.app.ui.theme.BydTheme
import com.bydmate.app.ui.theme.ScaledDialogContent

/** Preset for the custom connection card: fills URL and model, key stays the user's. */
internal data class CustomPreset(val name: String, val baseUrl: String, val model: String, val hintRes: Int)

/** Chip label of the blank custom preset: clears every form field instead of filling them. */
internal const val CUSTOM_PRESET_EMPTY_NAME = "<Custom>"

internal val CUSTOM_PRESETS = listOf(
    CustomPreset("Cloudflare", "https://api.cloudflare.com/client/v4/accounts/ACCOUNT_ID/ai/v1",
        "@cf/zai-org/glm-4.7-flash", R.string.settings_preset_hint_cloudflare),
    CustomPreset("Vercel", "https://ai-gateway.vercel.sh/v1",
        "openai/gpt-oss-120b", R.string.settings_preset_hint_vercel),
    CustomPreset("Kimi", "https://api.moonshot.ai/v1", "", R.string.settings_preset_hint_kimi),
    CustomPreset("NanoGPT", "https://nano-gpt.com/api/subscription/v1", "", R.string.settings_preset_hint_nanogpt),
    CustomPreset("DeepSeek", "https://api.deepseek.com/v1", "deepseek-chat", R.string.settings_preset_hint_deepseek),
    CustomPreset("Mistral", "https://api.mistral.ai/v1", "", R.string.settings_preset_hint_mistral),
    CustomPreset(CUSTOM_PRESET_EMPTY_NAME, "", "", R.string.settings_preset_hint_custom),
)

@Composable
internal fun ModelSelectionCard(state: SettingsUiState, viewModel: SettingsViewModel) {
    val colors = BydTheme.colors
    // Options: configured connections as id -> "label · model" pairs.
    // stringResource is resolved OUTSIDE buildList (its lambda is not composable).
    val customTitle = stringResource(R.string.settings_conn_custom_title)
    val fallbackOptions = buildList {
        if (state.openRouterConfigured) {
            add(LlmConnectionResolver.ID_OPENROUTER to "OpenRouter · ${state.openRouterModelName.ifBlank { state.openRouterModel }}")
        }
        if (state.googleConfigured) {
            add(LlmConnectionResolver.ID_GOOGLE to "Google · ${state.googleModel.ifBlank { LlmConnectionResolver.DEFAULT_GOOGLE_MODEL }}")
        }
        if (state.customConfigured) {
            add(LlmConnectionResolver.ID_CUSTOM to "${state.customName.ifBlank { customTitle }} · ${state.customModel}")
        }
    }
    val primaryId = state.primaryConn.ifBlank { LlmConnectionResolver.ID_OPENROUTER }
    Card(
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(containerColor = colors.cardSurfaceElevated),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            when (primaryId) {
                LlmConnectionResolver.ID_OPENROUTER -> {
                    SettingActionRow(
                        title = stringResource(R.string.settings_model_primary),
                        description = state.openRouterModelName.ifBlank { state.openRouterModel }.ifBlank { null },
                        buttonLabel = if (state.openRouterModelName.isNotBlank())
                            stringResource(R.string.settings_openrouter_model_selected, state.openRouterModelName)
                        else stringResource(R.string.settings_openrouter_model_pick),
                        onClick = { viewModel.showModelPicker() },
                        enabled = state.openRouterApiKey.isNotBlank(),
                    )
                }
                LlmConnectionResolver.ID_CUSTOM -> {
                    SettingActionRow(
                        title = stringResource(R.string.settings_model_primary),
                        description = state.customModel.ifBlank { stringResource(R.string.settings_conn_not_configured) },
                        buttonLabel = stringResource(R.string.settings_custom_list_models),
                        onClick = { viewModel.loadCustomModels() },
                        enabled = state.customBaseUrl.isNotBlank() && state.customApiKey.isNotBlank(),
                    )
                    state.customModelsError?.let {
                        Text(it, color = colors.socRed, fontSize = 12.sp, lineHeight = 16.sp)
                    }
                }
                else -> {
                    SettingInfoRow(
                        title = stringResource(R.string.settings_model_primary),
                        description = state.googleModel.ifBlank { LlmConnectionResolver.DEFAULT_GOOGLE_MODEL },
                    )
                }
            }
            if (primaryId != LlmConnectionResolver.ID_OPENROUTER && state.openRouterApiKey.isNotBlank()) {
                SettingDivider()
                SettingActionRow(
                    title = stringResource(R.string.settings_openrouter_model_title),
                    description = state.openRouterModelName.ifBlank { state.openRouterModel }.ifBlank { null },
                    buttonLabel = if (state.openRouterModelName.isNotBlank())
                        stringResource(R.string.settings_openrouter_model_selected, state.openRouterModelName)
                    else stringResource(R.string.settings_openrouter_model_pick),
                    onClick = { viewModel.showModelPicker() },
                    enabled = true,
                )
            }
            SettingDivider()
            ConnDropdown(
                label = stringResource(R.string.settings_model_fallback),
                options = fallbackOptions,
                selectedId = state.fallbackConn,
                allowNone = true,
                onSelect = { id ->
                    Trace.event(TraceArea.USER, "settings_conn_fallback", "id" to id)
                    viewModel.selectFallbackConn(id)
                },
            )
            SettingHint(stringResource(R.string.settings_models_hint))
        }
    }
}

@Composable
private fun ConnDropdown(
    label: String,
    options: List<Pair<String, String>>,
    selectedId: String,
    allowNone: Boolean,
    onSelect: (String) -> Unit,
) {
    val colors = BydTheme.colors
    var expanded by remember { mutableStateOf(false) }
    val noneLabel = stringResource(R.string.settings_model_none)
    val selectedLabel = options.firstOrNull { it.first == selectedId }?.second
        ?: if (allowNone) noneLabel else options.firstOrNull()?.second ?: noneLabel
    Column {
        Text(label, color = colors.textMuted, fontSize = 12.sp)
        Box {
            OutlinedButton(
                onClick = { expanded = true },
                shape = RoundedCornerShape(8.dp),
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
            ) {
                Text(selectedLabel, fontSize = 13.sp, maxLines = 1)
            }
            DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                ScaledDialogContent {
                    if (allowNone) {
                        DropdownMenuItem(text = { Text(noneLabel) }, onClick = { onSelect(""); expanded = false })
                    }
                    options.forEach { (id, text) ->
                        DropdownMenuItem(text = { Text(text) }, onClick = { onSelect(id); expanded = false })
                    }
                }
            }
        }
    }
}

@Composable
internal fun SearchStatusCard(state: SettingsUiState) {
    val colors = BydTheme.colors
    val nativeSearchOk = state.primaryConn.ifBlank { LlmConnectionResolver.ID_OPENROUTER } ==
        LlmConnectionResolver.ID_OPENROUTER && state.agentConnConfigured
    val searchOk = state.exaApiKey.isNotBlank() || nativeSearchOk
    val source = when {
        state.exaApiKey.isNotBlank() -> stringResource(R.string.settings_search_source_exa)
        nativeSearchOk -> stringResource(R.string.settings_search_source_native)
        else -> stringResource(R.string.settings_search_source_none)
    }
    Card(
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(containerColor = colors.cardSurfaceElevated),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            SettingStatusRow(
                title = stringResource(R.string.settings_search_status_title),
                description = source,
                ok = searchOk,
            )
            SettingHint(stringResource(R.string.settings_search_status_hint))
        }
    }
}

@Composable
internal fun CustomModelPickerDialog(
    models: List<String>,
    loading: Boolean,
    selectedId: String,
    onSelect: (String) -> Unit,
    onDismiss: () -> Unit
) {
    val colors = BydTheme.colors
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        ScaledDialogContent {
            Card(
                shape = RoundedCornerShape(16.dp),
                colors = CardDefaults.cardColors(containerColor = colors.cardSurface),
                modifier = Modifier
                    .fillMaxWidth(0.6f)
                    .heightIn(max = 500.dp)
                    .padding(16.dp)
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    BydModalHeader(
                        title = stringResource(R.string.settings_model_picker_title),
                        onClose = onDismiss,
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    if (loading) {
                        Text(
                            stringResource(R.string.settings_model_picker_loading),
                            color = colors.textSecondary, fontSize = 14.sp
                        )
                    } else {
                        LazyColumn(
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                            modifier = Modifier.weight(1f, fill = false)
                        ) {
                            items(models) { id ->
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .heightIn(min = 48.dp)
                                        .clickable { onSelect(id) }
                                        .background(
                                            if (id == selectedId) colors.accentGreen.copy(alpha = 0.15f)
                                            else Color.Transparent,
                                            RoundedCornerShape(8.dp)
                                        )
                                        .padding(horizontal = 12.dp, vertical = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(
                                        id,
                                        color = if (id == selectedId) colors.accentGreen else colors.textPrimary,
                                        fontSize = 13.sp,
                                        maxLines = 1
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

private const val RECOMMENDED_MODEL_FAST = LlmConnectionResolver.DEFAULT_OPENROUTER_MODEL
private const val RECOMMENDED_MODEL_SMART = "google/gemini-4-hydrogen"
private val PINNED_RECOMMENDED_MODEL_IDS = listOf(RECOMMENDED_MODEL_FAST, RECOMMENDED_MODEL_SMART)

/** Moves the recommended OpenRouter models to the top in fixed order without duplicates. */
internal fun pinRecommendedModels(models: List<OpenRouterModel>): List<OpenRouterModel> {
    val byId = models.associateBy { it.id }
    val pinned = PINNED_RECOMMENDED_MODEL_IDS.mapNotNull { byId[it] }
    val pinnedIds = pinned.mapTo(HashSet(pinned.size)) { it.id }
    // OpenRouter router models report a negative price (decided per request): last, not first.
    val (priced, unpriced) = models.filterNot { it.id in pinnedIds }.partition { it.pricingPrompt >= 0.0 }
    return pinned + priced + unpriced
}

/** Price per million prompt tokens as the picker shows it; a negative price means «varies». */
internal fun modelPriceLabel(pricingPrompt: Double): String = when {
    pricingPrompt < 0.0 -> "—"
    pricingPrompt == 0.0 -> "FREE"
    else -> "${"%.2f".format(pricingPrompt)}$/M"
}

@Composable
internal fun ModelPickerDialog(
    models: List<OpenRouterModel>,
    loading: Boolean,
    selectedId: String,
    onSelect: (OpenRouterModel) -> Unit,
    onDismiss: () -> Unit
) {
    val colors = BydTheme.colors
    var searchQuery by remember { mutableStateOf("") }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        ScaledDialogContent {
            Card(
                shape = RoundedCornerShape(16.dp),
                colors = CardDefaults.cardColors(containerColor = colors.cardSurface),
                modifier = Modifier
                    .fillMaxWidth(0.6f)
                    .heightIn(max = 500.dp)
                    .padding(16.dp)
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    BydModalHeader(
                        title = stringResource(R.string.settings_model_picker_title),
                        onClose = onDismiss,
                    )
                    Spacer(modifier = Modifier.height(8.dp))

                    OutlinedTextField(
                        value = searchQuery,
                        onValueChange = { searchQuery = it },
                        label = { Text(stringResource(R.string.settings_model_picker_search_label)) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(8.dp),
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedTextColor = colors.textPrimary,
                            unfocusedTextColor = colors.textPrimary,
                            focusedBorderColor = colors.accentGreen,
                            unfocusedBorderColor = colors.cardBorder,
                            focusedLabelColor = colors.accentGreen,
                            unfocusedLabelColor = colors.textSecondary,
                            cursorColor = colors.accentGreen
                        )
                    )

                    Spacer(modifier = Modifier.height(8.dp))

                    if (loading) {
                        Text(stringResource(R.string.settings_model_picker_loading), color = colors.textSecondary, fontSize = 14.sp)
                    } else {
                        val ordered = remember(models) { pinRecommendedModels(models) }
                        val filtered = if (searchQuery.isBlank()) ordered
                        else ordered.filter { it.name.contains(searchQuery, ignoreCase = true) ||
                            it.id.contains(searchQuery, ignoreCase = true) }

                        LazyColumn(
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                            modifier = Modifier.weight(1f, fill = false)
                        ) {
                            items(filtered) { model ->
                                val caption = when (model.id) {
                                    RECOMMENDED_MODEL_FAST -> stringResource(R.string.settings_model_caption_fast)
                                    RECOMMENDED_MODEL_SMART -> stringResource(R.string.settings_model_caption_smart)
                                    else -> null
                                }
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .heightIn(min = 48.dp)
                                        .clickable { onSelect(model) }
                                        .background(
                                            if (model.id == selectedId) colors.accentGreen.copy(alpha = 0.15f)
                                            else Color.Transparent,
                                            RoundedCornerShape(8.dp)
                                        )
                                        .padding(horizontal = 12.dp, vertical = 8.dp),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            model.name,
                                            color = if (model.id == selectedId) colors.accentGreen else colors.textPrimary,
                                            fontSize = 13.sp,
                                            maxLines = 1
                                        )
                                        if (caption != null) {
                                            Text(
                                                caption,
                                                color = colors.textSecondary,
                                                fontSize = 11.sp,
                                                maxLines = 1
                                            )
                                        }
                                    }
                                    Text(
                                        modelPriceLabel(model.pricingPrompt),
                                        color = if (model.pricingPrompt == 0.0) colors.accentGreen else colors.textSecondary,
                                        fontSize = 12.sp,
                                        fontWeight = FontWeight.Medium
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
