package orders

import bot.*
import com.google.gson.JsonObject
import org.junit.Assert.*
import org.junit.Test
import java.math.BigDecimal
import java.nio.file.Files
import java.time.LocalDate

class AddressInputModesTest {
    private val config = MaxBotConfig(listOf(BotStepConfig(1, listOf(ChatItem(ChatItemType.Button, "Заказать", serviceId = 1)))),
        botToken=orders.CONTACT_TEST_TOKEN, services = listOf(Service(1, "Услуга", BigDecimal("100.00"))))
    private fun store() = OrderStore(Files.createTempDirectory("address-modes-").resolve("orders.sqlite"))
    private fun button(body: JsonObject): String = body.getAsJsonArray("attachments")[0].asJsonObject.getAsJsonObject("payload")
        .getAsJsonArray("buttons")[0].asJsonArray[0].asJsonObject.get("payload").asString
    private fun complete(checkout: CheckoutService, candidate: JsonObject) {
        checkout.callback(10, 20, button(candidate), "confirm")
        orders.sharePhone(checkout,"+79991234567","phone"); chooseOnline(checkout)
        checkout.text(10, 20, "client@example.ru", "email")
    }

    @Test fun `disabled dadata offers only location rejects text and old manual buttons but completes booking`() {
        val forbidden = object : AddressNormalizer {
            override fun normalize(address: String): FormattedAddress? = throw AssertionError("DaData disabled")
            override fun reverse(latitude: Double, longitude: Double): FormattedAddress? = throw AssertionError("DaData disabled")
        }
        val db = store()
        val before = CheckoutService(config, db, forbidden, null, null)
        val oldChoice = before.select(10, 20, config.services.first(), "old-select")
        val checkout = CheckoutService(config.copy(dadataEnabled = false), db, forbidden, null, null)
        assertNull(checkout.callback(10, 20, button(oldChoice), "old-manual"))
        assertThrows(RestartConversation::class.java) { checkout.text(10, 20, "Ишим, Лермонтова 39", "address") }
        val choice = checkout.select(10, 20, config.services.first(), "new-select")
        val rows = choice.getAsJsonArray("attachments")[0].asJsonObject.getAsJsonObject("payload").getAsJsonArray("buttons")
        assertEquals(1, rows.size())
        assertEquals("request_geo_location", rows[0].asJsonArray[0].asJsonObject.get("type").asString)
        assertFalse(choice.get("text").asString.contains("Введите адрес"))
        val point = GeoPoint(56.123, 69.456)
        val candidate = checkout.location(10, 20, point, "geo")!!
        complete(checkout, candidate)
        val order = db.orders(LocalDate.parse("2020-01-01")).single()
        assertEquals(point.latitude, order.AddressLatitude, 0.0); assertEquals(point.longitude, order.AddressLongitude, 0.0)
    }

    @Test fun `approximate Ishim address can be confirmed and ordered without default city`() {
        val address = FormattedAddress("Тюменская обл, г Ишим, ул Лермонтова, д 39", latitude = 56.1137662, longitude = 69.4664003,
            city = "Ишим", coordinateQuality = 2, needsReview = true)
        var sent = ""
        val normalizer = CityAddressNormalizer(AddressNormalizer { sent = it; address }, "")
        val db = store(); val checkout = CheckoutService(config, db, normalizer, null, null)
        val choice = checkout.select(10, 20, config.services.first(), "select")
        val manual = checkout.callback(10, 20, button(choice), "manual")!!
        assertTrue(manual.get("text").asString.contains("город, улицу и дом"))
        assertFalse(manual.get("text").asString.contains("добавится автоматически"))
        val candidate = checkout.text(10, 20, "Ишим, Лермонтова 39", "address")!!
        assertEquals("Ишим, Лермонтова 39", sent)
        assertTrue(candidate.get("text").asString.contains("Адрес распознан неточно"))
        assertTrue(candidate.get("text").asString.contains("до улицы"))
        complete(checkout, candidate)
        val order = db.orders(LocalDate.parse("2020-01-01")).single()
        assertEquals(address.formatted, order.Address); assertEquals(56.1137662, order.AddressLatitude, 0.00000001)
        assertTrue(checkout.offerAgain(10, 20, "repeat")!!.get("text").asString.contains("Адрес распознан неточно"))
    }

    @Test fun `location checkout needs no city or dadata settings and preserves the exact point`() {
        val db = store(); val checkout = CheckoutService(config, db, null, null, null)
        checkout.select(10, 20, config.services.first(), "select")
        val point = GeoPoint(56.12345678, 69.87654321)
        val candidate = checkout.location(10, 20, point, "location")!!
        assertTrue(candidate.get("text").asString.contains("указанное местоположение"))
        assertFalse(candidate.get("text").asString.contains("Ближайший адрес"))
        assertTrue(db.current(10, 20)!!.address!!.fromLocation)
        complete(checkout, candidate)
        val order = db.orders(LocalDate.parse("2020-01-01")).single()
        assertEquals(point.latitude, order.AddressLatitude, 0.0); assertEquals(point.longitude, order.AddressLongitude, 0.0)
        assertTrue(order.Address.startsWith("Указанное местоположение:"))
        assertNotNull(checkout.offerAgain(10, 20, "repeat"))
        assertTrue(db.current(10, 20)!!.address!!.fromLocation)
    }

    @Test fun `failed reverse lookup still accepts the original location`() {
        var calls = 0
        val forbidden = object : AddressNormalizer {
            override fun normalize(address: String): FormattedAddress? = throw AssertionError("Unexpected text lookup")
            override fun reverse(latitude: Double, longitude: Double): FormattedAddress? { calls++; throw java.io.IOException("offline") }
        }
        val db = store(); val checkout = CheckoutService(config.copy(city = "Ишим"), db, forbidden, null, null)
        checkout.select(10, 20, config.services.first(), "select")
        val candidate = checkout.location(10, 20, GeoPoint(56.1, 69.4), "geo")!!
        complete(checkout, candidate)
        assertEquals(1, db.orders(LocalDate.parse("2020-01-01")).size)
        assertEquals(1, calls)
    }

    @Test fun `coordinates missing or marked undefined offer another address or location`() {
        for (invalid in listOf(FormattedAddress("Ишим", latitude = null, longitude = null),
            FormattedAddress("Ишим", latitude = 56.1, longitude = 69.4, coordinateQuality = 5))) {
            val checkout = CheckoutService(config, store(), AddressNormalizer { invalid }, null, null)
            checkout.select(10, 20, config.services.first(), "select")
            assertTrue(checkout.text(10, 20, "Ишим", "address")!!.get("text").asString.contains("Введите адрес заново"))
        }
    }
}
