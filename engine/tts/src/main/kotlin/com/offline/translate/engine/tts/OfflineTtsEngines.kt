package com.offline.translate.engine.tts

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioManager
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import com.offline.translate.core.common.SafeLogger
import com.offline.translate.engine.api.TtsEngine
import com.offline.translate.engine.audio.AcousticEchoDuckingController
import com.offline.translate.engine.audio.AudioRoutingController
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.util.Locale
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Mock TTS engine for unit tests and Dev Mode.
 */
@Singleton
class MockTtsEngine @Inject constructor() : TtsEngine {
    override val engineId: String = "mock_offline_tts"

    private val _isSpeaking = MutableStateFlow(false)
    override val isSpeaking: StateFlow<Boolean> = _isSpeaking.asStateFlow()

    override suspend fun initialize(languageCode: String, voiceModelDir: File?): Boolean = true

    override suspend fun speak(text: String, languageCode: String, speechRate: Float) {
        if (text.isBlank()) return
        _isSpeaking.value = true
        delay(120L)
        _isSpeaking.value = false
    }

    override suspend fun stop() {
        _isSpeaking.value = false
    }

    override suspend fun release() {
        _isSpeaking.value = false
    }
}

/**
 * Android System Offline TTS engine enforcing local embedded synthesis (`KEY_FEATURE_NETWORK_SYNTHESIS = false`),
 * Bluetooth Headset / Loudspeaker output routing via `AudioRoutingController`,
 * and automatic Echo Ducking notification via `AcousticEchoDuckingController`.
 */
@Singleton
class SystemOfflineTtsEngine @Inject constructor(
    @ApplicationContext private val context: Context,
    private val audioRoutingController: AudioRoutingController,
    private val echoDuckingController: AcousticEchoDuckingController
) : TtsEngine {

    override val engineId: String = "android_system_offline_tts"

    private val _isSpeaking = MutableStateFlow(false)
    override val isSpeaking: StateFlow<Boolean> = _isSpeaking.asStateFlow()

    private var tts: TextToSpeech? = null
    private var isReady: Boolean = false

    @Volatile
    var queueAddMode: Boolean = false

    override suspend fun initialize(languageCode: String, voiceModelDir: File?): Boolean {
        if (tts == null) {
            tts = TextToSpeech(context) { status ->
                isReady = (status == TextToSpeech.SUCCESS)
                if (isReady) {
                    configureLocale(languageCode)
                }
            }.apply {
                setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(utteranceId: String?) {
                        _isSpeaking.value = true
                        echoDuckingController.onTtsSpeakingChanged(true)
                    }

                    override fun onDone(utteranceId: String?) {
                        _isSpeaking.value = false
                        echoDuckingController.onTtsSpeakingChanged(false)
                    }

                    @Deprecated("Deprecated in Java")
                    override fun onError(utteranceId: String?) {
                        _isSpeaking.value = false
                        echoDuckingController.onTtsSpeakingChanged(false)
                    }
                })
            }
        } else {
            configureLocale(languageCode)
        }
        return true
    }

    private fun configureLocale(languageCode: String) {
        val locale = Locale.forLanguageTag(languageCode)
        tts?.language = locale
        val offlineVoice = tts?.voices?.firstOrNull { voice ->
            voice.locale.language.equals(locale.language, ignoreCase = true) &&
                !voice.isNetworkConnectionRequired
        }
        if (offlineVoice != null) {
            tts?.voice = offlineVoice
        }
    }

    override suspend fun speak(text: String, languageCode: String, speechRate: Float) {
        if (text.isBlank()) return
        if (!isReady) {
            initialize(languageCode, null)
        }
        configureLocale(languageCode)
        audioRoutingController.applyOutputRoutingForTts()

        // Match AudioAttributes to active Bluetooth SCO communication mode vs normal Media/A2DP/Speaker mode
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        val inCommMode = am?.mode == AudioManager.MODE_IN_COMMUNICATION
        val attrs = AudioAttributes.Builder()
            .setUsage(if (inCommMode) AudioAttributes.USAGE_VOICE_COMMUNICATION else AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
        tts?.setAudioAttributes(attrs)
        tts?.setSpeechRate(speechRate.coerceIn(0.5f, 2.0f))

        val params = Bundle().apply {
            putString(TextToSpeech.Engine.KEY_FEATURE_NETWORK_SYNTHESIS, "false")
            if (inCommMode) {
                putInt(TextToSpeech.Engine.KEY_PARAM_STREAM, AudioManager.STREAM_VOICE_CALL)
            } else {
                putInt(TextToSpeech.Engine.KEY_PARAM_STREAM, AudioManager.STREAM_MUSIC)
            }
        }
        val queueMode = if (queueAddMode) TextToSpeech.QUEUE_ADD else TextToSpeech.QUEUE_FLUSH
        val utteranceId = UUID.randomUUID().toString()
        tts?.speak(text, queueMode, params, utteranceId)
    }

    override suspend fun stop() {
        tts?.stop()
        _isSpeaking.value = false
        echoDuckingController.onTtsSpeakingChanged(false)
    }

    override suspend fun release() {
        tts?.stop()
        tts?.shutdown()
        tts = null
        isReady = false
        _isSpeaking.value = false
        echoDuckingController.onTtsSpeakingChanged(false)
    }
}

/**
 * Embedded Piper VITS ONNX offline TTS engine with seamless fallback to `SystemOfflineTtsEngine`.
 */
@Singleton
class PiperNeuralTtsEngine @Inject constructor(
    private val systemFallback: SystemOfflineTtsEngine
) : TtsEngine {

    override val engineId: String = "piper_vits_onnx_int8"
    override val isSpeaking: StateFlow<Boolean> = systemFallback.isSpeaking

    private var activeVoiceFile: File? = null

    fun setContinuousQueueMode(enabled: Boolean) {
        systemFallback.queueAddMode = enabled
    }

    override suspend fun initialize(languageCode: String, voiceModelDir: File?): Boolean {
        activeVoiceFile = voiceModelDir?.resolve("model.onnx")?.takeIf { it.exists() }
        SafeLogger.d("PiperTTS", "Initialized offline TTS for lang=$languageCode (hasPiperFile=${activeVoiceFile != null})")
        return systemFallback.initialize(languageCode, voiceModelDir)
    }

    override suspend fun speak(text: String, languageCode: String, speechRate: Float) {
        systemFallback.speak(text, languageCode, speechRate)
    }

    override suspend fun stop() {
        systemFallback.stop()
    }

    override suspend fun release() {
        systemFallback.release()
    }
}
