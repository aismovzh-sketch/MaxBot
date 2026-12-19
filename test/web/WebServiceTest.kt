package web

import bot.BotStepConfig
import bot.ChatItem
import bot.ChatItemType
import bot.MaxBotConfig
import bot.MaxBotConfigLoader
import bot.Service
import bot.MaxApiClient
import bot.MaxBot
import bot.MaxWebhook
import bot.RecordingApi
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.math.BigDecimal
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.junit.Assert.*
import org.junit.Test
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.atomic.AtomicInteger

class WebServiceTest {
    private val editorSid = "test-editor-sid-0123456789-abcdefghijk"
    private val client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build()
    private val original = MaxBotConfig(listOf(BotStepConfig(1, listOf(ChatItem(ChatItemType.Text, "Первый сценарий")))))
    private val updated = MaxBotConfig(listOf(BotStepConfig(7, listOf(ChatItem(ChatItemType.Text, "Обновлённый сценарий")))))

    @Test fun `failed registration leaves HTTP service editor and webhook handler operational`() {
        for (failure in listOf(java.io.IOException("private registration failure"), IllegalArgumentException("invalid webhook URL"))) {
            val directory = Files.createTempDirectory("failed-registration-")
            val path = directory.resolve("bot.json")
            Files.writeString(path, MaxBotConfigLoader.serialize(original))
            val api = RecordingApi()
            val service = WebService(path, editorSid = editorSid, port = 0) { config -> MaxWebhook(MaxBot(config, api), "test-secret") { throw failure } }
            try {
                service.start()
                val deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos()
                while (getConfig(service).getAsJsonObject("webhookRegistration").get("state").asString != "error" && System.nanoTime() < deadline) Thread.sleep(25)
                val status = getConfig(service).getAsJsonObject("webhookRegistration")
                assertEquals("error", status.get("state").asString)
                assertTrue(status.get("message").asString.contains("продолжает работать"))
                assertEquals(200, client.send(HttpRequest.newBuilder(url(service, "/")).GET().build(), HttpResponse.BodyHandlers.discarding()).statusCode())
                val event = """{"update_type":"bot_started","timestamp":123,"chat_id":10,"user":{"user_id":20}}"""
                val result = client.send(HttpRequest.newBuilder(url(service, "/max/webhook")).header("X-Max-Bot-Api-Secret", "test-secret")
                    .POST(HttpRequest.BodyPublishers.ofString(event)).build(), HttpResponse.BodyHandlers.discarding())
                assertEquals(200, result.statusCode()); assertEquals(1, api.messages.size)
            } finally { service.close(); Files.deleteIfExists(path); Files.deleteIfExists(directory) }
        }
    }

    @Test fun `webhook registers after listener is ready on startup and after every editor restart`() {
        val directory = Files.createTempDirectory("max-registration-test-")
        val path = directory.resolve("bot.json")
        Files.writeString(path, MaxBotConfigLoader.serialize(original))
        val registrations = AtomicInteger()
        val apiServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        apiServer.createContext("/subscriptions") { exchange ->
            exchange.use {
                it.requestBody.readAllBytes()
                registrations.incrementAndGet()
                val bytes = "{\"success\":true}".toByteArray()
                it.sendResponseHeaders(200, bytes.size.toLong())
                it.responseBody.write(bytes)
            }
        }
        apiServer.start()
        lateinit var service: WebService
        service = WebService(path, editorSid = editorSid, port = 0) { config ->
            MaxWebhook(MaxBot(config, RecordingApi()), "test-secret") {
                // A registration may probe the endpoint, so it must already accept requests.
                val probe = HttpRequest.newBuilder(url(service, "/max/webhook"))
                    .timeout(Duration.ofSeconds(2)).header("X-Max-Bot-Api-Secret", "test-secret")
                    .POST(HttpRequest.BodyPublishers.ofString("{\"update_type\":\"probe\"}")).build()
                check(client.send(probe, HttpResponse.BodyHandlers.discarding()).statusCode() == 200)
                MaxApiClient("test-token", "http://127.0.0.1:${apiServer.address.port}")
                    .registerWebhook("https://bot.example/max/webhook", "test-secret")
            }
        }
        try {
            service.start()
            awaitRegistration(service)
            assertEquals(1, registrations.get())
            val before = getConfig(service)
            assertEquals(202, put(service, before, MaxBotConfigLoader.serialize(updated)).statusCode())
            awaitRestart(service, before)
            awaitRegistration(service)
            assertEquals(2, registrations.get())
        } finally { service.close(); apiServer.stop(0); Files.deleteIfExists(path); Files.deleteIfExists(directory) }
    }

