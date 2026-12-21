package bot

import com.google.gson.Gson
import com.google.gson.JsonObject
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.math.BigDecimal

class StubAddressNormalizer(var result: FormattedAddress? = FormattedAddress("г Москва, ул Тверская, д 10", "test-fias")) : AddressNormalizer {
    var calls = 0
    var failure = false
    override fun normalize(address: String): FormattedAddress? {
        calls++
        if (failure) throw IOException("Simulated provider failure")
        return result
    }
}

class MaxBotAddressTest {
    @Test fun `manual entry hides location and a missed address keeps its step with both retry options`() {
        val steps = config().steps
        val bot = MaxBot(config().copy(steps = listOf(BotStepConfig(1, listOf(ChatItem(ChatItemType.Button, "Адрес", nextStepId = 10)))) + steps), api, normalizer)
        bot.handle(start()); bot.handle(click("open-address", payload(api.messages.last().second)))
        bot.handle(click("manual", payload(api.answers.last().first!!)))
        assertTrue(api.answers.last().first!!.getAsJsonArray("attachments").isEmpty)
        normalizer.result = null
        bot.handle(input("bad-address", "абракадабра"))
        val failed = api.messages.last().second
        assertTrue(failed.get("text").asString.contains("Введите адрес заново"))
        assertEquals("Ввести адрес заново", buttons(failed)[0].asJsonArray[0].asJsonObject.get("text").asString)
        assertEquals("request_geo_location", buttons(failed)[1].asJsonArray[0].asJsonObject.get("type").asString)
        bot.handle(click("manual-again", payload(failed)))
        assertTrue(api.answers.last().first!!.getAsJsonArray("attachments").isEmpty)
        bot.handle(input("bad-again", "???"))
        bot.handle(location("geo-after-error", 56.123, 69.456))
        bot.handle(click("confirm-after-error", payload(api.messages.last().second)))
        assertEquals("Следующий шаг", api.answers.last().first!!.get("text").asString)
        assertEquals(56.123, bot.confirmedAddress(10, 20, 10)!!.latitude!!, 0.0)
    }
    private val api = RecordingApi()
    private val normalizer = StubAddressNormalizer()
    private fun config(next: Int? = 20, serviceId: Int? = null) = MaxBotConfig(listOf(
        BotStepConfig(10, listOf(ChatItem(ChatItemType.Address, "Введите адрес", nextStepId = next, serviceId = serviceId))),
        BotStepConfig(20, listOf(ChatItem(ChatItemType.Text, "Следующий шаг")))
    ), services = listOf(Service(0, "Доставка", BigDecimal("100.50"))))

    @Test fun `disabled dadata hides manual input and refuses typed address in standalone address step`() {
        val bot = MaxBot(config().copy(dadataEnabled = false), api, normalizer)
        bot.handle(start())
        val choice = api.messages.last().second
        assertEquals(1, buttons(choice).size())
        assertEquals("request_geo_location", buttons(choice)[0].asJsonArray[0].asJsonObject.get("type").asString)
        assertFalse(choice.get("text").asString.contains("Введите адрес"))
        bot.handle(input("typed", "Ишим, Лермонтова 39"))
        assertEquals(0, normalizer.calls)
        assertTrue(api.messages.last().second.get("text").asString.contains("Ввод адреса текстом отключён"))
        bot.handle(location("point", 56.123, 69.456))
        bot.handle(click("confirm", payload(api.messages.last().second)))
        assertEquals("Следующий шаг", api.answers.last().first!!.get("text").asString)
        assertTrue(bot.confirmedAddress(10, 20, 10)!!.fromLocation)
        assertEquals(0, normalizer.calls)
    }

