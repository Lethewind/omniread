package dev.lethewind.omniread

import android.graphics.Bitmap
import java.io.Closeable
import java.net.InetAddress
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import javax.crypto.KeyGenerator
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** Only actual completions may consume a scripted response on the local test listener. */
internal class ChatServer : Closeable {
    private val loopback = InetAddress.getLoopbackAddress()
    private val replies = ConcurrentLinkedQueue<MockResponse>()
    val requests = CopyOnWriteArrayList<RecordedRequest>()
    private val server = MockWebServer().apply {
        dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.method != "POST" || request.path != "/v1/chat/completions") {
                    return MockResponse().setResponseCode(404)
                }
                requests.add(request)
                return replies.poll() ?: MockResponse().setResponseCode(400)
            }
        }
        start(loopback, 0)
    }

    fun url(path: String) = server.url(path).newBuilder().host(requireNotNull(loopback.hostAddress)).build()
    fun enqueue(reply: MockResponse) = replies.add(reply)
    override fun close() = server.close()
}

@RunWith(RobolectricTestRunner::class)
class BridgeTest {
    @Test fun encryptedKeyRoundTripsWithAddressBindingAndNoPlaintextInTheShelf() {
        val device = KeyGenerator.getInstance("AES").generateKey()
        val keys = ServiceKeys { device }
        val value = UUID.randomUUID().toString()
        val url = "https://example.org/v1"
        val sealed = keys.seal(url, value)
        assertFalse(keys.seal(url, value) == sealed)
        val endpoint = Endpoint(Engine.OPENAI, url, "reader", "vision", sealed)
        val saved = Json.encodeToString(ShelfState(endpoint = endpoint))
        assertFalse(saved.contains(value))
        val restored = Json.decodeFromString<ShelfState>(saved).endpoint
        assertTrue(keys.read(restored) == value)
        assertTrue(runCatching { keys.read(restored.copy(url = "https://example.com")) }.isFailure)
        assertTrue(runCatching { keys.read(restored.copy(sealedKey = sealed.drop(4))) }.isFailure)
        assertTrue(keys.read(restored.copy(engine = Engine.OFFLINE)).isEmpty())
        assertEquals("", ServiceKeys().read(Endpoint()))
    }

    @Test fun rootUrlUsesV1AndOnlyTheHeaderCarriesTheKey() {
        ChatServer().use { server ->
            val bridge = VisionBridge()
            val value = UUID.randomUUID().toString()
            val endpoint = Endpoint(Engine.OPENAI, server.url("/").toString(), "reader", "pictures")
            bridge.configure(endpoint, value)
            server.enqueue(MockResponse().setBody("""{"choices":[{"message":{"content":"证据 [P.2]"}}]}"""))
            assertEquals("证据 [P.2]", runBlocking { bridge.active.ask("问题") })
            val request = server.requests.single()
            assertEquals("/v1/chat/completions", request.path)
            assertTrue(request.getHeader("Authorization") == "Bearer $value")
            val payload = request.body.readUtf8()
            assertFalse(value in payload)
            val body = JSONObject(payload)
            assertEquals("reader", body.getString("model"))
            assertEquals("问题", body.getJSONArray("messages").getJSONObject(0).getString("content"))
            bridge.configure(endpoint.copy(url = server.url("/v1/chat/completions").toString()), value)
            server.enqueue(MockResponse().setBody(JSONObject().put("answer", value).toString()))
            assertNull(runBlocking { bridge.active.ask("翻译", Bitmap.createBitmap(12, 12, Bitmap.Config.ARGB_8888)) })
            val visual = server.requests[1]
            assertEquals("/v1/chat/completions", visual.path)
            assertEquals("pictures", JSONObject(visual.body.readUtf8()).getString("model"))
        }
    }

    @Test fun transientFailuresBackOffOnceAndPermanentFailuresDoNotRetry() {
        ChatServer().use { server ->
            val bridge = VisionBridge()
            val endpoint = Endpoint(Engine.OPENAI, server.url("/v1").toString(), "reader")
            bridge.configure(endpoint.copy(model = ""))
            assertNull(runBlocking { bridge.active.ask("未配置") })
            assertEquals(0, server.requests.size)
            bridge.configure(endpoint)
            server.enqueue(MockResponse().setResponseCode(503))
            server.enqueue(MockResponse().setBody("""{"choices":[{"message":{"content":"成功"}}]}"""))
            val start = System.nanoTime()
            assertEquals("成功", runBlocking { bridge.active.ask("重试") })
            assertTrue(System.nanoTime() - start >= TimeUnit.MILLISECONDS.toNanos(250))
            assertEquals(2, server.requests.size)
            server.enqueue(MockResponse().setResponseCode(401))
            assertNull(runBlocking { bridge.active.ask("未授权") })
            assertEquals(3, server.requests.size)
        }
    }

