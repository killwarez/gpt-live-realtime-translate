package com.m15.gptlive.audio

import android.media.AudioAttributes
import android.media.AudioDeviceInfo.*
import android.media.MediaRecorder

/** Descriptors are snapshots. Android can add a headset source after its call profile connects. */
data class RouteDevice(val id: Int, val type: Int, val name: String, val address: String) {
    val identity get() = "$type|$address|$name"
}

data class AudioPort(
    val key: String, val label: String, val device: RouteDevice,
    val preferredId: Int? = device.id, val callSinkId: Int? = null
)

enum class MicDirection(val label: String) {
    AUTO("Автоматически"), FRONT("В сторону экрана"), BACK("От экрана")
}

data class RouteState(
    val inputs: List<AudioPort> = emptyList(), val outputs: List<AudioPort> = emptyList(),
    val input: String = "", val output: String = "", val direction: MicDirection = MicDirection.AUTO,
    val actualInput: String? = null, val actualOutput: String? = null,
) {
    val selectedInput get() = inputs.find { it.key == input }
    val selectedOutput get() = outputs.find { it.key == output }
    val inputAvailable get() = input.isEmpty() || selectedInput != null
    val outputAvailable get() = output.isEmpty() || selectedOutput != null
    val effectiveInputType get() = selectedInput?.device?.type ?: selectedOutput?.device?.type?.takeIf(::isHeadsetCallProfile)
    val effectiveOutputType get() = selectedOutput?.device?.type ?: selectedInput?.device?.type?.takeIf(::isHeadsetCallProfile)

    fun describeActual(inputSide: Boolean, device: RouteDevice): String {
        val ports = if (inputSide) inputs else outputs
        val selected = if (inputSide) input else output
        val provisional = ports.filter { it.preferredId == null && it.device.type == device.type }
        val port = ports.firstOrNull { it.preferredId == device.id }
            ?: provisional.singleOrNull { device.address.isNotEmpty() && it.device.address == device.address }
        val label = port?.label ?: deviceLabel(device, inputSide)
        return if (selected.isNotEmpty() && port?.key != selected) "$label (выбрано Android)" else label
    }
}

internal fun isHeadsetCallProfile(type: Int) = when (type) {
    TYPE_BLUETOOTH_SCO, TYPE_BLE_HEADSET -> true
    else -> false
}
private fun isPhoneSpeaker(type: Int) = when (type) {
    TYPE_BUILTIN_SPEAKER, TYPE_BUILTIN_SPEAKER_SAFE -> true
    else -> false
}

internal fun captureSource(inputType: Int?, outputType: Int?): Int {
    val externalOutput = outputType != null && !isPhoneSpeaker(outputType) && outputType != TYPE_BUILTIN_EARPIECE
    // An explicitly selected USB, wired or phone mic must stay independent of a headset call route.
    val separateMic = inputType != null && !isHeadsetCallProfile(inputType)
    val receiverWithExternalMic = outputType == TYPE_BUILTIN_EARPIECE && inputType != TYPE_BUILTIN_MIC
    return if (separateMic && (externalOutput || receiverWithExternalMic)) MediaRecorder.AudioSource.MIC
        else MediaRecorder.AudioSource.VOICE_COMMUNICATION
}

internal fun playbackUsage(outputType: Int?): Int = when (outputType) {
    TYPE_BLUETOOTH_SCO, TYPE_BLE_HEADSET, TYPE_BUILTIN_EARPIECE -> AudioAttributes.USAGE_VOICE_COMMUNICATION
    else -> AudioAttributes.USAGE_MEDIA
}

