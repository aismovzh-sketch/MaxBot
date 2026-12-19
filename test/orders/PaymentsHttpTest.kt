package orders

import bot.*
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.sun.net.httpserver.HttpServer
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.net.InetSocketAddress
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.time.LocalDate
import java.util.Base64
import web.WebService

class PaymentsHttpTest {
    @Test fun `provider request contains basic auth stable key and receipt while unsafe links fail`() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        var body: JsonObject? = null; var missingLink = false; var unsafeLink = false; var failure = false
        val draft = CheckoutDraft(chatId = 10, userId = 20, serviceName = "Уборка", price = "1500.50", email = "client@example.ru")
        server.createContext("/v3/payments") { exchange -> exchange.use {
            assertEquals("Basic " + Base64.getEncoder().encodeToString("shop:secret".toByteArray()), it.requestHeaders.getFirst("Authorization"))
            if (it.requestMethod == "POST") {
                assertEquals(draft.paymentAttempt, it.requestHeaders.getFirst("Idempotence-Key"))
                body = JsonParser.parseString(it.requestBody.readAllBytes().toString(Charsets.UTF_8)).asJsonObject
            }
            val link = if (missingLink) "" else ",\"confirmation\":{\"confirmation_url\":\"${if (unsafeLink) "http://unsafe.example" else "https://payment.example/pay"}\"}"
            val response = if (failure) "secret provider details" else """{"id":"payment-1","status":"pending","paid":false,"amount":{"value":"1500.50","currency":"RUB"},"metadata":{"checkout_id":"${draft.id}"}$link}"""
            val bytes = response.toByteArray(); it.sendResponseHeaders(if (failure) 401 else 200, bytes.size.toLong()); it.responseBody.write(bytes)
        } }
        server.start()
        try {
            val config = MaxBotConfig(listOf(BotStepConfig(1, listOf(ChatItem(ChatItemType.Text, "Привет")))),
                yooKassaShopId = "shop", yooKassaSecretKey = "secret", yooKassaReturnUrl = "https://example.ru/payment/return", yooKassaVatCode = 11)
            val client = YooKassaClient(config, "http://127.0.0.1:${server.address.port}/v3")
            assertEquals("payment-1", client.create(draft).id)
            val sent = body!!; assertTrue(sent.get("capture").asBoolean)
            assertEquals(draft.id, sent.getAsJsonObject("metadata").get("checkout_id").asString)
            val receipt = sent.getAsJsonObject("receipt")
            assertEquals(draft.email, receipt.getAsJsonObject("customer").get("email").asString)
            val item = receipt.getAsJsonArray("items")[0].asJsonObject
            assertEquals(11, item.get("vat_code").asInt); assertEquals("full_prepayment", item.get("payment_mode").asString)
            assertEquals("service", item.get("payment_subject").asString)
            assertEquals(draft.price, item.getAsJsonObject("amount").get("value").asString)
            assertEquals(draft.id, client.get("payment-1").checkoutId)
            missingLink = true; assertThrows(IOException::class.java) { client.create(draft) }
            missingLink = false; unsafeLink = true; assertThrows(IOException::class.java) { client.create(draft) }
            failure = true
            val error = assertThrows(IOException::class.java) { client.get("payment-1") }
            assertFalse(error.message!!.contains("secret"))
        } finally { server.stop(0) }
    }

    @Test fun `orders page and filtered api require sid and route uses coordinates`() {
        val folder = Files.createTempDirectory("orders-web-test-")
        val path = folder.resolve("bot.json")
        val config = MaxBotConfig(listOf(BotStepConfig(1, listOf(ChatItem(ChatItemType.Text, "Привет")))))
        Files.writeString(path, MaxBotConfigLoader.serialize(config))
        val orders = OrderApplication(folder.resolve("orders.sqlite")) { null }
        val sid = "orders-test-sid-0123456789-abcdefghijk"
        val web = WebService(path, editorSid = sid, port = 0, orders = orders)
        val draft = CheckoutDraft(chatId = 10, userId = 20, serviceName = "Уборка", price = "50.00", stage = "PAID",
            address = FormattedAddress("Москва, дом 1", latitude = 55.76, longitude = 37.61), email = "a@example.ru", phone = "+79991234567", serviceDate = "2026-12-20")
        orders.store.save(draft)
        orders.store.recordPaid(draft, "paid-1", JsonObject())
        try {
            web.start(); val client = HttpClient.newHttpClient(); val base = "http://127.0.0.1:${web.boundPort}"
            fun get(path: String, authorized: Boolean = false): HttpResponse<String> {
                val request = HttpRequest.newBuilder(URI(base + path))
                if (authorized) request.header("X-Editor-Sid", sid)
                return client.send(request.GET().build(), HttpResponse.BodyHandlers.ofString())
            }
            assertEquals(403, get("/orders").statusCode())
            assertEquals(200, get("/orders?sid=$sid").statusCode())
            assertEquals(403, get("/api/orders?date=2026-12-20").statusCode())
            assertEquals(400, get("/api/orders?date=2026-12-20&date=2026-12-21", true).statusCode())
            assertEquals(400, get("/api/orders?date=2026-02-31", true).statusCode())
            val result = get("/api/orders?date=2026-12-20", true)
            assertEquals(200, result.statusCode())
            val json = JsonParser.parseString(result.body()).asJsonObject
            assertEquals(1, json.getAsJsonArray("orders").size())
            assertTrue(json.get("navigatorUrl").asString.contains("lat_to=55.76"))
            assertTrue(json.get("navigatorUrl").asString.contains("lon_to=37.61"))
            assertTrue(JsonParser.parseString(get("/api/orders?date=2026-12-21", true).body()).asJsonObject.getAsJsonArray("orders").isEmpty)
            assertEquals(200, get("/payment/return").statusCode())
            // Unrelated provider notifications are accepted without editor credentials.
            val callback = client.send(HttpRequest.newBuilder(URI("$base/yookassa/webhook"))
                .POST(HttpRequest.BodyPublishers.ofString("""{"type":"notification","event":"refund.succeeded"}""")).build(), HttpResponse.BodyHandlers.ofString())
            assertEquals(200, callback.statusCode())
        } finally { web.close(); orders.close() }
    }

    @Test fun `navigator route includes intermediate stops in displayed order`() {
        fun order(id: Long, lat: Double, lon: Double) = OrderRecord(id, "Услуга", "10.00", "+79991234567", "2026-12-20", "now", "Адрес", lat, lon, "a@b.ru", "p$id")
        val records = listOf(order(1, 55.1, 37.1), order(2, 55.2, 37.2), order(3, 55.3, 37.3))
        val route = NavigatorRoutes.navigator(records)!!
        assertTrue(route.contains("lat_via_0=55.1")); assertTrue(route.contains("lat_via_1=55.2"))
        assertTrue(route.contains("lat_to=55.3")); assertTrue(NavigatorRoutes.maps(records)!!.contains("rtext="))
        assertNull(NavigatorRoutes.navigator(emptyList()))
    }

    @Test fun `public payment webhook checks gateway and repeated calls insert one order`() {
        val folder = Files.createTempDirectory("paid-webhook-test-")
        val path = folder.resolve("bot.json")
        val config = MaxBotConfig(listOf(BotStepConfig(1, listOf(ChatItem(ChatItemType.Text, "Привет")))))
        Files.writeString(path, MaxBotConfigLoader.serialize(config))
        val draft = CheckoutDraft(chatId = 10, userId = 20, serviceName = "Уборка", price = "50.00", stage = "AWAITING_PAYMENT",
            address = FormattedAddress("Москва, дом 1", latitude = 55.76, longitude = 37.61), email = "a@example.ru",
            phone = "+79991234567", serviceDate = "2026-12-20", paymentId = "paid-1")
        var verified = 0; var offline = true
        val orders = OrderApplication(folder.resolve("orders.sqlite"), gatewayFactory = { object : PaymentGateway {
            override fun create(draft: CheckoutDraft): Payment = throw AssertionError("Webhook must not create payment")
            override fun get(id: String): Payment {
                verified++
                if (offline) throw IOException("provider unavailable")
                return Payment(id, "succeeded", true, "50.00", "RUB", draft.id)
            }
        } }) { null }
        orders.store.save(draft)
        val web = WebService(path, editorSid = "orders-test-sid-0123456789-abcdefghijk", port = 0, orders = orders)
        try {
            web.start(); val client = HttpClient.newHttpClient()
            fun notify(): Int = client.send(HttpRequest.newBuilder(URI("http://127.0.0.1:${web.boundPort}/yookassa/webhook"))
                .POST(HttpRequest.BodyPublishers.ofString("""{"type":"notification","event":"payment.succeeded","object":{"id":"paid-1"}}"""))
                .build(), HttpResponse.BodyHandlers.ofString()).statusCode()
            assertEquals(502, notify()); assertTrue(orders.store.orders(LocalDate.parse("2026-12-20")).isEmpty())
            offline = false
            assertEquals(200, notify()); assertEquals(200, notify())
            assertEquals(2, verified)
            assertEquals(1, orders.store.orders(LocalDate.parse("2026-12-20")).size)
            assertEquals(1, orders.store.notifications().size)
        } finally { web.close(); orders.close() }
    }
}
