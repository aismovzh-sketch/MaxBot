package orders

import bot.*
import com.google.gson.Gson
import com.google.gson.JsonObject
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.math.BigDecimal
import java.nio.file.Files
import java.nio.file.Path
import java.time.LocalDate

class DemoAndRecoveryTest {
    private val config = MaxBotConfig(listOf(BotStepConfig(90, listOf(ChatItem(ChatItemType.Text, "Первый шаг"),
        ChatItem(ChatItemType.Button, "Заказать", serviceId = 1)))), city = "Москва", botToken=orders.CONTACT_TEST_TOKEN, services = listOf(Service(1, "Уборка", BigDecimal("1500.50"))))
    private val address = FormattedAddress("г Москва, ул Тверская, д 10", latitude = 55.76, longitude = 37.61)
    private val gson = Gson()
    private class Api : BotApi {
        var fail = false
        val messages = mutableListOf<JsonObject>()
        val answers = mutableListOf<JsonObject>()
        override fun sendMessage(chatId: Long, message: JsonObject) { if (fail) throw IOException("offline"); messages.add(message) }
        override fun answerCallback(callbackId: String, message: JsonObject?, notification: String?) { if (fail) throw IOException("offline"); message?.let { answers.add(it) } }
    }
    private fun path() = Files.createTempDirectory("demo-recovery-").resolve("orders.sqlite")
    private fun input(id: String, text: String): JsonObject = gson.toJsonTree(mapOf("update_type" to "message_created", "message" to mapOf(
        "sender" to mapOf("user_id" to 20), "recipient" to mapOf("chat_id" to 10,"chat_type" to "dialog"), "body" to mapOf("mid" to id,"text" to text)))).asJsonObject.also {
            if(id=="phone") it.getAsJsonObject("message").getAsJsonObject("body").add("attachments",contactBody(text).get("attachments"))
        }
    private fun click(id: String, payload: String): JsonObject = gson.toJsonTree(mapOf("update_type" to "message_callback", "callback" to mapOf(
        "callback_id" to id,"payload" to payload,"user" to mapOf("user_id" to 20)), "message" to mapOf("recipient" to mapOf("chat_id" to 10,"chat_type" to "dialog")))).asJsonObject
    private fun button(body: JsonObject): String = body.getAsJsonArray("attachments")[0].asJsonObject.getAsJsonObject("payload")
        .getAsJsonArray("buttons")[0].asJsonArray[0].asJsonObject.get("payload").asString
    private fun checkout(path: Path, api: Api, gateway: PaymentGateway? = null) = CheckoutService(config, OrderStore(path), AddressNormalizer { address }, gateway, api)
    private fun toPhone(bot: MaxBot, api: Api) {
        bot.handle(input("start", "/start")); bot.handle(click("select", button(api.messages.last())))
        bot.handle(input("address", "Тверская 10")); bot.handle(click("confirm", button(api.messages.last())))
    }
    private fun toEmail(bot: MaxBot, api: Api) {
        toPhone(bot, api); bot.handle(input("phone", "+79991234567"))
        bot.handle(click("online", button(api.messages.last())))
    }

    @Test fun `missing cashier creates one paid order with placeholder and durable acceptance notification`() {
        val path = path(); val api = Api(); val checkout = checkout(path, api); val bot = MaxBot(config, api, checkout = checkout)
        toEmail(bot, api)
        val event = input("email", "client@example.ru")
        bot.handle(event); bot.handle(event)
        assertTrue(api.messages.last().get("text").asString.contains("<здесь будет ссылка на оплату>"))
        val order = checkout.store.orders(LocalDate.parse("2020-01-01")).single()
        assertTrue(order.PaymentId.startsWith("demo-")); assertEquals(1, order.ServiceId)
        assertEquals(20L, order.UserId); assertEquals(10L, order.ChatId)
        assertEquals(address.formatted, order.Address); assertEquals("1500.50", order.Price)
        assertEquals("PAID", checkout.store.current(10, 20)!!.stage)
        val restored = checkout(path, api)
        restored.flushNotifications(); restored.flushNotifications()
        assertTrue(api.messages.last().get("text").asString.contains("считается оплаченным"))
        assertTrue(api.messages.last().get("text").asString.contains("взят в работу"))
        assertTrue(restored.store.notifications().isEmpty())
        assertNotNull(restored.offerAgain(10, 20, "repeat-offer"))
    }

