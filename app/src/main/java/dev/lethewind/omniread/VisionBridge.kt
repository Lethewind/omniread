package dev.lethewind.omniread

import android.graphics.Bitmap
import android.util.Base64
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/** Authentication belongs in a header, never inside a stored URL. */
fun serverAddress(value: String): HttpUrl? = value.trim().toHttpUrlOrNull()?.takeIf {
    it.username.isEmpty() && it.password.isEmpty() && it.query == null && it.fragment == null
}

class VisionBridge(
    private val client: OkHttpClient = defaultClient,
    private val nowMillis: () -> Long = { System.nanoTime() / 1_000_000 },
) {
    private inner class Connection(
        val endpoint: Endpoint,
        val token: String,
        override val revision: Long,
    ) : Inference {
        override val engine get() = endpoint.engine
        override val textCompanion get() = engine == Engine.OPENAI
        override val visionScope get() = "$engine\n${endpoint.url}\n${endpoint.visionName}"
        private val gate = Mutex()
        private var failures = 0
        private var resumeAt: Long? = null

        // One half-open probe per configuration. Cancellation never trips the circuit.
        override suspend fun ask(prompt: String, image: Bitmap?): String? = gate.withLock {
            if (engine == Engine.OFFLINE || this !== connection || prompt.isBlank()) return@withLock null
            if (engine == Engine.OPENAI && endpoint.model.isBlank()) return@withLock null
            if (resumeAt?.let { nowMillis() < it } == true) return@withLock null
            val answer = try {
                withTimeoutOrNull(25_000) { request(this@Connection, prompt, image) }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                null
            }
            if (answer == null) {
                if (++failures >= 3) resumeAt = nowMillis() + 30_000
            } else {
                failures = 0
                resumeAt = null
            }
            answer
        }
    }

    @Volatile private var connection = Connection(Endpoint(), "", 0)
    // Capture at the user gesture, before any suspension for detection or rendering.
    val active: Inference get() = connection

    @Synchronized
    fun configure(endpoint: Endpoint, token: String = "") {
        val auth = if (endpoint.engine == Engine.OFFLINE) "" else token.trim()
        connection = Connection(endpoint, auth, connection.revision + 1)
    }

    private suspend fun request(current: Connection, prompt: String, image: Bitmap?): String? {
        val endpoint = current.endpoint
        val base = serverAddress(endpoint.url) ?: return null
        return withContext(Dispatchers.IO) {
            val url = when {
                endpoint.engine == Engine.HOMEWIN -> base
                base.encodedPath.trimEnd('/').endsWith("/chat/completions") -> base
                base.encodedPath == "/" -> base.newBuilder().addPathSegments("v1/chat/completions").build()
                else -> base.newBuilder().addPathSegments("chat/completions").build()
            }
            val body = payload(endpoint, prompt, image?.let(::encodeImage))
            val request = Request.Builder().url(url)
                .post(body.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
            if (current.token.isNotEmpty()) {
                if (!current.token.all { it.code in 33..126 }) return@withContext null
                request.header("Authorization", "Bearer ${current.token}")
            }
            if (current !== connection) return@withContext null
            val prepared = request.build()
            var reply = execute(client.newCall(prepared))
            if (endpoint.engine == Engine.OPENAI && reply.retryable) {
                delay(300)
                if (current !== connection) return@withContext null
                reply = execute(client.newCall(prepared))
            }
            reply.answer?.takeIf { answer ->
                current === connection && (current.token.isEmpty() || !answer.contains(current.token))
            }
        }
    }

    private fun encodeImage(bitmap: Bitmap): String {
        val ratio = (1536f / maxOf(bitmap.width, bitmap.height)).coerceAtMost(1f)
        val scaled = Bitmap.createScaledBitmap(
            bitmap, (bitmap.width * ratio).roundToInt().coerceAtLeast(1),
            (bitmap.height * ratio).roundToInt().coerceAtLeast(1), true
        )
        val bytes = ByteArrayOutputStream()
        scaled.compress(Bitmap.CompressFormat.JPEG, 90, bytes)
        if (scaled !== bitmap) scaled.recycle()
        return Base64.encodeToString(bytes.toByteArray(), Base64.NO_WRAP)
    }

    private fun payload(endpoint: Endpoint, prompt: String, image: String?): JSONObject {
        val body = JSONObject().put("model", if (image != null) endpoint.visionName else endpoint.model)
        if (endpoint.engine == Engine.HOMEWIN) {
            return body.put("prompt", prompt).put("image", image)
        }
        val content = JSONArray().put(JSONObject().put("type", "text").put("text", prompt))
        if (image != null) {
            val data = JSONObject().put("url", "data:image/jpeg;base64,$image")
            content.put(JSONObject().put("type", "image_url").put("image_url", data))
        }
        val message = JSONObject().put("role", "user")
        if (image == null) message.put("content", prompt) else message.put("content", content)
        return body.put("messages", JSONArray().put(message))
    }

    private data class Reply(val answer: String? = null, val retryable: Boolean = false)

    private suspend fun execute(call: Call): Reply = suspendCancellableCoroutine { continuation ->
        continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) = continuation.resume(Reply(retryable = true))

            override fun onResponse(call: Call, response: Response) {
                val answer = try {
                    response.use { result ->
                        if (!result.isSuccessful) {
                            val transient = result.code == 408 || result.code == 429 || result.code in 500..599
                            return@use Reply(retryable = transient && result.header("Retry-After") == null)
                        }
                        val source = result.body?.source() ?: return@use Reply()
                        if (source.request(1_048_577)) return@use Reply()
                        Reply(parse(JSONObject(source.readUtf8()))?.take(16_000))
                    }
                } catch (_: IOException) {
                    Reply(retryable = true)
                } catch (_: JSONException) {
                    Reply()
                }
                continuation.resume(answer)
            }
        })
    }

    private fun parse(json: JSONObject): String? {
        val message = json.optJSONArray("choices")?.optJSONObject(0)?.optJSONObject("message")
        return listOf(message?.opt("content"), json.opt("translation"), json.opt("answer"), json.opt("text"))
            .filterIsInstance<String>().firstOrNull { it.isNotBlank() }?.trim()
    }

    companion object {
        private val defaultClient by lazy {
            OkHttpClient.Builder()
                .followRedirects(false)
                .followSslRedirects(false)
                .retryOnConnectionFailure(false)
                .connectTimeout(4, TimeUnit.SECONDS)
                .readTimeout(15, TimeUnit.SECONDS)
                .writeTimeout(10, TimeUnit.SECONDS)
                .callTimeout(20, TimeUnit.SECONDS)
                .build()
        }
    }
}

private val Endpoint.visionName get() =
    if (engine == Engine.OPENAI && visionModel.isNotBlank()) visionModel else model
