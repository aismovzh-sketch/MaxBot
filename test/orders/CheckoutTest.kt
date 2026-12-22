package orders

import bot.*
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.math.BigDecimal
import java.nio.file.Files
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

class CheckoutTest {
    private val config = MaxBotConfig(listOf(BotStepConfig(1, listOf(ChatItem(ChatItemType.Button, "Заказать", serviceId = 1)))),
        botToken=orders.CONTACT_TEST_TOKEN, services = listOf(Service(1, "Уборка", BigDecimal("1500.50"))), city = "Москва")
    private val clock = Clock.fixed(Instant.parse("2026-12-18T10:00:00Z"), ZoneId.of("Europe/Moscow"))
    private val address = FormattedAddress("г Москва, ул Тверская, д 10", latitude = 55.76, longitude = 37.61, city = "Москва", coordinateQuality = 0)
    private class Gateway : PaymentGateway {
        val attempts = mutableListOf<String>()
        var fail = false
        var gets = 0
        lateinit var payment: Payment
        override fun create(draft: CheckoutDraft): Payment {
            attempts.add(draft.paymentAttempt)
            if (fail) throw IOException("offline")
            payment = Payment("payment-1", "pending", false, draft.price, "RUB", draft.id, "https://payment.example/pay")
            return payment
        }
        override fun get(id: String): Payment { gets++; return payment }
    }
    private class Api : BotApi {
        var fail = false
        val sent = mutableListOf<JsonObject>()
        val answers = mutableListOf<JsonObject>()
        override fun sendMessage(chatId: Long, message: JsonObject) { if (fail) throw IOException("offline"); sent.add(message) }
        override fun answerCallback(callbackId: String, message: JsonObject?, notification: String?) {
            if (fail) throw IOException("offline")
            message?.let { answers.add(it) }
        }
    }
    private fun store() = OrderStore(Files.createTempDirectory("checkout-test-").resolve("orders.sqlite"))
    private fun buttons(body: JsonObject, index: Int = 0): String = body.getAsJsonArray("attachments")[0].asJsonObject
        .getAsJsonObject("payload").getAsJsonArray("buttons")[index].asJsonArray[0].asJsonObject.get("payload").asString
    private fun notification(id: String) = JsonParser.parseString("""{"type":"notification","event":"payment.succeeded","object":{"id":"$id","paid":true}}""").asJsonObject
    private fun throughEmail(checkout: CheckoutService) {
        checkout.select(10, 20, config.services.first(), "select")
        val confirmed = checkout.text(10, 20, "Тверская 10", "address")!!
        checkout.callback(10, 20, buttons(confirmed), "confirm")
        orders.sharePhone(checkout,"8 (999) 123-45-67","phone"); chooseOnline(checkout)
    }

    @Test fun `full order verifies payment and persists exactly one order with confirmed coordinates`() {
        val store = store(); val gateway = Gateway(); val api = Api(); var lookups = 0
        val checkout = CheckoutService(config, store, AddressNormalizer { lookups++; address }, gateway, api, clock)
        throughEmail(checkout)
        assertThrows(RestartConversation::class.java) { checkout.text(10, 20, "invalid email", "bad-email") }
        val response = checkout.text(10, 20, "client@example.ru", "email")!!
        assertTrue(response.toString().contains("https://payment.example/pay"))
        assertTrue(store.orders(LocalDate.parse("2020-01-01")).isEmpty())
        checkout.text(10, 20, "client@example.ru", "email")
        assertEquals(1, gateway.attempts.size)
        assertEquals(1, lookups)
        // A body claiming success is insufficient while the authenticated API says pending.
        assertThrows(IOException::class.java) { checkout.paymentNotification(notification("payment-1")) }
        assertTrue(store.orders(LocalDate.parse("2020-01-01")).isEmpty())
        gateway.payment = gateway.payment.copy(status = "succeeded", paid = true)
        checkout.paymentNotification(notification("payment-1"))
        checkout.paymentNotification(notification("payment-1"))
        val order = store.orders(LocalDate.parse("2020-01-01")).single()
        assertEquals("Уборка", order.ServiceName); assertEquals("1500.50", order.Price)
        assertEquals(20L, order.UserId); assertEquals(10L, order.ChatId); assertEquals(1, order.ServiceId)
        assertEquals("+79991234567", order.Phone); assertEquals("client@example.ru", order.Email)
        assertEquals(clock.instant().toString(), order.CreateDateTime); assertFalse(order.IsCompleted)
        assertEquals(address.formatted, order.Address); assertEquals(55.76, order.AddressLatitude, 0.00001)
        assertEquals(37.61, order.AddressLongitude, 0.00001)
        assertTrue(store.orders(LocalDate.parse("2026-12-21")).isEmpty())
        api.fail = true; checkout.flushNotifications(); assertEquals(1, store.notifications().size)
        api.fail = false; checkout.flushNotifications(); checkout.flushNotifications()
        assertEquals(1, api.sent.size); assertTrue(api.sent.single().get("text").asString.contains("взят в работу"))
        assertTrue(store.notifications().isEmpty())
        assertTrue(checkout.beginAgain(10, 20, buttons(api.sent.single())))
        assertNull(store.current(10, 20))
    }