    @Test fun `invalid email and phone reset current checkout and retain a working first step menu`() {
        for (invalidStage in listOf("EMAIL")) {
            val path = path(); val api = Api(); val checkout = checkout(path, api); val bot = MaxBot(config, api, checkout = checkout)
            if (invalidStage == "EMAIL") toEmail(bot, api) else toPhone(bot, api)
            bot.handle(input("invalid", "непонятный ответ"))
            assertNull(checkout.store.current(10, 20)); assertTrue(checkout.store.orders(LocalDate.parse("2020-01-01")).isEmpty())
            val menu = api.messages.last()
            assertTrue(menu.get("text").asString.contains("первому шагу")); assertTrue(menu.get("text").asString.contains("Первый шаг"))
            bot.handle(click("fresh", button(menu)))
            assertEquals("ADDRESS_CHOICE", checkout.store.current(10, 20)!!.stage)
        }
    }

    @Test fun `MAX outage after demo payment restores first step on webhook retry without a duplicate order`() {
        val path = path(); val api = Api(); var checkout = checkout(path, api); var bot = MaxBot(config, api, checkout = checkout)
        toEmail(bot, api)
        val event = input("email", "client@example.ru")
        api.fail = true; assertThrows(IOException::class.java) { bot.handle(event) }
        assertEquals(1, checkout.store.orders(LocalDate.parse("2020-01-01")).size); assertNull(checkout.store.current(10, 20))
        api.fail = false; checkout = checkout(path, api); bot = MaxBot(config, api, checkout = checkout)
        bot.handle(event); bot.handle(event)
        assertTrue(api.messages.last().get("text").asString.contains("первому шагу"))
        assertEquals(1, checkout.store.orders(LocalDate.parse("2020-01-01")).size)
        bot.handle(click("fresh", button(api.messages.last())))
        assertEquals("ADDRESS_CHOICE", checkout.store.current(10, 20)!!.stage)
        checkout.flushNotifications()
        assertTrue(api.messages.last().get("text").asString.contains("взят в работу"))
    }

    @Test fun `configured cashier failure resets dialogue and never marks order paid`() {
        var calls = 0
        val gateway = object : PaymentGateway {
            override fun create(draft: CheckoutDraft): Payment { calls++; throw IOException("private cashier error") }
            override fun get(id: String): Payment = throw AssertionError("Not needed")
        }
        val path = path(); val api = Api(); val checkout = checkout(path, api, gateway); val bot = MaxBot(config, api, checkout = checkout)
        toEmail(bot, api); val event = input("email", "client@example.ru"); bot.handle(event); bot.handle(event)
        assertEquals(1, calls); assertTrue(checkout.store.orders(LocalDate.parse("2020-01-01")).isEmpty()); assertNull(checkout.store.current(10, 20))
        assertTrue(api.messages.last().get("text").asString.contains("первому шагу"))
        assertFalse(api.messages.last().toString().contains("private cashier error"))
        assertTrue(checkout.store.notifications().isEmpty())
    }

    @Test fun `stale button unknown attachment and unexpected location return to first step`() {
        val path = path(); val api = Api(); val checkout = checkout(path, api); val bot = MaxBot(config, api, checkout = checkout)
        toPhone(bot, api)
        bot.handle(click("stale", "unknown-button"))
        assertNull(checkout.store.current(10, 20)); assertTrue(api.answers.last().get("text").asString.contains("первому шагу"))
        val unknown = input("attachment", "")
        unknown.getAsJsonObject("message").getAsJsonObject("body").add("attachments", gson.toJsonTree(listOf(mapOf("type" to "image"))))
        bot.handle(unknown)
        assertTrue(api.messages.last().get("text").asString.contains("первому шагу"))
        bot.handle(click("again", button(api.messages.last())))
        bot.handle(input("address-2", "Тверская 10")); bot.handle(click("confirm-2", button(api.messages.last())))
        val geo = input("wrong-step-location", "")
        geo.getAsJsonObject("message").getAsJsonObject("body").add("attachments", gson.toJsonTree(listOf(mapOf("type" to "location", "latitude" to 55.76, "longitude" to 37.61))))
        bot.handle(geo)
        assertNull(checkout.store.current(10, 20)); assertTrue(api.messages.last().get("text").asString.contains("первому шагу"))
    }
}
