package com.m15.gptlive

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.Surface
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.m15.gptlive.prefs.LiveVoices
import com.m15.gptlive.ui.*
import com.m15.gptlive.ui.theme.GptLiveTheme

class MainActivity : ComponentActivity() {
    private val session get() = ServiceLocator.session
    private val permissions = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) startTranslation()
        else session.reportError("Для перевода разрешите микрофон в настройках приложения.")
    }

    private fun requestStart() {
        val needed = buildList {
            if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED)
                add(Manifest.permission.RECORD_AUDIO)
            if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
                PackageManager.PERMISSION_GRANTED && !getPreferences(MODE_PRIVATE).getBoolean("notification_asked", false)) {
                add(Manifest.permission.POST_NOTIFICATIONS)
                getPreferences(MODE_PRIVATE).edit().putBoolean("notification_asked", true).apply()
            }
        }
        if (needed.isEmpty()) startTranslation() else permissions.launch(needed.toTypedArray())
    }

    private fun startTranslation() {
        try {
            ContextCompat.startForegroundService(this, Intent(this, TranslationService::class.java))
        } catch (e: RuntimeException) {
            session.reportError(e.localizedMessage ?: "Не удалось начать перевод")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            GptLiveTheme {
                val ui by session.ui.collectAsStateWithLifecycle()
                UpdateDialog()
                val options by session.options.collectAsStateWithLifecycle()
                val routes by ServiceLocator.routes.state.collectAsStateWithLifecycle()
                val instructions by session.systemMessage.collectAsStateWithLifecycle()
                val voice by session.voice.collectAsStateWithLifecycle()
                val delegation by session.delegationModel.collectAsStateWithLifecycle()
                val disabled by session.disabledTools.collectAsStateWithLifecycle()
                val store by session.storeEnabled.collectAsStateWithLifecycle()
                var screen by rememberSaveable { mutableStateOf("setup") }
                fun back() { screen = if (screen in listOf("instructions", "voice", "delegation")) "settings" else "setup" }
                BackHandler(enabled = screen != "setup" && !ui.sessionActive) { back() }

                Surface {
                    if (ui.sessionActive) {
                        val visualizer by session.showVisualizer.collectAsStateWithLifecycle()
                        val tts by session.ttsLevel.collectAsStateWithLifecycle()
                        val mic by session.micLevel.collectAsStateWithLifecycle()
                        VoiceAgentScreen(ui, session::stopSession, session::toggleVisualizer, visualizer, maxOf(tts, mic),
                            options, routes)
                    } else when (screen) {
                        "key" -> ApiKeyScreen(ServiceLocator.apiKeyProvider, ::back)
                        "settings" -> SettingsScreen(instructions, LiveVoices.labelFor(voice), delegation, store,
                            session::setStoreEnabled, ::back, { screen = "instructions" }, { screen = "voice" },
                            { screen = "delegation" })
                        "instructions" -> CustomPromptScreen(instructions, { session.setSystemMessage(it); back() }, ::back)
                        "voice" -> VoicePickerScreen(voice, { session.setVoice(it); back() }, ::back)
                        "delegation" -> DelegationScreen(delegation, ServiceLocator.tools.map {
                            ToolSetting(it.name, it.description, it.name !in disabled)
                        }, session::setDelegationModel, session::setToolEnabled, ::back)
                        else -> SetupScreen(options, routes, ServiceLocator.apiKeyProvider.hasKey, ui.error,
                            session::setOptions, ServiceLocator.routes::choose, ServiceLocator.routes::chooseDirection, { screen = "key" }, { screen = "settings" },
                            ::requestStart)
                    }
                }
            }
        }
    }
}
