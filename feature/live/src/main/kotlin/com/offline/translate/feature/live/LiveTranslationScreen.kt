package com.offline.translate.feature.live

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.ContentPaste
import androidx.compose.material.icons.filled.Headphones
import androidx.compose.material.icons.filled.Hearing
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.PhoneAndroid
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.Translate
import androidx.compose.material.icons.filled.VolumeUp
import androidx.compose.material.icons.outlined.StarBorder
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.FloatingActionButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.offline.translate.core.designsystem.AudioLevelIndicator
import com.offline.translate.core.designsystem.ErrorDiagnosticBanner
import com.offline.translate.core.designsystem.LanguagePairSelectorBar
import com.offline.translate.core.designsystem.StreamingTextPanel
import com.offline.translate.core.designsystem.TechnicalDomainSelectorRow
import com.offline.translate.core.model.AudioInputRoute
import com.offline.translate.core.model.AudioOutputRoute
import com.offline.translate.core.model.Language
import com.offline.translate.core.model.TechnicalDomain
import java.util.Locale

@Composable
fun LiveTranslationRoute(
    viewModel: LiveTranslationViewModel = hiltViewModel()
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val context = LocalContext.current
    var pendingContinuousAfterPerm by remember { mutableStateOf(false) }
    var fgsStarted by remember { mutableStateOf(false) }

    // Keep TranslationForegroundService running while "Переводи всё" is active so it works with locked screen!
    LaunchedEffect(state.isContinuousMode) {
        if (!state.isContinuousMode && !fgsStarted) return@LaunchedEffect
        runCatching {
            val svcIntent = Intent().apply {
                setClassName(context.packageName, "com.offline.translate.app.TranslationForegroundService")
                action = if (state.isContinuousMode) {
                    "com.offline.translate.app.START_FGS"
                } else {
                    "com.offline.translate.app.STOP_FGS"
                }
            }
            if (state.isContinuousMode) {
                fgsStarted = true
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(svcIntent)
                } else {
                    context.startService(svcIntent)
                }
            } else {
                fgsStarted = false
                context.startService(svcIntent)
            }
        }
    }

    val multiPermLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions()
    ) { _ ->
        val micGranted = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        if (micGranted) {
            if (pendingContinuousAfterPerm) {
                viewModel.startContinuousTranslateAll()
            } else {
                viewModel.startRecording()
            }
        } else {
            viewModel.onMicrophonePermissionDenied()
        }
    }

    fun requestPermissionsAndRun(continuous: Boolean) {
        val permsNeeded = buildList {
            if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                add(Manifest.permission.RECORD_AUDIO)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED
            ) {
                add(Manifest.permission.BLUETOOTH_CONNECT)
            }
        }
        if (permsNeeded.isEmpty()) {
            if (continuous) viewModel.toggleContinuousTranslateAll() else viewModel.toggleRecording()
        } else {
            pendingContinuousAfterPerm = continuous
            multiPermLauncher.launch(permsNeeded.toTypedArray())
        }
    }

    LiveTranslationScreen(
        state = state,
        onInputChanged = viewModel::updateInputText,
        onClear = viewModel::clearAll,
        onTranslateClick = viewModel::translateCurrentText,
        onToggleContinuousAll = {
            if (state.isContinuousMode) viewModel.stopRecording() else requestPermissionsAndRun(continuous = true)
        },
        onToggleRecord = {
            if (state.isRecording) viewModel.stopRecording() else requestPermissionsAndRun(continuous = false)
        },
        onSelectInputRoute = viewModel::setAudioInputRoute,
        onSelectOutputRoute = viewModel::setAudioOutputRoute,
        onSpeakTranslation = viewModel::speakTranslatedResult,
        onToggleFavorite = viewModel::toggleFavoriteCurrentResult,
        onDismissError = viewModel::dismissError,
        onSelectSource = viewModel::selectSourceLanguage,
        onSelectTarget = viewModel::selectTargetLanguage,
        onSwapLanguages = viewModel::swapLanguages,
        onSelectDomain = viewModel::selectDomain
    )
}

