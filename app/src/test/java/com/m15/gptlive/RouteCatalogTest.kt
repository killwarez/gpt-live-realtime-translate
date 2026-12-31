package com.m15.gptlive

import android.media.AudioDeviceInfo.*
import com.m15.gptlive.audio.*
import org.junit.Assert.*
import org.junit.Test

class RouteCatalogTest {
    private fun port(id: Int, type: Int, address: String = "", name: String = "Phone") =
        RouteDevice(id, type, name, address)

    @Test fun preservesEveryPublicInputAndOutputAndTheirIndependentSelections() {
        val sources = listOf(TYPE_BUILTIN_MIC, TYPE_BUILTIN_MIC, TYPE_WIRED_HEADSET, TYPE_BLUETOOTH_SCO,
            TYPE_BLE_HEADSET, TYPE_USB_HEADSET, TYPE_USB_DEVICE, TYPE_LINE_ANALOG, TYPE_LINE_DIGITAL,
            TYPE_HDMI, TYPE_BUS, TYPE_UNKNOWN, 999).mapIndexed { i, type -> port(i, type, "input-$i") }
        val sinks = listOf(TYPE_BUILTIN_EARPIECE, TYPE_BUILTIN_SPEAKER, TYPE_BUILTIN_SPEAKER_SAFE,
            TYPE_WIRED_HEADPHONES, TYPE_WIRED_HEADSET, TYPE_USB_DEVICE, TYPE_USB_ACCESSORY, TYPE_USB_HEADSET,
            TYPE_BLUETOOTH_SCO, TYPE_BLUETOOTH_A2DP, TYPE_BLE_HEADSET, TYPE_BLE_SPEAKER, TYPE_BLE_BROADCAST,
            TYPE_HEARING_AID, TYPE_HDMI, TYPE_HDMI_ARC, TYPE_HDMI_EARC, TYPE_LINE_ANALOG, TYPE_LINE_DIGITAL,
            TYPE_AUX_LINE, TYPE_DOCK, TYPE_DOCK_ANALOG, TYPE_IP, TYPE_BUS, TYPE_UNKNOWN, 1001)
            .mapIndexed { i, type -> port(i + 100, type, "output-$i") }
        val state = RouteState().withDevices(sources, sinks, emptyList())
        assertEquals(sources.map { it.id }.toSet(), state.inputs.map { it.preferredId }.toSet())
        assertEquals(sinks.map { it.id }.toSet(), state.outputs.map { it.preferredId }.toSet())
        assertEquals(state.inputs.size, state.inputs.distinctBy { it.label }.size)
        assertEquals(state.outputs.size, state.outputs.distinctBy { it.label }.size)
        for (input in state.inputs) for (output in state.outputs) {
            val pair = state.copy(input = input.key, output = output.key)
            assertEquals(input.device.id, pair.selectedInput!!.preferredId)
            assertEquals(output.device.id, pair.selectedOutput!!.preferredId)
            assertEquals(input.label, pair.describeActual(true, input.device))
            assertEquals(output.label, pair.describeActual(false, output.device))
        }
    }

    @Test fun onlyEarpieceNeedsCommunicationModeWithPhoneMic() {
        val mic = port(2, TYPE_BUILTIN_MIC)
        val ear = port(3, TYPE_BUILTIN_EARPIECE)
        val loud = port(4, TYPE_BUILTIN_SPEAKER)
        val state = RouteState().withDevices(listOf(mic), listOf(loud), listOf(ear, loud))
        val phone = state.copy(input = mic.identity)
        assertEquals(ear.id, phone.copy(output = ear.identity).communicationTarget())
        assertNull(phone.copy(output = loud.identity).communicationTarget())
        assertNull(state.copy(output = loud.identity).communicationTarget())
        assertNotEquals(state.outputs.first().label, state.outputs.last().label)
        assertTrue(phone.copy(output = ear.identity).describeActual(false, loud).contains("выбрано Android"))
    }