    private fun awaitRegistration(service: WebService) {
        val deadline = System.nanoTime() + Duration.ofSeconds(8).toNanos()
        while (System.nanoTime() < deadline) {
            if (getConfig(service).getAsJsonObject("webhookRegistration").get("state").asString == "registered") return
            Thread.sleep(100)
        }
        throw AssertionError("Webhook registration did not succeed")
    }

    @Test fun `editor preserves decimal service prices through save and restart`() = withService { service, path, _ ->
        val before = getConfig(service)
        val precise = original.copy(services = listOf(Service(5, "Точная цена", BigDecimal("12345678901234567890123456.123"))))
        assertEquals(202, put(service, before, MaxBotConfigLoader.serialize(precise)).statusCode())
        val loaded = awaitRestart(service, before)
        val price = loaded.getAsJsonObject("config").getAsJsonArray("Services")[0].asJsonObject.get("Price")
        assertTrue(price.asJsonPrimitive.isString)
        assertEquals("12345678901234567890123456.123", price.asString)
        // The editor sends decimal strings, but the configuration file keeps numeric prices.
        assertEquals(202, put(service, loaded, loaded.getAsJsonObject("config").toString()).statusCode())
        awaitRestart(service, loaded)
        assertEquals(precise, MaxBotConfigLoader.load(path))
        val persisted = JsonParser.parseString(Files.readString(path)).asJsonObject.getAsJsonArray("Services")[0].asJsonObject.get("Price")
        assertTrue(persisted.asJsonPrimitive.isNumber)
    }

    @Test fun `token changes persist and the restarted runtime receives the new token`() {
        val folder = Files.createTempDirectory("max-token-test-")
        val path = folder.resolve("bot.json")
        Files.writeString(path, MaxBotConfigLoader.serialize(original.copy(botToken = "old-test-token")))
        val runtimeTokens = mutableListOf<String?>()
        val service = WebService(path, editorSid = editorSid, port = 0) { config -> runtimeTokens.add(config.botToken); null }
        try {
            service.start()
            val before = getConfig(service)
            assertEquals("old-test-token", before.getAsJsonObject("config").get("BotToken").asString)
            val changedToken = original.copy(botToken = "new-test-token")
            assertEquals(202, put(service, before, MaxBotConfigLoader.serialize(changedToken)).statusCode())
            val after = awaitRestart(service, before)
            assertEquals(changedToken, MaxBotConfigLoader.load(path))
            assertEquals(listOf("old-test-token", "new-test-token"), runtimeTokens)
            assertEquals("new-test-token", after.getAsJsonObject("config").get("BotToken").asString)
        } finally { service.close(); Files.deleteIfExists(path); Files.deleteIfExists(folder) }
    }

    @Test fun `runtime settings are checked before changing the configuration file`() {
        val folder = Files.createTempDirectory("max-token-test-")
        val path = folder.resolve("bot.json")
        val source = MaxBotConfigLoader.serialize(original)
        Files.writeString(path, source)
        val service = WebService(path, editorSid = editorSid, port = 0, validateConfig = { config ->
            require(config.botToken.isNullOrEmpty()) { "Invalid runtime settings" }
        })
        try {
            service.start()
            val before = getConfig(service)
            assertEquals(400, put(service, before, MaxBotConfigLoader.serialize(original.copy(botToken = "test-token"))).statusCode())
            assertEquals(source, Files.readString(path))
            assertEquals(before.get("instanceId"), getConfig(service).get("instanceId"))
        } finally { service.close(); Files.deleteIfExists(path); Files.deleteIfExists(folder) }
    }

