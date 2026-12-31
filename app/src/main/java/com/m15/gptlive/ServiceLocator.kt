package com.m15.gptlive

import android.content.Context
import android.media.AudioManager
import com.m15.gptlive.audio.DefaultAudioCapture
import com.m15.gptlive.data.db.AppDatabase
import com.m15.gptlive.data.repo.ConversationRepository
import com.m15.gptlive.prefs.ApiKeyProvider
import com.m15.gptlive.audio.AudioRoutes
import com.m15.gptlive.prefs.LocalPrefs
import com.m15.gptlive.realtime.OpenAiRealtimeClient
import com.m15.gptlive.realtime.RealtimeClient
import com.m15.gptlive.tools.BatteryTool
import com.m15.gptlive.tools.LiveTool
import com.m15.gptlive.tools.TimerTool
import okhttp3.OkHttpClient

object ServiceLocator {
    private var initialized = false

    lateinit var repo: ConversationRepository
    private lateinit var okHttp: OkHttpClient
    fun newClient(timing: com.m15.gptlive.prefs.ReplyTiming): RealtimeClient = OpenAiRealtimeClient(okHttp, timing = timing)
    lateinit var routes: AudioRoutes
    val session by lazy { TranslationSession() }
    lateinit var audio: DefaultAudioCapture
    lateinit var audioManager: AudioManager
    lateinit var apiKeyProvider: ApiKeyProvider
    lateinit var localPrefs: LocalPrefs
    /** Function tools offered to the delegated backend. Add yours here. */
    lateinit var tools: List<LiveTool>
    lateinit var appContext: Context

    fun init(ctx: Context) {
        if (initialized) return

        appContext = ctx.applicationContext
        audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager

        val db = AppDatabase.get(appContext)
        repo = ConversationRepository(db)

        localPrefs = LocalPrefs(appContext)

        okHttp = OkHttpClient.Builder()
            .pingInterval(java.time.Duration.ofSeconds(15))
            .build()

        apiKeyProvider = ApiKeyProvider(appContext)
        routes = AudioRoutes(appContext, audioManager)
        audio = DefaultAudioCapture(routes)

        tools = listOf(BatteryTool(appContext), TimerTool(appContext))

        initialized = true
    }
}