    @Test fun headsetMicCanAppearAfterScoConnectsAndDoesNotReplaceSpeakerSelection() {
        val sink = port(9, TYPE_BLUETOOTH_SCO, "paired")
        val loud = port(4, TYPE_BUILTIN_SPEAKER)
        val mic = sink.copy(id = 11)
        val setup = RouteState().withDevices(emptyList(), listOf(loud), listOf(sink))
        val selected = setup.copy(input = setup.inputs.single().key, output = loud.identity)
        assertEquals(sink.id, selected.communicationTarget())
        assertNull(selected.selectedInput!!.preferredId)
        val connected = selected.withDevices(listOf(mic), listOf(loud), listOf(sink))
        assertTrue(connected.inputAvailable && connected.outputAvailable)
        assertEquals(mic.id, connected.selectedInput!!.preferredId)
        assertEquals(loud.id, connected.selectedOutput!!.preferredId)
        assertEquals(connected.selectedInput!!.label, connected.describeActual(true, mic))
        assertFalse(connected.withDevices(emptyList(), listOf(loud), emptyList()).inputAvailable)
    }

    @Test fun twoIdenticallyNamedHeadsetsArePairedOnlyWithTheirOwnMicrophones() {
        val sinkA = port(4, TYPE_BLE_HEADSET, "A", "Buds")
        val sinkB = sinkA.copy(id = 5, address = "B")
        val srcA = sinkA.copy(id = 7)
        val srcB = sinkB.copy(id = 8)
        val state = RouteState().withDevices(listOf(srcB, srcA), listOf(sinkA, sinkB), listOf(sinkA, sinkB))
        assertEquals(mapOf(4 to 7, 5 to 8), state.inputs.associate { it.callSinkId to it.preferredId })
        assertEquals(2, state.inputs.distinctBy { it.label }.size)
        val lostA = state.copy(input = sinkA.identity).withDevices(listOf(srcB), listOf(sinkB), listOf(sinkB))
        assertFalse(lostA.inputAvailable)
        val back = lostA.withDevices(listOf(srcA.copy(id = 18)), listOf(sinkA.copy(id = 19)), listOf(sinkA.copy(id = 19)))
        assertEquals(18, back.selectedInput!!.preferredId)
    }

    @Test fun singleAnonymousCallEndpointCanBePairedWithoutGuessingBetweenKnownAddresses() {
        val sink = port(2, TYPE_BLUETOOTH_SCO, name = "Headset")
        val source = port(3, TYPE_BLUETOOTH_SCO, name = "Android")
        val paired = RouteState().withDevices(listOf(source), listOf(sink), listOf(sink))
        assertEquals(source.id, paired.inputs.single().preferredId)
        assertEquals(sink.id, paired.inputs.single().callSinkId)
        val known = RouteState().withDevices(listOf(source.copy(address = "a")), emptyList(), listOf(sink.copy(address = "b")))
        assertEquals(2, known.inputs.size)
        assertNull(known.inputs.single { it.callSinkId == sink.id }.preferredId)
    }

    @Test fun indistinguishableMicsKeepTheirOwnSelectionDuringHotplug() {
        val a = port(1, TYPE_BUILTIN_MIC)
        val b = a.copy(id = 2)
        val setup = RouteState().withDevices(listOf(a), emptyList(), emptyList()).copy(input = a.identity)
        val both = setup.withDevices(listOf(b, a), emptyList(), emptyList())
        assertEquals(2, both.inputs.distinctBy { it.key }.size)
        assertEquals(a.id, both.selectedInput!!.preferredId)
        val lost = both.withDevices(listOf(b), emptyList(), emptyList())
        assertFalse(lost.inputAvailable)
        val selectedB = both.copy(input = both.inputs.first { it.device.id == b.id }.key)
        assertEquals(b.id, selectedB.withDevices(listOf(b), emptyList(), emptyList()).selectedInput!!.preferredId)
    }

    @Test fun mediaOnlyHeadphonesAndProtectedSystemPortsDoNotBecomeMicrophones() {
        val media = port(4, TYPE_BLUETOOTH_A2DP)
        val phoneCall = port(5, TYPE_TELEPHONY)
        val systemMix = port(6, TYPE_REMOTE_SUBMIX)
        val state = RouteState().withDevices(listOf(phoneCall, systemMix), listOf(media, phoneCall, systemMix), listOf(media))
        assertTrue(state.inputs.isEmpty())
        assertEquals(media, state.outputs.single().device)
    }
}
