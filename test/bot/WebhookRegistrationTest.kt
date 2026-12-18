package bot

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.sun.net.httpserver.HttpServer
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.net.InetSocketAddress
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class WebhookRegistrationTest {
    @Test fun `registration sends token secret url and event types and checks success`() {
        val requestBody = AtomicReference<JsonObject>()
        val authorization = AtomicReference<String>()
        val method = AtomicReference<String>()
        val status = AtomicInteger(200)
        val response = AtomicReference("{\"success\":true}")
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/subscriptions") { exchange ->
            exchange.use {
                method.set(it.requestMethod)
                authorization.set(it.requestHeaders.getFirst("Authorization"))
                requestBody.set(JsonParser.parseString(it.requestBody.readAllBytes().toString(Charsets.UTF_8)).asJsonObject)
                val bytes = response.get().toByteArray(Charsets.UTF_8)
                it.sendResponseHeaders(status.get(), bytes.size.toLong())
                it.responseBody.write(bytes)
            }
        }
        server.start()
        try {
            val api = MaxApiClient("test-bot-token", "http://127.0.0.1:${server.address.port}")
            api.registerWebhook("https://bot.example/max/webhook", "test-secret")
            assertEquals("POST", method.get())
            assertEquals("test-bot-token", authorization.get())
            assertEquals("https://bot.example/max/webhook", requestBody.get().get("url").asString)
            assertEquals("test-secret", requestBody.get().get("secret").asString)
            assertEquals(setOf("bot_started", "bot_stopped", "message_created", "message_callback"),
                requestBody.get().getAsJsonArray("update_types").map { it.asString }.toSet())
            response.set("{\"success\":false}")
            assertThrows(IOException::class.java) { api.registerWebhook("https://bot.example/max/webhook", "test-secret") }
            response.set("{}")
            assertThrows(IOException::class.java) { api.registerWebhook("https://bot.example/max/webhook", "test-secret") }
            status.set(429)
            assertThrows(IOException::class.java) { api.registerWebhook("https://bot.example/max/webhook", "test-secret") }
        } finally { server.stop(0) }
    }

    @Test fun `registration validates public https url before making a request`() {
        listOf("http://bot.example/max/webhook", "https://localhost/max/webhook", "https://bot.example:8080/max/webhook",
            "https://bot.example/other", "https://token@bot.example/max/webhook", "https://bot.example/max/webhook?secret=x")
            .forEach { url -> assertThrows(IllegalArgumentException::class.java) { MaxApiClient.validateWebhookUrl(url) } }
        MaxApiClient.validateWebhookUrl("https://bot.example/max/webhook")
    }

    @Test fun `registration failure has a visible status and does not expose credentials`() {
        val bot = MaxBot(MaxBotConfigLoader.load(Path.of("config/bot.json")), RecordingApi())
        val webhook = MaxWebhook(bot, "test-secret") { throw IOException("private details must not be exposed") }
        webhook.register()
        assertEquals("error", webhook.registrationStatus.state)
        assertFalse(webhook.registrationStatus.message.contains("private details"))
    }
}
