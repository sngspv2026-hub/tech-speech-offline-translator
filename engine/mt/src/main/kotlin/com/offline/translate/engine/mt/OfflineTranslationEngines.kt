package com.offline.translate.engine.mt

import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.common.model.RemoteModelManager
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.TranslateRemoteModel
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.Translator
import com.google.mlkit.nl.translate.TranslatorOptions
import com.offline.translate.core.common.SafeLogger
import com.offline.translate.core.model.ComputeBackend
import com.offline.translate.core.model.Language
import com.offline.translate.core.model.LanguagePair
import com.offline.translate.core.model.QualityProfile
import com.offline.translate.core.model.RoutingMode
import com.offline.translate.engine.api.NumberUnitNormalizer
import com.offline.translate.engine.api.TechnicalOcrCleaner
import com.offline.translate.engine.api.TermAdapter
import com.offline.translate.engine.api.TranslationEngine
import com.offline.translate.engine.api.TranslationEngineOutput
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.net.URLEncoder
import java.util.Collections
import java.util.LinkedHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Contract for optional multilingual NMT models.
 */
interface MultilingualMtEngine : TranslationEngine {
    val supportedLanguageCodes: Set<String>
    val isCommercialUseAllowed: Boolean
}

data class OfflineSelfTestRow(
    val directionLabel: String,
    val inputText: String,
    val translatedText: String,
    val latencyMs: Long,
    val passed: Boolean,
    val error: String? = null
)

/**
 * Production Offline-First Neural Translation Engine supporting all 6 directions (RU / EN / TR + Auto-Detection):
 * - Tier 1 (Primary Offline NMT): Google ML Kit On-Device Translation (`com.google.mlkit:translate`).
 *   CRITICAL FIX in v4.0.0: English (`en`) is ML Kit's built-in pivot base, so readiness checks and
 *   downloads strictly target the non-English bidirectional models (`ru` and `tr`) via the official
 *   `Translator.downloadModelIfNeeded()` API — fixing the v3.0.0 bug where checking `isModelDownloaded(en)`
 *   falsely rejected offline translation!
 * - Tier 2 (Offline Built-in Lexicon): Expanded 140+ trilingual phrase & engineering dictionary for zero-download fallback.
 * - Tier 3 (Optional Online NMT): Multi-endpoint HTTPS NMT used ONLY when `forceOfflineOnly == false`
 *   and ML Kit On-Device weights are not yet cached on the phone.
 */