    @Test fun `location resolves an address once and preserves the original coordinates`() {
        var calls = 0
        val geoNormalizer = object : AddressNormalizer {
            override fun normalize(address: String): FormattedAddress? = throw AssertionError("Not text")
            override fun reverse(latitude: Double, longitude: Double): FormattedAddress {
                calls++
                return FormattedAddress("г Москва, ул Тверская, д 10", latitude = 55.76, longitude = 37.61)
            }
        }
        val bot = MaxBot(config(), api, geoNormalizer)
        bot.handle(start())
        val choice = api.messages.last().second
        assertEquals("Ввести адрес", buttons(choice)[0].asJsonArray[0].asJsonObject.get("text").asString)
        val request = buttons(choice)[1].asJsonArray[0].asJsonObject
        assertEquals("request_geo_location", request.get("type").asString); assertFalse(request.get("quick").asBoolean)
        val update = location("geo", 55.761, 37.611)
        bot.handle(update); bot.handle(update)
        assertEquals(1, calls)
        assertNull(bot.confirmedAddress(10, 20, 10))
        bot.handle(click("confirm", payload(api.messages.last().second)))
        assertEquals("Следующий шаг", api.answers.last().first!!.get("text").asString)
        assertEquals(55.761, bot.confirmedAddress(10, 20, 10)!!.latitude!!, 0.00001)
        assertEquals("г Москва, ул Тверская, д 10", bot.confirmedAddress(10, 20, 10)!!.formatted)
        assertTrue(bot.confirmedAddress(10, 20, 10)!!.fromLocation)
    }

    @Test fun `manual choice accepts text with nullable attachments and invalid location cannot advance`() {
        val bot = MaxBot(config(), api, normalizer)
        bot.handle(start())
        bot.handle(click("manual", payload(api.messages.last().second)))
        assertTrue(api.answers.last().first!!.get("text").asString.contains("Введите адрес"))
        bot.handle(location("bad", 91.0, 37.6))
        assertTrue(api.messages.last().second.get("text").asString.contains("первому шагу"))
        assertEquals(0, normalizer.calls)
        val text = input("text", "Тверская 10")
        text.getAsJsonObject("message").getAsJsonObject("body").add("attachments", com.google.gson.JsonNull.INSTANCE)
        bot.handle(text)
        assertEquals(1, normalizer.calls)
    }

    @Test fun `confirmation includes map pin and retry removes it`() {
        normalizer.result = FormattedAddress("г Москва, ул Тверская, д 10", latitude = 55.760123456, longitude = 37.610123456)
        val bot = MaxBot(config(), api, normalizer)
        bot.handle(start()); bot.handle(input("address", "Тверская 10"))
        val message = api.messages.last().second
        val location = message.getAsJsonArray("attachments").map { it.asJsonObject }.single { it.get("type").asString == "location" }
        assertEquals(55.760123, location.get("latitude").asDouble, 0.00000001)
        assertEquals(37.610123, location.get("longitude").asDouble, 0.00000001)
        assertFalse(location.has("payload"))
        assertEquals("Подтвердить", buttons(message)[0].asJsonArray[0].asJsonObject.get("text").asString)
        bot.handle(click("retry", payload(message, 1)))
        assertTrue(api.answers.last().first!!.getAsJsonArray("attachments").none { it.asJsonObject.get("type").asString == "location" })
    }

    @Test fun `address without coordinates retains confirmation without a map pin`() {
        val bot = MaxBot(config(), api, normalizer)
        bot.handle(start()); bot.handle(input("address", "Тверская 10"))
        val message = api.messages.last().second
        assertTrue(message.getAsJsonArray("attachments").none { it.asJsonObject.get("type").asString == "location" })
        assertEquals(2, buttons(message).size())
    }

    @Test fun `address is formatted but never accepted or advanced without confirmation`() {
        val bot = MaxBot(config(), api, normalizer)
        bot.handle(start())
        bot.handle(input("address", "москва тверская 10"))
        val message = api.messages.last().second
        assertTrue(message.get("text").asString.contains(normalizer.result!!.formatted))
        assertNull(bot.confirmedAddress(10, 20, 10))
        assertEquals("Подтвердить", buttons(message)[0].asJsonArray[0].asJsonObject.get("text").asString)
        assertEquals("Ввести заново", buttons(message)[1].asJsonArray[0].asJsonObject.get("text").asString)
        bot.handle(click("confirm", payload(message)))
        assertEquals("Следующий шаг", api.answers.last().first!!.get("text").asString)
        assertEquals(normalizer.result, bot.confirmedAddress(10, 20, 10))
        assertEquals(1, normalizer.calls)
    }

