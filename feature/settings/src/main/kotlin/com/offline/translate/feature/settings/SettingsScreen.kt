package com.offline.translate.feature.settings

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.CloudOff
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.offline.translate.core.datastore.AppSettingsDataStore
import com.offline.translate.core.datastore.AppThemeMode
import com.offline.translate.core.datastore.TtsEnginePreference
import com.offline.translate.core.datastore.UserSettings
import com.offline.translate.core.model.QualityProfile
import com.offline.translate.engine.api.EngineRegistry
import com.offline.translate.engine.api.HardwareBenchmarkRunner
import com.offline.translate.engine.asr.VoskInstallState
import com.offline.translate.engine.asr.VoskModelInfo
import com.offline.translate.engine.asr.VoskOfflineAsrManager
import com.offline.translate.engine.mt.OfflineNeuralTranslationEngine
import com.offline.translate.engine.mt.OfflineSelfTestRow
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.util.Locale
import javax.inject.Inject

data class OfflineCenterState(
    val isDownloadingMt: Boolean = false,
    val mtStatusMessage: String = "",
    val mtErrorMessage: String? = null,
    val isRunningSelfTest: Boolean = false,
    val selfTestResults: List<OfflineSelfTestRow> = emptyList()
)

data class SettingsUiState(
    val settings: UserSettings = UserSettings(),
    val downloadedMtLangs: Set<String> = emptySet(),
    val voskModels: Map<String, VoskModelInfo> = emptyMap(),
    val offlineCenter: OfflineCenterState = OfflineCenterState(),
    val estimatedRamMb: Int = 145
) {
    val isAllMtOfflineReady: Boolean
        get() = downloadedMtLangs.contains("ru") && downloadedMtLangs.contains("tr")
}

@HiltViewModel
class SettingsViewModel @Inject constructor(
    private val settingsDataStore: AppSettingsDataStore,
    private val engineRegistry: EngineRegistry,
    private val directMtEngine: OfflineNeuralTranslationEngine,
    private val voskAsrManager: VoskOfflineAsrManager,
    private val benchmarkRunner: HardwareBenchmarkRunner
) : ViewModel() {

    private val _offlineCenter = MutableStateFlow(OfflineCenterState())

    val state: StateFlow<SettingsUiState> = combine(
        settingsDataStore.settingsFlow,
        directMtEngine.downloadedOfflineLangs,
        voskAsrManager.modelsState,
        _offlineCenter,
        engineRegistry.estimatedMemoryUsageMb
    ) { settings, mtLangs, voskMap, center, ramMb ->
        SettingsUiState(
            settings = settings,
            downloadedMtLangs = mtLangs,
            voskModels = voskMap,
            offlineCenter = center,
            estimatedRamMb = ramMb
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), SettingsUiState())

    fun refreshOfflineStatuses() {
        viewModelScope.launch {
            directMtEngine.refreshDownloadedOfflineStatus()
            voskAsrManager.refreshInstalledStatus()
        }
    }

    fun downloadAllOfflineMtModels() {
        if (_offlineCenter.value.isDownloadingMt) return
        viewModelScope.launch {
            _offlineCenter.value = _offlineCenter.value.copy(
                isDownloadingMt = true,
                mtStatusMessage = "Подготовка загрузки нейросетей ML Kit (RU + TR)...",
                mtErrorMessage = null
            )
            val result = directMtEngine.downloadAllCoreOfflineModels { stepMsg ->
                _offlineCenter.value = _offlineCenter.value.copy(mtStatusMessage = stepMsg)
            }
            if (result.isSuccess) {
                _offlineCenter.value = _offlineCenter.value.copy(
                    isDownloadingMt = false,
                    mtStatusMessage = "✓ Все 6 направлений (RU ↔ EN ↔ TR) готовы к работе без интернета!",
                    mtErrorMessage = null
                )
            } else {
                _offlineCenter.value = _offlineCenter.value.copy(
                    isDownloadingMt = false,
                    mtStatusMessage = "",
                    mtErrorMessage = result.exceptionOrNull()?.localizedMessage
                        ?: "Не удалось скачать модели ML Kit. Проверьте интернет-соединение."
                )
            }
        }
    }

    fun deleteOfflineMtModels() {
        viewModelScope.launch {
            directMtEngine.deleteOfflineMlKitModels()
            _offlineCenter.value = _offlineCenter.value.copy(
                mtStatusMessage = "Офлайн-модели ML Kit удалены",
                selfTestResults = emptyList()
            )
        }
    }

    fun runOffline6DirectionSelfTest() {
        if (_offlineCenter.value.isRunningSelfTest) return
        viewModelScope.launch {
            _offlineCenter.value = _offlineCenter.value.copy(isRunningSelfTest = true)
            val rows = directMtEngine.runOfflineSelfTest6Directions()
            _offlineCenter.value = _offlineCenter.value.copy(
                isRunningSelfTest = false,
                selfTestResults = rows
            )
        }
    }

    fun downloadVoskVoiceModel(langCode: String) {
        viewModelScope.launch {
            voskAsrManager.downloadModel(langCode)
        }
    }

    fun deleteVoskVoiceModel(langCode: String) {
        viewModelScope.launch {
            voskAsrManager.deleteModel(langCode)
        }
    }

    fun setForceOfflineOnly(enabled: Boolean) {
        viewModelScope.launch {
            directMtEngine.forceOfflineOnly = enabled
            settingsDataStore.setForceOfflineOnly(enabled)
        }
    }

    fun selectTheme(mode: AppThemeMode) {
        viewModelScope.launch { settingsDataStore.setThemeMode(mode) }
    }

    fun setAutoDetectSource(enabled: Boolean) {
        viewModelScope.launch { settingsDataStore.setAutoDetectSource(enabled) }
    }

    fun selectProfile(profile: QualityProfile) {
        viewModelScope.launch { settingsDataStore.setQualityProfile(profile) }
    }

    fun setTtsEnabled(enabled: Boolean) {
        viewModelScope.launch { settingsDataStore.setTtsEnabled(enabled) }
    }

    fun setTtsSpeechRate(rate: Float) {
        viewModelScope.launch { settingsDataStore.setTtsSpeechRate(rate) }
    }

    fun selectTtsEngine(pref: TtsEnginePreference) {
        viewModelScope.launch { settingsDataStore.setTtsEnginePreference(pref) }
    }

    fun runHardwareBenchmark() {
        viewModelScope.launch {
            val res = benchmarkRunner.runMicroBenchmark()
            settingsDataStore.saveBenchmarkResult(res)
        }
    }
}

