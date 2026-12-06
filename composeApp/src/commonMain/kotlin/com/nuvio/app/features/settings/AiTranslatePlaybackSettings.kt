package com.nuvio.app.features.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.FilterChip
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.nuvio.app.core.ui.DialogButton
import com.nuvio.app.core.ui.DialogButtonStyle
import com.nuvio.app.core.ui.DialogButtons
import com.nuvio.app.core.ui.DialogSurface
import com.nuvio.app.features.aitranslate.AiSubtitlePreferencesRepository
import com.nuvio.app.features.aitranslate.AiSubtitleSettings
import com.nuvio.app.features.aitranslate.AiSubtitleTranslatorEngine
import com.nuvio.app.features.aitranslate.AiTranslateProvider
import kotlinx.coroutines.launch

@Composable
internal fun AiTranslatePlaybackSettingsRows(
    isTablet: Boolean,
    enabled: Boolean,
) {
    val aiSettings by remember {
        AiSubtitlePreferencesRepository.ensureLoaded()
        AiSubtitlePreferencesRepository.settings
    }.collectAsStateWithLifecycle()

    var showConfigDialog by remember { mutableStateOf(false) }
    var cacheClearedMessage by remember { mutableStateOf<String?>(null) }

    SettingsSwitchRow(
        title = "AI Translate Subtitles (Bahasa Melayu)",
        description = if (aiSettings.isConfigured) {
            "Terjemah automatik mana-mana sari kata yang dipilih ke Bahasa Melayu (${aiSettings.model})"
        } else {
            "Tetapkan API key di bawah untuk terjemah mana-mana sari kata ke Bahasa Melayu"
        },
        checked = aiSettings.enabled,
        enabled = enabled,
        isTablet = isTablet,
        onCheckedChange = { checked ->
            if (checked && !aiSettings.isConfigured) {
                showConfigDialog = true
            } else {
                AiSubtitlePreferencesRepository.setEnabled(checked)
            }
        },
    )
    SettingsGroupDivider(isTablet = isTablet)
    SettingsNavigationRow(
        title = "AI Provider & API Key (BM)",
        description = "${aiSettings.provider.displayName} · ${aiSettings.model} · Key: ${aiSettings.maskedApiKey}",
        enabled = enabled,
        isTablet = isTablet,
        onClick = { showConfigDialog = true },
    )
    SettingsGroupDivider(isTablet = isTablet)
    SettingsNavigationRow(
        title = "Padam Cache Terjemahan BM",
        description = cacheClearedMessage ?: "Kosongkan fail sari kata Bahasa Melayu yang disimpan",
        enabled = enabled,
        isTablet = isTablet,
        onClick = {
            val cleared = AiSubtitlePreferencesRepository.clearDiskCache()
            cacheClearedMessage = "Berjaya padam $cleared fail cache sari kata BM"
        },
    )

    if (showConfigDialog) {
        AiTranslateConfigDialog(
            initial = aiSettings,
            onDismiss = { showConfigDialog = false },
            onSaved = { updated ->
                AiSubtitlePreferencesRepository.update {
                    updated.copy(enabled = updated.isConfigured)
                }
                showConfigDialog = false
            },
        )
    }
}

@Composable
private fun AiTranslateConfigDialog(
    initial: AiSubtitleSettings,
    onDismiss: () -> Unit,
    onSaved: (AiSubtitleSettings) -> Unit,
) {
    var provider by remember { mutableStateOf(initial.provider) }
    var apiKey by remember { mutableStateOf(initial.apiKey) }
    var model by remember { mutableStateOf(initial.model) }
    var baseUrl by remember { mutableStateOf(initial.baseUrl) }
    var testing by remember { mutableStateOf(false) }
    var testMessage by remember { mutableStateOf<String?>(null) }
    var testOk by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    DialogSurface(
        onDismissRequest = onDismiss,
        title = "AI Translate (Bahasa Melayu)",
        message = "Klik mana-mana sari kata dalam player → terus diterjemah ke Bahasa Melayu.",
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(
                    selected = provider == AiTranslateProvider.GEMINI,
                    onClick = {
                        provider = AiTranslateProvider.GEMINI
                        if (model.isBlank() || model.contains("gpt") || model.contains("llama")) {
                            model = "gemini-2.5-flash"
                        }
                    },
                    label = { Text("Google Gemini") },
                )
                FilterChip(
                    selected = provider == AiTranslateProvider.OPENAI_COMPATIBLE,
                    onClick = {
                        provider = AiTranslateProvider.OPENAI_COMPATIBLE
                        if (model.isBlank() || model.contains("gemini")) {
                            model = "openai/gpt-4o-mini"
                        }
                    },
                    label = { Text("OpenAI / GitHub / Groq") },
                )
            }

            OutlinedTextField(
                value = apiKey,
                onValueChange = { apiKey = it },
                label = { Text("API Key") },
                placeholder = { Text("AIza... / AQ.... / github_pat_... / gsk_...") },
                singleLine = true,
                visualTransformation = PasswordVisualTransformation(),
                modifier = Modifier.fillMaxWidth(),
            )

            OutlinedTextField(
                value = model,
                onValueChange = { model = it },
                label = { Text("Model") },
                placeholder = { Text("gemini-2.5-flash") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )

            if (provider == AiTranslateProvider.OPENAI_COMPATIBLE) {
                OutlinedTextField(
                    value = baseUrl,
                    onValueChange = { baseUrl = it },
                    label = { Text("Base URL (Optional — auto untuk GitHub/Groq)") },
                    placeholder = { Text("https://models.github.ai/inference") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            if (testMessage != null) {
                Text(
                    text = testMessage!!,
                    color = if (testOk) Color(0xFF34D399) else Color(0xFFF87171),
                    style = MaterialTheme.typography.bodySmall,
                )
            }

            DialogButtons {
                DialogButton(
                    text = if (testing) "Menguji…" else "Test",
                    style = DialogButtonStyle.Secondary,
                    onClick = {
                        if (testing) return@DialogButton
                        testing = true
                        testMessage = "Menguji sambungan AI…"
                        scope.launch {
                            val candidate = AiSubtitleSettings(
                                enabled = true,
                                provider = provider,
                                apiKey = apiKey.trim(),
                                model = model.trim().ifBlank { "gemini-2.5-flash" },
                                baseUrl = baseUrl.trim(),
                            )
                            val (ok, msg) = AiSubtitleTranslatorEngine.testConnection(candidate)
                            testOk = ok
                            testMessage = msg
                            testing = false
                        }
                    },
                )
                DialogButton(
                    text = "Simpan",
                    style = DialogButtonStyle.Primary,
                    onClick = {
                        onSaved(
                            AiSubtitleSettings(
                                enabled = apiKey.trim().isNotEmpty(),
                                provider = provider,
                                apiKey = apiKey.trim(),
                                model = model.trim().ifBlank {
                                    if (provider == AiTranslateProvider.GEMINI) "gemini-2.5-flash" else "openai/gpt-4o-mini"
                                },
                                baseUrl = baseUrl.trim(),
                            ),
                        )
                    },
                )
            }
        }
    }
}