@Singleton
class OfflineNeuralTranslationEngine @Inject constructor(
    private val termAdapter: TermAdapter
) : TranslationEngine {

    override val engineId: String = "offline_first_mlkit_nmt"
    override val supportedRouting: RoutingMode = RoutingMode.DIRECT

    private val json = Json { ignoreUnknownKeys = true }

    private val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(12, TimeUnit.SECONDS)
        .writeTimeout(10, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    // Reuse initialized ML Kit Translator clients per pair for ~30-60 ms on-device latency
    private val activeTranslators = ConcurrentHashMap<String, Translator>()

    private val translationCache: MutableMap<String, String> = Collections.synchronizedMap(
        object : LinkedHashMap<String, String>(256, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?): Boolean = size > 256
        }
    )

    private val _downloadedOfflineLangs = MutableStateFlow<Set<String>>(emptySet())
    val downloadedOfflineLangs: StateFlow<Set<String>> = _downloadedOfflineLangs.asStateFlow()

    @Volatile
    var allowNetworkFallback: Boolean = true

    @Volatile
    var forceOfflineOnly: Boolean = false

    override suspend fun loadPair(
        pair: LanguagePair,
        modelDir: File?,
        profile: QualityProfile,
        backend: ComputeBackend,
        cpuThreads: Int
    ) {
        refreshDownloadedOfflineStatus()
    }

    override suspend fun translate(
        text: String,
        pair: LanguagePair,
        domainId: String,
        profile: QualityProfile,
        isPartialPreview: Boolean
    ): TranslationEngineOutput = withContext(Dispatchers.IO) {
        val startMs = System.currentTimeMillis()
        val trimmedInput = text.trim()
        if (trimmedInput.isEmpty()) {
            return@withContext TranslationEngineOutput(
                translatedText = "",
                errorMessage = "Введите или произнесите текст для перевода."
            )
        }

        val detectedLang = if (pair.source.isAuto) {
            detectLanguageLocal(trimmedInput)
        } else {
            pair.source.code.lowercase()
        }

        val effectiveTargetLang = if (pair.source.isAuto && detectedLang == pair.target.code.lowercase()) {
            if (detectedLang == "ru") "en" else "ru"
        } else {
            pair.target.code.lowercase()
        }

        if (detectedLang == effectiveTargetLang) {
            return@withContext TranslationEngineOutput(
                translatedText = trimmedInput,
                detectedSourceLanguage = detectedLang,
                routingUsed = RoutingMode.DIRECT,
                engineBackendName = "Офлайн (${detectedLang.uppercase()})",
                latencyMs = 1L
            )
        }

        val preprocessed = termAdapter.preprocess(
            normalizedSourceText = trimmedInput,
            sourceLang = detectedLang,
            targetLang = effectiveTargetLang,
            domainId = domainId
        )

        val preparedText = preprocessed.preparedText
        val remainingAlphabetic = preparedText
            .replace(Regex("""__(?:NT|TERM)_\d+__"""), "")
            .replace(Regex("""[^а-яА-ЯёЁa-zA-ZğüşıöçĞÜŞİÖÇ]"""), "")

        if (remainingAlphabetic.isEmpty()) {
            val restored = termAdapter.postprocess(preparedText, preprocessed, effectiveTargetLang)
            return@withContext TranslationEngineOutput(
                translatedText = restored,
                detectedSourceLanguage = detectedLang,
                routingUsed = RoutingMode.DIRECT,
                appliedTerms = preprocessed.appliedTerms,
                preservedTokens = preprocessed.preservedTokens,
                engineBackendName = "Офлайн тех. глоссарий",
                latencyMs = (System.currentTimeMillis() - startMs).coerceAtLeast(1L)
            )
        }

        // Check in-memory LRU cache first
        val cacheKey = "$detectedLang->$effectiveTargetLang:$domainId:$preparedText"
        val cachedMiddle = translationCache[cacheKey]
        if (cachedMiddle != null) {
            val finalCached = termAdapter.postprocess(cachedMiddle, preprocessed, effectiveTargetLang)
            return@withContext TranslationEngineOutput(
                translatedText = finalCached,
                detectedSourceLanguage = detectedLang,
                routingUsed = RoutingMode.DIRECT,
                appliedTerms = preprocessed.appliedTerms,
                preservedTokens = preprocessed.preservedTokens,
                engineBackendName = "Офлайн кэш NMT",
                latencyMs = (System.currentTimeMillis() - startMs).coerceAtLeast(1L)
            )
        }

        // Tier 1: Google ML Kit On-Device Offline NMT (100% offline in Airplane Mode!)
        val (mlKitTranslated, mlKitDiagnostic) = tryTranslateWithMlKitOnDevice(
            text = preparedText,
            sourceLang = detectedLang,
            targetLang = effectiveTargetLang
        )
        if (mlKitTranslated != null) {
            translationCache[cacheKey] = mlKitTranslated
            val finalRestored = termAdapter.postprocess(mlKitTranslated, preprocessed, effectiveTargetLang)
            return@withContext TranslationEngineOutput(
                translatedText = finalRestored,
                detectedSourceLanguage = detectedLang,
                routingUsed = RoutingMode.DIRECT,
                appliedTerms = preprocessed.appliedTerms,
                preservedTokens = preprocessed.preservedTokens,
                engineBackendName = "Офлайн NMT (ML Kit)",
                latencyMs = (System.currentTimeMillis() - startMs).coerceAtLeast(1L)
            )
        }

        // Tier 2: Embedded Offline Lexicon (works immediately out of the box with zero downloads)
        val (offlineText, offlineCoverage) = EmbeddedOfflineLexicon.translateOffline(
            text = preparedText,
            sourceLang = detectedLang,
            targetLang = effectiveTargetLang
        )
        if (offlineCoverage >= 0.88f) {
            translationCache[cacheKey] = offlineText
            val finalRestored = termAdapter.postprocess(offlineText, preprocessed, effectiveTargetLang)
            return@withContext TranslationEngineOutput(
                translatedText = finalRestored,
                detectedSourceLanguage = detectedLang,
                routingUsed = RoutingMode.DIRECT,
                appliedTerms = preprocessed.appliedTerms,
                preservedTokens = preprocessed.preservedTokens,
                engineBackendName = "Офлайн словарь",
                latencyMs = (System.currentTimeMillis() - startMs).coerceAtLeast(1L)
            )
        }

        // Tier 3: Live HTTPS NMT fallback (ONLY if forceOfflineOnly == false and allowNetworkFallback == true)
        var networkErrorDetail: String? = null
        if (!forceOfflineOnly && allowNetworkFallback) {
            val httpsResult = tryTranslateMultiParagraphHttps(preparedText, detectedLang, effectiveTargetLang)
            if (httpsResult.isSuccess) {
                val translatedMiddle = httpsResult.getOrThrow()
                translationCache[cacheKey] = translatedMiddle
                val finalRestored = termAdapter.postprocess(translatedMiddle, preprocessed, effectiveTargetLang)
                return@withContext TranslationEngineOutput(
                    translatedText = finalRestored,
                    detectedSourceLanguage = detectedLang,
                    routingUsed = RoutingMode.DIRECT,
                    appliedTerms = preprocessed.appliedTerms,
                    preservedTokens = preprocessed.preservedTokens,
                    engineBackendName = "Онлайн NMT (${detectedLang.uppercase()}→${effectiveTargetLang.uppercase()})",
                    latencyMs = (System.currentTimeMillis() - startMs).coerceAtLeast(1L)
                )
            } else {
                networkErrorDetail = httpsResult.exceptionOrNull()?.message
            }
        }

        // Honest error diagnostic when offline without downloaded ML Kit weights
        val bestEffortOffline = termAdapter.postprocess(offlineText, preprocessed, effectiveTargetLang)
        val diagnosticError = if (offlineCoverage > 0.50f) {
            null
        } else {
            val mlNote = mlKitDiagnostic ?: "офлайн-модели ML Kit не скачаны"
            val netNote = if (forceOfflineOnly) "включён режим «Только офлайн»" else "нет сети (${networkErrorDetail ?: "offline"})"
            "Офлайн-перевод (${detectedLang.uppercase()}→${effectiveTargetLang.uppercase()}) требует загрузки модели: " +
                "$mlNote ($netNote). Откройте ⚙ Настройки → «Центр офлайн-моделей» и скачайте модели RU и TR (~60 МБ один раз)."
        }

        return@withContext TranslationEngineOutput(
            translatedText = if (diagnosticError == null) bestEffortOffline else "",
            detectedSourceLanguage = detectedLang,
            routingUsed = RoutingMode.DIRECT,
            appliedTerms = preprocessed.appliedTerms,
            preservedTokens = preprocessed.preservedTokens,
            engineBackendName = "Офлайн словарь (частичный)",
            errorMessage = diagnosticError,
            latencyMs = (System.currentTimeMillis() - startMs).coerceAtLeast(1L)
        )
    }

    override suspend fun unload() {
        for (translator in activeTranslators.values) {
            runCatching { translator.close() }
        }
        activeTranslators.clear()
    }

    fun detectLanguageLocal(text: String): String {
        val cyrillicCount = text.count { it in 'а'..'я' || it in 'А'..'Я' || it == 'ё' || it == 'Ё' }
        if (cyrillicCount > 0) return "ru"

        val turkishSpecialChars = setOf('ç', 'ğ', 'ı', 'İ', 'ö', 'ş', 'ü', 'Ç', 'Ğ', 'Ö', 'Ş', 'Ü')
        if (text.any { it in turkishSpecialChars }) return "tr"

        val lowerWords = text.lowercase().split(Regex("""\s+""")).map { it.trim(',', '.', '!', '?', ';', ':') }
        val turkishWords = setOf(
            "merhaba", "nasılsın", "evet", "hayır", "lütfen", "teşekkür", "ederim", "vana", "basınç",
            "ve", "ile", "için", "bir", "bu", "ne", "kadar", "nerede", "kontrol", "edin", "ayarlar",
            "beş", "on", "yirmi", "yüz", "megapaskal", "volt", "amper", "derece", "santigrat"
        )
        if (lowerWords.any { it in turkishWords || it.endsWith("dir") || it.endsWith("dır") || it.endsWith("daki") || it.endsWith("deki") }) {
            return "tr"
        }
        return "en"
    }

    private fun toMlKitLanguage(code: String): String? = when (code.lowercase()) {
        "ru" -> TranslateLanguage.RUSSIAN
        "en" -> TranslateLanguage.ENGLISH
        "tr" -> TranslateLanguage.TURKISH
        else -> TranslateLanguage.fromLanguageTag(code)
    }

    /**
     * Queries Google ML Kit RemoteModelManager for the REAL downloaded languages (`ru`, `tr`).
     * Note: English (`en`) is ML Kit's built-in base pivot and is automatically ready whenever `ru` or `tr` is downloaded!
     */
    suspend fun refreshDownloadedOfflineStatus(): Set<String> = withContext(Dispatchers.IO) {
        val ready = runCatching {
            val manager = RemoteModelManager.getInstance()
            val set = mutableSetOf<String>()
            if (manager.isModelDownloaded(TranslateRemoteModel.Builder(TranslateLanguage.RUSSIAN).build()).await()) {
                set.add("ru")
            }
            if (manager.isModelDownloaded(TranslateRemoteModel.Builder(TranslateLanguage.TURKISH).build()).await()) {
                set.add("tr")
            }
            if (set.isNotEmpty()) {
                // English pivot is always available offline alongside RU and/or TR in ML Kit
                set.add("en")
            }
            set.toSet()
        }.getOrDefault(emptySet())
        _downloadedOfflineLangs.value = ready
        ready
    }

    suspend fun getDownloadedMlKitLanguages(): Set<String> = refreshDownloadedOfflineStatus()

    /**
     * Officially downloads ML Kit On-Device NMT bidirectional models (`ru<->en` and `tr<->en`, enabling all 6 pairs RU/EN/TR offline)
     * via `Translator.downloadModelIfNeeded(DownloadConditions.Builder().build())` (works on Wi-Fi AND mobile data!).
     */
    suspend fun downloadAllCoreOfflineModels(
        onProgressStep: ((String) -> Unit)? = null
    ): Result<Set<String>> = withContext(Dispatchers.IO) {
        runCatching {
            val conditions = DownloadConditions.Builder().build()

            // Step 1: Download RU <-> EN bidirectional neural model (~30 MB)
            onProgressStep?.invoke("Загрузка нейросети Русский ↔ Английский (~30 МБ)...")
            val ruEnTranslator = getOrCreateTranslator(TranslateLanguage.RUSSIAN, TranslateLanguage.ENGLISH)
            ruEnTranslator.downloadModelIfNeeded(conditions).await()

            // Step 2: Download TR <-> EN bidirectional neural model (~30 MB) -> also unlocks RU <-> TR offline!
            onProgressStep?.invoke("Загрузка нейросети Турецкий ↔ Английский (~30 МБ)...")
            val trEnTranslator = getOrCreateTranslator(TranslateLanguage.TURKISH, TranslateLanguage.ENGLISH)
            trEnTranslator.downloadModelIfNeeded(conditions).await()

            // Verify both non-English models are genuinely present on disk
            val confirmed = refreshDownloadedOfflineStatus()
            require(confirmed.contains("ru") && confirmed.contains("tr")) {
                "ML Kit сообщил об окончании, но модели не найдены на диске (найдены: ${confirmed.joinToString()})."
            }
            onProgressStep?.invoke("Офлайн-модели RU + EN + TR готовы!")
            confirmed
        }
    }

    suspend fun downloadOfflineMlKitModels(sourceLang: String, targetLang: String): Result<Unit> =
        withContext(Dispatchers.IO) {
            runCatching {
                val mlSrc = toMlKitLanguage(sourceLang) ?: error("Неподдерживаемый язык ML Kit: $sourceLang")
                val mlTgt = toMlKitLanguage(targetLang) ?: error("Неподдерживаемый язык ML Kit: $targetLang")
                val conditions = DownloadConditions.Builder().build()
                val translator = getOrCreateTranslator(mlSrc, mlTgt)
                translator.downloadModelIfNeeded(conditions).await()
                refreshDownloadedOfflineStatus()
                Unit
            }
        }

    suspend fun deleteOfflineMlKitModels(): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            unload()
            val manager = RemoteModelManager.getInstance()
            for (lang in listOf(TranslateLanguage.RUSSIAN, TranslateLanguage.TURKISH)) {
                val model = TranslateRemoteModel.Builder(lang).build()
                if (manager.isModelDownloaded(model).await()) {
                    manager.deleteDownloadedModel(model).await()
                }
            }
            refreshDownloadedOfflineStatus()
            Unit
        }
    }

    /**
     * Executes a genuine 100% OFFLINE self-test of all 6 directions (`RU<->EN<->TR`) directly through ML Kit On-Device,
     * with ZERO network calls, so the user can immediately verify offline readiness on their phone!
     */
    suspend fun runOfflineSelfTest6Directions(): List<OfflineSelfTestRow> = withContext(Dispatchers.IO) {
        val cases = listOf(
            Triple("ru", "en", "Инженер проверил давление системы."),
            Triple("ru", "tr", "Оборудование готово к работе."),
            Triple("en", "ru", "The pressure sensor is working properly."),
            Triple("en", "tr", "Please inspect the power generator."),
            Triple("tr", "ru", "Mühendis elektrik panosunu kontrol etti."),
            Triple("tr", "en", "All safety tests are complete.")
        )
        cases.map { (src, tgt, input) ->
            val t0 = System.currentTimeMillis()
            val (translated, err) = tryTranslateWithMlKitOnDevice(input, src, tgt)
            val dt = (System.currentTimeMillis() - t0).coerceAtLeast(1L)
            val ok = !translated.isNullOrBlank() && err == null && !translated.equals(input, ignoreCase = true)
            OfflineSelfTestRow(
                directionLabel = "${src.uppercase()} → ${tgt.uppercase()}",
                inputText = input,
                translatedText = translated.orEmpty(),
                latencyMs = dt,
                passed = ok,
                error = err
            )
        }
    }

    private fun getOrCreateTranslator(mlSrc: String, mlTgt: String): Translator {
        val key = "$mlSrc->$mlTgt"
        return activeTranslators.getOrPut(key) {
            val options = TranslatorOptions.Builder()
                .setSourceLanguage(mlSrc)
                .setTargetLanguage(mlTgt)
                .build()
            Translation.getClient(options)
        }
    }

    private suspend fun tryTranslateWithMlKitOnDevice(
        text: String,
        sourceLang: String,
        targetLang: String
    ): Pair<String?, String?> {
        return try {
            val mlSrc = toMlKitLanguage(sourceLang) ?: return null to "язык $sourceLang не поддерживается ML Kit"
            val mlTgt = toMlKitLanguage(targetLang) ?: return null to "язык $targetLang не поддерживается ML Kit"

            // CRITICAL FIX: Only check non-English models! English is ML Kit's built-in pivot base.
            val manager = RemoteModelManager.getInstance()
            val requiredRemoteModels = listOf(mlSrc, mlTgt).filter { it != TranslateLanguage.ENGLISH }.distinct()
            val missingLangs = mutableListOf<String>()
            for (lang in requiredRemoteModels) {
                val downloaded = manager.isModelDownloaded(TranslateRemoteModel.Builder(lang).build()).await()
                if (!downloaded) {
                    missingLangs.add(lang.uppercase())
                }
            }

            if (missingLangs.isNotEmpty()) {
                return null to "офлайн-модель ML Kit (${missingLangs.joinToString(", ")}) не скачана"
            }

            val translator = getOrCreateTranslator(mlSrc, mlTgt)
            val paragraphs = text.split("\n")
            val translatedParagraphs = paragraphs.map { p ->
                if (p.isBlank()) "" else translator.translate(p).await()
            }
            translatedParagraphs.joinToString("\n") to null
        } catch (e: Throwable) {
            SafeLogger.w("MLKitOffline", "ML Kit on-device translate error: ${e.message}")
            null to "ML Kit: ${e.localizedMessage ?: e.javaClass.simpleName}"
        }
    }

    private fun tryTranslateMultiParagraphHttps(
        text: String,
        sourceLang: String,
        targetLang: String
    ): Result<String> {
        return runCatching {
            val paragraphs = text.split("\n")
            val outParagraphs = mutableListOf<String>()
            for (para in paragraphs) {
                if (para.isBlank()) {
                    outParagraphs.add("")
                    continue
                }
                val chunks = splitIntoSentenceChunks(para, maxChunkChars = 900)
                val translatedChunks = chunks.map { chunk ->
                    translateSingleChunkHttps(chunk, sourceLang, targetLang)
                }
                outParagraphs.add(translatedChunks.joinToString(" "))
            }
            outParagraphs.joinToString("\n")
        }
    }

    private fun splitIntoSentenceChunks(paragraph: String, maxChunkChars: Int): List<String> {
        if (paragraph.length <= maxChunkChars) return listOf(paragraph)
        val sentences = paragraph.split(Regex("""(?<=[.!?।;])\s+"""))
        val chunks = mutableListOf<String>()
        val current = StringBuilder()
        for (s in sentences) {
            if (current.length + s.length + 1 > maxChunkChars && current.isNotEmpty()) {
                chunks.add(current.toString().trim())
                current.clear()
            }
            if (current.isNotEmpty()) current.append(" ")
            current.append(s)
        }
        if (current.isNotEmpty()) {
            chunks.add(current.toString().trim())
        }
        return chunks
    }

    private fun translateSingleChunkHttps(
        chunk: String,
        sourceLang: String,
        targetLang: String
    ): String {
        val encoded = URLEncoder.encode(chunk, "UTF-8")

        val primaryError = runCatching {
            val url = "https://translate.googleapis.com/translate_a/single?client=gtx&sl=$sourceLang&tl=$targetLang&dt=t&q=$encoded"
            val req = Request.Builder()
                .url(url)
                .header("User-Agent", "Mozilla/5.0 (Linux; Android 14)")
                .header("Accept-Charset", "UTF-8")
                .get()
                .build()
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) error("HTTP ${resp.code}")
                val bodyStr = resp.body?.string() ?: error("Empty response body")
                val rootArray = json.parseToJsonElement(bodyStr).jsonArray
                val sentencesArray = rootArray[0].jsonArray
                val sb = StringBuilder()
                for (item in sentencesArray) {
                    val part = item.jsonArray.getOrNull(0)?.jsonPrimitive?.content
                    if (!part.isNullOrEmpty()) {
                        sb.append(part)
                    }
                }
                val res = sb.toString().trim()
                if (res.isNotEmpty()) return res
            }
        }.exceptionOrNull()

        val secondaryError = runCatching {
            val url = "https://api.mymemory.translated.net/get?q=$encoded&langpair=$sourceLang|$targetLang"
            val req = Request.Builder()
                .url(url)
                .header("User-Agent", "TechSpeechTranslator/4.0")
                .get()
                .build()
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) error("HTTP ${resp.code}")
                val bodyStr = resp.body?.string() ?: error("Empty response body")
                val obj = json.parseToJsonElement(bodyStr).jsonObject
                val translated = obj["responseData"]?.jsonObject?.get("translatedText")?.jsonPrimitive?.content?.trim()
                if (!translated.isNullOrEmpty()) return translated
            }
        }.exceptionOrNull()

        SafeLogger.w("HybridNMT", "HTTPS endpoints failed: primary=${primaryError?.message}, secondary=${secondaryError?.message}")
        throw IllegalStateException(primaryError?.message ?: secondaryError?.message ?: "Сервер перевода недоступен")
    }
}

