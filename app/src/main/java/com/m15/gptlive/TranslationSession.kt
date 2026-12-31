package com.m15.gptlive

import android.media.*
import com.m15.gptlive.audio.openPlayback
import com.m15.gptlive.audio.CATCH_UP_SPEED
import com.m15.gptlive.audio.catchUpSpeed
import com.m15.gptlive.audio.InterpretationLag
import com.m15.gptlive.audio.TARGET_LAG_MS
import com.m15.gptlive.audio.LiveEdgeRecovery
import com.m15.gptlive.audio.LIVE_RATE
import com.m15.gptlive.audio.PlaybackPcm
import com.m15.gptlive.audio.interleaveMono
import com.m15.gptlive.audio.playbackAttributes
import android.util.Log
import android.Manifest
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.m15.gptlive.prefs.TranslationOptions
import com.m15.gptlive.realtime.RealtimeClient
import com.m15.gptlive.realtime.RealtimeEvent
import org.json.JSONObject
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.max
import kotlin.math.sqrt

// ---------------------------------------------------------------------------
// UI state
// ---------------------------------------------------------------------------

data class AgentUiState(
    val sessionId: String? = null,
    val sessionActive: Boolean = false,
    val connected: Boolean = false,
    val liveUserPartial: String? = null,   // streaming user transcript
    val assistantLive: String? = null,     // streaming assistant transcript
    val isThinking: Boolean = false,       // waiting for first audio delta
    val error: String? = null,
    val messages: List<Pair<String, String>> = emptyList(),
    /** Cumulative billed voice seconds from `session.usage.updated` (-1 until the first update). */
    val usageSeconds: Long = -1L,
    /** 0..1 of the 128k context window used; summarization kicks in above 0.9. */
    val contextRatio: Double = -1.0,
    val estimatedLagSeconds: Int? = null,
    val measuringQueueOnly: Boolean = false,
    val outputBlocked: Boolean = false,
    val micPaused: Boolean = false,
    val resyncCount: Int = 0,
)

// ---------------------------------------------------------------------------
// ViewModel
// ---------------------------------------------------------------------------

class TranslationSession {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    @Volatile private var client: RealtimeClient? = null
    private var startupTimeout: Job? = null
    private val _options = MutableStateFlow(ServiceLocator.localPrefs.translation())
    val options = _options.asStateFlow()
    fun setOptions(value: TranslationOptions) {
        if (_ui.value.sessionActive) return
        ServiceLocator.localPrefs.saveTranslation(value)
        _options.value = value
    }

    fun reportError(message: String) { _ui.update { it.copy(error = message) } }


    companion object {
        private const val TAG = "GptLiveVM"
        /** AudioTrack capacity. Only bounds how far ahead the pump can write. */
        private const val TRACK_BUFFER_MS = 600
        /** Initial reserve queued before play() starts, and rebuilt after every real pause. */
        private const val PREROLL_MS = 200
        /** Start anyway if a reply is shorter than PREROLL_MS. */
        private const val PREROLL_TIMEOUT_MS = 400L
        /** Below this much buffered audio with nothing queued, pad with silence instead of running dry. */
        private const val LOW_WATER_MS = 50
        /** Size of each silence slice. Small enough to be inaudible when it lands mid-word. */
        private const val PAD_MS = 20
        /** Padding this long means a real pause: hold the next chunks until PREROLL_MS is queued. */
        private const val REBUILD_AFTER_PAD_MS = 120
        /** After this much continuous padding the utterance is over: park the track. */
        private const val MAX_PAD_MS = 600
        /** Fade applied at every discontinuity so pads never click. */
        private const val FADE_MS = 8
        /** Session-timeline gap used to split same-speaker bubbles (Live has no turn-done). */
        private const val TURN_GAP_MS = 1_200L
    }

    private val _ui = MutableStateFlow(AgentUiState())
    val ui: StateFlow<AgentUiState> = _ui

    // --- System message ---
    private val _systemMessage = MutableStateFlow(ServiceLocator.localPrefs.getSystemMessage())
    val systemMessage: StateFlow<String> = _systemMessage

    private val _voice = MutableStateFlow(ServiceLocator.localPrefs.getVoice())
    val voice: StateFlow<String> = _voice

    // --- Delegation (backend model + tool switches); applied at the next session start ---
    private val _delegationModel = MutableStateFlow(ServiceLocator.localPrefs.getDelegationModel())
    val delegationModel: StateFlow<String> = _delegationModel

    private val _disabledTools = MutableStateFlow(ServiceLocator.localPrefs.getDisabledTools())
    val disabledTools: StateFlow<Set<String>> = _disabledTools

    private val _storeEnabled = MutableStateFlow(ServiceLocator.localPrefs.getStoreEnabled())
    val storeEnabled: StateFlow<Boolean> = _storeEnabled