    @Test fun timeoutHasBoundedRetriesAndCircuitReopensForOneProbeAfterCooldown() {
        ChatServer().use { server ->
            var time = 0L
            repeat(2) { server.enqueue(MockResponse().setHeadersDelay(2, TimeUnit.SECONDS)) }
            repeat(2) { server.enqueue(MockResponse().setResponseCode(429).setHeader("Retry-After", "1")) }
            server.enqueue(MockResponse().setBody("""{"choices":[{"message":{"content":"恢复"}}]}"""))
            val client = OkHttpClient.Builder().retryOnConnectionFailure(false)
                .readTimeout(500, TimeUnit.MILLISECONDS).callTimeout(2, TimeUnit.SECONDS).build()
            val bridge = VisionBridge(client) { time }
            bridge.configure(Endpoint(Engine.OPENAI, server.url("/").toString(), "reader"))
            assertNull(runBlocking { bridge.active.ask("超时") })
            assertEquals(2, server.requests.size)
            repeat(2) {
                assertNull(runBlocking { bridge.active.ask("限流") })
            }
            time = 29_999
            assertNull(runBlocking { bridge.active.ask("熔断中") })
            assertEquals(4, server.requests.size)
            time++
            assertEquals("恢复", runBlocking { bridge.active.ask("再试") })
            assertEquals(5, server.requests.size)
        }
    }

    @Test fun visualRequestSendsOnlySelectedCrop() {
        ChatServer().use { server ->
            server.enqueue(MockResponse().setBody("""{"choices":[{"message":{"content":"译文"}}]}"""))
            val bridge = VisionBridge()
            bridge.configure(Endpoint(Engine.OPENAI, server.url("/v1/").toString(), "vision"))
            val crop = Bitmap.createBitmap(50, 60, Bitmap.Config.ARGB_8888)
            assertEquals("译文", runBlocking { bridge.active.ask("翻译", crop) })
            val request = server.requests.single()
            assertEquals("/v1/chat/completions", request.path)
            val body = JSONObject(request.body.readUtf8())
            assertEquals("vision", body.getString("model"))
            val parts = body.getJSONArray("messages").getJSONObject(0).getJSONArray("content")
            assertEquals("翻译", parts.getJSONObject(0).getString("text"))
            assertTrue(parts.getJSONObject(1).getJSONObject("image_url")
                .getString("url").startsWith("data:image/jpeg;base64,"))
        }
    }

    @Test fun homeWinUsesExactUrlAndSupportsTextOnlyRequests() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("""{"answer":"摘要"}"""))
            val bridge = VisionBridge()
            bridge.configure(Endpoint(Engine.HOMEWIN, server.url("/read").toString()))
            assertEquals("摘要", runBlocking { bridge.active.ask("总结") })
            val request = checkNotNull(server.takeRequest(1, TimeUnit.SECONDS))
            assertEquals("/read", request.path)
            val body = JSONObject(request.body.readUtf8())
            assertEquals("总结", body.getString("prompt"))
            assertFalse(body.has("image"))
        }
    }

    @Test fun noRequestWhenOfflineAndNoFollowOnRedirectOrFailure() {
        MockWebServer().use { server ->
            val bridge = VisionBridge()
            assertNull(runBlocking { bridge.active.ask("离线") })
            assertEquals(0, server.requestCount)
            val url = server.url("/translate")
            bridge.configure(Endpoint(Engine.HOMEWIN, url.toString()))
            server.enqueue(MockResponse().setResponseCode(307).setHeader("Location", server.url("/other")))
            server.enqueue(MockResponse().setResponseCode(503))
            server.enqueue(MockResponse().setBody("malformed"))
            repeat(3) { assertNull(runBlocking { bridge.active.ask("回退") }) }
            assertEquals(3, server.requestCount)
        }
    }

    @Test fun settingsChangesDuringRenderingCannotRedirectAnEarlierAction() {
        MockWebServer().use { server ->
            val bridge = VisionBridge()
            val offline = bridge.active
            val endpoint = Endpoint(Engine.HOMEWIN, server.url("/read").toString(), "first")
            bridge.configure(endpoint)
            val beforeChange = bridge.active
            bridge.configure(endpoint.copy(model = "second"))
            server.enqueue(MockResponse().setBody("""{"answer":"second"}"""))
            runBlocking {
                assertNull(offline.ask("离线操作"))
                assertNull(beforeChange.ask("旧配置"))
                assertEquals(0, server.requestCount)
                assertEquals("second", bridge.active.ask("新操作"))
            }
            assertEquals(1, server.requestCount)
        }
    }

    @Test fun addressesRejectInlineAuthenticationAndQueryStrings() {
        assertNull(serverAddress("file:///tmp/book"))
        assertNull(serverAddress("https://reader@example.org/"))
        assertNull(serverAddress("https://example.org/?q=query"))
        assertNull(serverAddress("https://example.org/#fragment"))
        assertEquals("example.org", serverAddress("https://example.org/opds")?.host)
    }
}