@Composable
fun SettingsRoute(
    viewModel: SettingsViewModel = hiltViewModel()
) {
    val state by viewModel.state.collectAsStateWithLifecycle()

    LaunchedEffect(Unit) {
        viewModel.refreshOfflineStatuses()
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp)
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Text("Центр офлайн-моделей и Настройки", style = MaterialTheme.typography.headlineSmall)

        // 1. Force Offline Only Mode Card
        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(16.dp),
            colors = CardDefaults.cardColors(
                containerColor = if (state.settings.forceOfflineOnly) {
                    MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.6f)
                } else {
                    MaterialTheme.colorScheme.surface
                }
            ),
            elevation = CardDefaults.cardElevation(defaultElevation = 2.dp)
        ) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.weight(1f)) {
                        Icon(Icons.Default.CloudOff, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                        Spacer(modifier = Modifier.width(8.dp))
                        Text("Режим «Только офлайн»", style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.SemiBold)
                    }
                    Switch(
                        checked = state.settings.forceOfflineOnly,
                        onCheckedChange = viewModel::setForceOfflineOnly
                    )
                }
                Text(
                    text = "Полностью запрещает сетевые запросы при переводе. Используются только локальные модели на телефоне.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        // 2. Offline Neural Translation (ML Kit RU + EN + TR) + 6-Direction Offline Self-Test
        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(16.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            elevation = CardDefaults.cardElevation(defaultElevation = 2.dp)
        ) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "1. Офлайн-перевод (RU ↔ EN ↔ TR)",
                        style = MaterialTheme.typography.bodyLarge,
                        fontWeight = FontWeight.SemiBold
                    )
                    if (state.isAllMtOfflineReady) {
                        Icon(Icons.Default.CheckCircle, contentDescription = "Готово", tint = MaterialTheme.colorScheme.secondary)
                    }
                }

                val ruReady = state.downloadedMtLangs.contains("ru")
                val trReady = state.downloadedMtLangs.contains("tr")
                Text(
                    text = "• Русский ↔ Английский (~30 МБ): ${if (ruReady) "✓ Скачано (офлайн готов)" else "Не скачано"}\n" +
                        "• Турецкий ↔ Английский + RU↔TR (~30 МБ): ${if (trReady) "✓ Скачано (офлайн готов)" else "Не скачано"}\n" +
                        "• Офлайн Фото OCR (RU/EN/TR): ✓ Встроен в APK (работает сразу)",
                    style = MaterialTheme.typography.bodyMedium
                )

                if (state.offlineCenter.isDownloadingMt) {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
                if (state.offlineCenter.mtStatusMessage.isNotBlank()) {
                    Text(
                        text = state.offlineCenter.mtStatusMessage,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.secondary,
                        fontWeight = FontWeight.Medium
                    )
                }
                if (state.offlineCenter.mtErrorMessage != null) {
                    Text(
                        text = "⚠ ${state.offlineCenter.mtErrorMessage}",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.error
                    )
                }

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        onClick = viewModel::downloadAllOfflineMtModels,
                        enabled = !state.offlineCenter.isDownloadingMt,
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.weight(1f)
                    ) {
                        Icon(Icons.Default.Download, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(if (state.isAllMtOfflineReady) "Проверить / Обновить" else "Скачать офлайн (60 МБ)")
                    }
                    if (ruReady || trReady) {
                        IconButton(onClick = viewModel::deleteOfflineMtModels) {
                            Icon(Icons.Default.Delete, contentDescription = "Удалить модели")
                        }
                    }
                }

                // Built-in 6-Direction Strictly Offline Self-Test
                OutlinedButton(
                    onClick = viewModel::runOffline6DirectionSelfTest,
                    enabled = !state.offlineCenter.isRunningSelfTest,
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    if (state.offlineCenter.isRunningSelfTest) {
                        CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                        Spacer(modifier = Modifier.width(8.dp))
                        Text("Тестирование офлайн-моделей...")
                    } else {
                        Icon(Icons.Default.PlayArrow, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Тест офлайн-перевода (все 6 направлений)")
                    }
                }

                if (state.offlineCenter.selfTestResults.isNotEmpty()) {
                    HorizontalDivider()
                    state.offlineCenter.selfTestResults.forEach { row ->
                        val mark = if (row.passed) "✓" else "✗"
                        val detail = if (row.passed) {
                            "${row.translatedText} (${row.latencyMs} ms)"
                        } else {
                            row.error ?: "Ошибка"
                        }
                        Text(
                            text = "$mark ${row.directionLabel}: $detail",
                            style = MaterialTheme.typography.labelMedium,
                            color = if (row.passed) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.error
                        )
                    }
                }
            }
        }

        // 3. Offline Streaming Voice Recognition (Vosk Android — works in Airplane Mode without Google!)
        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(16.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            elevation = CardDefaults.cardElevation(defaultElevation = 2.dp)
        ) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Default.Mic, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = "2. Офлайн распознавание речи (Vosk ASR)",
                        style = MaterialTheme.typography.bodyLarge,
                        fontWeight = FontWeight.SemiBold
                    )
                }
                Text(
                    text = "Позволяет диктовать голосом и переводить разговоры полностью без интернета и без Google-сервисов.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                state.voskModels.values.forEach { model ->
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(model.displayName, fontWeight = FontWeight.Medium)
                                val sub = when (model.state) {
                                    VoskInstallState.INSTALLED -> "✓ Установлено (~${model.approxSizeMb} МБ, офлайн активен)"
                                    VoskInstallState.DOWNLOADING -> "Скачивание: ${model.progressPercent}%"
                                    VoskInstallState.EXTRACTING -> "Распаковка модели..."
                                    VoskInstallState.FAILED -> "⚠ Ошибка: ${model.errorMessage ?: "сбой сети"}"
                                    VoskInstallState.NOT_INSTALLED -> "Размер ~${model.approxSizeMb} МБ"
                                }
                                Text(
                                    text = sub,
                                    style = MaterialTheme.typography.labelMedium,
                                    color = when (model.state) {
                                        VoskInstallState.INSTALLED -> MaterialTheme.colorScheme.secondary
                                        VoskInstallState.FAILED -> MaterialTheme.colorScheme.error
                                        else -> MaterialTheme.colorScheme.onSurfaceVariant
                                    }
                                )
                            }
                            if (model.state == VoskInstallState.INSTALLED) {
                                IconButton(onClick = { viewModel.deleteVoskVoiceModel(model.languageCode) }) {
                                    Icon(Icons.Default.Delete, contentDescription = "Удалить голос")
                                }
                            } else {
                                OutlinedButton(
                                    onClick = { viewModel.downloadVoskVoiceModel(model.languageCode) },
                                    enabled = model.state != VoskInstallState.DOWNLOADING && model.state != VoskInstallState.EXTRACTING,
                                    shape = RoundedCornerShape(10.dp)
                                ) {
                                    Text("Скачать")
                                }
                            }
                        }
                        if (model.state == VoskInstallState.DOWNLOADING || model.state == VoskInstallState.EXTRACTING) {
                            LinearProgressIndicator(
                                progress = { model.progressPercent / 100f },
                                modifier = Modifier.fillMaxWidth()
                            )
                        }
                    }
                }
            }
        }

        // 4. Theme & Auto-Detect Language
        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(16.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
        ) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("Оформление и Язык", style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.SemiBold)
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    val themeLabels = mapOf(
                        AppThemeMode.SYSTEM to "Системная",
                        AppThemeMode.LIGHT to "Светлая",
                        AppThemeMode.DARK to "Тёмная"
                    )
                    AppThemeMode.entries.forEach { mode ->
                        FilterChip(
                            selected = state.settings.themeMode == mode,
                            onClick = { viewModel.selectTheme(mode) },
                            label = { Text(themeLabels[mode] ?: mode.name) }
                        )
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("Автоопределение исходного языка (RU / EN / TR)", modifier = Modifier.weight(1f))
                    Switch(
                        checked = state.settings.autoDetectSource,
                        onCheckedChange = viewModel::setAutoDetectSource
                    )
                }
            }
        }

        // 5. TTS Voice & Speed Settings
        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(16.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
        ) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("Автоозвучка голосового перевода (TTS)", style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                    Switch(
                        checked = state.settings.ttsEnabled,
                        onCheckedChange = viewModel::setTtsEnabled
                    )
                }
                Text(
                    text = "Скорость речи: ${String.format(Locale.US, "%.2fx", state.settings.ttsSpeechRate)}",
                    style = MaterialTheme.typography.bodyMedium
                )
                Slider(
                    value = state.settings.ttsSpeechRate,
                    onValueChange = viewModel::setTtsSpeechRate,
                    valueRange = 0.5f..2.0f,
                    steps = 5
                )
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    FilterChip(
                        selected = state.settings.ttsEnginePreference == TtsEnginePreference.ANDROID_SYSTEM_OFFLINE,
                        onClick = { viewModel.selectTtsEngine(TtsEnginePreference.ANDROID_SYSTEM_OFFLINE) },
                        label = { Text("Системный офлайн TTS") }
                    )
                    FilterChip(
                        selected = state.settings.ttsEnginePreference == TtsEnginePreference.PIPER_NEURAL,
                        onClick = { viewModel.selectTtsEngine(TtsEnginePreference.PIPER_NEURAL) },
                        label = { Text("Piper VITS Neural") }
                    )
                }
            }
        }

        // 6. Performance Profile & Hardware Benchmark
        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(16.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
        ) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Производительность и диагностика", style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.SemiBold)
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    QualityProfile.entries.forEach { profile ->
                        FilterChip(
                            selected = state.settings.qualityProfile == profile,
                            onClick = { viewModel.selectProfile(profile) },
                            label = { Text(profile.name) }
                        )
                    }
                }
                Text(
                    text = "Потребление RAM активной парой: ${state.estimatedRamMb} МБ (бюджет < 1500 МБ)",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.secondary
                )
                val bench = state.settings.benchmarkResult
                if (bench != null) {
                    Text(
                        text = "${bench.deviceModel} (${bench.socName}, ${bench.totalRamMb} MB RAM) • ${bench.optimalCpuThreads} потоков",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                OutlinedButton(onClick = viewModel::runHardwareBenchmark) {
                    Text("Обновить замер устройства")
                }
            }
        }

        Spacer(modifier = Modifier.height(16.dp))
    }
}
