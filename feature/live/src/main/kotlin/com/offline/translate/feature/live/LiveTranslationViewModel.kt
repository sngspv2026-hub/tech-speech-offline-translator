package com.offline.translate.feature.live

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.offline.translate.core.database.TranslationHistoryDao
import com.offline.translate.core.database.TranslationHistoryEntity
import com.offline.translate.core.datastore.AppSettingsDataStore
import com.offline.translate.core.datastore.UserSettings
import com.offline.translate.core.model.AppliedTermMatch
import com.offline.translate.core.model.AudioDeviceStatus
import com.offline.translate.core.model.AudioInputRoute
import com.offline.translate.core.model.AudioOutputRoute
import com.offline.translate.core.model.Language
import com.offline.translate.core.model.LanguagePair
import com.offline.translate.core.model.QualityProfile
import com.offline.translate.core.model.RoutingMode
import com.offline.translate.core.model.SpeechRecognitionEvent
import com.offline.translate.core.model.TechnicalDomain
import com.offline.translate.core.model.ThermalLevel
import com.offline.translate.engine.api.EngineRegistry
import com.offline.translate.engine.api.LanguagePackManager
import com.offline.translate.engine.api.StreamingTranslationPipeline
import com.offline.translate.engine.api.ThermalMonitor
import com.offline.translate.engine.api.VadEngine
import com.offline.translate.engine.asr.AndroidSystemAsrEngine
import com.offline.translate.engine.asr.MockAsrEngine
import com.offline.translate.engine.audio.AudioRoutingController
import com.offline.translate.engine.tts.PiperNeuralTtsEngine
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

data class ContinuousFeedItem(
    val id: Long,
    val directionLabel: String,
    val sourceText: String,
    val translatedText: String,
    val latencyMs: Long
)

data class LiveTranslationUiState(
    val pair: LanguagePair = LanguagePair(Language.RUSSIAN, Language.ENGLISH),
    val availableLanguages: List<Language> = Language.DEFAULT_LANGUAGES,
    val detectedSourceCode: String? = null,
    val selectedDomain: TechnicalDomain = TechnicalDomain.GENERAL_TECH,
    val availableDomains: List<TechnicalDomain> = TechnicalDomain.BUILT_IN_DOMAINS,
    val qualityProfile: QualityProfile = QualityProfile.BALANCED,
    val effectiveProfile: QualityProfile = QualityProfile.BALANCED,
    val thermalLevel: ThermalLevel = ThermalLevel.NORMAL,
    val inputText: String = "",
    val isTranslating: Boolean = false,
    val isRecording: Boolean = false,
    val isContinuousMode: Boolean = false,
    val isSpeechDetected: Boolean = false,
    val audioRmsDb: Float = -60f,
    val audioInputRoute: AudioInputRoute = AudioInputRoute.AUTO,
    val audioOutputRoute: AudioOutputRoute = AudioOutputRoute.AUTO,
    val audioDeviceStatus: AudioDeviceStatus = AudioDeviceStatus(),
    val continuousFeed: List<ContinuousFeedItem> = emptyList(),
    val sourceConfirmedText: String = "",
    val sourceUnstablePartialText: String = "",
    val translatedConfirmedText: String = "",
    val translatedUnstablePartialText: String = "",
    val isFinalSegment: Boolean = false,
    val routingUsed: RoutingMode = RoutingMode.DIRECT,
    val engineBackendName: String = "",
    val errorMessage: String? = null,
    val lastHistoryId: Long? = null,
    val isCurrentFavorite: Boolean = false,
    val appliedTerms: List<AppliedTermMatch> = emptyList(),
    val preservedTokens: List<String> = emptyList(),
    val endToEndLatencyMs: Long = 0L,
    val estimatedRamMb: Int = 145,
    val ttsEnabled: Boolean = true,
    val ttsSpeechRate: Float = 1.0f,
    val devMockMode: Boolean = false
)