private fun deviceLabel(device: RouteDevice, input: Boolean): String {
    val kind = when (device.type) {
        TYPE_BUILTIN_MIC -> when (device.address.lowercase()) {
            "back" -> "Микрофон телефона · задний"
            "bottom" -> "Микрофон телефона · нижний"
            "front" -> "Микрофон телефона · передний"
            "top" -> "Микрофон телефона · верхний"
            else -> "Микрофон телефона"
        }
        TYPE_BUILTIN_SPEAKER -> "Громкий динамик телефона"
        TYPE_BUILTIN_SPEAKER_SAFE -> "Громкий динамик · ограниченная громкость"
        TYPE_BUILTIN_EARPIECE -> "Разговорный динамик"
        TYPE_BLUETOOTH_SCO -> if (input) "Микрофон Bluetooth-гарнитуры" else "Bluetooth-гарнитура · разговор"
        TYPE_BLUETOOTH_A2DP -> "Bluetooth стерео"
        TYPE_BLE_HEADSET -> if (input) "Микрофон Bluetooth LE" else "Наушники Bluetooth LE"
        TYPE_BLE_SPEAKER -> "Колонка Bluetooth LE"
        TYPE_BLE_BROADCAST -> "Трансляция Bluetooth LE"
        TYPE_HEARING_AID -> "Слуховой аппарат"
        TYPE_WIRED_HEADSET -> if (input) "Микрофон проводной гарнитуры" else "Проводная гарнитура"
        TYPE_WIRED_HEADPHONES -> "Проводные наушники"
        TYPE_USB_DEVICE, TYPE_USB_ACCESSORY, TYPE_USB_HEADSET -> if (input) "USB-микрофон" else "USB-аудио"
        TYPE_LINE_ANALOG, TYPE_AUX_LINE -> if (input) "Линейный вход" else "Линейный выход"
        TYPE_LINE_DIGITAL -> if (input) "Цифровой вход" else "Цифровой выход"
        TYPE_HDMI -> "HDMI"
        TYPE_HDMI_ARC -> "HDMI ARC"
        TYPE_HDMI_EARC -> "HDMI eARC"
        TYPE_DOCK, TYPE_DOCK_ANALOG -> "Док-станция"
        TYPE_IP -> "Сетевое аудио"
        TYPE_BUS -> "Аудиошина"
        TYPE_FM, TYPE_FM_TUNER -> "FM"
        TYPE_TV_TUNER -> "ТВ-тюнер"
        else -> if (input) "Аудиовход" else "Аудиовыход"
    }
    return if (device.type == TYPE_BUILTIN_MIC || isPhoneSpeaker(device.type) ||
        device.type == TYPE_BUILTIN_EARPIECE || device.name.isBlank()) kind else "$kind · ${device.name}"
}

internal fun RouteState.withDevices(
    sources: List<RouteDevice>, sinks: List<RouteDevice>, communication: List<RouteDevice>
): RouteState {
    fun selectable(device: RouteDevice) = when (device.type) {
        TYPE_TELEPHONY, TYPE_REMOTE_SUBMIX -> false
        else -> true
    }
    val availableOutputs = (sinks + communication).filter(::selectable).distinctBy { it.id }
    val availableInputs = sources.filter(::selectable).distinctBy { it.id }
    val headsetSinks = communication.distinctBy { it.id }.filter { isHeadsetCallProfile(it.type) }
    val paired = mutableSetOf<Int>()
    val headsetInputs = headsetSinks.map { sink ->
        val candidates = availableInputs.filter { it.type == sink.type && it.id !in paired }
        val source = candidates.singleOrNull { sink.address.isNotEmpty() && it.address == sink.address }
            ?: candidates.singleOrNull { it.name == sink.name && (it.address.isEmpty() || sink.address.isEmpty()) }
                ?.takeIf { headsetSinks.count { it.type == sink.type && it.name == sink.name } == 1 }
            ?: candidates.singleOrNull()?.takeIf { candidate ->
                (candidate.address.isEmpty() || sink.address.isEmpty()) &&
                    headsetSinks.count { it.type == sink.type } == 1
            }
        source?.let { paired.add(it.id) }
        val label = deviceLabel(sink, true) + if (source == null) " (после подключения)" else ""
        AudioPort(sink.identity, label, sink, source?.id, sink.id)
    }
    fun identify(ports: List<AudioPort>, previous: List<AudioPort>, saved: String): List<AudioPort> {
        val previousById = previous.associateBy { it.device.id }
        val identities = ports.groupingBy { it.key }.eachCount()
        val labels = ports.groupingBy { it.label }.eachCount()
        return ports.map { port ->
            val keyedId = "${port.key}|${port.device.id}"
            val prior = previousById[port.device.id]
            val key = when {
                prior?.device?.identity == port.device.identity -> prior.key
                saved == keyedId || identities.getValue(port.key) > 1 -> keyedId
                else -> port.key
            }
            val label = if (labels.getValue(port.label) > 1) "${port.label} #${port.device.id}" else port.label
            port.copy(key = key, label = label)
        }
    }
    val otherInputs = availableInputs.filterNot { it.id in paired }.map { AudioPort(it.identity, deviceLabel(it, true), it) }
    val outputs = availableOutputs.map { AudioPort(it.identity, deviceLabel(it, false), it) }
    return copy(inputs = identify(otherInputs + headsetInputs, this.inputs, input),
        outputs = identify(outputs, this.outputs, output))
}

/** Android allows one communication sink. Mixed routes still set the two stream preferences separately. */
internal fun RouteState.communicationTarget(): Int? {
    selectedInput?.callSinkId?.let { return it }
    val out = selectedOutput ?: return null
    val type = out.device.type
    if (isHeadsetCallProfile(type) || type == TYPE_BUILTIN_EARPIECE) return out.device.id
    val localMic = selectedInput == null || selectedInput?.device?.type == TYPE_BUILTIN_MIC
    return if (isPhoneSpeaker(type) && localMic) out.device.id else null
}
