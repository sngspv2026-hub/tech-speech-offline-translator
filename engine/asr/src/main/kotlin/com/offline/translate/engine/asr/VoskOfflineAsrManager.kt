package com.offline.translate.engine.asr

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import com.offline.translate.core.common.SafeLogger
import com.offline.translate.core.model.AudioInputRoute
import com.offline.translate.core.model.SpeechRecognitionEvent
import com.offline.translate.engine.audio.AcousticEchoDuckingController
import com.offline.translate.engine.audio.AudioRoutingController
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request
import org.vosk.Model
import org.vosk.Recognizer
import java.io.File
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.ZipInputStream
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.log10
import kotlin.math.sqrt

enum class VoskInstallState {
    NOT_INSTALLED,
    DOWNLOADING,
    EXTRACTING,
    INSTALLED,
    FAILED
}

data class VoskModelInfo(
    val languageCode: String,
    val displayName: String,
    val downloadUrl: String,
    val approxSizeMb: Int,
    val state: VoskInstallState = VoskInstallState.NOT_INSTALLED,
    val progressPercent: Int = 0,
    val errorMessage: String? = null
)

/**
 * 100% On-Device Offline Streaming Speech Recognition powered by Vosk (`com.alphacephei:vosk-android`, Apache-2.0).
 *
 * Features in v5.0.0:
 * - Continuous "Translate Everything" loop (`continuousMode = true`): never stops between sentences!
 * - Parallel Offline Auto-LID: loads up to 2 Vosk models simultaneously (~200 MB RAM) and scores every spoken
 *   phrase across both languages via `VoskAutoLidScorer` word-level confidence (`setWords(true)`).
 * - Hardware Input Routing via `AudioRoutingController` (Bluetooth/Wired Headset Mic vs Phone Mic vs Auto).
 * - Acoustic Echo Ducking via `AcousticEchoDuckingController` (full duplex in headphones, anti-echo on loudspeaker).
 */