    @Test fun `draft and event replies survive reopening database and validation does not advance`() {
        val path = Files.createTempDirectory("checkout-reopen-").resolve("orders.sqlite")
        var db = OrderStore(path); val gateway = Gateway()
        val first = CheckoutService(config, db, AddressNormalizer { address }, gateway, null, clock)
        first.select(10, 20, config.services.first(), "select")
        val candidate = first.text(10, 20, "Тверская 10", "addr")!!
        val location = candidate.getAsJsonArray("attachments").map { it.asJsonObject }.single { it.get("type").asString == "location" }
        assertEquals(55.76, location.get("latitude").asDouble, 0.000001)
        assertEquals(37.61, location.get("longitude").asDouble, 0.000001)
        db = OrderStore(path)
        val resumed = CheckoutService(config, db, AddressNormalizer { throw AssertionError("Must reuse result") }, gateway, null, clock)
        assertEquals(candidate, resumed.text(10, 20, "Тверская 10", "addr"))
        assertNull(resumed.callback(10, 99, buttons(candidate), "foreign"))
        val emailPrompt = resumed.callback(10, 20, buttons(candidate), "confirm")!!
        assertTrue(emailPrompt.getAsJsonArray("attachments").none { it.asJsonObject.get("type").asString == "location" })
        assertTrue(resumed.text(10,20,"123","bad-phone")!!.toString().contains("request_contact"))
        assertEquals("PHONE", db.current(10, 20)!!.stage)
        orders.sharePhone(resumed,"+79991234567","phone")
        assertEquals("PAYMENT_METHOD", db.current(10, 20)!!.stage); chooseOnline(resumed)
        assertThrows(RestartConversation::class.java) { resumed.text(10, 20, "invalid email", "bad-email") }
        assertEquals("EMAIL", db.current(10, 20)!!.stage)
        resumed.text(10, 20, "client@example.ru", "email")
        assertEquals("AWAITING_PAYMENT", db.current(10, 20)!!.stage)
        assertEquals(address, db.current(10, 20)!!.address)
        resumed.markDelivered("addr"); assertTrue(OrderStore(path).delivered("addr"))
    }

    @Test fun `missing coordinates are rejected and old confirmation is rejected after reentry`() {
        val db = store(); var candidate = address.copy(coordinateQuality = 5, latitude = null)
        val checkout = CheckoutService(config, db, AddressNormalizer { candidate }, Gateway(), null, clock)
        checkout.select(10, 20, config.services.first(), "select")
        assertTrue(checkout.text(10, 20, "Москва", "vague")!!.get("text").asString.contains("Не удалось распознать"))
        assertEquals("ADDRESS_CHOICE", db.current(10, 20)!!.stage)
        candidate = address
        val response = checkout.text(10, 20, "Тверская 10", "addr")!!
        checkout.callback(10, 20, buttons(response, 1), "retry")
        assertNull(checkout.callback(10, 20, buttons(response), "old"))
        assertEquals("ADDRESS_CHOICE", db.current(10, 20)!!.stage)
    }

