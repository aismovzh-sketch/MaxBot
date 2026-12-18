package bot

import com.google.gson.JsonObject
import com.sun.net.httpserver.HttpServer
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.net.InetSocketAddress
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Path

class MaxHttpTest {
    @Test fun `webhook checks secret payload and method and dispatches start`() {
        val api = RecordingApi()
        val handler = MaxWebhook(MaxBot(MaxBotConfigLoader.load(Path.of("config/bot.json")), api), "test-secret")
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/max/webhook", handler::handle)
        server.start()
        try {
            val url = "http://127.0.0.1:${server.address.port}/max/webhook"
            val client = HttpClient.newHttpClient()
            fun post(body: String, secret: String = "test-secret"): Int = client.send(
                HttpRequest.newBuilder(URI(url)).header("X-Max-Bot-Api-Secret", secret)
                    .POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.discarding()).statusCode()
            assertEquals(403, post("{}", "wrong"))
            assertEquals(400, post("not-json"))
            assertEquals(400, post("{}"))
            assertEquals(413, post(" ".repeat(1_048_577)))
            assertEquals(405, client.send(HttpRequest.newBuilder(URI(url)).GET().build(), HttpResponse.BodyHandlers.discarding()).statusCode())
            val event = """{"update_type":"bot_started","timestamp":123,"chat_id":10,"user":{"user_id":20}}"""
            api.failNext = true
            assertEquals(502, post(event))
            assertEquals(200, post(event))
            assertEquals(200, post(event))
            assertEquals(1, api.messages.size)
        } finally { server.stop(0) }
    }

    @Test fun `api uses authorization header utf8 and checks http and logical errors`() {
        var status = 200
        var responseBody = "{\"success\":true}"
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/messages") { exchange ->
            exchange.use {
                assertEquals("test-token", exchange.requestHeaders.getFirst("Authorization"))
                assertEquals("chat_id=10", exchange.requestURI.query)
                assertTrue(exchange.requestBody.readAllBytes().toString(Charsets.UTF_8).contains("Привет"))
                val body = responseBody.toByteArray(Charsets.UTF_8)
                exchange.sendResponseHeaders(status, body.size.toLong())
                exchange.responseBody.write(body)
            }
        }
        server.start()
        try {
            val api = MaxApiClient("test-token", "http://127.0.0.1:${server.address.port}")
            val body = JsonObject().apply { addProperty("text", "Привет") }
            api.sendMessage(10, body)
            responseBody = "{\"success\":false}"
            assertThrows(IOException::class.java) { api.sendMessage(10, body) }
            status = 429
            assertThrows(IOException::class.java) { api.sendMessage(10, body) }
        } finally { server.stop(0) }
    }
}
