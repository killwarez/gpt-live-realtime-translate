package com.m15.gptlive

import android.media.AudioAttributes.*
import android.media.AudioDeviceInfo.*
import android.media.MediaRecorder.AudioSource
import com.m15.gptlive.audio.*
import org.junit.Assert.*
import org.junit.Test

class AudioRoutesTest {
    @Test fun phoneMicAndStereoHeadphonesUseIndependentStreams() {
        assertEquals(AudioSource.MIC, captureSource(TYPE_BUILTIN_MIC, TYPE_BLUETOOTH_A2DP))
        assertEquals(USAGE_MEDIA, playbackUsage(TYPE_BLUETOOTH_A2DP))
    }

    @Test fun headsetMicAndPhoneSpeakerKeepMediaOutput() {
        assertEquals(AudioSource.VOICE_COMMUNICATION, captureSource(TYPE_BLUETOOTH_SCO, TYPE_BUILTIN_SPEAKER))
        assertEquals(USAGE_MEDIA, playbackUsage(TYPE_BUILTIN_SPEAKER))
    }

    @Test fun externalMicsKeepTheirOwnInputWhenListeningThroughACallDevice() {
        for (mic in listOf(TYPE_USB_DEVICE, TYPE_USB_HEADSET, TYPE_WIRED_HEADSET, TYPE_LINE_ANALOG)) {
            for (sink in listOf(TYPE_BUILTIN_EARPIECE, TYPE_BLUETOOTH_SCO, TYPE_BLE_HEADSET)) {
                assertEquals(AudioSource.MIC, captureSource(mic, sink))
            }
        }
        assertEquals(AudioSource.VOICE_COMMUNICATION, captureSource(TYPE_BLUETOOTH_SCO, TYPE_BUILTIN_EARPIECE))
    }

    @Test fun handsFreeBluetoothUsesCommunicationOutput() {
        assertEquals(USAGE_VOICE_COMMUNICATION, playbackUsage(TYPE_BLUETOOTH_SCO))
        assertEquals(USAGE_VOICE_COMMUNICATION, playbackUsage(TYPE_BLE_HEADSET))
    }

    @Test fun missingExplicitInputOrOutputDoesNotBecomeAutomatic() {
        assertTrue(RouteState().inputAvailable && RouteState().outputAvailable)
        assertFalse(RouteState(input = "disconnected").inputAvailable)
        assertTrue(RouteState(input = "disconnected").outputAvailable)
        assertFalse(RouteState(output = "disconnected").outputAvailable)
    }
}
