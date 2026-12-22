package orders

import bot.*
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files
import java.time.LocalDate
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import web.WebService

class PaymentMethodTest {
    private val config = MaxBotConfig(listOf(BotStepConfig(1, listOf(ChatItem(ChatItemType.Button, "Заказать", serviceId = 1)))),
        botToken=orders.CONTACT_TEST_TOKEN, services = listOf(Service(1, "Услуга", "1500.50".toBigDecimal())))
    private val from = LocalDate.parse("2020-01-01")
    private class Gateway : PaymentGateway {
        var creates = 0
        var gets = 0
        var email: String? = null
        override fun create(draft: CheckoutDraft): Payment {
            creates++; email = draft.email
            return Payment("payment-${draft.id}", "pending", false, draft.price, "RUB", draft.id, "https://payment.example/pay")
        }
        override fun get(id: String): Payment { gets++; throw AssertionError("Unexpected payment verification") }
    }
    private class Api : BotApi {
        val sent = mutableListOf<JsonObject>()
        override fun sendMessage(chatId: Long, message: JsonObject) { sent.add(message) }
        override fun answerCallback(callbackId: String, message: JsonObject?, notification: String?) = Unit
    }
    private fun button(body: JsonObject, index: Int = 0) = body.getAsJsonArray("attachments")[0].asJsonObject
        .getAsJsonObject("payload").getAsJsonArray("buttons")[index].asJsonArray[0].asJsonObject
    private fun prepare(checkout: CheckoutService): JsonObject {
        checkout.select(10, 20, config.services.first(), "select")
        val location = checkout.location(10, 20, GeoPoint(56.123, 69.456), "point")!!
        val phone = checkout.callback(10, 20, button(location).get("payload").asString, "confirm")!!
        assertTrue(phone.get("text").asString.contains("телефона"))
        assertEquals("PHONE", checkout.store.current(10, 20)!!.stage)
        assertTrue(checkout.store.current(10, 20)!!.email.isEmpty())
        return orders.sharePhone(checkout,"8 (999) 123-45-67","phone")!!
    }

    @Test fun `phone precedes payment choice and only online choice asks for receipt email`() {
        val store = OrderStore(Files.createTempDirectory("online-choice-").resolve("orders.sqlite"))
        val gateway = Gateway(); val checkout = CheckoutService(config, store, null, gateway, null)
        val methods = prepare(checkout)
        assertEquals("PAYMENT_METHOD", store.current(10, 20)!!.stage)
        assertEquals("Оплатить онлайн", button(methods).get("text").asString)
        assertEquals("Оплатить на месте наличными или банковским переводом", button(methods, 1).get("text").asString)
        assertEquals(0, gateway.creates); assertTrue(store.orders(from).isEmpty())
        val online = button(methods).get("payload").asString
        assertTrue(checkout.callback(10, 20, online, "online")!!.get("text").asString.contains("email"))
        assertEquals("EMAIL", store.current(10, 20)!!.stage)
        assertEquals(0, gateway.creates)
        assertNull(checkout.callback(10, 20, button(methods, 1).get("payload").asString, "old-onsite"))
        val invoice = checkout.text(10, 20, "receipt@example.ru", "email")!!
        assertTrue(invoice.toString().contains("https://payment.example/pay"))
        assertEquals("receipt@example.ru", gateway.email); assertEquals(1, gateway.creates)
        assertTrue(store.orders(from).isEmpty())
        assertEquals(invoice, checkout.text(10, 20, "receipt@example.ru", "email"))
        assertEquals(1, gateway.creates)
    }

