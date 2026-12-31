package com.m15.gptlive.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import android.media.AudioDeviceInfo
import android.os.Build
import com.m15.gptlive.audio.MicDirection
import com.m15.gptlive.audio.AudioPort
import com.m15.gptlive.audio.RouteState
import com.m15.gptlive.prefs.*

@Composable
fun SetupScreen(options: TranslationOptions, routes: RouteState, hasKey: Boolean, error: String?,
                onOptions: (TranslationOptions) -> Unit, onRoute: (Boolean, String) -> Unit,
                onDirection: (MicDirection) -> Unit, onKey: () -> Unit, onSettings: () -> Unit, onStart: () -> Unit) {
    Column(Modifier.fillMaxSize().safeDrawingPadding().verticalScroll(rememberScrollState()).padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("Голосовой перевод", style = MaterialTheme.typography.headlineMedium)
        Text("Направление перевода", style = MaterialTheme.typography.titleMedium)
        Direction.entries.forEach { pair ->
            val selected = options.pair == pair
            FilterChip(selected = selected, onClick = { onOptions(options.copy(pair = pair)) },
                modifier = Modifier.fillMaxWidth(),
                label = { Text(pair.label, style = MaterialTheme.typography.titleMedium) },
                leadingIcon = { RadioButton(selected = selected, onClick = null) })
        }
        Choice("Модель", options.model, TranslationOptions.MODELS) {
            onOptions(options.copy(model = TranslationOptions.MODELS[it]))
        }
        if (options.model == TranslationOptions.LIVE_12) {
            Choice("Когда начинать перевод", options.timing.label, ReplyTiming.entries.map { it.label }) {
                onOptions(options.copy(timing = ReplyTiming.entries[it]))
            }
        }
        DeviceChoice("Микрофон", routes.input, routes.inputs) { onRoute(true, it) }
        if (Build.VERSION.SDK_INT >= 29 && routes.selectedInput?.device?.type == AudioDeviceInfo.TYPE_BUILTIN_MIC) {
            Choice("Направление микрофона", routes.direction.label, MicDirection.entries.map { it.label }) {
                onDirection(MicDirection.entries[it])
            }
        }
        DeviceChoice("Вывод перевода", routes.output, routes.outputs) { onRoute(false, it) }
        Row(Modifier.fillMaxWidth().toggleable(value = options.muteDuringPlayback, role = Role.Switch,
            onValueChange = { onOptions(options.copy(muteDuringPlayback = it)) }),
            verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f).padding(end = 12.dp)) {
                Text("Защита от эха для диалога", style = MaterialTheme.typography.titleMedium)
                Text("Во время озвучки микрофон не передаёт речь. Говорите по очереди. Для лекций отключите.",
                    style = MaterialTheme.typography.bodyMedium)
            }
            Switch(checked = options.muteDuringPlayback, onCheckedChange = null)
        }
        Row(Modifier.fillMaxWidth().toggleable(value = options.lectureMode, role = Role.Switch,
            onValueChange = { onOptions(options.copy(lectureMode = it)) }),
            verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f).padding(end = 12.dp)) {
                Text("Длинное выступление", style = MaterialTheme.typography.titleMedium)
                Text("Переводить короткими фразами с начала выступления.",
                    style = MaterialTheme.typography.bodyMedium)
            }
            Switch(checked = options.lectureMode, onCheckedChange = null)
        }
        Row(Modifier.fillMaxWidth().toggleable(value = options.jumpToLive, role = Role.Switch,
            onValueChange = { onOptions(options.copy(jumpToLive = it)) }),
            verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f).padding(end = 12.dp)) {
                Text("Переходить к текущей речи", style = MaterialTheme.typography.titleMedium)
                Text("При отставании около 9 с пропустить старую озвучку. При задержке модели — переподключиться.",
                    style = MaterialTheme.typography.bodyMedium)
            }
            Switch(checked = options.jumpToLive, onCheckedChange = null)
        }
        if (!routes.inputAvailable || !routes.outputAvailable)
            Text("Подключите выбранное устройство или выберите другое.")
        if (error != null) Text(error, color = MaterialTheme.colorScheme.error)
        Button(onClick = onStart, enabled = hasKey && routes.inputAvailable && routes.outputAvailable,
            modifier = Modifier.fillMaxWidth()) { Text("Начать перевод") }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = onKey) { Text(if (hasKey) "Изменить ключ" else "Ввести API-ключ") }
            TextButton(onClick = onSettings) { Text("Настройки") }
        }
    }
}

@Composable
private fun DeviceChoice(title: String, key: String, ports: List<AudioPort>, select: (String) -> Unit) {
    val automatic = "Автоматически"
    val selected = if (key.isEmpty()) automatic else ports.find { it.key == key }?.label ?: "Отключено"
    Choice(title, selected, listOf(automatic) + ports.map { it.label }) { index ->
        select(if (index == 0) "" else ports[index - 1].key)
    }
}

@Composable
private fun Choice(title: String, selected: String, items: List<String>, select: (Int) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Column {
        Text(title, style = MaterialTheme.typography.labelLarge)
        Box {
            OutlinedButton(onClick = { expanded = true }, modifier = Modifier.fillMaxWidth()) { Text("$selected  ▾") }
            DropdownMenu(expanded, onDismissRequest = { expanded = false }) {
                items.forEachIndexed { i, label ->
                    DropdownMenuItem(text = { Text(label) }, onClick = { expanded = false; select(i) })
                }
            }
        }
    }
}