@Singleton
class VoskOfflineAsrManager @Inject constructor(
    @ApplicationContext private val context: Context,
    private val audioRoutingController: AudioRoutingController,
    private val echoDuckingController: AcousticEchoDuckingController
) {
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val json = Json { ignoreUnknownKeys = true }
    private val segmentCounter = AtomicLong(5000L)

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    private val modelsRoot: File
        get() = File(context.filesDir, "vosk_models").apply { mkdirs() }

    private val _modelsState = MutableStateFlow(buildInitialCatalog())
    val modelsState: StateFlow<Map<String, VoskModelInfo>> = _modelsState.asStateFlow()

    // 2-slot LRU pool (keeps max 2 small Vosk models = ~200 MB RAM for parallel Auto-LID)
    private val loadedModels = LinkedHashMap<String, Model>(3, 0.75f, true)
    private var captureJob: Job? = null
    private val agreementPolicy = LocalAgreementPolicy()

    init {
        refreshInstalledStatus()
    }

    fun refreshInstalledStatus() {
        val updated = _modelsState.value.mapValues { (code, info) ->
            if (info.state == VoskInstallState.DOWNLOADING || info.state == VoskInstallState.EXTRACTING) {
                info
            } else if (isModelInstalled(code)) {
                info.copy(state = VoskInstallState.INSTALLED, progressPercent = 100, errorMessage = null)
            } else {
                info.copy(state = VoskInstallState.NOT_INSTALLED, progressPercent = 0)
            }
        }
        _modelsState.value = updated
    }

    fun isModelInstalled(languageCode: String): Boolean {
        val dir = modelDirFor(languageCode)
        return dir.exists() && dir.isDirectory && (
            File(dir, "am/final.mdl").exists() ||
                File(dir, "final.mdl").exists() ||
                File(dir, "conf/model.conf").exists()
            )
    }

    fun getInstalledLanguages(): List<String> =
        listOf("ru", "en", "tr").filter { isModelInstalled(it) }

    private fun modelDirFor(languageCode: String): File =
        File(modelsRoot, languageCode.lowercase())

    suspend fun downloadModel(languageCode: String): Result<Unit> = withContext(Dispatchers.IO) {
        val code = languageCode.lowercase()
        val info = _modelsState.value[code] ?: return@withContext Result.failure(
            IllegalArgumentException("Нет Vosk-модели для языка $code")
        )

        updateModelState(code) {
            it.copy(state = VoskInstallState.DOWNLOADING, progressPercent = 0, errorMessage = null)
        }

        val zipFile = File(modelsRoot, "$code.zip.part")
        val stagingDir = File(modelsRoot, "${code}_staging").apply {
            deleteRecursively()
            mkdirs()
        }

        runCatching {
            val req = Request.Builder()
                .url(info.downloadUrl)
                .header("User-Agent", "TechSpeechTranslator/5.0")
                .get()
                .build()

            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) error("HTTP ${resp.code} при скачивании Vosk ($code)")
                val body = resp.body ?: error("Пустой ответ сервера")
                val totalLen = body.contentLength()
                var downloaded = 0L
                var lastPct = -1

                zipFile.outputStream().buffered().use { out ->
                    val buf = ByteArray(16384)
                    body.byteStream().use { input ->
                        var read = input.read(buf)
                        while (read >= 0) {
                            out.write(buf, 0, read)
                            downloaded += read
                            if (totalLen > 0) {
                                val pct = ((downloaded * 100L) / totalLen).toInt().coerceIn(0, 99)
                                if (pct != lastPct) {
                                    lastPct = pct
                                    updateModelState(code) { it.copy(progressPercent = pct) }
                                }
                            }
                            read = input.read(buf)
                        }
                    }
                }
            }

            updateModelState(code) { it.copy(state = VoskInstallState.EXTRACTING, progressPercent = 99) }

            ZipInputStream(zipFile.inputStream().buffered()).use { zis ->
                var entry = zis.nextEntry
                while (entry != null) {
                    val outFile = File(stagingDir, entry.name)
                    require(outFile.canonicalPath.startsWith(stagingDir.canonicalPath)) {
                        "Blocked zip-slip entry"
                    }
                    if (entry.isDirectory) {
                        outFile.mkdirs()
                    } else {
                        outFile.parentFile?.mkdirs()
                        outFile.outputStream().buffered().use { out -> zis.copyTo(out) }
                    }
                    zis.closeEntry()
                    entry = zis.nextEntry
                }
            }

            val subDirs = stagingDir.listFiles()?.filter { it.isDirectory }.orEmpty()
            val actualModelRoot = if (subDirs.size == 1) subDirs.first() else stagingDir

            val finalDir = modelDirFor(code)
            unloadSingleModel(code)
            if (finalDir.exists()) finalDir.deleteRecursively()
            check(actualModelRoot.renameTo(finalDir)) { "Не удалось установить папку модели Vosk" }
            stagingDir.deleteRecursively()
            zipFile.delete()

            updateModelState(code) {
                it.copy(state = VoskInstallState.INSTALLED, progressPercent = 100, errorMessage = null)
            }
            Unit
        }.onFailure { err ->
            zipFile.delete()
            stagingDir.deleteRecursively()
            val msg = err.localizedMessage ?: err.javaClass.simpleName
            updateModelState(code) {
                it.copy(state = VoskInstallState.FAILED, progressPercent = 0, errorMessage = msg)
            }
        }
    }

    suspend fun deleteModel(languageCode: String) = withContext(Dispatchers.IO) {
        val code = languageCode.lowercase()
        unloadSingleModel(code)
        modelDirFor(code).deleteRecursively()
        refreshInstalledStatus()
    }

    /**
     * Starts offline Vosk streaming recognition (single-utterance OR continuous "Translate Everything" mode)
     * across 1 or 2 parallel languages (for automatic offline language identification).
     */
    @SuppressLint("MissingPermission")
    fun startOfflineRecognition(
        candidateLanguages: List<String>,
        inputRoute: AudioInputRoute = AudioInputRoute.AUTO,
        continuousMode: Boolean = false,
        initialSegmentId: Long = segmentCounter.incrementAndGet(),
        onEvent: suspend (SpeechRecognitionEvent) -> Unit
    ): Boolean {
        val installedCandidates = candidateLanguages
            .map { it.lowercase() }
            .distinct()
            .filter { isModelInstalled(it) }
            .take(2) // Max 2 concurrent models (~200 MB RAM) for fast Auto-LID on mid-range phones

        if (installedCandidates.isEmpty()) return false

        stopOfflineRecognition()
        agreementPolicy.reset()

        captureJob = ioScope.launch {
            var audioRecord: AudioRecord? = null
            val activeRecognizers = linkedMapOf<String, Recognizer>()
            var currentSegId = initialSegmentId

            try {
                for (langCode in installedCandidates) {
                    val model = ensureModelLoaded(langCode)
                    val rec = Recognizer(model, SAMPLE_RATE_HZ.toFloat()).apply {
                        setWords(true) // Enables per-word confidence scoring for Parallel Offline Auto-LID
                    }
                    activeRecognizers[langCode] = rec
                }

                val minBuf = AudioRecord.getMinBufferSize(
                    SAMPLE_RATE_HZ,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT
                ).coerceAtLeast(4096)

                val record = AudioRecord(
                    MediaRecorder.AudioSource.VOICE_RECOGNITION,
                    SAMPLE_RATE_HZ,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    minBuf * 2
                )
                if (record.state != AudioRecord.STATE_INITIALIZED) {
                    record.release()
                    onEvent(
                        SpeechRecognitionEvent(
                            segmentId = currentSegId,
                            languageCode = installedCandidates.first(),
                            confirmedText = "",
                            unstableTailText = "",
                            isFinal = true,
                            errorMessage = "Не удалось открыть микрофон (AudioRecord). Проверьте разрешение RECORD_AUDIO."
                        )
                    )
                    return@launch
                }

                // Apply explicit Microphone routing (Bluetooth Headset vs Phone Built-In Mic vs Auto)
                audioRoutingController.applyInputRoutingForRecord(record, inputRoute)

                audioRecord = record
                record.startRecording()

                val buffer = ShortArray(2400) // 150 ms chunks at 16 kHz
                val byteBuf = ByteArray(buffer.size * 2)
                var lastPartialText = ""
                var phraseStartMs = System.currentTimeMillis()
                var wasEchoGated = false

                while (isActive) {
                    val readSamples = record.read(buffer, 0, buffer.size)
                    if (readSamples <= 0) continue

                    // Anti-echo ducking: when TTS plays via phone loudspeaker, gate mic frames + 250ms reverb guard.
                    // When TTS plays into Bluetooth/Wired headphones, full duplex stays 100% open!
                    val isHeadsetOut = audioRoutingController.isOutputRoutedToHeadset()
                    if (echoDuckingController.shouldGateMicrophoneFrame(isHeadsetActive = isHeadsetOut)) {
                        if (!wasEchoGated) {
                            wasEchoGated = true
                            activeRecognizers.values.forEach { it.reset() }
                            lastPartialText = ""
                        }
                        continue
                    } else if (wasEchoGated) {
                        wasEchoGated = false
                        phraseStartMs = System.currentTimeMillis()
                    }

                    val rmsDb = computeRmsDb(buffer, readSamples)
                    for (i in 0 until readSamples) {
                        val s = buffer[i].toInt()
                        byteBuf[i * 2] = (s and 0xFF).toByte()
                        byteBuf[i * 2 + 1] = ((s shr 8) and 0xFF).toByte()
                    }

                    var anyEndOfPhrase = false
                    for ((_, rec) in activeRecognizers) {
                        if (rec.acceptWaveForm(byteBuf, readSamples * 2)) {
                            anyEndOfPhrase = true
                        }
                    }

                    if (anyEndOfPhrase) {
                        val hypotheses = activeRecognizers.map { (lang, rec) ->
                            // Read final/result from every parallel recognizer and reset them in sync
                            val rawJson = rec.result.takeIf { !it.isNullOrBlank() && extractJsonField(it, "text").isNotBlank() }
                                ?: rec.finalResult
                            VoskAutoLidScorer.parseHypothesis(lang, rawJson)
                        }
                        val winner = VoskAutoLidScorer.pickBestCandidate(hypotheses)
                        if (winner != null && winner.text.isNotBlank()) {
                            val split = agreementPolicy.update(winner.text, isFinal = true)
                            onEvent(
                                SpeechRecognitionEvent(
                                    segmentId = currentSegId,
                                    languageCode = winner.languageCode,
                                    confirmedText = split.confirmedText,
                                    unstableTailText = "",
                                    isFinal = true,
                                    audioRmsDb = -58f,
                                    processingLatencyMs = (System.currentTimeMillis() - phraseStartMs).coerceAtLeast(1L)
                                )
                            )
                            lastPartialText = ""
                            if (!continuousMode) {
                                break
                            }
                            // Prepare seamlessly for the next spoken phrase in Continuous Mode!
                            currentSegId = segmentCounter.incrementAndGet()
                            phraseStartMs = System.currentTimeMillis()
                            agreementPolicy.reset()
                            activeRecognizers.values.forEach { it.reset() }
                        }
                    } else {
                        // Show live streaming partial text from the recognizer producing the richest partial hypothesis
                        var bestPartialLang = installedCandidates.first()
                        var bestPartial = ""
                        for ((lang, rec) in activeRecognizers) {
                            val p = extractJsonField(rec.partialResult, "partial")
                            if (p.length > bestPartial.length) {
                                bestPartial = p
                                bestPartialLang = lang
                            }
                        }
                        if (bestPartial.isNotBlank() && bestPartial != lastPartialText) {
                            lastPartialText = bestPartial
                            val split = agreementPolicy.update(bestPartial, isFinal = false)
                            onEvent(
                                SpeechRecognitionEvent(
                                    segmentId = currentSegId,
                                    languageCode = bestPartialLang,
                                    confirmedText = split.confirmedText,
                                    unstableTailText = split.unstableTailText,
                                    isFinal = false,
                                    audioRmsDb = rmsDb,
                                    processingLatencyMs = 60L
                                )
                            )
                        }
                    }
                }

                // Emit any remaining spoken phrase if user tapped Stop mid-sentence
                if (!isActive && activeRecognizers.isNotEmpty() && lastPartialText.isNotBlank()) {
                    val tailHyps = activeRecognizers.map { (lang, rec) ->
                        VoskAutoLidScorer.parseHypothesis(lang, rec.finalResult)
                    }
                    val tailWinner = VoskAutoLidScorer.pickBestCandidate(tailHyps)
                    if (tailWinner != null && tailWinner.text.isNotBlank()) {
                        val split = agreementPolicy.update(tailWinner.text, isFinal = true)
                        onEvent(
                            SpeechRecognitionEvent(
                                segmentId = currentSegId,
                                languageCode = tailWinner.languageCode,
                                confirmedText = split.confirmedText,
                                unstableTailText = "",
                                isFinal = true,
                                audioRmsDb = -60f,
                                processingLatencyMs = 50L
                            )
                        )
                    }
                }
            } catch (e: Throwable) {
                SafeLogger.w("VoskOfflineASR", "Offline ASR error: ${e.message}")
                onEvent(
                    SpeechRecognitionEvent(
                        segmentId = currentSegId,
                        languageCode = installedCandidates.first(),
                        confirmedText = "",
                        unstableTailText = "",
                        isFinal = true,
                        errorMessage = "Ошибка офлайн-голоса Vosk: ${e.localizedMessage ?: e.javaClass.simpleName}"
                    )
                )
            } finally {
                runCatching { audioRecord?.stop() }
                runCatching { audioRecord?.release() }
                activeRecognizers.values.forEach { runCatching { it.close() } }
                audioRoutingController.releaseSessionRouting()
            }
        }
        return true
    }

    fun stopOfflineRecognition() {
        captureJob?.cancel()
        captureJob = null
    }

    @Synchronized
    private fun ensureModelLoaded(code: String): Model {
        loadedModels[code]?.let { return it }
        // Evict oldest model if already holding 2 models to stay strictly within RAM budget (< 1.5 GB)
        while (loadedModels.size >= 2) {
            val oldestKey = loadedModels.keys.first()
            unloadSingleModel(oldestKey)
        }
        val newModel = Model(modelDirFor(code).absolutePath)
        loadedModels[code] = newModel
        return newModel
    }

    @Synchronized
    private fun unloadSingleModel(code: String) {
        loadedModels.remove(code)?.let { runCatching { it.close() } }
    }

    @Synchronized
    fun unloadModel() {
        loadedModels.values.forEach { runCatching { it.close() } }
        loadedModels.clear()
    }

    private fun extractJsonField(rawJson: String?, key: String): String {
        if (rawJson.isNullOrBlank()) return ""
        return runCatching {
            json.parseToJsonElement(rawJson).jsonObject[key]?.jsonPrimitive?.content?.trim().orEmpty()
        }.getOrDefault("")
    }

    private fun computeRmsDb(samples: ShortArray, count: Int): Float {
        if (count <= 0) return -60f
        var sum = 0.0
        for (i in 0 until count) {
            val v = samples[i] / 32768.0
            sum += v * v
        }
        val rms = sqrt(sum / count)
        return if (rms <= 1e-6) -60f else (20.0 * log10(rms)).toFloat().coerceIn(-60f, 0f)
    }

    private fun updateModelState(code: String, transform: (VoskModelInfo) -> VoskModelInfo) {
        val map = _modelsState.value.toMutableMap()
        val existing = map[code] ?: return
        map[code] = transform(existing)
        _modelsState.value = map
    }

    companion object {
        const val SAMPLE_RATE_HZ = 16000

        private fun buildInitialCatalog(): Map<String, VoskModelInfo> = linkedMapOf(
            "ru" to VoskModelInfo(
                languageCode = "ru",
                displayName = "Русский голос (Vosk Small RU)",
                downloadUrl = "https://alphacephei.com/vosk/models/vosk-model-small-ru-0.22.zip",
                approxSizeMb = 45
            ),
            "en" to VoskModelInfo(
                languageCode = "en",
                displayName = "Английский голос (Vosk Small EN)",
                downloadUrl = "https://alphacephei.com/vosk/models/vosk-model-small-en-us-0.15.zip",
                approxSizeMb = 40
            ),
            "tr" to VoskModelInfo(
                languageCode = "tr",
                displayName = "Турецкий голос (Vosk Small TR)",
                downloadUrl = "https://alphacephei.com/vosk/models/vosk-model-small-tr-0.3.zip",
                approxSizeMb = 35
            )
        )
    }
}