    /** Tools that will be offered to the backend, honouring the user's switches. */
    private fun activeTools() = ServiceLocator.tools.filter { it.name !in _disabledTools.value }

    // --- Visualizer levels ---
    private val _ttsLevel = MutableStateFlow(0f)
    val ttsLevel: StateFlow<Float> = _ttsLevel

    private val _micLevel = MutableStateFlow(0f)
    val micLevel: StateFlow<Float> = _micLevel

    private val _showVisualizer = MutableStateFlow(true)  // default to orb
    val showVisualizer: StateFlow<Boolean> = _showVisualizer

    // --- Live transcript segmentation (deltas only; no authoritative turn-done) ---
    private val userBuf = StringBuilder()
    private val assistantBuf = StringBuilder()
    private var lastUserEndMs = -1L
    private var lastAssistantEndMs = -1L

    // --- Internal state ---
    private val am: AudioManager = ServiceLocator.audioManager
    private var sessionJob: Job? = null
    private var streamJob: Job? = null
    private var micStarted = false
    private lateinit var languageGuard: OutputLanguageGuard
    private var lastReminder = -1L
    private fun setSpeaking(speaking: Boolean) {
        val paused = speaking && _options.value.muteDuringPlayback
        if (_ui.value.micPaused != paused) _ui.update { it.copy(micPaused = paused) }
    }

    // Playback: a dedicated audio-priority thread owns the AudioTrack (see playbackLoop).
    @Volatile private var audioTrack: AudioTrack? = null   // exposed only for routing changes
    private data class AudioPacket(val pcm: ByteArray, val endBytes: Long)
    private val playbackQueue = LinkedBlockingQueue<AudioPacket>(256)
    private var receivedBytes = 0L
    private val skipBeforeBytes = AtomicLong(0)
    @Volatile private var heardMs = -1L
    @Volatile private var lagMs = 0L
    private var lagTracker: InterpretationLag? = null
    private var lagJob: Job? = null
    private var captureOriginMs = 0L
    private val awaitingRecognition = AtomicLong(-1L)
    @Volatile private var lastVoiceMs = -1L
    @Volatile private var lastOutputVoiceMs = -1L
    private var playbackThread: Thread? = null
    @Volatile private var flushRequested = false
    private var focusRequest: AudioFocusRequest? = null

