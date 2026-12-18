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

    companion object {
        fun validateWebhookUrl(url: String) {
            val uri = runCatching { URI(url) }.getOrNull()
            require(uri != null && uri.scheme == "https" && !uri.host.isNullOrBlank() &&
                uri.host.lowercase() !in setOf("localhost", "127.0.0.1", "[::1]") &&
                uri.port in setOf(-1, 443) && uri.rawUserInfo == null && uri.rawQuery == null &&
                uri.rawFragment == null && uri.path == "/max/webhook") {
                "MAX_WEBHOOK_URL должен быть публичным HTTPS-адресом на порту 443 с путём /max/webhook."
            }
        }
    }

    fun registerWebhook(url: String, secret: String) {
        validateWebhookUrl(url)
        WebhookSecret.validate(secret)
        val body = JsonObject().apply {
            addProperty("url", url)
            add("update_types", gson.toJsonTree(listOf("bot_started", "bot_stopped", "message_created", "message_callback")))
            addProperty("secret", secret)
        }
        val result = post("/subscriptions", body)
        val success = result.get("success")
        if (success == null || !success.isJsonPrimitive || !success.asJsonPrimitive.isBoolean || !success.asBoolean) {
            throw IOException("MAX API /subscriptions did not confirm registration")
        }
    }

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
    private fun post(path: String, body: JsonObject, chatId: Long? = null): JsonObject {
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
        return result
    }
}