@HiltViewModel
class LiveTranslationViewModel @Inject constructor(
    private val settingsDataStore: AppSettingsDataStore,
    private val pipeline: StreamingTranslationPipeline,
    private val engineRegistry: EngineRegistry,
    private val packManager: LanguagePackManager,
    private val thermalMonitor: ThermalMonitor,
    private val vadEngine: VadEngine,
    private val realAsrEngine: AndroidSystemAsrEngine,
    private val mockAsrEngine: MockAsrEngine,
    private val audioRoutingController: AudioRoutingController,
    private val piperTtsEngine: PiperNeuralTtsEngine,
    private val historyDao: TranslationHistoryDao
) : ViewModel() {

    private val _sessionState = MutableStateFlow(LiveTranslationUiState())
    private var recordingJob: Job? = null
    private var translationJob: Job? = null

    val uiState: StateFlow<LiveTranslationUiState> = combine(
        settingsDataStore.settingsFlow,
        _sessionState,
        packManager.availableLanguages,
        audioRoutingController.deviceStatus,
        engineRegistry.estimatedMemoryUsageMb
    ) { settings: UserSettings, session: LiveTranslationUiState, langs: List<Language>, audioDev: AudioDeviceStatus, ramMb: Int ->
        val pair = settings.activePair
        val domain = TechnicalDomain.byId(settings.defaultDomainId)
        audioRoutingController.updateRoutePreferences(settings.audioInputRoute, settings.audioOutputRoute)
        session.copy(
            pair = pair,
            availableLanguages = langs,
            selectedDomain = domain,
            qualityProfile = settings.qualityProfile,
            effectiveProfile = thermalMonitor.effectiveProfile(settings.qualityProfile),
            thermalLevel = thermalMonitor.thermalLevel.value,
            estimatedRamMb = ramMb,
            ttsEnabled = settings.ttsEnabled,
            ttsSpeechRate = settings.ttsSpeechRate,
            audioInputRoute = settings.audioInputRoute,
            audioOutputRoute = settings.audioOutputRoute,
            audioDeviceStatus = audioDev,
            devMockMode = settings.devMockMode
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = LiveTranslationUiState()
    )

    init {
        viewModelScope.launch {
            merge(realAsrEngine.events, mockAsrEngine.events).collect { speechEvent ->
                val continuous = _sessionState.value.isContinuousMode

                if (speechEvent.errorMessage != null && speechEvent.fullText.isBlank()) {
                    _sessionState.value = _sessionState.value.copy(
                        isRecording = false,
                        isContinuousMode = false,
                        isSpeechDetected = false,
                        isTranslating = false,
                        audioRmsDb = -60f,
                        errorMessage = speechEvent.errorMessage
                    )
                    pipeline.setRecordingState(false)
                    return@collect
                }

                val current = uiState.value
                // In Continuous "Translate Everything" mode, automatically route spoken language -> opposite language!
                val effectivePair = resolveContinuousPair(
                    configuredPair = current.pair,
                    spokenLanguageCode = speechEvent.languageCode,
                    isContinuous = continuous
                )

                _sessionState.value = _sessionState.value.copy(
                    inputText = speechEvent.fullText,
                    sourceConfirmedText = speechEvent.confirmedText,
                    sourceUnstablePartialText = speechEvent.unstableTailText,
                    audioRmsDb = speechEvent.audioRmsDb,
                    isSpeechDetected = !speechEvent.isFinal || continuous,
                    isRecording = continuous || !speechEvent.isFinal,
                    isTranslating = true,
                    errorMessage = null
                )

                // Always speak translated output in Continuous "Translate Everything" mode (to headset or speaker)
                val shouldSpeak = continuous || current.ttsEnabled
                val translated = pipeline.processSpeechEvent(
                    event = speechEvent,
                    pair = effectivePair,
                    domainId = current.selectedDomain.id,
                    requestedProfile = current.qualityProfile,
                    ttsEnabled = shouldSpeak,
                    speechRate = current.ttsSpeechRate
                )

                var savedId: Long? = null
                var updatedFeed = _sessionState.value.continuousFeed
                if (translated.isFinal && translated.errorMessage == null && translated.fullTranslatedText.isNotBlank()) {
                    savedId = historyDao.insert(
                        TranslationHistoryEntity(
                            sourceLang = translated.sourceLanguage,
                            targetLang = translated.targetLanguage,
                            domainId = translated.domainId,
                            sourceText = translated.normalizedSourceText,
                            translatedText = translated.fullTranslatedText,
                            routingMode = translated.routingUsed.name,
                            appliedTermsSummary = translated.appliedTerms.joinToString("; ") { "${it.sourceTerm}->${it.targetTerm}" },
                            latencyMs = translated.endToEndLatencyMs
                        )
                    )
                    if (continuous) {
                        val item = ContinuousFeedItem(
                            id = savedId,
                            directionLabel = "${translated.sourceLanguage.uppercase()} → ${translated.targetLanguage.uppercase()}",
                            sourceText = translated.normalizedSourceText,
                            translatedText = translated.fullTranslatedText,
                            latencyMs = translated.endToEndLatencyMs
                        )
                        updatedFeed = (listOf(item) + updatedFeed).take(8)
                    }
                }

                _sessionState.value = _sessionState.value.copy(
                    isTranslating = false,
                    isRecording = continuous || !speechEvent.isFinal,
                    detectedSourceCode = translated.detectedSourceLanguage ?: speechEvent.languageCode,
                    sourceConfirmedText = translated.normalizedSourceText.takeIf { speechEvent.isFinal } ?: speechEvent.confirmedText,
                    sourceUnstablePartialText = if (speechEvent.isFinal) "" else speechEvent.unstableTailText,
                    translatedConfirmedText = translated.translatedConfirmedText,
                    translatedUnstablePartialText = translated.translatedPreviewTailText,
                    continuousFeed = updatedFeed,
                    isFinalSegment = translated.isFinal,
                    routingUsed = translated.routingUsed,
                    engineBackendName = translated.engineBackendName,
                    errorMessage = translated.errorMessage,
                    lastHistoryId = savedId ?: _sessionState.value.lastHistoryId,
                    isCurrentFavorite = if (savedId != null) false else _sessionState.value.isCurrentFavorite,
                    appliedTerms = translated.appliedTerms,
                    preservedTokens = translated.preservedTokens,
                    endToEndLatencyMs = translated.endToEndLatencyMs
                )

                if (speechEvent.isFinal && !continuous) {
                    pipeline.setRecordingState(false)
                }
            }
        }
    }

    private fun resolveContinuousPair(
        configuredPair: LanguagePair,
        spokenLanguageCode: String,
        isContinuous: Boolean
    ): LanguagePair {
        if (!isContinuous) return configuredPair
        val detected = spokenLanguageCode.lowercase()
        val tgtCode = configuredPair.target.code.lowercase()
        val srcCode = if (configuredPair.source.isAuto) {
            if (tgtCode == "ru") "en" else "ru"
        } else {
            configuredPair.source.code.lowercase()
        }

        // Bidirectional continuous Auto-LID:
        // If user configured RU <-> TR and someone speaks TR -> translate TR -> RU!
        // If someone speaks RU -> translate RU -> TR!
        return if (detected == tgtCode && detected != srcCode) {
            LanguagePair(
                source = Language.byCodeOrCreate(detected),
                target = Language.byCodeOrCreate(srcCode)
            )
        } else if (detected == srcCode && detected != tgtCode) {
            LanguagePair(
                source = Language.byCodeOrCreate(detected),
                target = Language.byCodeOrCreate(tgtCode)
            )
        } else {
            LanguagePair(
                source = Language.AUTO,
                target = configuredPair.target
            )
        }
    }

    /**
     * Toggles the flagship Continuous Simultaneous Interpreter Mode ("Переводи всё"):
     * continuously listens via chosen Microphone (Headset / Phone / Auto), auto-detects spoken language
     * across both languages of the active pair, translates offline, and speaks continuously into Headset or Speaker!
     */
    fun toggleContinuousTranslateAll() {
        if (_sessionState.value.isContinuousMode) {
            stopRecording()
        } else {
            startContinuousTranslateAll()
        }
    }

    fun startContinuousTranslateAll() {
        if (_sessionState.value.isContinuousMode) return
        recordingJob?.cancel()
        _sessionState.value = _sessionState.value.copy(
            isContinuousMode = true,
            isRecording = true,
            isFinalSegment = false,
            errorMessage = null
        )
        pipeline.setRecordingState(true)
        piperTtsEngine.setContinuousQueueMode(true)

        recordingJob = viewModelScope.launch {
            val settings = settingsDataStore.settingsFlow.first()
            audioRoutingController.updateRoutePreferences(settings.audioInputRoute, settings.audioOutputRoute)
            engineRegistry.setDevMockMode(false)
            engineRegistry.acquireActivePair(settings.activePair, settings.qualityProfile)

            // Listen to BOTH languages of the active pair simultaneously for Offline Auto-LID.
            // If source is AUTO, prioritize target + remaining installed offline languages (en, tr, ru).
            val targetCode = settings.targetLanguageCode.takeIf { it != Language.AUTO_CODE } ?: "en"
            val candidates = buildList {
                if (settings.sourceLanguageCode != Language.AUTO_CODE) {
                    add(settings.sourceLanguageCode)
                }
                add(targetCode)
                addAll(listOf("en", "tr", "ru"))
            }.distinct()
            realAsrEngine.startContinuousStream(
                candidateLanguages = candidates,
                inputRoute = settings.audioInputRoute
            )
        }
    }

    fun setAudioInputRoute(route: AudioInputRoute) {
        viewModelScope.launch {
            settingsDataStore.setAudioInputRoute(route)
            val s = settingsDataStore.settingsFlow.first()
            audioRoutingController.updateRoutePreferences(route, s.audioOutputRoute)
            // If continuous translation is active, seamlessly re-bind microphone to the newly selected source!
            if (_sessionState.value.isContinuousMode) {
                stopRecording()
                startContinuousTranslateAll()
            }
        }
    }

    fun setAudioOutputRoute(route: AudioOutputRoute) {
        viewModelScope.launch {
            settingsDataStore.setAudioOutputRoute(route)
            val s = settingsDataStore.settingsFlow.first()
            audioRoutingController.updateRoutePreferences(s.audioInputRoute, route)
            audioRoutingController.applyOutputRoutingForTts(route)
        }
    }

    fun updateInputText(newText: String) {
        _sessionState.value = _sessionState.value.copy(
            inputText = newText,
            errorMessage = null
        )
    }

    fun clearAll() {
        translationJob?.cancel()
        _sessionState.value = _sessionState.value.copy(
            inputText = "",
            sourceConfirmedText = "",
            sourceUnstablePartialText = "",
            translatedConfirmedText = "",
            translatedUnstablePartialText = "",
            continuousFeed = emptyList(),
            errorMessage = null,
            appliedTerms = emptyList(),
            preservedTokens = emptyList(),
            lastHistoryId = null,
            isCurrentFavorite = false,
            isTranslating = false
        )
    }

    fun translateCurrentText() {
        if (_sessionState.value.isTranslating) return
        val rawText = _sessionState.value.inputText.trim()
        if (rawText.isEmpty()) {
            _sessionState.value = _sessionState.value.copy(
                errorMessage = "Поле ввода пустое. Введите текст или нажмите «Переводи всё»."
            )
            return
        }

        translationJob?.cancel()
        translationJob = viewModelScope.launch {
            _sessionState.value = _sessionState.value.copy(
                isTranslating = true,
                errorMessage = null,
                isFinalSegment = false
            )
            val s = settingsDataStore.settingsFlow.first()
            val seg = pipeline.processSpeechEvent(
                event = SpeechRecognitionEvent(
                    segmentId = System.currentTimeMillis(),
                    languageCode = if (s.autoDetectSource) "auto" else s.sourceLanguageCode,
                    confirmedText = rawText,
                    unstableTailText = "",
                    isFinal = true
                ),
                pair = s.activePair,
                domainId = s.defaultDomainId,
                requestedProfile = s.qualityProfile,
                ttsEnabled = false,
                speechRate = s.ttsSpeechRate
            )

            var savedId: Long? = null
            if (seg.errorMessage == null && seg.fullTranslatedText.isNotBlank()) {
                savedId = historyDao.insert(
                    TranslationHistoryEntity(
                        sourceLang = seg.sourceLanguage,
                        targetLang = seg.targetLanguage,
                        domainId = seg.domainId,
                        sourceText = seg.normalizedSourceText,
                        translatedText = seg.fullTranslatedText,
                        routingMode = seg.routingUsed.name,
                        appliedTermsSummary = seg.appliedTerms.joinToString("; ") { "${it.sourceTerm}->${it.targetTerm}" },
                        latencyMs = seg.endToEndLatencyMs
                    )
                )
            }

            _sessionState.value = _sessionState.value.copy(
                isTranslating = false,
                detectedSourceCode = seg.detectedSourceLanguage,
                sourceConfirmedText = seg.normalizedSourceText,
                sourceUnstablePartialText = "",
                translatedConfirmedText = seg.translatedConfirmedText,
                translatedUnstablePartialText = "",
                isFinalSegment = true,
                routingUsed = seg.routingUsed,
                engineBackendName = seg.engineBackendName,
                errorMessage = seg.errorMessage,
                lastHistoryId = savedId,
                isCurrentFavorite = false,
                appliedTerms = seg.appliedTerms,
                preservedTokens = seg.preservedTokens,
                endToEndLatencyMs = seg.endToEndLatencyMs
            )
        }
    }

    fun speakTranslatedResult() {
        val text = _sessionState.value.translatedConfirmedText.trim()
        if (text.isEmpty()) return
        viewModelScope.launch {
            val s = settingsDataStore.settingsFlow.first()
            audioRoutingController.updateRoutePreferences(s.audioInputRoute, s.audioOutputRoute)
            val bundle = engineRegistry.acquireActivePair(s.activePair, s.qualityProfile)
            bundle.ttsEngine.speak(text, s.targetLanguageCode, s.ttsSpeechRate)
        }
    }

    fun toggleFavoriteCurrentResult() {
        val id = _sessionState.value.lastHistoryId ?: return
        val newFav = !_sessionState.value.isCurrentFavorite
        viewModelScope.launch {
            historyDao.setFavorite(id, newFav)
            _sessionState.value = _sessionState.value.copy(isCurrentFavorite = newFav)
        }
    }

    fun onMicrophonePermissionDenied() {
        _sessionState.value = _sessionState.value.copy(
            isRecording = false,
            isContinuousMode = false,
            errorMessage = "Доступ к микрофону отклонён. Разрешите доступ к микрофону для голосового перевода."
        )
    }

    fun toggleRecording() {
        if (_sessionState.value.isRecording) {
            stopRecording()
        } else {
            startRecording()
        }
    }

    fun startRecording() {
        if (_sessionState.value.isRecording) return
        _sessionState.value = _sessionState.value.copy(
            isRecording = true,
            isContinuousMode = false,
            isFinalSegment = false,
            errorMessage = null
        )
        pipeline.setRecordingState(true)
        piperTtsEngine.setContinuousQueueMode(false)
        recordingJob?.cancel()
        recordingJob = viewModelScope.launch {
            val settings = settingsDataStore.settingsFlow.first()
            audioRoutingController.updateRoutePreferences(settings.audioInputRoute, settings.audioOutputRoute)
            engineRegistry.setDevMockMode(settings.devMockMode)
            val bundle = engineRegistry.acquireActivePair(settings.activePair, settings.qualityProfile)
            val langForSpeech = if (settings.autoDetectSource) settings.sourceLanguageCode else settings.activePair.source.code
            if (settings.devMockMode) {
                mockAsrEngine.simulateStreamingUtterance(languageCode = langForSpeech)
                _sessionState.value = _sessionState.value.copy(isRecording = false, isSpeechDetected = false, audioRmsDb = -60f)
                pipeline.setRecordingState(false)
            } else {
                bundle.asrEngine.startStream(langForSpeech)
            }
        }
    }

    fun stopRecording() {
        recordingJob?.cancel()
        piperTtsEngine.setContinuousQueueMode(false)
        viewModelScope.launch {
            val settings = settingsDataStore.settingsFlow.first()
            if (settings.devMockMode) {
                mockAsrEngine.finishStream()
            } else {
                realAsrEngine.finishStream()
            }
            vadEngine.reset()
            audioRoutingController.releaseSessionRouting()
            _sessionState.value = _sessionState.value.copy(
                isRecording = false,
                isContinuousMode = false,
                isSpeechDetected = false,
                audioRmsDb = -60f
            )
            pipeline.setRecordingState(false)
        }
    }

    fun dismissError() {
        _sessionState.value = _sessionState.value.copy(errorMessage = null)
    }

    fun selectSourceLanguage(language: Language) {
        viewModelScope.launch {
            val currentTarget = uiState.value.pair.target
            if (!language.isAuto && language.code == currentTarget.code) {
                settingsDataStore.swapLanguages(_sessionState.value.detectedSourceCode)
            } else {
                settingsDataStore.setLanguagePair(language.code, currentTarget.code)
            }
        }
    }

    fun selectTargetLanguage(language: Language) {
        viewModelScope.launch {
            val currentSource = uiState.value.pair.source
            if (!currentSource.isAuto && language.code == currentSource.code) {
                settingsDataStore.swapLanguages(_sessionState.value.detectedSourceCode)
            } else {
                val srcCode = if (currentSource.isAuto) Language.AUTO_CODE else currentSource.code
                settingsDataStore.setLanguagePair(srcCode, language.code)
            }
        }
    }

    fun swapLanguages() {
        viewModelScope.launch {
            val prevTranslated = _sessionState.value.translatedConfirmedText
            settingsDataStore.swapLanguages(_sessionState.value.detectedSourceCode)
            if (prevTranslated.isNotBlank()) {
                _sessionState.value = _sessionState.value.copy(inputText = prevTranslated)
            }
        }
    }

    fun selectDomain(domain: TechnicalDomain) {
        viewModelScope.launch {
            settingsDataStore.setDefaultDomain(domain.id)
        }
    }
}