    @Test fun `failed creation retries same persisted idempotency key and rejects mismatched paid amount`() {
        val db = store(); val gateway = Gateway(); val checkout = CheckoutService(config, db, AddressNormalizer { address }, gateway, null, clock)
        throughEmail(checkout); gateway.fail = true
        assertThrows(RestartConversation::class.java) { checkout.text(10, 20, "client@example.ru", "email") }
        val pending = db.current(10, 20)!!
        assertEquals("PAYMENT_CREATING", db.current(10, 20)!!.stage)
        gateway.fail = false
        checkout.callback(10, 20, "order:pay:${pending.id}:${pending.nonce}", "pay-retry")
        assertEquals(2, gateway.attempts.size); assertEquals(gateway.attempts[0], gateway.attempts[1])
        gateway.payment = gateway.payment.copy(status = "succeeded", paid = true, amount = "1.00")
        assertThrows(IllegalArgumentException::class.java) { checkout.paymentNotification(notification("payment-1")) }
        assertTrue(db.orders(LocalDate.parse("2020-01-01")).isEmpty())
        gateway.payment = gateway.payment.copy(amount = "1500.50", checkoutId = "other")
        assertThrows(IllegalArgumentException::class.java) { checkout.paymentNotification(notification("payment-1")) }
    }

    @Test fun `city prefix is added only when omitted and another city is rejected`() {
        val inputs = mutableListOf<String>()
        val normalizer = CityAddressNormalizer(AddressNormalizer { inputs.add(it); address }, "Москва")
        normalizer.normalize("Тверская 10"); normalizer.normalize("г. Москва, Тверская 10")
        assertEquals(listOf("Москва, Тверская 10", "г. Москва, Тверская 10"), inputs)
        assertNull(CityAddressNormalizer(AddressNormalizer { address.copy(city = "Казань") }, "Москва").normalize("Казань, дом 1"))
    }

    @Test fun `payment settings roundtrip and invalid urls fiscal settings are rejected`() {
        val updated = config.copy(yooKassaShopId = "shop", yooKassaSecretKey = "secret", yooKassaReturnUrl = "https://example.ru/payment/return",
            yooKassaVatCode = 11, yooKassaTaxSystemCode = 2)
        assertEquals(updated, MaxBotConfigLoader.parse(MaxBotConfigLoader.serialize(updated)))
        assertThrows(IllegalArgumentException::class.java) { MaxBotConfigLoader.validate(updated.copy(yooKassaReturnUrl = "http://example.ru")) }
        assertThrows(IllegalArgumentException::class.java) { MaxBotConfigLoader.validate(updated.copy(yooKassaVatCode = 13)) }
        assertThrows(IllegalArgumentException::class.java) { MaxBotConfigLoader.validate(updated.copy(yooKassaSecretKey = "has space")) }
    }

