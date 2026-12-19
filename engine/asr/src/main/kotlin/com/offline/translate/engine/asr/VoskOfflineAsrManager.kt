package com.offline.translate.engine.asr

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import com.offline.translate.core.common.SafeLogger
import com.offline.translate.core.model.SpeechRecognitionEvent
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
 * Works completely without Google Play Services or Internet (even in Airplane Mode) for RU, EN, and TR!
 */
@Singleton
class VoskOfflineAsrManager @Inject constructor(
    @ApplicationContext private val context: Context
) {
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val json = Json { ignoreUnknownKeys = true }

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

    private var loadedModelLang: String? = null
    private var loadedModel: Model? = null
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
                .header("User-Agent", "TechSpeechTranslator/4.0")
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

            // Vosk archives contain a single top-level folder (e.g. vosk-model-small-ru-0.22/)
            val subDirs = stagingDir.listFiles()?.filter { it.isDirectory }.orEmpty()
            val actualModelRoot = if (subDirs.size == 1) subDirs.first() else stagingDir

            val finalDir = modelDirFor(code)
            if (loadedModelLang == code) {
                unloadModel()
            }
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
        if (loadedModelLang == code) {
            unloadModel()
        }
        modelDirFor(code).deleteRecursively()
        refreshInstalledStatus()
    }

    @SuppressLint("MissingPermission")
    fun startOfflineRecognition(
        languageCode: String,
        segmentId: Long,
        onEvent: suspend (SpeechRecognitionEvent) -> Unit
    ): Boolean {
        val code = languageCode.lowercase()
        if (!isModelInstalled(code)) return false

        stopOfflineRecognition()
        agreementPolicy.reset()

        captureJob = ioScope.launch {
            var audioRecord: AudioRecord? = null
            var recognizer: Recognizer? = null
            try {
                val model = ensureModelLoaded(code)
                recognizer = Recognizer(model, SAMPLE_RATE_HZ.toFloat())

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
                            segmentId = segmentId,
                            languageCode = code,
                            confirmedText = "",
                            unstableTailText = "",
                            isFinal = true,
                            errorMessage = "Не удалось открыть микрофон (AudioRecord). Проверьте разрешение RECORD_AUDIO."
                        )
                    )
                    return@launch
                }

                audioRecord = record
                record.startRecording()

                val buffer = ShortArray(2400) // 150 ms chunks at 16 kHz
                val byteBuf = ByteArray(buffer.size * 2)
                var lastPartial = ""
                val startMs = System.currentTimeMillis()

                while (isActive) {
                    val readSamples = record.read(buffer, 0, buffer.size)
                    if (readSamples <= 0) continue

                    val rmsDb = computeRmsDb(buffer, readSamples)
                    // Little-endian PCM16 conversion for Vosk JNI
                    for (i in 0 until readSamples) {
                        val s = buffer[i].toInt()
                        byteBuf[i * 2] = (s and 0xFF).toByte()
                        byteBuf[i * 2 + 1] = ((s shr 8) and 0xFF).toByte()
                    }

                    val isEndOfPhrase = recognizer.acceptWaveForm(byteBuf, readSamples * 2)
                    if (isEndOfPhrase) {
                        val finalText = extractJsonField(recognizer.result, "text")
                        if (finalText.isNotBlank()) {
                            val split = agreementPolicy.update(finalText, isFinal = true)
                            onEvent(
                                SpeechRecognitionEvent(
                                    segmentId = segmentId,
                                    languageCode = code,
                                    confirmedText = split.confirmedText,
                                    unstableTailText = "",
                                    isFinal = true,
                                    audioRmsDb = -58f,
                                    processingLatencyMs = (System.currentTimeMillis() - startMs).coerceAtLeast(1L)
                                )
                            )
                            break
                        }
                    } else {
                        val partial = extractJsonField(recognizer.partialResult, "partial")
                        if (partial.isNotBlank() && partial != lastPartial) {
                            lastPartial = partial
                            val split = agreementPolicy.update(partial, isFinal = false)
                            onEvent(
                                SpeechRecognitionEvent(
                                    segmentId = segmentId,
                                    languageCode = code,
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

                // If stopped manually while speaking, emit final recognized text
                if (!isActive && recognizer != null) {
                    val tailText = extractJsonField(recognizer.finalResult, "text").ifBlank { lastPartial }
                    if (tailText.isNotBlank()) {
                        val split = agreementPolicy.update(tailText, isFinal = true)
                        onEvent(
                            SpeechRecognitionEvent(
                                segmentId = segmentId,
                                languageCode = code,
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
                        segmentId = segmentId,
                        languageCode = code,
                        confirmedText = "",
                        unstableTailText = "",
                        isFinal = true,
                        errorMessage = "Ошибка офлайн-голоса Vosk: ${e.localizedMessage ?: e.javaClass.simpleName}"
                    )
                )
            } finally {
                runCatching { audioRecord?.stop() }
                runCatching { audioRecord?.release() }
                runCatching { recognizer?.close() }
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
        val current = loadedModel
        if (current != null && loadedModelLang == code) return current
        unloadModel()
        val newModel = Model(modelDirFor(code).absolutePath)
        loadedModel = newModel
        loadedModelLang = code
        return newModel
    }

    @Synchronized
    fun unloadModel() {
        runCatching { loadedModel?.close() }
        loadedModel = null
        loadedModelLang = null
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