    @Test fun `saving writes config and restarts listener and bot on the same port`() = withService { service, path, boots ->
        val before = getConfig(service)
        val response = put(service, before, MaxBotConfigLoader.serialize(updated))
        assertEquals(202, response.statusCode())
        val after = awaitRestart(service, before)
        assertEquals(updated, MaxBotConfigLoader.load(path))
        assertEquals(7, after.getAsJsonObject("config").getAsJsonArray("Steps")[0].asJsonObject.get("Id").asInt)
        assertEquals(2, boots.get())
        assertNotEquals(before.get("version"), after.get("version"))
        assertEquals(200, get(service, "/").statusCode())
    }

    @Test fun `invalid config leaves file and running service untouched`() = withService { service, path, boots ->
        val before = getConfig(service)
        val contents = Files.readString(path)
        assertEquals(400, put(service, before, "{\"Steps\":[]}").statusCode())
        assertEquals(contents, Files.readString(path))
        assertEquals(before.get("instanceId"), getConfig(service).get("instanceId"))
        assertEquals(1, boots.get())
    }

    @Test fun `stale tab cannot overwrite a newer scenario`() = withService { service, path, _ ->
        val before = getConfig(service)
        assertEquals(202, put(service, before, MaxBotConfigLoader.serialize(updated)).statusCode())
        awaitRestart(service, before)
        assertEquals(409, put(service, before, MaxBotConfigLoader.serialize(original)).statusCode())
        assertEquals(updated, MaxBotConfigLoader.load(path))
    }

    @Test fun `external file changes are not overwritten`() = withService { service, path, _ ->
        val before = getConfig(service)
        Files.writeString(path, MaxBotConfigLoader.serialize(updated))
        assertEquals(409, put(service, before, MaxBotConfigLoader.serialize(original)).statusCode())
        assertEquals(updated, MaxBotConfigLoader.load(path))
    }

