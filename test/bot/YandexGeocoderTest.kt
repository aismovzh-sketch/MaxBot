package bot

import com.google.gson.JsonObject
import com.sun.net.httpserver.HttpServer
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.net.InetSocketAddress
import java.net.URLDecoder
import java.nio.file.Files
import java.time.LocalDate
import orders.CheckoutService
import orders.OrderStore

class YandexGeocoderTest {
    private val config = MaxBotConfig(listOf(BotStepConfig(1, listOf(ChatItem(ChatItemType.Address, "Адрес")))), botToken=orders.CONTACT_TEST_TOKEN)
    private fun response(kind: String = "house", precision: String = "exact", pos: String = "69.4664 56.1137") = """
        {"response":{"GeoObjectCollection":{"featureMember":[{"GeoObject":{
          "metaDataProperty":{"GeocoderMetaData":{"kind":"$kind","precision":"$precision","text":"Россия, Ишим, Лермонтова, 39",
            "Address":{"formatted":"Ишим, улица Лермонтова, 39","Components":[{"kind":"locality","name":"Ишим"}]}}},
          "Point":{"pos":"$pos"}}}]}}}
    """.trimIndent()

    @Test fun `direct and reverse requests encode query key and longitude latitude order`() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        var output = response(); var status = 200; var query = emptyMap<String,String>()
        server.createContext("/geocode") { exchange -> exchange.use {
            assertEquals("GET", it.requestMethod)
            query = it.requestURI.rawQuery.split('&').associate { part ->
                part.substringBefore('=') to URLDecoder.decode(part.substringAfter('='), Charsets.UTF_8)
            }
            val bytes = output.toByteArray(); it.sendResponseHeaders(status, bytes.size.toLong()); it.responseBody.write(bytes)
        } }
        server.start()
        try {
            val client = YandexGeocoder("test-key+special", "http://127.0.0.1:${server.address.port}/geocode")
            val address = CityAddressNormalizer(client, "Ишим").normalize("Лермонтова 39")!!
            assertEquals("test-key+special", query["apikey"]); assertEquals("Ишим, Лермонтова 39", query["geocode"])
            assertEquals("ru_RU", query["lang"]); assertEquals("json", query["format"]); assertEquals("1", query["results"])
            assertEquals("Ишим", address.city); assertEquals(56.1137, address.latitude!!, 0.0); assertEquals(69.4664, address.longitude!!, 0.0)
            assertFalse(address.needsReview)
            assertNotNull(client.reverse(56.123, 69.456))
            assertEquals("69.456,56.123", query["geocode"]); assertEquals("longlat", query["sco"]); assertEquals("house", query["kind"])
            output = response("street", "street"); val approximate = client.normalize("Ишим, Лермонтова")!!
            assertEquals(2, approximate.coordinateQuality); assertTrue(approximate.needsReview)
            assertNull(client.reverse(56.123, 69.456))
            output = response("country", "other"); assertNull(client.normalize("Нераспознанный адрес"))
            output = response(pos = "NaN 1000"); assertNull(client.normalize("Адрес"))
            output = """{"response":{"GeoObjectCollection":{"featureMember":[]}}}"""; assertNull(client.normalize("Адрес"))
            output = "private provider details"; assertFalse(assertThrows(IOException::class.java) { client.normalize("Адрес") }.message!!.contains("private"))
            status = 403; assertFalse(assertThrows(IOException::class.java) { client.normalize("Адрес") }.message!!.contains("test-key"))
        } finally { server.stop(0) }
    }

    @Test fun `provider config is strict backwards compatible and selects only configured provider`() {
        assertEquals(GeocodingProvider.Dadata, MaxBotConfigLoader.parse(MaxBotConfigLoader.serialize(config)).effectiveGeocodingProvider())
        assertEquals(GeocodingProvider.None, config.copy(dadataEnabled = false).effectiveGeocodingProvider())
        for (provider in GeocodingProvider.entries) {
            val selected = config.copy(geocodingProvider = provider, yandexApiKey = "test-yandex", dadataApiKey = "test-dadata", dadataSecretKey = "test-secret")
            assertEquals(selected, MaxBotConfigLoader.parse(MaxBotConfigLoader.serialize(selected)))
            assertEquals(provider != GeocodingProvider.None, selected.geocodingEnabled())
            if (provider == GeocodingProvider.None) assertNull(Geocoders.fromConfig(selected)) else assertNotNull(Geocoders.fromConfig(selected))
            if (provider != GeocodingProvider.Dadata) assertNull(DadataClient.fromConfig(selected))
        }
        assertEquals(GeocodingProvider.Yandex, config.copy(dadataEnabled = false, geocodingProvider = GeocodingProvider.Yandex).effectiveGeocodingProvider())
        assertNull(Geocoders.fromConfig(config.copy(geocodingProvider = GeocodingProvider.Yandex)))
        assertThrows(IllegalArgumentException::class.java) { MaxBotConfigLoader.validate(config.copy(yandexApiKey = "bad key")) }
        val json = MaxBotConfigLoader.serialize(config)
        for (invalid in listOf("\"Other\"", "true", "42")) {
            assertThrows(IllegalArgumentException::class.java) { MaxBotConfigLoader.parse(json.replaceFirst("{", "{\"GeocodingProvider\":$invalid,")) }
        }
    }

    @Test fun `reverse lookup label is saved with user coordinates and errors fall back to raw point`() {
        val point = GeoPoint(56.12345, 69.45678)
        for (mode in listOf("match", "empty", "offline", "disabled")) {
            val store = OrderStore(Files.createTempDirectory("reverse-provider-").resolve("orders.sqlite"))
            var calls = 0
            val provider = object : AddressNormalizer {
                override fun normalize(address: String): FormattedAddress? = throw AssertionError("Unexpected text lookup")
                override fun reverse(latitude: Double, longitude: Double): FormattedAddress? {
                    calls++; assertNotEquals("disabled", mode)
                    if (mode == "offline") throw IOException("provider unavailable")
                    return if (mode == "match") FormattedAddress("Ишим, Лермонтова, 39", latitude = 56.0, longitude = 69.0) else null
                }
            }
            val checkout = CheckoutService(config.copy(geocodingProvider = if (mode == "disabled") GeocodingProvider.None else GeocodingProvider.Yandex), store, provider, null, null)
            checkout.select(10, 20, Service(1, "Услуга", "10.00".toBigDecimal()), "select")
            val candidate = checkout.location(10, 20, point, "point")!!
            assertEquals(candidate, checkout.location(10, 20, point, "point"))
            val payload = candidate.getAsJsonArray("attachments")[0].asJsonObject.getAsJsonObject("payload").getAsJsonArray("buttons")[0].asJsonArray[0].asJsonObject.get("payload").asString
            checkout.callback(10, 20, payload, "confirm")
            orders.sharePhone(checkout,"+79991234567","phone"); orders.chooseOnline(checkout)
            checkout.text(10, 20, "receipt@example.ru", "email")
            val order = store.orders(LocalDate.parse("2020-01-01")).single()
            assertEquals(point.latitude, order.AddressLatitude, 0.0); assertEquals(point.longitude, order.AddressLongitude, 0.0)
            assertEquals(if (mode == "match") "Ишим, Лермонтова, 39" else point.asAddress().formatted, order.Address)
            assertEquals(if (mode == "disabled") 0 else 1, calls)
        }
    }
}