    @Test fun `max bot starts checkout from service button and resumes input after restart and send failure`() {
        val path = Files.createTempDirectory("max-checkout-").resolve("orders.sqlite")
        val api = Api(); val gateway = Gateway(); var calls = 0
        fun checkout() = CheckoutService(config, OrderStore(path), object : AddressNormalizer {
            override fun normalize(input: String): FormattedAddress { calls++; return address }
            override fun reverse(latitude: Double, longitude: Double): FormattedAddress { calls++; return address }
        }, gateway, api, clock)
        var bot = MaxBot(config, api, checkout = checkout())
        fun json(text: String) = JsonParser.parseString(text).asJsonObject
        fun input(mid: String, text: String) = json("""{"update_type":"message_created","message":{"sender":{"user_id":20},"recipient":{"chat_id":10,"chat_type":"dialog"},"body":{"mid":"$mid","text":"$text"}}}""").also {
            if(mid=="phone") it.getAsJsonObject("message").getAsJsonObject("body").add("attachments",contactBody(text).get("attachments"))
        }
        fun click(id: String, payload: String) = json("""{"update_type":"message_callback","callback":{"callback_id":"$id","payload":"$payload","user":{"user_id":20}},"message":{"recipient":{"chat_id":10,"chat_type":"dialog"}}}""")
        bot.handle(input("start", "/start"))
        bot.handle(click("select", buttons(api.sent.last())))
        assertTrue(api.answers.last().get("text").asString.contains("Введите адрес"))
        bot = MaxBot(config, api, checkout = checkout())
        api.fail = true
        val message = json("""{"update_type":"message_created","message":{"sender":{"user_id":20},"recipient":{"chat_id":10,"chat_type":"dialog"},"body":{"mid":"location","text":null,"attachments":[{"type":"location","latitude":55.761,"longitude":37.611}]}}}""")
        assertThrows(IOException::class.java) { bot.handle(message) }
        api.fail = false
        bot = MaxBot(config, api, checkout = checkout())
        bot.handle(message); bot.handle(message)
        assertEquals(1, calls)
        assertTrue(api.sent.last().get("text").asString.contains("первому шагу"))
        assertNull(OrderStore(path).current(10, 20))
        bot.handle(click("select-new", buttons(api.sent.last())))
        val fresh = message.deepCopy()
        fresh.getAsJsonObject("message").getAsJsonObject("body").addProperty("mid", "fresh-location")
        bot.handle(fresh)
        bot.handle(click("confirm", buttons(api.sent.last())))
        assertTrue(api.answers.last().get("text").asString.contains("телефона"))
        bot = MaxBot(config, api, checkout = checkout())
        bot.handle(input("phone", "+79991234567"))
        assertTrue(api.sent.last().get("text").asString.contains("удобно оплатить"))
        assertEquals("PAYMENT_METHOD", OrderStore(path).current(10, 20)!!.stage)
    }

    @Test fun `uncertain payment older than idempotency retention is not created again`() {
        val db = store(); val gateway = Gateway(); gateway.fail = true
        val checkout = CheckoutService(config, db, AddressNormalizer { address }, gateway, null, clock)
        throughEmail(checkout)
        assertThrows(RestartConversation::class.java) { checkout.text(10, 20, "client@example.ru", "email") }
        val later = CheckoutService(config, db, AddressNormalizer { address }, gateway, null,
            Clock.offset(clock, java.time.Duration.ofHours(25)))
        val error = assertThrows(RestartConversation::class.java) { later.text(10, 20, "Повторить", "later") }
        assertEquals(1, gateway.attempts.size)
        assertTrue(error.message!!.contains("Свяжитесь с исполнителем"))
    }

    @Test fun `address choice offers native location request and manual input with stale button protection`() {
        val db = store(); val checkout = CheckoutService(config, db, AddressNormalizer { address }, Gateway(), null, clock)
        val choice = checkout.select(10, 20, config.services.first(), "select")
        val rows = choice.getAsJsonArray("attachments")[0].asJsonObject.getAsJsonObject("payload").getAsJsonArray("buttons")
        val native = rows[1].asJsonArray[0].asJsonObject
        assertEquals("request_geo_location", native.get("type").asString)
        assertFalse(native.get("quick").asBoolean)
        val manual = buttons(choice)
        assertNull(checkout.callback(10, 99, manual, "foreign"))
        assertTrue(checkout.callback(10, 20, manual, "manual")!!.get("text").asString.contains("Введите адрес"))
        assertEquals("ADDRESS", db.current(10, 20)!!.stage)
        assertNull(checkout.callback(10, 20, manual, "old"))
        assertTrue(checkout.text(10, 20, "Тверская 10", "address")!!.get("text").asString.contains("Всё верно"))
    }

