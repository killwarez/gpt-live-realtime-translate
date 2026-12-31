package com.m15.gptlive

import com.m15.gptlive.prefs.TranslationOptions
import com.m15.gptlive.prefs.ReplyTiming
import com.m15.gptlive.realtime.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.collect
import okhttp3.*
import okhttp3.mockwebserver.*
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.TimeUnit

class LiveConnectionTest {
    private val server = MockWebServer()
    private val http = OkHttpClient.Builder().addInterceptor { chain ->
        val req = chain.request()
        check(req.url.host == "api.openai.com" && req.url.encodedPath == "/v1/live/sessions")
        chain.proceed(req.newBuilder().url(server.url(req.url.encodedPath)).build())
    }.build()

    @After fun shutdown() {
        http.dispatcher.cancelAll()
        server.shutdown()
        http.connectionPool.evictAll()
        http.dispatcher.executorService.shutdown()
    }

    @Test fun streamsBothTranscriptsAndPcmThenClosesForEachModel() = runBlocking {
        server.start()
        for (model in TranslationOptions.MODELS) {
            withTimeout(8_000) {
                val outgoing = Channel<JSONObject>(Channel.UNLIMITED)
                val socket = CompletableDeferred<WebSocket>()
                server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                    override fun onOpen(webSocket: WebSocket, response: Response) { socket.complete(webSocket) }
                    override fun onMessage(webSocket: WebSocket, text: String) { outgoing.trySend(JSONObject(text)) }
                }))
                val client = OpenAiRealtimeClient(http, timing = ReplyTiming.HIGH)
                val events = Channel<RealtimeEvent>(Channel.UNLIMITED)
                val prompt = TranslationOptions(model = model).instructions("")
                val job = launch { client.connect("test-only", model, prompt).collect { events.send(it) } }
                try {
                    val peer = socket.await()
                    val start = outgoing.receive()
                    assertEquals("session.start", start.getString("type"))
                    val config = start.getJSONObject("session")
                    assertEquals(model, config.getString("model"))
                    if (model == TranslationOptions.LIVE_12) assertEquals("high", config.getString("speech_eagerness"))
                    else assertFalse(config.has("speech_eagerness"))
                    assertEquals(prompt, config.getString("instructions"))
                    assertEquals(24000, config.getJSONObject("audio").getJSONObject("format").getInt("rate"))
                    assertEquals("client", config.getJSONObject("delegation").getString("type"))
                    assertFalse(config.getBoolean("store"))
                    assertEquals("Bearer test-only", server.takeRequest(1, TimeUnit.SECONDS)!!.getHeader("Authorization"))
                    peer.send("""{"type":"session.started","session":{"id":"test"}}""")
                    assertEquals(RealtimeEvent.Started, events.receive())
                    client.sendPcm(shortArrayOf(1, -1))
                    val audio = outgoing.receive()
                    assertEquals("session.input_audio.append", audio.getString("type"))
                    assertEquals("AQD//w==", audio.getString("audio"))
                    peer.send("""{"type":"session.input_transcript.delta","delta":"Hallo"}""")
                    peer.send("""{"type":"session.output_transcript.delta","delta":"Привет"}""")
                    peer.send("""{"type":"session.output_audio.delta","delta":"AQD//w=="}""")
                    assertEquals("Hallo", (events.receive() as RealtimeEvent.UserTranscriptDelta).text)
                    assertEquals("Привет", (events.receive() as RealtimeEvent.AssistantTranscriptDelta).text)
                    assertArrayEquals(byteArrayOf(1, 0, -1, -1), (events.receive() as RealtimeEvent.AudioDelta).pcm)
                    client.close()
                    assertEquals("session.close", outgoing.receive().getString("type"))
                    peer.send("""{"type":"session.closed","reason":"close_requested","usage":{"seconds":3}}""")
                    assertEquals(RealtimeEvent.SessionClosed("close_requested", 3, true), events.receive())
                    peer.close(1000, "done")
                } finally { job.cancelAndJoin() }
            }
        }
    }

    @Test fun rejectedKeyProducesFatalHttpError() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(401))
        server.start()
        val client = OpenAiRealtimeClient(http, timing = ReplyTiming.HIGH)
        val result = CompletableDeferred<RealtimeEvent.Error>()
        val job = launch {
            client.connect("invalid", "gpt-live-1", "Translate").collect {
                if (it is RealtimeEvent.Error) result.complete(it)
            }
        }
        try {
            val error = withTimeout(8_000) { result.await() }
            assertEquals("http_401", error.code)
            assertTrue(error.fatal)
        } finally { client.close(); job.cancelAndJoin() }
    }
}
