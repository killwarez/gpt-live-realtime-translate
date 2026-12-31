package com.m15.gptlive.audio

import android.content.Context
import android.content.IntentFilter
import android.content.SharedPreferences
import android.media.*
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.annotation.ChecksSdkIntAtLeast
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withTimeoutOrNull

private fun AudioDeviceInfo.descriptor() = RouteDevice(id, type, productName.toString(),
    if (Build.VERSION.SDK_INT >= 28) address else "")

@Suppress("DEPRECATION")
class AudioRoutes(
    context: Context, private val manager: AudioManager,
    private val sdkLevel: Int = Build.VERSION.SDK_INT,
    private val prefs: SharedPreferences = context.getSharedPreferences("translation_routes", Context.MODE_PRIVATE),
) {
    private val appContext = context.applicationContext

    @ChecksSdkIntAtLeast(parameter = 0)
    private fun atLeast(api: Int): Boolean = sdkLevel >= api

    private val handler = Handler(Looper.getMainLooper())
    private val mutable = MutableStateFlow(RouteState(input = prefs.getString("input", "").orEmpty(),
        output = prefs.getString("output", "").orEmpty(), direction = MicDirection.entries.find {
            it.name == prefs.getString("mic_direction", null)
        } ?: MicDirection.AUTO))
    val state = mutable.asStateFlow()
    @Volatile private var devices = emptyMap<Int, AudioDeviceInfo>()
    private var active = false
    private var communicationRequested = false
    private var legacySco = false
    private var previousSpeaker: Boolean? = null
    private var onLost: (() -> Unit)? = null
    var generation: Long = 0
        private set

    private val devicesChanged = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<AudioDeviceInfo>) = refresh()
        override fun onAudioDevicesRemoved(removedDevices: Array<AudioDeviceInfo>) = refresh()
    }

    init {
        refresh()
        manager.registerAudioDeviceCallback(devicesChanged, handler)
    }

    fun dispose() {
        manager.unregisterAudioDeviceCallback(devicesChanged)
        end()
    }

    private fun refresh() {
        val inputs = manager.getDevices(AudioManager.GET_DEVICES_INPUTS).toList()
        val outputs = manager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).toList()
        val call = if (atLeast(31)) manager.availableCommunicationDevices else outputs
        devices = (inputs + outputs + call).associateBy { it.id }
        val next = mutable.value.withDevices(inputs.map { it.descriptor() }, outputs.map { it.descriptor() },
            call.map { it.descriptor() })
        mutable.value = next
        if (active && (!next.inputAvailable || !next.outputAvailable)) onLost?.invoke()
    }

    fun choose(input: Boolean, key: String) {
        if (active) return
        val current = mutable.value
        val options = if (input) current.inputs else current.outputs
        if (key.isNotEmpty() && options.none { it.key == key }) return
        prefs.edit().putString(if (input) "input" else "output", key).apply()
        mutable.value = if (input) current.copy(input = key) else current.copy(output = key)
    }

    fun chooseDirection(direction: MicDirection) {
        if (active) return
        prefs.edit().putString("mic_direction", direction.name).apply()
        mutable.value = mutable.value.copy(direction = direction)
    }

    val inputDevice get() = mutable.value.selectedInput?.preferredId?.let(devices::get)
    val outputDevice get() = mutable.value.selectedOutput?.preferredId?.let(devices::get)

    suspend fun begin(onDeviceLost: () -> Unit) {
        refresh()
        val current = mutable.value
        check(current.inputAvailable && current.outputAvailable) { "Выбранное устройство отключено" }
        active = true
        generation++
        onLost = onDeviceLost
        val target = current.communicationTarget()?.let(devices::get)
        val needsLegacySco = !atLeast(31) &&
            (current.effectiveInputType == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                current.effectiveOutputType == AudioDeviceInfo.TYPE_BLUETOOTH_SCO)
        if (target == null && !needsLegacySco) return
        communicationRequested = true
        manager.mode = AudioManager.MODE_IN_COMMUNICATION
        if (atLeast(31) && target != null) {
            val supported = manager.availableCommunicationDevices.any { it.id == target.id }
            // A media speaker can be reported as an output only. Its AudioTrack preference still applies.
            if (!supported && target.type in listOf(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER,
                    AudioDeviceInfo.TYPE_BUILTIN_SPEAKER_SAFE)) return
            check(supported && manager.setCommunicationDevice(target)) { "Android отклонил разговорный маршрут" }
            waitForRoute { manager.communicationDevice?.id == target.id }
        } else if (needsLegacySco) {
            legacySco = true
            manager.startBluetoothSco()
            val filter = IntentFilter(AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED)
            waitForRoute {
                appContext.registerReceiver(null, filter)?.getIntExtra(AudioManager.EXTRA_SCO_AUDIO_STATE, -1) ==
                    AudioManager.SCO_AUDIO_STATE_CONNECTED
            }
            manager.isBluetoothScoOn = true
        } else {
            previousSpeaker = manager.isSpeakerphoneOn
            manager.isSpeakerphoneOn = target?.type != AudioDeviceInfo.TYPE_BUILTIN_EARPIECE
        }
        refresh()
    }

    private suspend fun waitForRoute(ready: () -> Boolean) {
        val accepted = withTimeoutOrNull(30_000) {
            while (!ready()) delay(100)
            true
        }
        check(accepted == true) { "Android не включил выбранный разговорный маршрут" }
    }

    fun report(input: Boolean, device: AudioDeviceInfo?, owner: Long, detail: String? = null) {
        if (!active || generation != owner) return
        val current = mutable.value
        val value = device?.let {
            listOfNotNull(current.describeActual(input, it.descriptor()), detail).joinToString(" · ")
        }
        mutable.value = if (input) current.copy(actualInput = value) else current.copy(actualOutput = value)
    }

    fun end() {
        active = false
        onLost = null
        try {
            if (communicationRequested) {
                if (atLeast(31)) manager.clearCommunicationDevice()
                else {
                    if (legacySco) { manager.isBluetoothScoOn = false; manager.stopBluetoothSco() }
                    previousSpeaker?.let { manager.isSpeakerphoneOn = it }
                }
            }
        } finally {
            try {
                if (communicationRequested) manager.mode = AudioManager.MODE_NORMAL
            } finally {
                communicationRequested = false
                legacySco = false
                previousSpeaker = null
                mutable.value = mutable.value.copy(actualInput = null, actualOutput = null)
            }
        }
    }
}