    @Test fun `on site order is durable unpaid without email and never contacts payment gateway`() {
        val path = Files.createTempDirectory("onsite-order-").resolve("orders.sqlite")
        val store = OrderStore(path); val gateway = Gateway(); val api = Api()
        var checkout = CheckoutService(config, store, null, gateway, api)
        val methods = prepare(checkout)
        val payload = button(methods, 1).get("payload").asString
        assertNull(checkout.callback(10, 99, payload, "foreign-user"))
        assertNull(checkout.callback(99, 20, payload, "foreign-chat"))
        val reply = checkout.callback(10, 20, payload, "onsite")!!
        val order = store.orders(from).single()
        assertFalse(order.IsPaid); assertFalse(order.IsCompleted); assertEquals("", order.Email)
        assertEquals("+79991234567", order.Phone); assertEquals(1, order.ServiceId)
        assertEquals(10L, order.ChatId); assertEquals(20L, order.UserId)
        assertEquals(56.123, order.AddressLatitude, 0.0); assertEquals(69.456, order.AddressLongitude, 0.0)
        assertEquals("ON_SITE", store.current(10, 20)!!.stage)
        assertTrue(order.PaymentId.startsWith("onsite-"))
        checkout = CheckoutService(config, OrderStore(path), null, gateway, api)
        assertEquals(reply, checkout.callback(10, 20, payload, "onsite"))
        assertNull(checkout.callback(10, 20, button(methods).get("payload").asString, "stale-online"))
        checkout.checkPendingPayments()
        checkout.paymentNotification(JsonParser.parseString("""{"type":"notification","event":"payment.succeeded","object":{"id":"${order.PaymentId}"}}""").asJsonObject)
        assertEquals(0, gateway.gets); assertEquals(0, gateway.creates)
        checkout.flushNotifications(); checkout.flushNotifications()
        val accepted = api.sent.single()
        assertTrue(accepted.get("text").asString.contains("взят в работу")); assertTrue(accepted.get("text").asString.contains("не оплачен"))
        assertEquals(1, store.orders(from).size)
        assertTrue(checkout.beginAgain(10, 20, button(accepted).get("payload").asString))
        val repeat = checkout.offerAgain(10, 20, "again")!!
        checkout.callback(10, 20, button(repeat).get("payload").asString, "repeat")
        assertEquals("PAYMENT_METHOD", store.current(10, 20)!!.stage)
        chooseOnline(checkout, "repeat-online")
        // A previous on-site order has no receipt email to reuse.
        assertEquals("EMAIL", store.current(10, 20)!!.stage)
        checkout.text(10, 20, "new@example.ru", "repeat-email")
        assertEquals(1, gateway.creates); assertEquals("new@example.ru", gateway.email)
    }

    @Test fun `on site choice remains available without cashier and is not converted into demo payment`() {
        val store = OrderStore(Files.createTempDirectory("onsite-no-cashier-").resolve("orders.sqlite"))
        val checkout = CheckoutService(config, store, null, null, null)
        val methods = prepare(checkout)
        val reply = checkout.callback(10, 20, button(methods, 1).get("payload").asString, "onsite")!!
        assertFalse(reply.toString().contains("здесь будет ссылка"))
        assertFalse(store.orders(from).single().IsPaid)
    }

    @Test fun `orders api includes on site orders with unpaid status and online orders remain paid`() {
        val directory = Files.createTempDirectory("onsite-api-"); val path = directory.resolve("bot.json")
        Files.writeString(path, MaxBotConfigLoader.serialize(config))
        val app = OrderApplication(directory.resolve("orders.sqlite")) { null }
        val sid = "onsite-orders-sid-0123456789-abcdefghijk"
        val web = WebService(path, editorSid = sid, port = 0, orders = app)
        try {
            web.start(); val checkout = requireNotNull(app.checkout)
            val methods = prepare(checkout)
            checkout.callback(10, 20, button(methods, 1).get("payload").asString, "onsite")
            val paid = CheckoutDraft(chatId = 11, userId = 21, serviceName = "Услуга онлайн", price = "100.00", phone = "+79991234567",
                email = "receipt@example.ru", address = GeoPoint(56.1, 69.4).asAddress())
            app.store.save(paid); app.store.recordPaid(paid, "payment-paid", JsonObject())
            val response = HttpClient.newHttpClient().send(HttpRequest.newBuilder(URI("http://127.0.0.1:${web.boundPort}/api/orders?from=2020-01-01"))
                .header("X-Editor-Sid", sid).GET().build(), HttpResponse.BodyHandlers.ofString())
            assertEquals(200, response.statusCode())
            val records = JsonParser.parseString(response.body()).asJsonObject.getAsJsonArray("orders")
            assertEquals(listOf(false, true), records.map { it.asJsonObject.get("IsPaid").asBoolean })
        } finally { web.close(); app.close() }
    }
}