    fun startSession() {
        if (_ui.value.sessionActive) return
        _ui.value = AgentUiState(sessionActive = true)
        _showVisualizer.value = false
        sessionJob = scope.launch {
            try {
                val key = withContext(Dispatchers.IO) { ServiceLocator.apiKeyProvider.getApiKey() }
                val options = _options.value
                val sid = ServiceLocator.repo.newSession(options.direction)
                _ui.update { it.copy(sessionId = sid) }
                ServiceLocator.routes.begin { fail("Выбранное аудиоустройство отключено") }
                requestAudioFocus()
                while (isActive) {
                    val connection = ServiceLocator.newClient(options.timing)
                    languageGuard = OutputLanguageGuard(options.pair)
                    lastReminder = -1L
                    _ui.update { it.copy(outputBlocked = false) }
                    client = connection
                    startupTimeout = scope.launch {
                        delay(25_000)
                        if (client === connection) fail("Сервер не подтвердил подключение за 25 секунд")
                    }
                    val stream = launch {
                        connection.connect(
                            apiKey = key, model = options.model, instructions = options.instructions(_systemMessage.value),
                            voice = _voice.value,
                            store = _storeEnabled.value,
                        ).collect { if (client === connection) handleRealtimeEvent(it, sid) }
                    }
                    streamJob = stream
                    stream.join()
                    if (!isActive) break
                    if (!stream.isCancelled) { fail("Поток перевода завершён"); break }
                    // Only the lag monitor cancels this child without ending the meeting.
                    closeStream()
                    _ui.update { it.copy(connected = false, estimatedLagSeconds = null, resyncCount = it.resyncCount + 1) }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                fail(e.localizedMessage ?: "Не удалось начать перевод")
            }
        }
    }

    private fun fail(message: String) {
        stopSession()
        reportError(message)
    }

    private fun startMicrophone() {
        if (micStarted) return
        check(ServiceLocator.appContext.checkSelfPermission(Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED) { "Разрешите доступ к микрофону" }
        val connection = client ?: return
        captureOriginMs = SystemClock.elapsedRealtime()
        startLagMonitor(connection)
        ServiceLocator.audio.start({ pcm ->
            // Keep the Live audio clock advancing while suppressing loudspeaker feedback.
            if (_ui.value.micPaused) pcm.fill(0)
            connection.sendPcm(pcm)
            updateMicLevel(pcm)
        }, { message -> scope.launch { if (connection === client) fail(message) } })
        micStarted = true
    }

    private fun startLagMonitor(connection: RealtimeClient) {
        val tracker = InterpretationLag()
        lagTracker = tracker
        lagJob = scope.launch {
            var lastNudge = -60_000L
            var urgent = false
            val recovery = LiveEdgeRecovery()
            var lastLocalSkip = -10_000L
            while (isActive && client === connection) {
                val now = SystemClock.elapsedRealtime() - captureOriginMs
                val played = heardMs
                val localMs = (receivedBytes / (LIVE_RATE * 2 / 1000) - played.coerceAtLeast(0L)).coerceAtLeast(0L)
                val waiting = awaitingRecognition.get()
                val recognitionMs = if (waiting >= 0 && now - lastVoiceMs < 700) now - waiting else 0L
                val estimate = tracker.estimate(now, played, localMs)
                val outputWithoutCaptions = lastOutputVoiceMs >= 0 && now - lastOutputVoiceMs < 1_500 &&
                    (tracker.lastTranslationArrivalMs < 0 || now - tracker.lastTranslationArrivalMs > 3_000)
                val translationMs = if (outputWithoutCaptions) localMs else estimate
                lagMs = maxOf(recognitionMs, translationMs)
                // Background noise alone must not discard a translation. Allow two ticks for
                // captions and their corresponding audio to arrive in either order.
                val activeSpeech = (lastVoiceMs >= 0 && now - lastVoiceMs < 1_000) ||
                    (tracker.lastSourceArrivalMs >= 0 && now - tracker.lastSourceArrivalMs < 1_500)
                if (_options.value.jumpToLive && recovery.shouldRestart(now, translationMs, activeSpeech, localMs) &&
                    now - lastLocalSkip >= 1_500L) {
                    if (localMs >= TARGET_LAG_MS) {
                        // The server already sent newer audio. Keep the latest second and the connection.
                        skipBeforeBytes.set((receivedBytes - LIVE_RATE * 2L).coerceAtLeast(0L) and -2L)
                        lastLocalSkip = now
                        _ui.update { it.copy(resyncCount = it.resyncCount + 1) }
                    } else {
                        streamJob?.cancel()
                        return@launch
                    }
                }
                if (lagMs >= 7_000 && !urgent && now - lastNudge >= 30_000) {
                    connection.updateInstructions("During fast passages keep the spoken interpretation within five seconds of the speaker. " +
                        "Start each clause promptly and use shorter equivalent wording and minimal pauses. Preserve every fact and number.")
                    urgent = true
                    lastNudge = now
                } else if (lagMs <= TARGET_LAG_MS) urgent = false
                _ui.update { it.copy(estimatedLagSeconds = (lagMs / 1000).toInt(),
                    measuringQueueOnly = outputWithoutCaptions && recognitionMs <= localMs) }
                delay(200)
            }
        }
    }

    fun stopSession() {
        if (!_ui.value.sessionActive) return
        sessionJob?.cancel(); sessionJob = null
        closeStream()
        _ui.update { it.copy(sessionActive = false, connected = false, isThinking = false, estimatedLagSeconds = null) }
        abandonAudioFocus()
        runCatching { ServiceLocator.routes.end() }
        Log.i(TAG, "Session stopped")
    }

    private fun closeStream() {
        startupTimeout?.cancel()
        startupTimeout = null
        lagJob?.cancel()
        lagJob = null
        lagTracker = null
        // Commit any open caption rows before clearing.
        flushUserTurn(sessionId = _ui.value.sessionId)
        flushAssistantTurn(sessionId = _ui.value.sessionId)

        _ttsLevel.value = 0f
        _micLevel.value = 0f
        setSpeaking(false)
        clearTranscriptBuffers()

        stopAudioPlayback()
        releaseAudioTrack()
        setSpeaking(false)

        runCatching { client?.close() }
        client = null
        runCatching { ServiceLocator.audio.stop() }
        receivedBytes = 0
        skipBeforeBytes.set(0)
        heardMs = -1
        lagMs = 0
        awaitingRecognition.set(-1L)
        lastVoiceMs = -1
        lastOutputVoiceMs = -1
        micStarted = false

        streamJob = null
    }

    // -----------------------------------------------------------------------
    // Event handler
    // -----------------------------------------------------------------------

    private fun handleRealtimeEvent(
        event: RealtimeEvent,
        sessionId: String,
    ) {
        when (event) {
            RealtimeEvent.Started -> {
                startupTimeout?.cancel()
                startMicrophone()
                _ui.update { it.copy(connected = true) }
            }

            is RealtimeEvent.UserTranscriptDelta -> {
                lagTracker?.let {
                    val now = SystemClock.elapsedRealtime() - captureOriginMs
                    val end = if (event.endMs >= 0) event.endMs.coerceAtMost(now) else now
                    val onset = awaitingRecognition.getAndSet(-1L)
                    val start = if (event.startMs >= 0) event.startMs else if (onset >= 0) onset else end
                    it.source(event.text, minOf(start, end), end, now)
                }
                // Speaker change / resume: close open assistant row (kept after barge-in).
                if (assistantBuf.isNotEmpty()) flushAssistantTurn(sessionId)
                if (shouldSplitSameSpeaker(lastUserEndMs, event.startMs)) {
                    flushUserTurn(sessionId)
                }
                userBuf.append(event.text)
                if (event.endMs >= 0) lastUserEndMs = event.endMs
                _ui.update { it.copy(liveUserPartial = userBuf.toString()) }
            }

            is RealtimeEvent.AssistantTranscriptDelta -> {
                val wasBlocked = languageGuard.blocked
                languageGuard.observe(event.text)
                if (wasBlocked != languageGuard.blocked) {
                    _ui.update { it.copy(outputBlocked = languageGuard.blocked) }
                    if (languageGuard.blocked) {
                        stopAudioPlayback()
                        val now = SystemClock.elapsedRealtime()
                        if (lastReminder < 0 || now - lastReminder > 10_000) {
                            client?.updateInstructions(_options.value.pair.rule)
                            lastReminder = now
                        }
                    }
                }
                if (languageGuard.blocked) return
                lagTracker?.let {
                    // With no caption timestamps, use the current end of the received audio stream.
                    val fallback = maxOf(1L, receivedBytes / (LIVE_RATE * 2 / 1000))
                    val start = if (event.startMs >= 0) event.startMs else if (event.endMs >= 0) event.endMs else fallback
                    it.translation(event.text, start, if (event.endMs >= start) event.endMs else start,
                        SystemClock.elapsedRealtime() - captureOriginMs)
                }
                if (userBuf.isNotEmpty()) flushUserTurn(sessionId)
                if (shouldSplitSameSpeaker(lastAssistantEndMs, event.startMs)) {
                    flushAssistantTurn(sessionId)
                }
                assistantBuf.append(event.text)
                if (event.endMs >= 0) lastAssistantEndMs = event.endMs
                _ui.update { st ->
                    st.copy(
                        isThinking = false,
                        assistantLive = assistantBuf.toString()
                    )
                }
            }

            is RealtimeEvent.AudioDelta -> {
                _ui.update { it.copy(isThinking = false) }
                if (languageGuard.blocked) {
                    // Preserve the wire timeline used by the lag estimator.
                    receivedBytes += event.pcm.size
                    heardMs = receivedBytes / (LIVE_RATE * 2 / 1000)
                } else enqueueAudio(event.pcm)
            }

            is RealtimeEvent.DelegationCreated -> {
                Log.i(TAG, "Delegation created id=${event.delegationId} target=${event.target}")
                _ui.update { it.copy(isThinking = true) }
            }

            is RealtimeEvent.FunctionCall -> runTool(event, sessionId)

            is RealtimeEvent.UsageUpdated -> {
                _ui.update { it.copy(usageSeconds = event.seconds, contextRatio = event.contextRatio) }
            }

            is RealtimeEvent.SessionClosed -> {
                // Server-side end (expired, content filter, dropped link) or an
                // unconfirmed close. Our own stopSession() cancels the collector
                // before its session.closed arrives, so this is never the echo.
                Log.w(TAG, "Session closed by server reason=${event.reason} seconds=${event.seconds} confirmed=${event.confirmed}")
                val message = when (event.reason) {
                    "expired" -> "Session reached its duration limit"
                    "content" -> "Session ended by the safety filter"
                    "connection_lost" -> "Connection lost"
                    "remote_hangup" -> "Remote side hung up"
                    else -> "Session ended (${event.reason})"
                }
                stopSession()
                _ui.update { it.copy(error = message) }
            }

            is RealtimeEvent.Unknown -> {
                Log.i(TAG, "Unknown Live event: ${event.type}")
            }

            is RealtimeEvent.Error -> {
                Log.e(TAG, "Live error [${event.code}] ${event.message} fatal=${event.fatal} client_event_id=${event.clientEventId}")
                if (event.fatal) {
                    // Startup or transport failure: session.started will never come.
                    stopSession()
                    _ui.update { it.copy(error = "[${event.code}] ${event.message}") }
                } else if (event.clientEventId?.startsWith("instructions_") == true) {
                    // A rejected pacing hint must not interrupt audio that is already on the phone.
                    Log.w(TAG, "Live did not apply translation instructions")
                } else {
                    // Command or moderation error; the session stays up. A
                    // moderation cutoff stops the server's audio, so drop ours too.
                    stopAudioPlayback()
                    flushAssistantTurn(sessionId)
                    _ui.update { it.copy(isThinking = false, error = "[${event.code}] ${event.message}") }
                }
            }
        }
    }

    // -----------------------------------------------------------------------
    // Audio playback (24 kHz PCM-16 from GPT-Live)
    //
    // The server streams 100 ms chunks at (slightly under) real-time pace with
    // network jitter, and omits silence. A dedicated URGENT_AUDIO thread owns
    // the AudioTrack and runs an adaptive jitter buffer:
    //   * play() starts once PREROLL_MS is queued;
    //   * if a chunk is late and the reserve drops below LOW_WATER_MS, short
    //     faded slices of silence are padded in, so the hardware never runs
    //     dry (an underrun is an audible click) and the reserve grows to match
    //     the jitter actually seen;
    //   * after a real pause the reserve is rebuilt before audio resumes;
    //   * after MAX_PAD_MS of padding the track is parked until the next chunk.
    // -----------------------------------------------------------------------

    private fun playbackLoop() {
        android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_AUDIO)
        val owner = client
        val generation = ServiceLocator.routes.generation
        try {
            val track = openPlayback(ServiceLocator.routes, TRACK_BUFFER_MS, CATCH_UP_SPEED)
            try {
                audioTrack = track
                pump(track, generation)
            } finally {
                runCatching { track.pause(); track.flush(); track.stop() }
                track.release()
                audioTrack = null
            }
        } catch (e: Exception) {
            scope.launch { if (client === owner && _ui.value.sessionActive) fail(e.message ?: "Ошибка воспроизведения") }
            Log.e(TAG, "Playback failed", e)
        }
    }

    private fun pump(track: AudioTrack, generation: Long) {
        val rate = track.sampleRate
        var maxSpeed = CATCH_UP_SPEED
        var speed = 1f
        var converter = PlaybackPcm(rate)
        var framesWritten = 0L          // frames handed to the track since the last flush (incl. padding)
        var primed = false              // track.play() has been called for this burst
        var firstChunkAtMs = 0L         // when the current burst started (for the pre-roll timeout)
        var lastUnderruns = 0
        var padFrames = 0L              // silence padded since the last real audio
        var fadeInPending = true        // next real audio starts after a discontinuity
        var held: ByteArray? = null     // tail of the last chunk, kept back so it can be faded out
        val pending = ArrayList<ByteArray>() // chunks waiting while the reserve is rebuilt after a pause
        var pendingBytes = 0
        var pendingSinceMs = 0L
        var consumedWireMs = 0L

        val prerollFrames = rate * PREROLL_MS / 1000
        val lowWaterFrames = rate * LOW_WATER_MS / 1000
        val maxPadFrames = rate * MAX_PAD_MS / 1000
        val rebuildAfterFrames = rate * REBUILD_AFTER_PAD_MS / 1000
        val fadeBytes = rate * FADE_MS / 1000 * 2
        val silence = ByteArray(rate * PAD_MS / 1000 * 2)

        fun buffered(t: AudioTrack): Long {
            val played = t.playbackHeadPosition.toLong() and 0xFFFFFFFFL
            return (framesWritten - played).coerceAtLeast(0)
        }

        fun startTrack(t: AudioTrack) {
            t.play()
            Handler(Looper.getMainLooper()).post { if (audioTrack === t) ServiceLocator.routes.report(false, t.routedDevice, generation) }
            primed = true
            Log.d(TAG, "playback started with ${framesWritten * 1000 / rate} ms buffered")
        }

        fun rePrime(t: AudioTrack, reason: String) {
            try { t.pause(); t.flush() } catch (_: Throwable) {}
            framesWritten = 0
            firstChunkAtMs = 0L
            primed = false
            padFrames = 0
            fadeInPending = true
            held = null
            pending.clear(); pendingBytes = 0
            setSpeaking(false)
            _ttsLevel.value = 0f
            Log.d(TAG, "playback paused ($reason)")
        }

        /** Non-blocking write loop. Returns false if interrupted or flushed mid-way. */
        fun writeAll(t: AudioTrack, pcm: ByteArray, len: Int = pcm.size): Boolean {
            val channels = t.channelCount
            val interleaved = interleaveMono(pcm, len, channels)
            val bytes = len * channels
            var offset = 0
            while (offset < bytes) {
                if (flushRequested || skipBeforeBytes.get() > 0L || Thread.currentThread().isInterrupted) return false
                val wrote = t.write(interleaved, offset, bytes - offset, AudioTrack.WRITE_NON_BLOCKING)
                when {
                    wrote < 0 -> error("Ошибка воспроизведения ($wrote)")
                    wrote == 0 -> {
                        // Buffer full. Cannot happen before play() (pre-roll < buffer), but be safe.
                        if (!primed) startTrack(t)
                        try { Thread.sleep(5) } catch (_: InterruptedException) { Thread.currentThread().interrupt() }
                    }
                    else -> { offset += wrote; framesWritten += wrote / (2 * channels) }
                }
            }
            return true
        }

        /** Write one chunk, applying a fade-in after a discontinuity and holding back its tail. */
        fun writeChunk(t: AudioTrack, pcm: ByteArray) {
            if (fadeInPending) { fadeIn(pcm, fadeBytes); fadeInPending = false }
            held?.let { writeAll(t, it) }
            val keep = minOf(fadeBytes, pcm.size)
            writeAll(t, pcm, pcm.size - keep)
            held = pcm.copyOfRange(pcm.size - keep, pcm.size)
        }

        fun flushPending(t: AudioTrack, why: String) {
            Log.d(TAG, "resuming after ${padFrames * 1000 / rate} ms pause with ${pendingBytes / 2 * 1000 / rate} ms queued ($why)")
            padFrames = 0
            for (p in pending) writeChunk(t, p)
            pending.clear(); pendingBytes = 0
        }

        while (!Thread.currentThread().isInterrupted) {
            val skipTo = skipBeforeBytes.getAndSet(0)
            if (skipTo > 0) {
                rePrime(track, "catch up")
                converter = PlaybackPcm(rate)
                while ((playbackQueue.peek()?.endBytes ?: Long.MAX_VALUE) <= skipTo) playbackQueue.poll()
                consumedWireMs = maxOf(consumedWireMs, skipTo / (LIVE_RATE * 2 / 1000))
                heardMs = consumedWireMs
            }
            if (flushRequested) {
                flushRequested = false
                playbackQueue.clear()
                rePrime(track, "flush")
                converter = PlaybackPcm(rate)
            }

            val packet = try {
                playbackQueue.poll(20, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                break
            }

            if (consumedWireMs > 0) {
                val reservedFrames = buffered(track) + (pendingBytes.toLong() + (held?.size ?: 0)) / 2
                heardMs = maxOf(heardMs, consumedWireMs - reservedFrames * 1000 / rate)
            }
            if (maxSpeed > 1f || speed > 1f) {
                val next = minOf(maxSpeed, catchUpSpeed(lagMs, speed))
                if (next != speed) {
                    try {
                        track.playbackParams = PlaybackParams().allowDefaults().setPitch(1f).setSpeed(next)
                        speed = next
                    } catch (e: IllegalArgumentException) {
                        // Some output routes only support normal speed. Keep the session running.
                        if (next == 1f) throw e
                        maxSpeed = if (next == CATCH_UP_SPEED) 1.25f else 1f
                        Log.w(TAG, "Playback speed $next unavailable on this output", e)
                    }
                }
            }

            if (packet == null) {
                val t = track
                val now = System.currentTimeMillis()
                if (!primed) {
                    // Short reply that never reached the pre-roll threshold: play what we have.
                    if (firstChunkAtMs > 0 && now - firstChunkAtMs >= PREROLL_TIMEOUT_MS) {
                        held?.let { writeAll(t, it); held = null }
                        if (framesWritten > 0) startTrack(t)
                    }
                    continue
                }
                if (pending.isNotEmpty() && now - pendingSinceMs >= PREROLL_TIMEOUT_MS) {
                    flushPending(t, "timeout")
                }
                if (buffered(t) <= lowWaterFrames) {
                    if (padFrames >= maxPadFrames && pending.isNotEmpty()) {
                        flushPending(t, "max pad")
                        continue
                    }
                    if (padFrames >= maxPadFrames) {
                        // Long silence: the utterance is over. Park the track cleanly (it is
                        // already outputting zeros, so pausing here cannot click).
                        rePrime(t, "idle")
                        continue
                    }
                    // The next chunk is late. Pad with a slice of silence rather than let the
                    // hardware run dry: fade the held tail out first so there is no step.
                    held?.let { fadeOut(it, it.size); writeAll(t, it); held = null }
                    writeAll(t, silence)
                    padFrames += silence.size / 2
                    fadeInPending = true
                    _ttsLevel.value = 0f
                }
                continue
            }
            setSpeaking(true)
            consumedWireMs = packet.endBytes / (LIVE_RATE * 2 / 1000)
            val skipBytes = (skipTo - (packet.endBytes - packet.pcm.size)).coerceIn(0L, packet.pcm.size.toLong()).toInt()
            val bytes = if (skipBytes > 0) packet.pcm.copyOfRange(skipBytes, packet.pcm.size) else packet.pcm
            val pcm = converter.convert(bytes)
            if (pcm.isEmpty()) continue

            val t = track
            if (firstChunkAtMs == 0L) firstChunkAtMs = System.currentTimeMillis()
            _ttsLevel.value = rms16leTo01(pcm)
            if (_ttsLevel.value > 0.025f) lastOutputVoiceMs = SystemClock.elapsedRealtime() - captureOriginMs

            if (primed && padFrames >= rebuildAfterFrames && pending.isEmpty()) {
                // A real pause just ended. Hold chunks back until a full pre-roll is queued so
                // the reserve is rebuilt; the track keeps padding silence meanwhile.
                pendingSinceMs = System.currentTimeMillis()
            }
            if (pending.isNotEmpty() || (primed && padFrames >= rebuildAfterFrames)) {
                pending.add(pcm); pendingBytes += pcm.size
                if (pendingBytes / 2 >= prerollFrames) flushPending(t, "pre-roll")
                continue
            }

            if (padFrames > 0) Log.d(TAG, "stretched by ${padFrames * 1000 / rate} ms")
            padFrames = 0
            writeChunk(t, pcm)

            if (!primed && framesWritten >= prerollFrames) startTrack(t)

            val underruns = t.underrunCount
            if (underruns != lastUnderruns) {
                Log.w(TAG, "AudioTrack underrun count=$underruns (+${underruns - lastUnderruns})")
                lastUnderruns = underruns
            }
        }
    }

    /** Linear fade-in over the first [bytes] of a PCM16LE buffer, in place. */
    private fun fadeIn(pcm: ByteArray, bytes: Int) {
        val n = minOf(bytes, pcm.size) / 2
        if (n <= 0) return
        for (i in 0 until n) {
            val idx = i * 2
            val s = ((pcm[idx + 1].toInt() shl 8) or (pcm[idx].toInt() and 0xFF)).toShort()
            val v = (s * i / n).toInt()
            pcm[idx] = (v and 0xFF).toByte()
            pcm[idx + 1] = ((v shr 8) and 0xFF).toByte()
        }
    }

    /** Linear fade-out over the last [bytes] of a PCM16LE buffer, in place. */
    private fun fadeOut(pcm: ByteArray, bytes: Int) {
        val n = minOf(bytes, pcm.size) / 2
        if (n <= 0) return
        val start = pcm.size / 2 - n
        for (i in 0 until n) {
            val idx = (start + i) * 2
            val s = ((pcm[idx + 1].toInt() shl 8) or (pcm[idx].toInt() and 0xFF)).toShort()
            val v = (s * (n - i) / n).toInt()
            pcm[idx] = (v and 0xFF).toByte()
            pcm[idx + 1] = ((v shr 8) and 0xFF).toByte()
        }
    }

    private fun ensurePlaybackPump() {
        if (playbackThread?.isAlive == true) return
        flushRequested = false
        playbackThread = Thread(::playbackLoop, "gptlive-playback").apply {
            isDaemon = true
            start()
        }
    }

    private fun enqueueAudio(pcm: ByteArray) {
        receivedBytes += pcm.size
        val packet = AudioPacket(pcm, receivedBytes)
        ensurePlaybackPump()
        if (!playbackQueue.offer(packet)) {
            // Queue holds many seconds of audio; only reachable if the sink is stuck.
            Log.w(TAG, "playback queue full (${playbackQueue.size}) — dropping oldest chunk")
            playbackQueue.poll()
            playbackQueue.offer(packet)
        }
    }

    /** Discard everything queued and buffered (barge-in / cancel); the pump re-primes on the next chunk. */
    private fun stopAudioPlayback() {
        playbackQueue.clear()
        flushRequested = true
        setSpeaking(false)
        _ttsLevel.value = 0f
    }

    /** Stop the pump thread; it releases the AudioTrack on the way out. */
    private fun releaseAudioTrack() {
        playbackQueue.clear()
        playbackThread?.let { t ->
            t.interrupt()
            try { t.join(500) } catch (_: InterruptedException) {}
        }
        playbackThread = null
        audioTrack = null
    }

    private fun rms16leTo01(data: ByteArray): Float {
        val n = data.size / 2
        if (n <= 0) return 0f
        var sum = 0.0
        var i = 0
        while (i + 1 < data.size) {
            val lo = data[i].toInt() and 0xFF
            val hi = data[i + 1].toInt()
            val s = (hi shl 8) or lo
            sum += (s / 32768.0).let { it * it }
            i += 2
        }
        return (sqrt(sum / n).toFloat() * 5f).coerceIn(0f, 1f)
    }

    // -----------------------------------------------------------------------
    // Mic level
    // -----------------------------------------------------------------------

    private fun updateMicLevel(pcm: ShortArray) {
        if (pcm.isEmpty()) return
        var sumSq = 0.0
        for (s in pcm) { val v = s.toDouble(); sumSq += v * v }
        val rms = sqrt(sumSq / pcm.size) / 32768.0
        if (rms >= 0.012) {
            val now = SystemClock.elapsedRealtime() - captureOriginMs
            if (lastVoiceMs < 0 || now - lastVoiceMs > 700) awaitingRecognition.set(now)
            else awaitingRecognition.compareAndSet(-1L, now)
            lastVoiceMs = now
        }
        val scaled = (rms * 6.0).coerceIn(0.0, 1.0).toFloat()
        _micLevel.value = max(scaled, _micLevel.value * 0.82f)
    }

    // -----------------------------------------------------------------------
    // UI actions
    // -----------------------------------------------------------------------

    fun setSystemMessage(message: String) {
        ServiceLocator.localPrefs.setSystemMessage(message)
        _systemMessage.value = message
        if (_ui.value.sessionActive) {
            client?.updateInstructions(_options.value.instructions(message))
        }
    }

    fun setVoice(voiceId: String) {
        ServiceLocator.localPrefs.setVoice(voiceId)
        _voice.value = voiceId
    }

    fun setDelegationModel(model: String) {
        val m = model.trim().ifBlank { return }
        _delegationModel.value = m
        ServiceLocator.localPrefs.setDelegationModel(m)
        pushDelegationUpdate()
    }

    fun setToolEnabled(name: String, enabled: Boolean) {
        val next = if (enabled) _disabledTools.value - name else _disabledTools.value + name
        _disabledTools.value = next
        ServiceLocator.localPrefs.setDisabledTools(next)
        pushDelegationUpdate()
    }

    /** Backend model and tools can change mid-session via `session.update`; the voice model cannot. */
    private fun pushDelegationUpdate() {
        if (!_ui.value.sessionActive) return
        client?.updateDelegation(_delegationModel.value, activeTools())
    }

    fun setStoreEnabled(enabled: Boolean) {
        _storeEnabled.value = enabled
        ServiceLocator.localPrefs.setStoreEnabled(enabled)
    }


    // -----------------------------------------------------------------------
    // Tool calling (Responses delegation)
    // -----------------------------------------------------------------------

    /**
     * Execute a function call from the delegated backend off the main thread,
     * then return the output and continue the response. Errors are reported
     * back to the model as text so it can explain rather than stall.
     */
    private fun runTool(call: RealtimeEvent.FunctionCall, sessionId: String) {
        val connection = client ?: return
        val tool = activeTools().firstOrNull { it.name == call.name }
        scope.launch(Dispatchers.Default) {
            val output = try {
                if (tool == null) {
                    """{"error":"unknown tool '${call.name}'"}"""
                } else {
                    val args = runCatching { JSONObject(call.arguments) }.getOrElse { JSONObject() }
                    tool.execute(args)
                }
            } catch (t: Throwable) {
                Log.w(TAG, "tool ${call.name} failed: ${t.message}")
                """{"error":${JSONObject.quote(t.message ?: "tool failed")}}"""
            }
            Log.i(TAG, "tool ${call.name}(${call.arguments}) -> $output")
            connection.sendFunctionResult(call.callId, output)

            val label = "${call.name} → $output"
            withContext(Dispatchers.Main) {
                if (client === connection) _ui.update { st -> st.copy(messages = st.messages + ("tool" to label)) }
            }
            if (sessionId.isNotBlank()) ServiceLocator.repo.addToolText(sessionId, label)
        }
    }

    // -----------------------------------------------------------------------
    // Transcript turn grouping (application-side; Live has no turn-done event)
    // -----------------------------------------------------------------------

    private fun shouldSplitSameSpeaker(prevEndMs: Long, nextStartMs: Long): Boolean {
        if (prevEndMs < 0 || nextStartMs < 0) return false
        return nextStartMs - prevEndMs >= TURN_GAP_MS
    }

    private fun clearTranscriptBuffers() {
        userBuf.clear()
        assistantBuf.clear()
        lastUserEndMs = -1L
        lastAssistantEndMs = -1L
    }

    private fun flushUserTurn(sessionId: String?) {
        val text = userBuf.toString()
        userBuf.clear()
        lastUserEndMs = -1L
        if (text.isBlank()) {
            _ui.update { it.copy(liveUserPartial = null) }
            return
        }
        if (!sessionId.isNullOrBlank()) {
            scope.launch { ServiceLocator.repo.addUserText(sessionId, text) }
        }
        _ui.update { st ->
            st.copy(
                liveUserPartial = null,
                messages = st.messages + ("user" to text)
            )
        }
    }

    private fun flushAssistantTurn(sessionId: String?) {
        val text = assistantBuf.toString()
        assistantBuf.clear()
        lastAssistantEndMs = -1L
        if (text.isBlank()) {
            _ui.update { it.copy(assistantLive = null, isThinking = false) }
            return
        }
        if (!sessionId.isNullOrBlank()) {
            scope.launch { ServiceLocator.repo.addAssistantText(sessionId, text) }
        }
        _ui.update { st ->
            st.copy(
                assistantLive = null,
                isThinking = false,
                messages = st.messages + ("assistant" to text)
            )
        }
    }

    fun toggleVisualizer() { _showVisualizer.value = !_showVisualizer.value }

    // -----------------------------------------------------------------------
    private fun requestAudioFocus() {
        val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
            .setAudioAttributes(playbackAttributes(ServiceLocator.routes))
            .setOnAudioFocusChangeListener { change ->
                if (change == AudioManager.AUDIOFOCUS_LOSS && _ui.value.sessionActive)
                    fail("Другое приложение получило управление звуком")
            }.build()
        check(am.requestAudioFocus(request) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
            "Android не предоставил доступ к звуку"
        }
        focusRequest = request
    }

    private fun abandonAudioFocus() {
        focusRequest?.let { am.abandonAudioFocusRequest(it) }
        focusRequest = null
    }
}
