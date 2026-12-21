package web

import bot.AddressNormalizer
import bot.BotStepConfig
import bot.ChatItem
import bot.ChatItemType
import bot.FormattedAddress
import bot.MaxBotConfig
import bot.MaxBotConfigLoader
import com.google.gson.Gson
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files

class AddressPreviewTest {
    @Test fun `preview selects yandex with unsaved key and city and persists provider settings`() {
        val directory = Files.createTempDirectory("yandex-preview-"); val path = directory.resolve("bot.json")
        val config = MaxBotConfig(listOf(BotStepConfig(1, listOf(ChatItem(ChatItemType.Address, "Адрес")))) )
        Files.writeString(path, MaxBotConfigLoader.serialize(config))
        var calls = 0
        val service = WebService(path, editorSid = sid, port = 0, addressNormalizerFactory = { _, _ -> throw AssertionError("Wrong provider") },
            yandexNormalizerFactory = { key ->
                assertEquals("unsaved-yandex-key", key)
                AddressNormalizer { address ->
                    calls++; assertEquals("Ишим, Лермонтова 39", address)
                    FormattedAddress("Ишим, Лермонтова, 39", latitude = 56.1, longitude = 69.4, city = "Ишим")
                }
            })
        try {
            service.start(); val client = HttpClient.newHttpClient(); val base = "http://127.0.0.1:${service.boundPort}"
            val settings = JsonParser.parseString(client.send(HttpRequest.newBuilder(URI("$base/api/config")).header("X-Editor-Sid", sid).GET().build(), HttpResponse.BodyHandlers.ofString()).body()).asJsonObject
            val result = client.send(HttpRequest.newBuilder(URI("$base/api/address/normalize"))
                .header("X-Editor-Sid", sid).header("X-CSRF-Token", settings.get("csrfToken").asString).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("""{"Address":"Лермонтова 39","City":"Ишим","GeocodingProvider":"Yandex","YandexApiKey":"unsaved-yandex-key"}""")).build(), HttpResponse.BodyHandlers.ofString())
            assertEquals(200, result.statusCode()); assertEquals(1, calls)
            assertTrue(JsonParser.parseString(result.body()).asJsonObject.get("matched").asBoolean)
            assertFalse(result.body().contains("unsaved-yandex-key"))
            val updated = config.copy(geocodingProvider = bot.GeocodingProvider.Yandex, yandexApiKey = "unsaved-yandex-key")
            val save = client.send(HttpRequest.newBuilder(URI("$base/api/config"))
                .header("X-Editor-Sid", sid).header("X-CSRF-Token", settings.get("csrfToken").asString).header("Content-Type", "application/json").header("If-Match", settings.get("version").asString)
                .PUT(HttpRequest.BodyPublishers.ofString(MaxBotConfigLoader.serialize(updated))).build(), HttpResponse.BodyHandlers.ofString())
            assertEquals(202, save.statusCode())
            assertEquals(updated, MaxBotConfigLoader.load(path))
        } finally { service.close() }
    }
    private val sid = "address-preview-sid-0123456789-abcdefghijk"

    @Test fun `disabled dadata rejects preview requests without constructing a provider`() {
        val directory = Files.createTempDirectory("disabled-dadata-preview-")
        val path = directory.resolve("bot.json")
        val config = MaxBotConfig(listOf(BotStepConfig(1, listOf(ChatItem(ChatItemType.Address, "Адрес")))), dadataEnabled = false)
        Files.writeString(path, MaxBotConfigLoader.serialize(config))
        var calls = 0
        val service = WebService(path, editorSid = sid, port = 0, addressNormalizerFactory = { _, _ ->
            calls++; throw AssertionError("Provider must not be constructed")
        })
        val client = HttpClient.newHttpClient()
        try {
            service.start()
            val base = "http://127.0.0.1:${service.boundPort}"
            val before = client.send(HttpRequest.newBuilder(URI("$base/api/config")).header("X-Editor-Sid", sid).GET().build(), HttpResponse.BodyHandlers.ofString())
            val settings = JsonParser.parseString(before.body()).asJsonObject
            val result = client.send(HttpRequest.newBuilder(URI("$base/api/address/normalize"))
                .header("Content-Type", "application/json").header("X-Editor-Sid", sid).header("X-CSRF-Token", settings.get("csrfToken").asString)
                .POST(HttpRequest.BodyPublishers.ofString("""{"Address":"Ишим, Лермонтова 39","DadataApiKey":"test-key","DadataSecretKey":"test-secret","DadataEnabled":true}""")).build(), HttpResponse.BodyHandlers.ofString())
            assertEquals(409, result.statusCode()); assertEquals(0, calls)
            assertFalse(settings.getAsJsonObject("config").get("DadataEnabled").asBoolean)
        } finally { service.close(); Files.deleteIfExists(path); Files.deleteIfExists(directory) }
    }

    @Test fun `preview uses unsaved dadata keys server side and requires sid and csrf`() {
        val directory = Files.createTempDirectory("address-preview-test-")
        val path = directory.resolve("bot.json")
        val source = MaxBotConfigLoader.serialize(MaxBotConfig(listOf(BotStepConfig(1, listOf(ChatItem(ChatItemType.Address, "Введите адрес"))))))
        Files.writeString(path, source)
        var calls = 0
        var providerFailure = false
        val service = WebService(path, editorSid = sid, port = 0, addressNormalizerFactory = { key, secret ->
            assertEquals("preview-key", key)
            assertEquals("preview-secret", secret)
            AddressNormalizer { input ->
                calls++
                if (providerFailure) throw IOException("private response")
                if (input == "Не найден") null else FormattedAddress("г Москва, ул Тверская, д 10", "test-fias")
            }
        })
        val client = HttpClient.newHttpClient()
        try {
            service.start()
            val base = "http://127.0.0.1:${service.boundPort}"
            val config = client.send(HttpRequest.newBuilder(URI("$base/api/config")).header("X-Editor-Sid", sid).GET().build(), HttpResponse.BodyHandlers.ofString())
            val csrf = JsonParser.parseString(config.body()).asJsonObject.get("csrfToken").asString
            fun check(input: String, authorization: String = sid, csrfToken: String = csrf, key: String = "preview-key"): HttpResponse<String> {
                val body = Gson().toJson(mapOf("Address" to input, "DadataApiKey" to key, "DadataSecretKey" to "preview-secret"))
                return client.send(HttpRequest.newBuilder(URI("$base/api/address/normalize"))
                    .header("Content-Type", "application/json").header("X-Editor-Sid", authorization).header("X-CSRF-Token", csrfToken)
                    .POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString())
            }
            assertEquals(403, check("Адрес", authorization = "wrong").statusCode())
            assertEquals(403, check("Адрес", csrfToken = "wrong").statusCode())
            assertEquals(400, check("Адрес", key = "").statusCode())
            assertEquals(400, check("x".repeat(301)).statusCode())
            assertEquals(0, calls)
            val response = check("Москва Тверская 10")
            assertEquals(200, response.statusCode())
            val data = JsonParser.parseString(response.body()).asJsonObject
            assertTrue(data.get("matched").asBoolean)
            assertEquals("г Москва, ул Тверская, д 10", data.getAsJsonObject("address").get("formatted").asString)
            assertFalse(response.body().contains("preview-key"))
            assertFalse(response.body().contains("preview-secret"))
            assertFalse(JsonParser.parseString(check("Не найден").body()).asJsonObject.get("matched").asBoolean)
            providerFailure = true
            val failure = check("Адрес")
            assertEquals(502, failure.statusCode())
            assertFalse(failure.body().contains("private response"))
            assertEquals(source, Files.readString(path))
        } finally { service.close(); Files.deleteIfExists(path); Files.deleteIfExists(directory) }
    }

    @Test fun `dadata settings survive saving and restarting the editor`() {
        val directory = Files.createTempDirectory("address-settings-test-")
        val path = directory.resolve("bot.json")
        val config = MaxBotConfig(listOf(BotStepConfig(1, listOf(ChatItem(ChatItemType.Address, "Введите адрес")))))
        Files.writeString(path, MaxBotConfigLoader.serialize(config))
        val service = WebService(path, editorSid = sid, port = 0)
        val client = HttpClient.newHttpClient()
        try {
            service.start()
            val uri = URI("http://127.0.0.1:${service.boundPort}/api/config")
            fun get(): JsonObject = JsonParser.parseString(client.send(HttpRequest.newBuilder(uri).header("X-Editor-Sid", sid).GET().build(), HttpResponse.BodyHandlers.ofString()).body()).asJsonObject
            val before = get()
            val updated = config.copy(dadataApiKey = "test-api-key", dadataSecretKey = "test-secret-key", city = "Москва",
                yooKassaShopId = "test-shop", yooKassaSecretKey = "test-secret", yooKassaReturnUrl = "https://example.ru/payment/return",
                yooKassaVatCode = 11, yooKassaTaxSystemCode = 2, dadataEnabled = false)
            val result = client.send(HttpRequest.newBuilder(uri).header("X-Editor-Sid", sid).header("X-CSRF-Token", before.get("csrfToken").asString)
                .header("If-Match", before.get("version").asString).header("Content-Type", "application/json")
                .PUT(HttpRequest.BodyPublishers.ofString(MaxBotConfigLoader.serialize(updated))).build(), HttpResponse.BodyHandlers.ofString())
            assertEquals(202, result.statusCode())
            val deadline = System.nanoTime() + 10_000_000_000L
            var after: JsonObject? = null
            while (System.nanoTime() < deadline) {
                try { val next = get(); if (next.get("instanceId") != before.get("instanceId") && !next.get("restarting").asBoolean) { after = next; break } }
                catch (_: IOException) { /* Listener is restarting. */ }
                Thread.sleep(100)
            }
            assertNotNull(after)
            assertEquals("test-api-key", after!!.getAsJsonObject("config").get("DadataApiKey").asString)
            assertEquals("test-secret-key", after.getAsJsonObject("config").get("DadataSecretKey").asString)
            assertFalse(after.getAsJsonObject("config").get("DadataEnabled").asBoolean)
            assertEquals(updated, MaxBotConfigLoader.load(path))
        } finally { service.close(); Files.deleteIfExists(path); Files.deleteIfExists(directory) }
    }
}
