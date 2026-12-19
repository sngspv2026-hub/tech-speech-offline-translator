package com.offline.translate.core.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class AudioRoutingModelsTest {

    @Test
    fun `audio input and output route enums cover all required modes`() {
        assertEquals(
            setOf("AUTO", "HEADSET_MIC", "PHONE_MIC"),
            AudioInputRoute.entries.map { it.name }.toSet()
        )
        assertEquals(
            setOf("AUTO", "HEADSET", "SPEAKER"),
            AudioOutputRoute.entries.map { it.name }.toSet()
        )
    }

    @Test
    fun `default AudioDeviceStatus indicates phone mic and loudspeaker without headset`() {
        val status = AudioDeviceStatus()
        assertFalse(status.isHeadsetConnected)
        assertFalse(status.isBluetoothHeadset)
        assertFalse(status.isWiredHeadset)
        assertEquals("", status.headsetName)
        assertEquals("Микрофон телефона", status.activeInputLabel)
        assertEquals("Динамик телефона", status.activeOutputLabel)
    }
}
