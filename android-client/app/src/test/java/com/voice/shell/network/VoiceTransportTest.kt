package com.voice.shell.network

import com.voice.shell.audio.PcmAudioFormat
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.PI
import kotlin.math.sin
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceTransportTest {

    @Test
    fun protocolJsonCodecEncodesAllClientEventsMatchingSharedProtocol() {
        val startJson = ProtocolJsonCodec.encodeClientEvent(
            ClientEvent.SessionStart(mode = "live", voiceId = "cartesia-1", privateMode = true, id = "evt-1"),
        )
        val startObj = Json.parseToJsonElement(startJson).jsonObject
        assertEquals("session.start", startObj["type"]!!.jsonPrimitive.content)
        assertEquals("evt-1", startObj["id"]!!.jsonPrimitive.content)
        val startPayload = startObj["payload"]!!.jsonObject
        assertEquals("live", startPayload["mode"]!!.jsonPrimitive.content)
        assertEquals("cartesia-1", startPayload["voice_id"]!!.jsonPrimitive.content)
        assertTrue(startPayload["private_mode"]!!.jsonPrimitive.boolean)
        val audioFmt = startPayload["audio_format"]!!.jsonObject
        assertEquals(16_000, audioFmt["sample_rate"]!!.jsonPrimitive.int)
        assertEquals(1, audioFmt["channels"]!!.jsonPrimitive.int)
        assertEquals("pcm_s16le", audioFmt["encoding"]!!.jsonPrimitive.content)
        assertEquals(32, audioFmt["chunk_ms"]!!.jsonPrimitive.int)
        assertEquals(1_024, audioFmt["chunk_bytes"]!!.jsonPrimitive.int)

        val stopObj = Json.parseToJsonElement(
            ProtocolJsonCodec.encodeClientEvent(ClientEvent.SessionStop(reason = "timeout")),
        ).jsonObject
        assertEquals("session.stop", stopObj["type"]!!.jsonPrimitive.content)
        assertEquals("timeout", stopObj["payload"]!!.jsonObject["reason"]!!.jsonPrimitive.content)

        val modeObj = Json.parseToJsonElement(
            ProtocolJsonCodec.encodeClientEvent(ClientEvent.ModeSet(mode = "silent")),
        ).jsonObject
        assertEquals("mode.set", modeObj["type"]!!.jsonPrimitive.content)
        assertEquals("silent", modeObj["payload"]!!.jsonObject["mode"]!!.jsonPrimitive.content)

        val bargeObj = Json.parseToJsonElement(
            ProtocolJsonCodec.encodeClientEvent(ClientEvent.BargeIn(source = "ptt")),
        ).jsonObject
        assertEquals("barge_in", bargeObj["type"]!!.jsonPrimitive.content)
        assertEquals("ptt", bargeObj["payload"]!!.jsonObject["source"]!!.jsonPrimitive.content)

        val textObj = Json.parseToJsonElement(
            ProtocolJsonCodec.encodeClientEvent(ClientEvent.TextInput(text = "check status")),
        ).jsonObject
        assertEquals("text.input", textObj["type"]!!.jsonPrimitive.content)
        assertEquals("check status", textObj["payload"]!!.jsonObject["text"]!!.jsonPrimitive.content)

        val confirmObj = Json.parseToJsonElement(
            ProtocolJsonCodec.encodeClientEvent(ClientEvent.ConfirmResponse(requestId = "req-9", approved = false)),
        ).jsonObject
        assertEquals("confirm.response", confirmObj["type"]!!.jsonPrimitive.content)
        assertEquals("req-9", confirmObj["payload"]!!.jsonObject["request_id"]!!.jsonPrimitive.content)
        assertFalse(confirmObj["payload"]!!.jsonObject["approved"]!!.jsonPrimitive.boolean)

        val rpcObj = Json.parseToJsonElement(
            ProtocolJsonCodec.encodeClientEvent(
                ClientEvent.RpcResult(requestId = "rpc-2", ok = true, resultJson = """{"opened":"Keep"}"""),
            ),
        ).jsonObject
        assertEquals("rpc.result", rpcObj["type"]!!.jsonPrimitive.content)
        assertEquals("Keep", rpcObj["payload"]!!.jsonObject["result"]!!.jsonObject["opened"]!!.jsonPrimitive.content)

        val defaultStartObj = Json.parseToJsonElement(
            ProtocolJsonCodec.encodeClientEvent(ClientEvent.SessionStart(mode = "command")),
        ).jsonObject
        assertEquals("assistant", defaultStartObj["payload"]!!.jsonObject["voice_id"]!!.jsonPrimitive.content)

        val voiceSetObj = Json.parseToJsonElement(
            ProtocolJsonCodec.encodeClientEvent(ClientEvent.VoiceSet(voiceId = "coach")),
        ).jsonObject
        assertEquals("voice.set", voiceSetObj["type"]!!.jsonPrimitive.content)
        assertEquals("coach", voiceSetObj["payload"]!!.jsonObject["voice_id"]!!.jsonPrimitive.content)

        val endUttObj = Json.parseToJsonElement(
            ProtocolJsonCodec.encodeClientEvent(ClientEvent.EndOfUtterance(id = "eou-1")),
        ).jsonObject
        assertEquals("end_of_utterance", endUttObj["type"]!!.jsonPrimitive.content)
        assertEquals("eou-1", endUttObj["id"]!!.jsonPrimitive.content)

        val pingObj = Json.parseToJsonElement(
            ProtocolJsonCodec.encodeClientEvent(ClientEvent.Ping(id = "p-1")),
        ).jsonObject
        assertEquals("ping", pingObj["type"]!!.jsonPrimitive.content)
        assertEquals("p-1", pingObj["id"]!!.jsonPrimitive.content)
    }

    @Test
    fun protocolJsonCodecDecodesServerMessagesAndHandlesMalformedJsonSafely() {
        assertEquals(
            ServerMessage.SessionReady("sess-1", "command", "aura-1", id = "1"),
            ProtocolJsonCodec.decodeServerMessage(
                """{"type":"session.ready","id":"1","payload":{"session_id":"sess-1","active_mode":"command","voice_id":"aura-1"}}""",
            ),
        )
        assertEquals(
            ServerMessage.StateChanged("listening"),
            ProtocolJsonCodec.decodeServerMessage("""{"type":"state.changed","payload":{"state":"listening"}}"""),
        )
        assertEquals(
            ServerMessage.AudioStop("barge_in"),
            ProtocolJsonCodec.decodeServerMessage("""{"type":"audio.stop","payload":{"reason":"barge_in"}}"""),
        )
        assertEquals(
            ServerMessage.Transcript("user", "hello", isFinal = false),
            ProtocolJsonCodec.decodeServerMessage("""{"type":"transcript.partial","payload":{"role":"user","text":"hello"}}"""),
        )
        assertEquals(
            ServerMessage.Transcript("assistant", "Hi there", isFinal = true),
            ProtocolJsonCodec.decodeServerMessage("""{"type":"transcript.final","payload":{"role":"assistant","text":"Hi there"}}"""),
        )
        assertEquals(
            ServerMessage.ConfirmRequest("c-1", "send_email", "Send email to Alex?", "high"),
            ProtocolJsonCodec.decodeServerMessage(
                """{"type":"confirm.request","payload":{"request_id":"c-1","action":"send_email","summary":"Send email to Alex?","risk_level":"high"}}""",
            ),
        )
        assertEquals(
            ServerMessage.RpcRequest("r-1", "open_app", """{"package":"com.google.android.keep"}"""),
            ProtocolJsonCodec.decodeServerMessage(
                """{"type":"rpc.request","payload":{"request_id":"r-1","method":"open_app","params":{"package":"com.google.android.keep"}}}""",
            ),
        )
        assertEquals(
            ServerMessage.Error("stt_timeout", "STT timed out", recoverable = true),
            ProtocolJsonCodec.decodeServerMessage(
                """{"type":"error","payload":{"code":"stt_timeout","message":"STT timed out","recoverable":true}}""",
            ),
        )
        assertEquals(
            ServerMessage.Pong(id = "p-1"),
            ProtocolJsonCodec.decodeServerMessage("""{"type":"pong","id":"p-1","payload":{}}"""),
        )
        assertEquals(
            ServerMessage.CuePlay(cue = "listening", id = "c-2"),
            ProtocolJsonCodec.decodeServerMessage("""{"type":"cue.play","id":"c-2","payload":{"cue":"listening"}}"""),
        )
        assertEquals(
            ServerMessage.ThinkingStatus(summary = "Recalled 2 memories", id = "t-1"),
            ProtocolJsonCodec.decodeServerMessage("""{"type":"thinking.status","id":"t-1","payload":{"summary":"Recalled 2 memories"}}"""),
        )
        assertEquals(
            ServerMessage.VoiceChanged(voiceId = "coach", name = "Orion"),
            ProtocolJsonCodec.decodeServerMessage("""{"type":"voice.changed","payload":{"voice_id":"coach","name":"Orion"}}"""),
        )
        assertEquals(
            ServerMessage.ModeChanged(mode = "silent"),
            ProtocolJsonCodec.decodeServerMessage("""{"type":"mode.changed","payload":{"mode":"silent"}}"""),
        )
        assertEquals(
            ServerMessage.AudioStop("cancel"),
            ProtocolJsonCodec.decodeServerMessage("""{"type":"audio.stop","payload":{}}"""),
        )

        val unknown = ProtocolJsonCodec.decodeServerMessage("""{"type":"metrics.debug","payload":{"rtt_ms":42}}""")
        assertTrue(unknown is ServerMessage.Unknown)
        assertEquals("metrics.debug", (unknown as ServerMessage.Unknown).type)

        val malformed = ProtocolJsonCodec.decodeServerMessage("{not-valid-json")
        assertTrue(malformed is ServerMessage.Error)
        assertEquals("invalid_json", (malformed as ServerMessage.Error).code)
        assertTrue(malformed.recoverable)

        val missingType = ProtocolJsonCodec.decodeServerMessage("""{"payload":{}}""")
        assertTrue(missingType is ServerMessage.Error)
        assertEquals("invalid_json", (missingType as ServerMessage.Error).code)
    }

    @Test
    fun backoffDelayComputesBoundedExponentialProgression() {
        assertEquals(1_000L, computeBackoffDelayMs(attempt = 0, baseMs = 1_000L, maxMs = 30_000L))
        assertEquals(2_000L, computeBackoffDelayMs(attempt = 1, baseMs = 1_000L, maxMs = 30_000L))
        assertEquals(4_000L, computeBackoffDelayMs(attempt = 2, baseMs = 1_000L, maxMs = 30_000L))
        assertEquals(30_000L, computeBackoffDelayMs(attempt = 8, baseMs = 1_000L, maxMs = 30_000L))
    }

    @Test
    fun connectSendAndReceiveBinaryPcmAndControlEventsOverWebSocket() = runBlocking {
        val server = MockWebServer()
        val serverOpened = CountDownLatch(1)
        val serverReceivedText = CountDownLatch(1)
        val serverReceivedBinary = CountDownLatch(1)
        var capturedText: String? = null
        var capturedBytes: ByteArray? = null
        val ttsFrame = generateSinePcmFrame(frequencyHz = 523.25)
        val micFrame = generateSinePcmFrame(frequencyHz = 440.0)

        server.enqueue(
            MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    serverOpened.countDown()
                    webSocket.send("""{"type":"session.ready","payload":{"session_id":"s-42","active_mode":"command","voice_id":"default"}}""")
                    webSocket.send(ttsFrame.toByteString())
                    webSocket.send("""{"type":"audio.stop","payload":{"reason":"barge_in"}}""")
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    capturedText = text
                    serverReceivedText.countDown()
                }

                override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                    capturedBytes = bytes.toByteArray()
                    serverReceivedBinary.countDown()
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    webSocket.close(1000, null)
                }
            }),
        )
        server.start()

        val transport = OkHttpVoiceTransport(backoffBaseMs = 20L, backoffMaxMs = 100L)
        try {
            val incomingJob = async(start = CoroutineStart.UNDISPATCHED) {
                withTimeout(5_000L) { transport.incoming.take(3).toList() }
            }

            transport.connect(server.url("/ws/voice").toString())
            assertTrue(serverOpened.await(3, TimeUnit.SECONDS))
            withTimeout(3_000L) {
                transport.connectionState.first { it == ConnectionState.CONNECTED }
            }

            assertTrue(transport.sendEvent(ClientEvent.SessionStart(mode = "command")))
            assertTrue(transport.sendAudio(micFrame))
            assertTrue(serverReceivedText.await(3, TimeUnit.SECONDS))
            assertTrue(serverReceivedBinary.await(3, TimeUnit.SECONDS))

            assertEquals("session.start", Json.parseToJsonElement(capturedText!!).jsonObject["type"]!!.jsonPrimitive.content)
            assertArrayEquals(micFrame, capturedBytes)

            val received = incomingJob.await()
            assertEquals(ServerMessage.SessionReady("s-42", "command", "default"), received[0])
            assertTrue(received[1] is ServerMessage.AudioChunk)
            assertArrayEquals(ttsFrame, (received[1] as ServerMessage.AudioChunk).pcm)
            assertEquals(ServerMessage.AudioStop("barge_in"), received[2])
        } finally {
            transport.release()
            server.shutdown()
        }
    }

    @Test
    fun sendAudioRejectsDisconnectedEmptyAndOddLengthFrames() = runBlocking {
        val server = MockWebServer()
        val serverOpened = CountDownLatch(1)
        server.enqueue(
            MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    serverOpened.countDown()
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    webSocket.close(1000, null)
                }
            }),
        )
        server.start()

        val transport = OkHttpVoiceTransport()
        try {
            assertFalse(transport.sendAudio(generateSinePcmFrame()))
            assertFalse(transport.sendEvent(ClientEvent.Ping()))

            transport.connect(server.url("/ws/voice").toString())
            assertTrue(serverOpened.await(3, TimeUnit.SECONDS))
            withTimeout(3_000L) {
                transport.connectionState.first { it == ConnectionState.CONNECTED }
            }

            assertFalse(transport.sendAudio(ByteArray(0)))
            assertFalse(transport.sendAudio(byteArrayOf(0x01, 0x02, 0x03)))
            assertTrue(transport.sendAudio(ByteArray(640))) // non-1024 but valid 16-bit even alignment
        } finally {
            transport.release()
            server.shutdown()
        }
    }

    @Test
    fun unexpectedServerCloseTriggersBackoffReconnectAndRecovers() = runBlocking {
        val server = MockWebServer()
        val firstClosed = CountDownLatch(1)
        val secondConnected = CountDownLatch(1)

        server.enqueue(
            MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    webSocket.close(1011, "cold start restart")
                    firstClosed.countDown()
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    webSocket.close(1000, null)
                }
            }),
        )
        server.enqueue(
            MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    secondConnected.countDown()
                    webSocket.send("""{"type":"pong","payload":{}}""")
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    webSocket.close(1000, null)
                }
            }),
        )
        server.start()

        val transport = OkHttpVoiceTransport(backoffBaseMs = 30L, backoffMaxMs = 100L)
        try {
            val pongDeferred = async(start = CoroutineStart.UNDISPATCHED) {
                withTimeout(5_000L) { transport.incoming.first { it is ServerMessage.Pong } }
            }

            transport.connect(server.url("/ws/voice").toString())
            assertTrue(firstClosed.await(3, TimeUnit.SECONDS))
            assertTrue(secondConnected.await(4, TimeUnit.SECONDS))

            withTimeout(3_000L) {
                transport.connectionState.first { it == ConnectionState.CONNECTED }
            }
            assertEquals(ServerMessage.Pong(), pongDeferred.await())
        } finally {
            transport.release()
            server.shutdown()
        }
    }

    @Test
    fun manualDisconnectCancelsReconnectAndReleaseIsIdempotent() = runBlocking {
        val server = MockWebServer()
        val firstOpened = CountDownLatch(1)
        server.enqueue(
            MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    firstOpened.countDown()
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    webSocket.close(1000, null)
                }
            }),
        )
        server.start()

        val transport = OkHttpVoiceTransport(backoffBaseMs = 50L, backoffMaxMs = 200L)
        try {
            transport.connect(server.url("/ws/voice").toString())
            assertTrue(firstOpened.await(3, TimeUnit.SECONDS))
            withTimeout(3_000L) {
                transport.connectionState.first { it == ConnectionState.CONNECTED }
            }

            transport.disconnect()
            assertEquals(ConnectionState.DISCONNECTED, transport.connectionState.value)
            assertFalse(transport.sendEvent(ClientEvent.Ping()))
            assertEquals(1, server.requestCount)

            transport.release()
            transport.release()
            transport.connect(server.url("/ws/voice").toString())
            assertEquals(ConnectionState.DISCONNECTED, transport.connectionState.value)
        } finally {
            transport.release()
            server.shutdown()
        }
    }

    @Test
    fun connectAttachesBearerAuthHeaderAcrossReconnects() = runBlocking {
        val server = MockWebServer()
        val authHeaders = mutableListOf<String?>()
        val firstClosed = CountDownLatch(1)
        val secondOpened = CountDownLatch(1)

        server.enqueue(
            MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    authHeaders += response.request.header("Authorization")
                    webSocket.close(1011, "cold start")
                    firstClosed.countDown()
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    webSocket.close(1000, null)
                }
            }),
        )
        server.enqueue(
            MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    authHeaders += response.request.header("Authorization")
                    secondOpened.countDown()
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    webSocket.close(1000, null)
                }
            }),
        )
        server.start()

        val transport = OkHttpVoiceTransport(backoffBaseMs = 20L, backoffMaxMs = 100L)
        try {
            transport.connect(server.url("/ws/voice").toString(), authToken = "  modal-secret-123  ")
            assertTrue(firstClosed.await(3, TimeUnit.SECONDS))
            assertTrue(secondOpened.await(4, TimeUnit.SECONDS))
            assertEquals(listOf("Bearer modal-secret-123", "Bearer modal-secret-123"), authHeaders)
        } finally {
            transport.release()
            server.shutdown()
        }
    }

    private fun generateSinePcmFrame(frequencyHz: Double = 440.0, amplitude: Int = 8_000): ByteArray {
        val bytes = ByteArray(PcmAudioFormat.FRAME_BYTES)
        for (i in 0 until PcmAudioFormat.FRAME_SAMPLES) {
            val angle = 2.0 * PI * frequencyHz * i / PcmAudioFormat.SAMPLE_RATE_HZ
            val sample = (sin(angle) * amplitude).toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
            val idx = i * PcmAudioFormat.BYTES_PER_SAMPLE
            bytes[idx] = (sample and 0xFF).toByte()
            bytes[idx + 1] = ((sample ushr 8) and 0xFF).toByte()
        }
        return bytes
    }
}