    @Test fun `retry asks for a fresh address and invalidates the old confirmation`() {
        val bot = MaxBot(config(), api, normalizer)
        bot.handle(start())
        bot.handle(input("first", "Первый адрес"))
        val first = api.messages.last().second
        bot.handle(click("retry", payload(first, 1)))
        assertEquals("Введите адрес", api.answers.last().first!!.get("text").asString)
        assertEquals(1, normalizer.calls)
        bot.handle(click("stale", payload(first)))
        assertTrue(api.answers.last().first!!.get("text").asString.contains("первому шагу"))
        normalizer.result = FormattedAddress("г Самара, ул Авроры, д 7")
        bot.handle(input("second", "Другой адрес"))
        bot.handle(click("confirm", payload(api.messages.last().second)))
        assertEquals(normalizer.result, bot.confirmedAddress(10, 20, 10))
        assertEquals(2, normalizer.calls)
    }

    @Test fun `new text while waiting for confirmation replaces the candidate`() {
        val bot = MaxBot(config(), api, normalizer)
        bot.handle(start())
        bot.handle(input("first", "Первый адрес"))
        val stalePayload = payload(api.messages.last().second)
        normalizer.result = FormattedAddress("г Самара, ул Авроры, д 7")
        bot.handle(input("second", "Другой адрес"))
        bot.handle(click("old", stalePayload))
        assertNull(bot.confirmedAddress(10, 20, 10))
        assertTrue(api.answers.last().first!!.get("text").asString.contains("первому шагу"))
        bot.handle(input("fresh", "Другой адрес"))
        bot.handle(click("new", payload(api.messages.last().second)))
        assertEquals(normalizer.result, bot.confirmedAddress(10, 20, 10))
    }

    @Test fun `no match provider error and excessive input never advance the scenario`() {
        val bot = MaxBot(config(), api, normalizer)
        bot.handle(start())
        normalizer.result = null
        bot.handle(input("missing", "Адрес не найден"))
        assertTrue(api.messages.last().second.get("text").asString.contains("Не удалось распознать"))
        normalizer.failure = true
        bot.handle(input("failure", "Другой адрес"))
        assertTrue(api.messages.last().second.get("text").asString.contains("Не удалось проверить"))
        bot.handle(input("too-long", "x".repeat(301)))
        assertTrue(api.messages.last().second.get("text").asString.contains("слишком длинный"))
        assertNull(bot.confirmedAddress(10, 20, 10))
        assertEquals(2, normalizer.calls)
        assertTrue(api.answers.isEmpty())
    }

    @Test fun `missing dadata credentials leave the dialog usable`() {
        val bot = MaxBot(config(), api)
        bot.handle(start())
        bot.handle(input("address", "Адрес"))
        assertTrue(api.messages.last().second.get("text").asString.contains("временно недоступна"))
        assertNull(bot.confirmedAddress(10, 20, 10))
    }

    @Test fun `MAX message failure resets the address dialog without repeating lookup`() {
        val bot = MaxBot(config(), api, normalizer)
        bot.handle(start())
        val update = input("address", "Адрес")
        api.failNext = true
        bot.handle(update)
        assertNull(bot.confirmedAddress(10, 20, 10))
        bot.handle(update)
        bot.handle(update)
        assertEquals(1, normalizer.calls)
        assertEquals(2, api.messages.size)
        assertTrue(api.messages.last().second.get("text").asString.contains("первому шагу"))
    }