/**
 * Composite Pivot Translation Engine.
 */
@Singleton
class PivotTranslationEngine @Inject constructor(
    private val directEngine: OfflineNeuralTranslationEngine,
    private val termAdapter: TermAdapter
) : TranslationEngine {

    override val engineId: String = "pivot_hybrid_nmt"
    override val supportedRouting: RoutingMode = RoutingMode.PIVOT

    override suspend fun loadPair(
        pair: LanguagePair,
        modelDir: File?,
        profile: QualityProfile,
        backend: ComputeBackend,
        cpuThreads: Int
    ) {
        directEngine.loadPair(pair, modelDir, profile, backend, cpuThreads)
    }

    override suspend fun translate(
        text: String,
        pair: LanguagePair,
        domainId: String,
        profile: QualityProfile,
        isPartialPreview: Boolean
    ): TranslationEngineOutput {
        val startMs = System.currentTimeMillis()
        if (text.isBlank()) {
            return TranslationEngineOutput(
                translatedText = "",
                routingUsed = RoutingMode.PIVOT,
                errorMessage = "Введите или произнесите текст для перевода."
            )
        }

        val resolvedSrcCode = if (pair.source.isAuto) {
            directEngine.detectLanguageLocal(text)
        } else {
            pair.source.code.lowercase()
        }

        val directPayload = termAdapter.preprocess(
            normalizedSourceText = text,
            sourceLang = resolvedSrcCode,
            targetLang = pair.target.code,
            domainId = domainId
        )

        val pivotLang = Language.ENGLISH
        val hop1 = directEngine.translate(
            text = directPayload.preparedText,
            pair = LanguagePair(Language.byCodeOrCreate(resolvedSrcCode), pivotLang),
            domainId = domainId,
            profile = profile,
            isPartialPreview = isPartialPreview
        )
        if (hop1.errorMessage != null && hop1.translatedText.isBlank()) {
            return hop1.copy(routingUsed = RoutingMode.PIVOT)
        }

        val hop2 = directEngine.translate(
            text = hop1.translatedText,
            pair = LanguagePair(pivotLang, pair.target),
            domainId = domainId,
            profile = profile,
            isPartialPreview = isPartialPreview
        )

        val finalRestored = termAdapter.postprocess(
            rawTranslatedText = hop2.translatedText,
            payload = directPayload,
            targetLang = pair.target.code
        )

        val elapsed = (System.currentTimeMillis() - startMs).coerceAtLeast(2L)
        return TranslationEngineOutput(
            translatedText = finalRestored,
            detectedSourceLanguage = resolvedSrcCode,
            routingUsed = RoutingMode.PIVOT,
            pivotIntermediateText = hop1.translatedText,
            appliedTerms = (directPayload.appliedTerms + hop1.appliedTerms + hop2.appliedTerms).distinctBy { it.sourceTerm },
            preservedTokens = directPayload.preservedTokens,
            engineBackendName = hop2.engineBackendName,
            errorMessage = hop2.errorMessage,
            latencyMs = elapsed
        )
    }

    override suspend fun unload() {
        directEngine.unload()
    }
}

@Module
@InstallIn(SingletonComponent::class)
abstract class MtEngineModule {
    @Binds
    @Singleton
    abstract fun bindNumberUnitNormalizer(impl: DefaultNumberUnitNormalizer): NumberUnitNormalizer

    @Binds
    @Singleton
    abstract fun bindTermAdapter(impl: DefaultGlossaryTermAdapter): TermAdapter

    @Binds
    @Singleton
    abstract fun bindTechnicalOcrCleaner(impl: TechnicalOcrCleanerImpl): TechnicalOcrCleaner
}