    @Test fun `editor is hidden on home page and requires sid and csrf for saving`() = withService { service, _, _ ->
        val before = getConfig(service)
        assertFalse(get(service, "/").body().contains("/editor"))
        assertFalse(get(service, "/").body().contains(editorSid))
        assertEquals(200, get(service, "/editor").statusCode())
        assertEquals(200, get(service, "/editor.css").statusCode())
        assertTrue(get(service, "/editor.js").body().contains("waitForRestart"))
        assertEquals(403, put(service, before, MaxBotConfigLoader.serialize(updated), secret = "wrong").statusCode())
        assertEquals(403, put(service, before, MaxBotConfigLoader.serialize(updated), origin = "http://another-site.example").statusCode())
        assertEquals(413, put(service, before, " ".repeat(1_048_577)).statusCode())
        val head = client.send(HttpRequest.newBuilder(url(service, "/editor?sid=$editorSid")).method("HEAD", HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.ofString())
        assertEquals(200, head.statusCode())
        assertEquals("", head.body())
    }

    @Test fun `missing invalid and duplicate sid cannot read editor or configuration`() = withService { service, path, _ ->
        fun anonymousGet(route: String) = client.send(HttpRequest.newBuilder(url(service, route)).GET().build(), HttpResponse.BodyHandlers.ofString())
        val source = Files.readString(path)
        listOf("/editor", "/editor/", "/editor?sid=wrong", "/editor?sid=", "/editor?sid=$editorSid&sid=$editorSid",
            "/api/config", "/api/config?sid=wrong").forEach { route ->
            val response = anonymousGet(route)
            assertEquals("Unexpected access to $route", 403, response.statusCode())
            assertFalse(response.body().contains("Первый сценарий"))
        }
        val noSidWrite = client.send(HttpRequest.newBuilder(url(service, "/api/config"))
            .header("Content-Type", "application/json").PUT(HttpRequest.BodyPublishers.ofString(MaxBotConfigLoader.serialize(updated))).build(), HttpResponse.BodyHandlers.ofString())
        assertEquals(403, noSidWrite.statusCode())
        assertEquals(source, Files.readString(path))
        assertEquals(200, anonymousGet("/editor?sid=$editorSid").statusCode())
        assertEquals(200, anonymousGet("/editor?%73id=$editorSid").statusCode())
        assertEquals(200, anonymousGet("/api/config?sid=$editorSid").statusCode())
        assertEquals(200, anonymousGet("/").statusCode())
        assertEquals(200, anonymousGet("/editor.css").statusCode())
        assertFalse(anonymousGet("/editor.js").body().contains(editorSid))
        assertEquals("no-referrer", anonymousGet("/editor?sid=$editorSid").headers().firstValue("Referrer-Policy").get())
    }

    @Test fun `editor permits same host https origin when hosted behind a reverse proxy`() = withService { service, _, _ ->
        val before = getConfig(service)
        val origin = "https://127.0.0.1:${service.boundPort}"
        assertEquals(202, put(service, before, MaxBotConfigLoader.serialize(updated), origin = origin).statusCode())
        awaitRestart(service, before)
        assertEquals(200, get(service, "/editor").statusCode())
    }

    @Test fun `startup failure restores previous file and running service`() {
        val folder = Files.createTempDirectory("max-editor-test-")
        val path = folder.resolve("bot.json")
        val source = MaxBotConfigLoader.serialize(original)
        Files.writeString(path, source)
        val service = WebService(path, editorSid = editorSid, port = 0) { config ->
            check(config.steps.first().id != 7) { "Simulated bot initialization failure" }
            null
        }
        try {
            service.start()
            val before = getConfig(service)
            assertEquals(202, put(service, before, MaxBotConfigLoader.serialize(updated)).statusCode())
            val after = awaitRestart(service, before)
            assertTrue(after.get("restartError").asString.contains("Восстановлены"))
            assertEquals(source, Files.readString(path))
            assertEquals(original, MaxBotConfigLoader.load(path))
            assertEquals(200, get(service, "/editor").statusCode())
        } finally {
            service.close()
            Files.deleteIfExists(path)
            Files.deleteIfExists(folder)
        }
    }

    private fun withService(action: (WebService, Path, AtomicInteger) -> Unit) {
        val folder = Files.createTempDirectory("max-editor-test-")
        val path = folder.resolve("bot.json")
        Files.writeString(path, MaxBotConfigLoader.serialize(original))
        val boots = AtomicInteger()
        val service = WebService(path, editorSid = editorSid, port = 0) { boots.incrementAndGet(); null }
        try { service.start(); action(service, path, boots) }
        finally { service.close(); Files.deleteIfExists(path); Files.deleteIfExists(folder) }
    }

    private fun get(service: WebService, route: String) = client.send(HttpRequest.newBuilder(url(service,
        if (route == "/editor") "$route?sid=$editorSid" else route))
        .header("X-Editor-Sid", editorSid).timeout(Duration.ofSeconds(3)).GET().build(), HttpResponse.BodyHandlers.ofString())

    private fun getConfig(service: WebService): JsonObject {
        val response = get(service, "/api/config")
        check(response.statusCode() == 200) { "Unexpected status ${response.statusCode()}" }
        return JsonParser.parseString(response.body()).asJsonObject
    }

    private fun put(service: WebService, previous: JsonObject, body: String, secret: String = previous.get("csrfToken").asString, origin: String? = null): HttpResponse<String> {
        val request = HttpRequest.newBuilder(url(service, "/api/config"))
            .timeout(Duration.ofSeconds(4)).header("Content-Type", "application/json")
            .header("X-Editor-Sid", editorSid)
            .header("X-CSRF-Token", secret).header("If-Match", previous.get("version").asString)
            .PUT(HttpRequest.BodyPublishers.ofString(body))
        origin?.let { request.header("Origin", it) }
        return client.send(request.build(), HttpResponse.BodyHandlers.ofString())
    }

    private fun url(service: WebService, route: String) = URI("http://127.0.0.1:${service.boundPort}$route")

    private fun awaitRestart(service: WebService, previous: JsonObject): JsonObject {
        val deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos()
        while (System.nanoTime() < deadline) {
            try {
                val next = getConfig(service)
                if (!next.get("restarting").asBoolean && next.get("instanceId") != previous.get("instanceId")) return next
            } catch (_: Exception) { /* Listener is being replaced. */ }
            Thread.sleep(100)
        }
        throw AssertionError("Service did not restart")
    }
}
