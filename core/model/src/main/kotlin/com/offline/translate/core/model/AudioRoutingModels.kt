package com.offline.translate.core.model

import kotlinx.serialization.Serializable

/**
 * User-selectable microphone input source for continuous simultaneous translation.
 */
@Serializable
enum class AudioInputRoute {
    /** Automatically uses connected Bluetooth/wired headset mic if available, otherwise phone built-in mic. */
    AUTO,
    /** Forces Bluetooth (SCO / BLE) or wired headset microphone. */
    HEADSET_MIC,
    /** Forces the smartphone's built-in microphone (ideal when wearing earbuds for output while placing phone near a speaker). */
    PHONE_MIC
}

/**
 * User-selectable TTS audio output route for continuous simultaneous translation.
 */
@Serializable
enum class AudioOutputRoute {
    /** Automatically plays translated audio into connected Bluetooth/wired headphones, or phone loudspeaker if none connected. */
    AUTO,
    /** Routes translated TTS audio into connected Bluetooth/wired headset. */
    HEADSET,
    /** Forces translated TTS audio to the phone's loudspeaker so interlocutors nearby can hear it. */
    SPEAKER
}

data class AudioDeviceStatus(
    val isHeadsetConnected: Boolean = false,
    val headsetName: String = "",
    val isBluetoothHeadset: Boolean = false,
    val isWiredHeadset: Boolean = false,
    val activeInputLabel: String = "Микрофон телефона",
    val activeOutputLabel: String = "Динамик телефона"
)