@Composable
fun LiveTranslationScreen(
    state: LiveTranslationUiState,
    onInputChanged: (String) -> Unit,
    onClear: () -> Unit,
    onTranslateClick: () -> Unit,
    onToggleContinuousAll: () -> Unit,
    onToggleRecord: () -> Unit,
    onSelectInputRoute: (AudioInputRoute) -> Unit,
    onSelectOutputRoute: (AudioOutputRoute) -> Unit,
    onSpeakTranslation: () -> Unit,
    onToggleFavorite: () -> Unit,
    onDismissError: () -> Unit,
    onSelectSource: (Language) -> Unit,
    onSelectTarget: (Language) -> Unit,
    onSwapLanguages: () -> Unit,
    onSelectDomain: (TechnicalDomain) -> Unit,
    modifier: Modifier = Modifier
) {
    val uiLocale = Locale.getDefault().language.takeIf { it in setOf("ru", "en", "tr") } ?: "ru"
    val clipboard = LocalClipboardManager.current
    var copiedFeedback by remember { mutableStateOf(false) }

    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp, vertical = 10.dp)
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // 1. Language Pair Selector (Auto-detect, RU, EN, TR + Swap)
        LanguagePairSelectorBar(
            pair = state.pair,
            availableLanguages = state.availableLanguages,
            uiLocale = uiLocale,
            onSelectSource = onSelectSource,
            onSelectTarget = onSelectTarget,
            onSwap = onSwapLanguages,
            swapContentDescription = "Поменять языки местами",
            allowAutoDetect = true,
            detectedSourceCode = state.detectedSourceCode
        )

        // 2. Flagship Continuous "Переводи всё" Card with Headset / Phone Mic & Output Selector
        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(18.dp),
            colors = CardDefaults.cardColors(
                containerColor = if (state.isContinuousMode) {
                    MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.75f)
                } else {
                    MaterialTheme.colorScheme.surface
                }
            ),
            elevation = CardDefaults.cardElevation(defaultElevation = 2.dp)
        ) {
            Column(
                modifier = Modifier.padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.weight(1f)) {
                        Icon(
                            imageVector = if (state.audioDeviceStatus.isHeadsetConnected) Icons.Default.Headphones else Icons.Default.PhoneAndroid,
                            contentDescription = null,
                            tint = if (state.audioDeviceStatus.isHeadsetConnected) {
                                MaterialTheme.colorScheme.secondary
                            } else {
                                MaterialTheme.colorScheme.primary
                            },
                            modifier = Modifier.size(20.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            text = if (state.audioDeviceStatus.isHeadsetConnected) {
                                "Гарнитура: ${state.audioDeviceStatus.headsetName}"
                            } else {
                                "Телефон (гарнитура не подключена)"
                            },
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                    if (state.isContinuousMode) {
                        Text(
                            text = "● LIVE",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.error,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }

                // Big One-Tap "Переводи всё" Continuous Button
                Button(
                    onClick = onToggleContinuousAll,
                    shape = RoundedCornerShape(14.dp),
                    colors = if (state.isContinuousMode) {
                        ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)
                    } else {
                        ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.primary)
                    },
                    contentPadding = PaddingValues(vertical = 13.dp, horizontal = 16.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Icon(
                        imageVector = if (state.isContinuousMode) Icons.Default.Stop else Icons.Default.Hearing,
                        contentDescription = null,
                        modifier = Modifier.size(22.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = if (state.isContinuousMode) {
                            "Остановить «Переводи всё»"
                        } else {
                            "Переводи всё (Непрерывно + Авто-язык)"
                        },
                        fontWeight = FontWeight.Bold
                    )
                }

                if (state.isContinuousMode) {
                    AudioLevelIndicator(
                        rmsDb = state.audioRmsDb,
                        isSpeechDetected = state.isSpeechDetected
                    )
                    Text(
                        text = "Вход: ${state.audioDeviceStatus.activeInputLabel} → Вывод: ${state.audioDeviceStatus.activeOutputLabel}",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                // Microphone Input Route Selector (Auto / Headset Mic / Phone Mic)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("Микрофон:", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold)
                    FilterChip(
                        selected = state.audioInputRoute == AudioInputRoute.AUTO,
                        onClick = { onSelectInputRoute(AudioInputRoute.AUTO) },
                        label = { Text("Авто") }
                    )
                    FilterChip(
                        selected = state.audioInputRoute == AudioInputRoute.HEADSET_MIC,
                        onClick = { onSelectInputRoute(AudioInputRoute.HEADSET_MIC) },
                        label = { Text("Гарнитура") }
                    )
                    FilterChip(
                        selected = state.audioInputRoute == AudioInputRoute.PHONE_MIC,
                        onClick = { onSelectInputRoute(AudioInputRoute.PHONE_MIC) },
                        label = { Text("Телефон") }
                    )
                }

                // Audio Output Route Selector (Auto / Headset / Loudspeaker)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("Озвучка:", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold)
                    FilterChip(
                        selected = state.audioOutputRoute == AudioOutputRoute.AUTO,
                        onClick = { onSelectOutputRoute(AudioOutputRoute.AUTO) },
                        label = { Text("Авто") }
                    )
                    FilterChip(
                        selected = state.audioOutputRoute == AudioOutputRoute.HEADSET,
                        onClick = { onSelectOutputRoute(AudioOutputRoute.HEADSET) },
                        label = { Text("В наушники") }
                    )
                    FilterChip(
                        selected = state.audioOutputRoute == AudioOutputRoute.SPEAKER,
                        onClick = { onSelectOutputRoute(AudioOutputRoute.SPEAKER) },
                        label = { Text("В динамик") }
                    )
                }
            }
        }

        // 3. Technical Domain Selector
        TechnicalDomainSelectorRow(
            domains = state.availableDomains,
            selectedDomainId = state.selectedDomain.id,
            uiLocale = uiLocale,
            onSelectDomain = onSelectDomain
        )

        if (state.isTranslating || (state.isRecording && !state.isContinuousMode)) {
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        }

        if (state.errorMessage != null) {
            ErrorDiagnosticBanner(
                errorMessage = state.errorMessage,
                onRetry = if (state.inputText.isNotBlank()) onTranslateClick else null,
                onDismiss = onDismissError
            )
        }

        // 4. Rolling Live Continuous Transcript Feed (shown during / after "Переводи всё")
        if (state.continuousFeed.isNotEmpty()) {
            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(16.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
            ) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "Лента синхронного перевода",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.primary,
                            fontWeight = FontWeight.SemiBold
                        )
                        IconButton(onClick = onClear, modifier = Modifier.size(28.dp)) {
                            Icon(Icons.Default.Clear, contentDescription = "Очистить ленту", modifier = Modifier.size(18.dp))
                        }
                    }
                    state.continuousFeed.forEachIndexed { idx, entry ->
                        if (idx > 0) HorizontalDivider()
                        Text(
                            text = "${entry.directionLabel} • ${entry.latencyMs} ms",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Text(text = entry.sourceText, style = MaterialTheme.typography.bodyMedium)
                        Text(
                            text = entry.translatedText,
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.secondary,
                            fontWeight = FontWeight.Medium
                        )
                    }
                }
            }
        }

        // 5. Source Input Card (Text input + Clear + Paste + Translate + Single-phrase Mic)
        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(16.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            elevation = CardDefaults.cardElevation(defaultElevation = 2.dp)
        ) {
            Column(
                modifier = Modifier.padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                OutlinedTextField(
                    value = state.inputText,
                    onValueChange = {
                        copiedFeedback = false
                        onInputChanged(it)
                    },
                    label = {
                        val srcLabel = if (state.pair.source.isAuto) {
                            "Исходный текст (Авто: RU / EN / TR)"
                        } else {
                            "Исходный текст (${state.pair.source.localizedName(uiLocale)})"
                        }
                        Text(srcLabel)
                    },
                    placeholder = { Text("Введите текст или нажмите «Переводи всё» выше...") },
                    trailingIcon = {
                        if (state.inputText.isNotEmpty()) {
                            IconButton(onClick = {
                                copiedFeedback = false
                                onClear()
                            }) {
                                Icon(Icons.Default.Clear, contentDescription = "Очистить поле")
                            }
                        }
                    },
                    minLines = 3,
                    maxLines = 7,
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth()
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    OutlinedButton(
                        onClick = {
                            val clip = clipboard.getText()?.text
                            if (!clip.isNullOrBlank()) onInputChanged(clip)
                        },
                        shape = RoundedCornerShape(12.dp),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp)
                    ) {
                        Icon(Icons.Default.ContentPaste, contentDescription = "Вставить", modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Вставить")
                    }

                    Button(
                        onClick = {
                            copiedFeedback = false
                            onTranslateClick()
                        },
                        enabled = !state.isTranslating && state.inputText.isNotBlank(),
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.weight(1f),
                        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp)
                    ) {
                        if (state.isTranslating) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(18.dp),
                                strokeWidth = 2.dp,
                                color = MaterialTheme.colorScheme.onPrimary
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text("Перевод...")
                        } else {
                            Icon(Icons.Default.Translate, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(modifier = Modifier.width(8.dp))
                            Text("Перевести", fontWeight = FontWeight.SemiBold)
                        }
                    }

                    val micDesc = if (state.isRecording) "Остановить запись" else "Сказать 1 фразу"
                    FloatingActionButton(
                        onClick = onToggleRecord,
                        shape = CircleShape,
                        containerColor = if (state.isRecording && !state.isContinuousMode) {
                            MaterialTheme.colorScheme.error
                        } else {
                            MaterialTheme.colorScheme.primaryContainer
                        },
                        elevation = FloatingActionButtonDefaults.elevation(defaultElevation = 3.dp),
                        modifier = Modifier
                            .size(50.dp)
                            .semantics { contentDescription = micDesc }
                    ) {
                        Icon(
                            imageVector = if (state.isRecording && !state.isContinuousMode) Icons.Default.Stop else Icons.Default.Mic,
                            contentDescription = micDesc,
                            tint = if (state.isRecording && !state.isContinuousMode) {
                                MaterialTheme.colorScheme.onError
                            } else {
                                MaterialTheme.colorScheme.onPrimaryContainer
                            }
                        )
                    }
                }
            }
        }

        // 6. High-Contrast Translation Result Area with Copy, Speak (TTS), and Favorite
        val backendBadge = buildString {
            if (state.engineBackendName.isNotBlank()) append(state.engineBackendName)
            if (state.endToEndLatencyMs > 0) {
                if (isNotEmpty()) append(" • ")
                append("${state.endToEndLatencyMs} ms")
            }
        }.ifBlank { null }

        StreamingTextPanel(
            title = "Перевод (${state.pair.target.localizedName(uiLocale)})",
            confirmedText = state.translatedConfirmedText,
            unstablePartialText = state.translatedUnstablePartialText,
            isFinal = state.isFinalSegment,
            placeholderText = "Результат перевода появится здесь...",
            appliedTerms = state.appliedTerms,
            latencyBadgeText = backendBadge,
            actionsRow = if (state.translatedConfirmedText.isNotBlank()) {
                {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            FilledTonalIconButton(onClick = {
                                clipboard.setText(AnnotatedString(state.translatedConfirmedText))
                                copiedFeedback = true
                            }) {
                                Icon(Icons.Default.ContentCopy, contentDescription = "Копировать")
                            }
                            FilledTonalIconButton(onClick = onSpeakTranslation) {
                                Icon(Icons.Default.VolumeUp, contentDescription = "Озвучить")
                            }
                            if (state.lastHistoryId != null) {
                                FilledTonalIconButton(onClick = onToggleFavorite) {
                                    Icon(
                                        imageVector = if (state.isCurrentFavorite) Icons.Filled.Star else Icons.Outlined.StarBorder,
                                        contentDescription = "В избранное"
                                    )
                                }
                            }
                        }
                        if (copiedFeedback) {
                            Text(
                                text = "✓ Скопировано",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.secondary,
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                    }
                }
            } else null
        )

        Spacer(modifier = Modifier.height(8.dp))
    }
}
