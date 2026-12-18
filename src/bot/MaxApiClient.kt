package bot

import com.google.gson.Gson
import com.google.gson.JsonObject
import java.io.IOException
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.time.Duration

interface BotApi {
    fun sendMessage(chatId: Long, message: JsonObject)
    fun answerCallback(callbackId: String, message: JsonObject? = null, notification: String? = null)
}

class MaxApiClient(
    private val token: String,
    private val baseUrl: String = "https://platform-api2.max.ru",
    private val client: HttpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()
) : BotApi {
    private val gson = Gson()
    private var lastRequestNanos = 0L
    private var lastAnswerNanos = 0L
    private val chatRequests = mutableMapOf<Long, Long>()

    override fun sendMessage(chatId: Long, message: JsonObject) {
        post("/messages?chat_id=$chatId", message, chatId)
    }

    override fun answerCallback(callbackId: String, message: JsonObject?, notification: String?) {
        val body = JsonObject()
        message?.let { body.add("message", it) }
        notification?.let { body.addProperty("notification", it) }
        post("/answers?callback_id=${URLEncoder.encode(callbackId, StandardCharsets.UTF_8)}", body)
    }

    @Synchronized
    private fun post(path: String, body: JsonObject, chatId: Long? = null) {
        // Stay below 30 requests/s globally and two messages/s per dialog.
        val now = System.nanoTime()
        val isAnswer = path.startsWith("/answers?")
        val earliest = maxOf(lastRequestNanos + 40_000_000L,
            chatId?.let { (chatRequests[it] ?: 0L) + 550_000_000L } ?: 0L,
            if (isAnswer) lastAnswerNanos + 550_000_000L else 0L)
        if (earliest > now) Thread.sleep(Duration.ofNanos(earliest - now))
        lastRequestNanos = System.nanoTime()
        if (isAnswer) lastAnswerNanos = lastRequestNanos
        if (chatId != null) chatRequests[chatId] = lastRequestNanos
        val request = HttpRequest.newBuilder(URI.create(baseUrl.trimEnd('/') + path))
            .timeout(Duration.ofSeconds(8))
            .header("Authorization", token)
            .header("Content-Type", "application/json; charset=UTF-8")
            .POST(HttpRequest.BodyPublishers.ofString(gson.toJson(body), StandardCharsets.UTF_8))
            .build()
        val response = client.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8))
        if (response.statusCode() !in 200..299) {
            throw IOException("MAX API ${path.substringBefore('?')}: HTTP ${response.statusCode()}")
        }
        val result = try {
            gson.fromJson(response.body(), JsonObject::class.java)
        } catch (e: RuntimeException) {
            throw IOException("MAX API returned invalid JSON", e)
        }
        if (result == null || result.get("success")?.let { it.isJsonPrimitive && it.asString == "false" } == true) {
            throw IOException("MAX API reported an unsuccessful operation")
        }
    }
}
