package com.m15.gptlive

import android.content.*
import android.media.*
import android.media.AudioDeviceInfo.*
import com.m15.gptlive.audio.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import org.mockito.ArgumentCaptor
import org.mockito.ArgumentMatchers.*
import org.mockito.Mockito.*

/** Runs production AudioRoutes against Android API doubles; no device, account or network required. */
@Suppress("DEPRECATION")
class AndroidRoutingContractTest {
    private val context = mock(Context::class.java)
    private val manager = mock(AudioManager::class.java)
    private val prefs = mock(SharedPreferences::class.java)
    private val editor = mock(SharedPreferences.Editor::class.java)
    private val mic = device(1, TYPE_BUILTIN_MIC)
    private val speaker = device(2, TYPE_BUILTIN_SPEAKER)
    private val earpiece = device(3, TYPE_BUILTIN_EARPIECE)
    private val headset = device(4, TYPE_BLUETOOTH_SCO)
    private val headsetMic = device(5, TYPE_BLUETOOTH_SCO)
    private var inputs = arrayOf(mic, headsetMic)
    private var outputs = arrayOf(speaker, earpiece, headset)

    init {
        `when`(context.applicationContext).thenReturn(context)
        `when`(context.getSharedPreferences(anyString(), anyInt())).thenReturn(prefs)
        `when`(prefs.edit()).thenReturn(editor)
        `when`(editor.putString(anyString(), anyString())).thenReturn(editor)
        `when`(manager.getDevices(AudioManager.GET_DEVICES_INPUTS)).thenAnswer { inputs }
        `when`(manager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)).thenAnswer { outputs }
        `when`(manager.availableCommunicationDevices).thenAnswer { outputs.toList() }
    }

    private fun device(id: Int, type: Int): AudioDeviceInfo = mock(AudioDeviceInfo::class.java).also {
        `when`(it.id).thenReturn(id)
        `when`(it.type).thenReturn(type)
        `when`(it.productName).thenReturn("Phone or headset")
        `when`(it.address).thenReturn("")
    }

    private fun select(routes: AudioRoutes, inputId: Int, outputId: Int) {
        routes.choose(true, routes.state.value.inputs.single { it.preferredId == inputId }.key)
        routes.choose(false, routes.state.value.outputs.single { it.preferredId == outputId }.key)
    }

    @Test fun loudspeakerKeepsMediaVolumeWithPhoneMic() = runBlocking {
        for (api in listOf(26, 35)) {
            val routes = AudioRoutes(context, manager, api)
            select(routes, mic.id, speaker.id)
            routes.begin { fail("unexpected disconnect") }
            assertSame(mic, routes.inputDevice)
            assertSame(speaker, routes.outputDevice)
            assertEquals(AudioAttributes.USAGE_MEDIA, playbackUsage(routes.state.value.effectiveOutputType))
            routes.dispose()
        }
        verify(manager, never()).mode = anyInt()
        verify(manager, never()).isSpeakerphoneOn = anyBoolean()
        verify(manager, never()).setCommunicationDevice(any())
        verify(manager, never()).clearCommunicationDevice()
    }

    @Test fun modernEarpieceRequestsExactSinkAndReleasesIt() = runBlocking {
        val routes = AudioRoutes(context, manager, 35)
        `when`(manager.setCommunicationDevice(earpiece)).thenReturn(true)
        `when`(manager.communicationDevice).thenReturn(earpiece)
        select(routes, mic.id, earpiece.id)
        routes.begin { fail("unexpected disconnect") }
        assertSame(mic, routes.inputDevice)
        assertSame(earpiece, routes.outputDevice)
        verify(manager).setCommunicationDevice(earpiece)
        routes.end()
        verify(manager).clearCommunicationDevice()
        verify(manager).mode = AudioManager.MODE_NORMAL
    }

    @Test fun independentHeadsetMicAndSpeakerAndDeviceRemoval() = runBlocking {
        val routes = AudioRoutes(context, manager, 35)
        `when`(manager.setCommunicationDevice(headset)).thenReturn(true)
        `when`(manager.communicationDevice).thenReturn(headset)
        select(routes, headsetMic.id, speaker.id)
        var lost = false
        routes.begin { lost = true }
        assertSame(headsetMic, routes.inputDevice)
        assertSame(speaker, routes.outputDevice)
        verify(manager).setCommunicationDevice(headset)
        val owner = routes.generation
        routes.report(true, headsetMic, owner)
        routes.report(false, earpiece, owner)
        assertTrue(routes.state.value.actualOutput!!.contains("выбрано Android"))
        val cb = ArgumentCaptor.forClass(AudioDeviceCallback::class.java)
        verify(manager).registerAudioDeviceCallback(cb.capture(), any())
        inputs = arrayOf(mic)
        outputs = arrayOf(speaker, earpiece)
        cb.value.onAudioDevicesRemoved(arrayOf(headsetMic, headset))
        assertTrue(lost)
        assertFalse(routes.state.value.inputAvailable)
        routes.end()
        routes.report(false, earpiece, owner)
        assertNull(routes.state.value.actualOutput)
    }

    @Test fun actualRecorderAndTrackBuildersBindDifferentDevicesAndDeliverConvertedMicFrames() = runBlocking {
        val routes = AudioRoutes(context, manager, 35)
        `when`(manager.setCommunicationDevice(headset)).thenReturn(true)
        `when`(manager.communicationDevice).thenReturn(headset)
        select(routes, headsetMic.id, speaker.id)
        routes.begin {}
        val record = mock(AudioRecord::class.java)
        val track = mock(AudioTrack::class.java)
        val format = mock(AudioFormat::class.java)
        val attributes = mock(AudioAttributes::class.java)
        `when`(record.state).thenReturn(AudioRecord.STATE_INITIALIZED)
        `when`(record.recordingState).thenReturn(AudioRecord.RECORDSTATE_RECORDING)
        `when`(record.setPreferredDevice(headsetMic)).thenReturn(true)
        `when`(record.sampleRate).thenReturn(8000)
        `when`(record.channelCount).thenReturn(1)
        `when`(record.routedDevice).thenReturn(headsetMic)
        `when`(record.read(any(ShortArray::class.java), anyInt(), anyInt())).thenAnswer { invocation ->
            val buffer = invocation.getArgument<ShortArray>(0)
            buffer.fill(1200)
            Thread.sleep(1)
            buffer.size
        }
        `when`(track.state).thenReturn(AudioTrack.STATE_INITIALIZED)
        `when`(track.setPreferredDevice(speaker)).thenReturn(true)
        val self = withSettings().defaultAnswer(RETURNS_SELF)
        val formats = mockConstruction(AudioFormat.Builder::class.java, self) { builder, _ ->
            `when`(builder.build()).thenReturn(format)
        }
        val attrs = mockConstruction(AudioAttributes.Builder::class.java, self) { builder, _ ->
            `when`(builder.build()).thenReturn(attributes)
        }
        val records = mockConstruction(AudioRecord.Builder::class.java, self) { builder, _ ->
            `when`(builder.build()).thenReturn(record)
        }
        val tracks = mockConstruction(AudioTrack.Builder::class.java, self) { builder, _ ->
            `when`(builder.build()).thenReturn(track)
        }
        val capture = DefaultAudioCapture(routes)
        try {
            val packet = CompletableDeferred<ShortArray>()
            capture.start({ packet.complete(it.copyOf()) }, { packet.completeExceptionally(IllegalStateException(it)) })
            val pcm = withTimeout(3000) { packet.await() }
            assertEquals(480, pcm.size)
            assertTrue(pcm.all { kotlin.math.abs(it - 1200) <= 1 })
            assertSame(track, openPlayback(routes, 600))
            verify(record).setPreferredDevice(headsetMic)
            verify(track).setPreferredDevice(speaker)
            verify(record).startRecording()
        } finally {
            capture.stop()
            track.release()
            tracks.close()
            records.close()
            attrs.close()
            formats.close()
            routes.dispose()
        }
        verify(record).release()
    }

    @Test fun failedOrCancelledModernRequestAlwaysReleasesCommunicationMode() = runBlocking {
        val routes = AudioRoutes(context, manager, 35)
        select(routes, mic.id, earpiece.id)
        try {
            routes.begin {}
            fail("refused route accepted")
        } catch (_: IllegalStateException) {
            routes.end()
        }
        `when`(manager.setCommunicationDevice(earpiece)).thenReturn(true)
        val pending = launch(start = CoroutineStart.UNDISPATCHED) {
            try { routes.begin {} } finally { routes.end() }
        }
        assertTrue(pending.isActive)
        pending.cancelAndJoin()
        verify(manager, times(2)).clearCommunicationDevice()
        verify(manager, times(2)).mode = AudioManager.MODE_NORMAL
    }

    @Test fun legacyEarpieceRestoresPreviousSpeakerAndScoWaitsForConnectedBroadcast() = runBlocking {
        val routes = AudioRoutes(context, manager, 26)
        `when`(manager.isSpeakerphoneOn).thenReturn(true)
        select(routes, mic.id, earpiece.id)
        routes.begin {}
        verify(manager).isSpeakerphoneOn = false
        routes.end()
        verify(manager).isSpeakerphoneOn = true

        val state = mock(Intent::class.java)
        `when`(context.registerReceiver(isNull(), any(IntentFilter::class.java))).thenReturn(state)
        `when`(state.getIntExtra(AudioManager.EXTRA_SCO_AUDIO_STATE, -1))
            .thenReturn(AudioManager.SCO_AUDIO_STATE_CONNECTING, AudioManager.SCO_AUDIO_STATE_CONNECTED)
        select(routes, headsetMic.id, speaker.id)
        withTimeout(2000) { routes.begin {} }
        verify(manager).startBluetoothSco()
        verify(manager).isBluetoothScoOn = true
        assertSame(speaker, routes.outputDevice)
        routes.end()
        verify(manager).stopBluetoothSco()
        verify(manager).isBluetoothScoOn = false
    }
}
