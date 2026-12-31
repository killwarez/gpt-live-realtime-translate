package com.m15.gptlive.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.m15.gptlive.prefs.ApiKeyProvider
import kotlinx.coroutines.*

@Composable
fun ApiKeyScreen(provider: ApiKeyProvider, onBack: () -> Unit) {
    var value by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    fun change(action: () -> Unit) {
        busy = true
        scope.launch {
            try {
                withContext(Dispatchers.IO) { action() }
                value = ""
                onBack()
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                error = "Не удалось обновить ключ. Проверьте введённое значение."
            } finally { busy = false }
        }
    }
    Column(Modifier.fillMaxSize().safeDrawingPadding().imePadding().verticalScroll(rememberScrollState()).padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("Ключ OpenAI", style = MaterialTheme.typography.headlineMedium)
        Text("Введите личный API-ключ. Он хранится на этом телефоне в зашифрованном виде.")
        OutlinedTextField(value, { value = it }, singleLine = true, label = { Text("API-ключ") },
            visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password))
        error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        Button(onClick = { val token = value; change { provider.save(token) } },
            enabled = value.isNotBlank() && !busy) { Text("Сохранить") }
        if (provider.hasKey) TextButton(onClick = { change { provider.clear() } }, enabled = !busy) { Text("Удалить сохранённый ключ") }
        TextButton(onClick = onBack, enabled = !busy) { Text("Назад") }
    }
}