    @Test fun `failed confirmation discards address and resets the dialog`() {
        val bot = MaxBot(config(), api, normalizer)
        bot.handle(start())
        bot.handle(input("address", "Адрес"))
        val confirm = click("confirm", payload(api.messages.last().second))
        api.failNext = true
        bot.handle(confirm)
        assertNull(bot.confirmedAddress(10, 20, 10))
        bot.handle(confirm)
        bot.handle(confirm)
        assertNull(bot.confirmedAddress(10, 20, 10))
        assertEquals(1, api.answers.size)
        assertTrue(api.answers.last().first!!.get("text").asString.contains("первому шагу"))
    }

    @Test fun `confirmation can finish the step or select a service`() {
        val terminal = MaxBot(config(next = null), api, normalizer)
        terminal.handle(start())
        terminal.handle(input("address", "Адрес"))
        terminal.handle(click("confirm", payload(api.messages.last().second)))
        assertTrue(api.answers.last().first!!.get("text").asString.startsWith("Адрес подтверждён:"))
        terminal.handle(input("finished", "Лишнее сообщение после подтверждения"))
        assertEquals(1, normalizer.calls)
        val service = MaxBot(config(next = null, serviceId = 0), api, normalizer)
        service.handle(start())
        service.handle(input("service-address", "Адрес"))
        service.handle(click("service-confirm", payload(api.messages.last().second)))
        assertEquals("оплатите услугу Доставка 100.50", api.answers.last().first!!.get("text").asString)
        assertNotNull(service.confirmedAddress(10, 20, 10))
        service.handle(click("reorder", payload(api.answers.last().first!!)))
        assertNull(service.confirmedAddress(10, 20, 10))
        assertEquals("Введите адрес", api.answers.last().first!!.get("text").asString)
    }

    @Test fun `confirmation is isolated by chat and start discards old candidates`() {
        val bot = MaxBot(config(), api, normalizer)
        bot.handle(start())
        bot.handle(input("address", "Адрес"))
        val pending = payload(api.messages.last().second)
        bot.handle(click("other-chat", pending, 99))
        assertNull(bot.confirmedAddress(10, 20, 10))
        assertTrue(api.answers.last().first!!.get("text").asString.contains("первому шагу"))
        bot.handle(input("start", "/start"))
        bot.handle(click("stale", pending))
        assertTrue(api.answers.last().first!!.get("text").asString.contains("первому шагу"))
    }

    private fun start() = json(mapOf("update_type" to "bot_started", "timestamp" to 123, "chat_id" to 10, "user" to mapOf("user_id" to 20)))
    private fun location(id: String, latitude: Double, longitude: Double) = json(mapOf("update_type" to "message_created", "message" to mapOf(
        "sender" to mapOf("user_id" to 20), "recipient" to mapOf("chat_id" to 10, "chat_type" to "dialog"),
        "body" to mapOf("mid" to id, "text" to null, "attachments" to listOf(mapOf("type" to "location", "latitude" to latitude, "longitude" to longitude))))))
    private fun input(id: String, text: String) = json(mapOf("update_type" to "message_created", "message" to mapOf(
        "sender" to mapOf("user_id" to 20, "is_bot" to false), "recipient" to mapOf("chat_id" to 10, "chat_type" to "dialog"),
        "body" to mapOf("mid" to id, "text" to text))))
    private fun click(id: String, payload: String, chat: Int = 10) = json(mapOf("update_type" to "message_callback", "callback" to mapOf(
        "callback_id" to id, "payload" to payload, "user" to mapOf("user_id" to 20)), "message" to mapOf("recipient" to mapOf("chat_id" to chat, "chat_type" to "dialog"))))
    private fun json(data: Any): JsonObject = Gson().toJsonTree(data).asJsonObject
    private fun buttons(message: JsonObject) = message.getAsJsonArray("attachments")[0].asJsonObject.requiredObject("payload").getAsJsonArray("buttons")
    private fun payload(message: JsonObject, row: Int = 0) = buttons(message)[row].asJsonArray[0].asJsonObject.get("payload").asString
}