    @Test fun `unmatched location is durable reused and only confirmation advances to phone`() {
        val path = Files.createTempDirectory("location-checkout-").resolve("orders.sqlite")
        val db = OrderStore(path); var calls = 0
        val normalizer = object : AddressNormalizer {
            override fun normalize(address: String): FormattedAddress? = throw AssertionError("Not a text lookup")
            override fun reverse(latitude: Double, longitude: Double): FormattedAddress? {
                calls++; assertEquals(55.761, latitude, 0.00001); assertEquals(37.611, longitude, 0.00001)
                return null
            }
        }
        val first = CheckoutService(config, db, normalizer, Gateway(), null, clock)
        first.select(10, 20, config.services.first(), "select")
        val candidate = first.location(10, 20, GeoPoint(55.761, 37.611), "geo")!!
        assertEquals("ADDRESS_CONFIRM", db.current(10, 20)!!.stage)
        assertTrue(candidate.get("text").asString.contains("указанное местоположение"))
        assertTrue(db.current(10, 20)!!.email.isEmpty())
        val reopened = CheckoutService(config, OrderStore(path), normalizer, Gateway(), null, clock)
        assertEquals(candidate, reopened.location(10, 20, GeoPoint(55.761, 37.611), "geo"))
        reopened.callback(10, 20, buttons(candidate), "confirm")
        assertEquals("PHONE", db.current(10, 20)!!.stage)
        assertEquals(GeoPoint(55.761, 37.611).asAddress(), db.current(10, 20)!!.address)
        assertThrows(RestartConversation::class.java) { reopened.location(10, 20, GeoPoint(55.761, 37.611), "unexpected") }
        assertEquals(1, calls)
        assertEquals("PHONE", db.current(10, 20)!!.stage)
    }

    @Test fun `unmatched foreign city or unavailable text address offers a retry`() {
        val db = store(); var candidate: FormattedAddress? = address.copy(city = "Казань"); var fail = false
        val lookup = object : AddressNormalizer {
            override fun normalize(address: String): FormattedAddress? {
                if (fail) throw IOException("private provider error")
                return candidate
            }
            override fun reverse(latitude: Double, longitude: Double): FormattedAddress? {
                if (fail) throw IOException("private provider error")
                return candidate
            }
        }
        val checkout = CheckoutService(config, db, CityAddressNormalizer(lookup, "Москва"), Gateway(), null, clock)
        checkout.select(10, 20, config.services.first(), "select")
        assertTrue(checkout.text(10, 20, "Другой город, дом 1", "foreign")!!.get("text").asString.contains("Введите адрес заново"))
        assertNull(db.current(10, 20)!!.address)
        candidate = null
        assertTrue(checkout.text(10, 20, "Адрес", "unmatched")!!.get("text").asString.contains("Введите адрес заново"))
        assertEquals("ADDRESS_CHOICE", db.current(10, 20)!!.stage)
        fail = true
        val failure = checkout.text(10, 20, "Адрес", "failure")!!
        assertFalse(failure.toString().contains("private"))
        assertNull(db.current(10, 20)!!.address)
    }

    @Test fun `manual entry hides location button and unrecognized address offers durable retry or location`() {
        val path = Files.createTempDirectory("manual-address-retry-").resolve("orders.sqlite")
        val db = OrderStore(path)
        val normalizer = AddressNormalizer { null }
        var checkout = CheckoutService(config, db, normalizer, Gateway(), null, clock)
        val choice = checkout.select(10, 20, config.services.first(), "select")
        val manual = checkout.callback(10, 20, buttons(choice), "manual")!!
        assertTrue(manual.getAsJsonArray("attachments").isEmpty)
        val failed = checkout.text(10, 20, "абракадабра", "missing")!!
        assertEquals("ADDRESS_CHOICE", db.current(10, 20)!!.stage)
        val rows = failed.getAsJsonArray("attachments")[0].asJsonObject.getAsJsonObject("payload").getAsJsonArray("buttons")
        assertEquals("Ввести адрес заново", rows[0].asJsonArray[0].asJsonObject.get("text").asString)
        assertEquals("request_geo_location", rows[1].asJsonArray[0].asJsonObject.get("type").asString)
        checkout = CheckoutService(config, OrderStore(path), normalizer, Gateway(), null, clock)
        assertEquals(failed, checkout.text(10, 20, "абракадабра", "missing"))
        assertTrue(checkout.callback(10, 20, buttons(failed), "manual-again")!!.getAsJsonArray("attachments").isEmpty)
        val failedAgain = checkout.text(10, 20, "всё ещё не адрес", "missing-again")!!
        val location = checkout.location(10, 20, GeoPoint(56.1, 69.4), "location")!!
        assertTrue(checkout.callback(10, 20, buttons(location), "confirm")!!.get("text").asString.contains("телефона"))
        assertNull(checkout.callback(10, 20, buttons(failedAgain), "old-retry"))
        assertEquals("PHONE", db.current(10, 20)!!.stage)
    }
}
