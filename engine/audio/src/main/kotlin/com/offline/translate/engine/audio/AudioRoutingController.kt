package com.offline.translate.engine.audio

import android.content.Context
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.AudioRecord
import android.os.Build
import com.offline.translate.core.common.SafeLogger
import com.offline.translate.core.model.AudioDeviceStatus
import com.offline.translate.core.model.AudioInputRoute
import com.offline.translate.core.model.AudioOutputRoute
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Professional Android Audio Input/Output Router supporting:
 * - Live detection of connected Bluetooth (A2DP / SCO / BLE Audio) & Wired headsets via `AudioDeviceCallback`
 * - Explicit user choice of Microphone source: Headset Mic vs Phone Built-In Mic vs Auto
 * - Explicit user choice of TTS Output destination: Headset vs Phone Loudspeaker vs Auto
 * - Clean coordination with `AcousticEchoDuckingController` (full duplex in headphones, anti-echo gating on loudspeaker).
 */
@Singleton
class AudioRoutingController @Inject constructor(
    @ApplicationContext private val context: Context
) {
    private val audioManager: AudioManager? =
        context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager

    private val _deviceStatus = MutableStateFlow(AudioDeviceStatus())
    val deviceStatus: StateFlow<AudioDeviceStatus> = _deviceStatus.asStateFlow()

    @Volatile
    private var currentInputRoute: AudioInputRoute = AudioInputRoute.AUTO

    @Volatile
    private var currentOutputRoute: AudioOutputRoute = AudioOutputRoute.AUTO

    private val deviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) {
            refreshConnectedDevices()
        }

        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) {
            refreshConnectedDevices()
        }
    }

    init {
        runCatching {
            audioManager?.registerAudioDeviceCallback(deviceCallback, null)
            refreshConnectedDevices()
        }
    }

    fun updateRoutePreferences(inputRoute: AudioInputRoute, outputRoute: AudioOutputRoute) {
        currentInputRoute = inputRoute
        currentOutputRoute = outputRoute
        refreshConnectedDevices()
    }

    fun refreshConnectedDevices(): AudioDeviceStatus {
        val am = audioManager ?: return _deviceStatus.value
        val outputs = runCatching { am.getDevices(AudioManager.GET_DEVICES_OUTPUTS) }.getOrDefault(emptyArray())

        val btOut = outputs.firstOrNull { isBluetoothOutputDevice(it) }
        val wiredOut = outputs.firstOrNull { isWiredHeadsetDevice(it) }
        val headset = btOut ?: wiredOut
        val isHeadsetConnected = headset != null
        val headsetName = headset?.productName?.toString()?.trim().orEmpty().ifBlank {
            if (btOut != null) "Bluetooth-гарнитура" else if (wiredOut != null) "Проводные наушники" else ""
        }

        val inputLabel = when (currentInputRoute) {
            AudioInputRoute.HEADSET_MIC -> if (isHeadsetConnected) "Микрофон гарнитуры ($headsetName)" else "Микрофон телефона (гарнитура не подкл.)"
            AudioInputRoute.PHONE_MIC -> "Микрофон телефона"
            AudioInputRoute.AUTO -> if (isHeadsetConnected) "Авто: Гарнитура ($headsetName)" else "Авто: Микрофон телефона"
        }

        val outputLabel = when (currentOutputRoute) {
            AudioOutputRoute.HEADSET -> if (isHeadsetConnected) "В наушники ($headsetName)" else "Динамик (наушники не подкл.)"
            AudioOutputRoute.SPEAKER -> "Динамик телефона"
            AudioOutputRoute.AUTO -> if (isHeadsetConnected) "Авто: В гарнитуру ($headsetName)" else "Авто: В динамик"
        }

        val status = AudioDeviceStatus(
            isHeadsetConnected = isHeadsetConnected,
            headsetName = headsetName,
            isBluetoothHeadset = btOut != null,
            isWiredHeadset = wiredOut != null,
            activeInputLabel = inputLabel,
            activeOutputLabel = outputLabel
        )
        _deviceStatus.value = status
        return status
    }

    /**
     * Returns true if translated TTS audio is currently routed into headphones/earbuds (allowing full-duplex mic capture),
     * or false if TTS is playing through the phone's built-in loudspeaker (requiring echo ducking).
     */
    fun isOutputRoutedToHeadset(): Boolean {
        val status = refreshConnectedDevices()
        return when (currentOutputRoute) {
            AudioOutputRoute.SPEAKER -> false
            AudioOutputRoute.HEADSET -> status.isHeadsetConnected
            AudioOutputRoute.AUTO -> status.isHeadsetConnected
        }
    }

    /**
     * Configures both `AudioRecord.preferredDevice` and Bluetooth SCO / Communication Device
     * according to the user's selected `AudioInputRoute` and `AudioOutputRoute`.
     */
    fun applyInputRoutingForRecord(record: AudioRecord, inputRoute: AudioInputRoute = currentInputRoute) {
        currentInputRoute = inputRoute
        val am = audioManager ?: return
        runCatching {
            val inputs = am.getDevices(AudioManager.GET_DEVICES_INPUTS)
            val btInput = inputs.firstOrNull { isBluetoothInputDevice(it) }
            val wiredInput = inputs.firstOrNull { isWiredHeadsetDevice(it) }
            val builtInMic = inputs.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_MIC }

            val chosenInput: AudioDeviceInfo? = when (inputRoute) {
                AudioInputRoute.PHONE_MIC -> builtInMic
                AudioInputRoute.HEADSET_MIC -> btInput ?: wiredInput ?: builtInMic
                AudioInputRoute.AUTO -> btInput ?: wiredInput ?: builtInMic
            }

            if (chosenInput != null) {
                record.preferredDevice = chosenInput
                SafeLogger.i("AudioRouting", "Preferred AudioRecord input: type=${chosenInput.type} (${chosenInput.productName})")
            }

            val wantsBluetoothMic = (inputRoute == AudioInputRoute.HEADSET_MIC || inputRoute == AudioInputRoute.AUTO) && btInput != null
            if (wantsBluetoothMic) {
                activateBluetoothCommunication(am)
            } else {
                // Keep A2DP media playback open to Bluetooth earbuds while capturing from the phone's built-in mic!
                deactivateBluetoothScoOnly(am)
            }
            refreshConnectedDevices()
        }
    }

    /**
     * Configures audio output routing before TTS speaks a translated phrase:
     * - If `SPEAKER`, forces phone loudspeaker (`isSpeakerphoneOn = true` / clears BT communication device).
     * - If `HEADSET` or `AUTO` (with headset connected), routes directly to Bluetooth/wired headphones.
     */
    fun applyOutputRoutingForTts(outputRoute: AudioOutputRoute = currentOutputRoute) {
        currentOutputRoute = outputRoute
        val am = audioManager ?: return
        runCatching {
            val status = refreshConnectedDevices()
            val shouldUseSpeaker = outputRoute == AudioOutputRoute.SPEAKER || !status.isHeadsetConnected
            if (shouldUseSpeaker) {
                if (status.isHeadsetConnected) {
                    // Must enter MODE_IN_COMMUNICATION so Android overrides active Bluetooth A2DP media routing
                    // and routes TTS audio cleanly through the phone's built-in loudspeaker.
                    am.mode = AudioManager.MODE_IN_COMMUNICATION
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    val speaker = am.availableCommunicationDevices.firstOrNull {
                        it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
                    }
                    if (speaker != null) {
                        am.setCommunicationDevice(speaker)
                    } else {
                        am.clearCommunicationDevice()
                    }
                } else {
                    @Suppress("DEPRECATION")
                    am.isBluetoothScoOn = false
                    @Suppress("DEPRECATION")
                    am.isSpeakerphoneOn = true
                }
            } else {
                // Route cleanly to Bluetooth or Wired Headset
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    val headsetComm = am.availableCommunicationDevices.firstOrNull {
                        isBluetoothOutputDevice(it) || isWiredHeadsetDevice(it)
                    }
                    if (headsetComm != null && am.mode == AudioManager.MODE_IN_COMMUNICATION) {
                        am.setCommunicationDevice(headsetComm)
                    } else if (currentInputRoute == AudioInputRoute.PHONE_MIC && am.mode == AudioManager.MODE_IN_COMMUNICATION) {
                        // Return to MODE_NORMAL so Bluetooth A2DP high-quality stereo playback resumes while using Phone Mic
                        am.clearCommunicationDevice()
                        am.mode = AudioManager.MODE_NORMAL
                    }
                } else {
                    @Suppress("DEPRECATION")
                    am.isSpeakerphoneOn = false
                    if (currentInputRoute == AudioInputRoute.PHONE_MIC && am.mode == AudioManager.MODE_IN_COMMUNICATION) {
                        am.mode = AudioManager.MODE_NORMAL
                    }
                }
            }
        }
    }

    fun releaseSessionRouting() {
        val am = audioManager ?: return
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                am.clearCommunicationDevice()
            } else {
                @Suppress("DEPRECATION")
                am.isBluetoothScoOn = false
                @Suppress("DEPRECATION")
                am.stopBluetoothSco()
                @Suppress("DEPRECATION")
                am.isSpeakerphoneOn = false
            }
            am.mode = AudioManager.MODE_NORMAL
            refreshConnectedDevices()
        }
    }

    private fun activateBluetoothCommunication(am: AudioManager) {
        am.mode = AudioManager.MODE_IN_COMMUNICATION
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val btComm = am.availableCommunicationDevices.firstOrNull {
                it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                    it.type == AudioDeviceInfo.TYPE_BLE_HEADSET
            }
            if (btComm != null) {
                am.setCommunicationDevice(btComm)
            }
        } else {
            @Suppress("DEPRECATION")
            am.startBluetoothSco()
            @Suppress("DEPRECATION")
            am.isBluetoothScoOn = true
            @Suppress("DEPRECATION")
            am.isSpeakerphoneOn = false
        }
    }

    private fun deactivateBluetoothScoOnly(am: AudioManager) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            am.clearCommunicationDevice()
        } else {
            @Suppress("DEPRECATION")
            am.isBluetoothScoOn = false
            @Suppress("DEPRECATION")
            am.stopBluetoothSco()
        }
        am.mode = AudioManager.MODE_NORMAL
    }

    private fun isBluetoothInputDevice(info: AudioDeviceInfo): Boolean =
        info.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
            (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && info.type == AudioDeviceInfo.TYPE_BLE_HEADSET)

    private fun isBluetoothOutputDevice(info: AudioDeviceInfo): Boolean =
        info.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
            info.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
            (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                (info.type == AudioDeviceInfo.TYPE_BLE_HEADSET || info.type == AudioDeviceInfo.TYPE_BLE_SPEAKER))

    private fun isWiredHeadsetDevice(info: AudioDeviceInfo): Boolean =
        info.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
            info.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
            info.type == AudioDeviceInfo.TYPE_USB_HEADSET
}
