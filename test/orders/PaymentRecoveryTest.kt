package orders

import bot.*
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.nio.file.Files
import java.time.*
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class PaymentRecoveryTest {
    private val config = MaxBotConfig(listOf(BotStepConfig(1, listOf(ChatItem(ChatItemType.Text, "Меню")))))
    private val start = Instant.parse("2026-12-21T10:00:00Z")
    private class Time(var now: Instant) : Clock() {
        override fun instant() = now
        override fun getZone(): ZoneId = ZoneId.of("Europe/Moscow")
        override fun withZone(zone: ZoneId): Clock = Clock.fixed(now, zone)
        fun advance(seconds: Long) { now = now.plusSeconds(seconds) }
    }
    private class Gateway(draft: CheckoutDraft) : PaymentGateway {
        var value = Payment("payment-1", "pending", false, draft.price, "RUB", draft.id, "https://payment.example/pay")
        var gets = 0
        var creates = 0
        var failure = false
        override fun get(id: String): Payment { gets++; if (failure) throw IOException("offline"); return value }
        override fun create(draft: CheckoutDraft): Payment {
            creates++
            return value.copy(id = "payment-new", checkoutId = draft.id)
        }
    }
    private fun draft() = CheckoutDraft(chatId = 10, userId = 20, serviceName = "Услуга", price = "1500.50",
        stage = "AWAITING_PAYMENT", address = FormattedAddress("Адрес", latitude = 56.1, longitude = 69.4),
        email = "client@example.ru", phone = "+79991234567", paymentId = "payment-1", paymentUrl = "https://payment.example/pay",
        paymentCreatedAt = start.minusSeconds(30).toString(), paymentIssuedAt = start.toString(), createdAt = start.minusSeconds(60).toString())
    private fun notification() = JsonParser.parseString("""{"type":"notification","event":"payment.succeeded","object":{"id":"payment-1"}}""").asJsonObject
    private fun rows(body: JsonObject) = body.getAsJsonArray("attachments")[0].asJsonObject.getAsJsonObject("payload").getAsJsonArray("buttons")

    @Test fun `payment recovered at eleven minutes survives restart and webhook does not duplicate order`() {
        val path = Files.createTempDirectory("payment-recovery-").resolve("orders.sqlite")
        val store = OrderStore(path); val draft = draft(); val time = Time(start); val gateway = Gateway(draft)
        store.transition(draft, "invoice", JsonObject())
        var service = CheckoutService(config, store, null, gateway, null, time)
        time.advance(659); service.checkPendingPayments(); assertEquals(0, gateway.gets)
        gateway.value = gateway.value.copy(status = "succeeded", paid = true)
        service = CheckoutService(config, OrderStore(path), null, gateway, null, time)
        time.advance(1); service.checkPendingPayments()
        assertEquals(1, gateway.gets)
        val order = OrderStore(path).orders(LocalDate.parse("2020-01-01")).single()
        assertEquals(draft.createdAt, order.CreateDateTime); assertEquals(draft.email, order.Email)
        assertEquals("PAID", store.draft(draft.id)!!.stage)
        assertTrue(store.notifications().single().body.get("text").asString.contains("взят в работу"))
        service.paymentNotification(notification()); service.checkPendingPayments()
        assertEquals(1, gateway.gets); assertEquals(1, store.notifications().size)
        assertEquals(1, store.orders(LocalDate.parse("2020-01-01")).size)
    }

    @Test fun `unpaid reminder sent once has existing payment link and menu then late payment is accepted`() {
        val path = Files.createTempDirectory("payment-pending-").resolve("orders.sqlite")
        val store = OrderStore(path); val draft = draft(); val time = Time(start); val gateway = Gateway(draft)
        store.transition(draft, "invoice", JsonObject())
        var service = CheckoutService(config, store, null, gateway, null, time)
        time.advance(660); service.checkPendingPayments()
        val reminder = store.notifications().single()
        assertTrue(reminder.body.get("text").asString.contains("не оплачен"))
        val buttons = rows(reminder.body); assertEquals(2, buttons.size())
        val pay = buttons[0].asJsonArray[0].asJsonObject
        assertEquals("Оплатить", pay.get("text").asString); assertEquals(draft.paymentUrl, pay.get("url").asString)
        val menu = buttons[1].asJsonArray[0].asJsonObject
        assertEquals("В главное меню", menu.get("text").asString)
        assertTrue(service.callback(10, 20, "order:pay:${draft.id}:${draft.nonce}", "pay-link")!!.toString().contains(draft.paymentUrl!!))
        assertEquals(0, gateway.creates)
        service = CheckoutService(config, OrderStore(path), null, gateway, null, time)
        time.advance(59); service.checkPendingPayments(); assertEquals(1, gateway.gets)
        time.advance(1); service.checkPendingPayments(); assertEquals(2, gateway.gets)
        assertEquals(1, store.notifications().size)
        assertTrue(service.beginAgain(10, 20, menu.get("payload").asString)); assertNull(store.current(10, 20))
        gateway.value = gateway.value.copy(status = "succeeded", paid = true)
        time.advance(60); service.checkPendingPayments()
        assertEquals(1, store.orders(LocalDate.parse("2020-01-01")).size)
        // A queued stale reminder must not be delivered after success.
        assertEquals("payment-1", store.notifications().single().paymentId)
        service.paymentNotification(notification()); assertEquals(1, store.notifications().size)
    }

    @Test fun `failed or mismatched checks retry without calling an unpaid payment paid`() {
        val store = OrderStore(Files.createTempDirectory("payment-failure-").resolve("orders.sqlite"))
        val draft = draft(); val time = Time(start); val gateway = Gateway(draft)
        store.save(draft); val service = CheckoutService(config, store, null, gateway, null, time)
        time.advance(660); gateway.failure = true; service.checkPendingPayments()
        assertTrue(store.notifications().isEmpty()); assertEquals("AWAITING_PAYMENT", store.draft(draft.id)!!.stage)
        gateway.failure = false; gateway.value = gateway.value.copy(status = "succeeded", paid = true, amount = "1.00")
        time.advance(60); service.checkPendingPayments(); assertTrue(store.notifications().isEmpty())
        gateway.value = gateway.value.copy(amount = draft.price, checkoutId = "foreign")
        time.advance(60); service.checkPendingPayments(); assertTrue(store.notifications().isEmpty())
        gateway.value = gateway.value.copy(checkoutId = draft.id, currency = "USD")
        time.advance(60); service.checkPendingPayments(); assertTrue(store.notifications().isEmpty())
        gateway.value = gateway.value.copy(currency = "RUB", status = "waiting_for_capture", paid = true)
        time.advance(60); service.checkPendingPayments()
        assertTrue(store.orders(LocalDate.parse("2020-01-01")).isEmpty())
        assertEquals(1, store.notifications().size)
        gateway.value = gateway.value.copy(status = "succeeded", paid = true)
        time.advance(60); service.checkPendingPayments()
        assertEquals(1, store.orders(LocalDate.parse("2020-01-01")).size)
        assertEquals("payment-1", store.notifications().single().paymentId)
    }

    @Test fun `webhook received before deadline avoids polling and legacy drafts use persisted start time`() {
        val store = OrderStore(Files.createTempDirectory("payment-webhook-first-").resolve("orders.sqlite"))
        val draft = draft().copy(paymentIssuedAt = null); val time = Time(start); val gateway = Gateway(draft)
        store.save(draft); val service = CheckoutService(config, store, null, gateway, null, time)
        gateway.value = gateway.value.copy(status = "succeeded", paid = true)
        service.paymentNotification(notification()); assertEquals(1, gateway.gets)
        time.advance(660); service.checkPendingPayments(); assertEquals(1, gateway.gets)
        val otherStore = OrderStore(Files.createTempDirectory("payment-legacy-").resolve("orders.sqlite"))
        otherStore.save(draft)
        CheckoutService(config, otherStore, null, gateway, null, time).checkPendingPayments()
        assertEquals(2, gateway.gets); assertEquals("PAID", otherStore.draft(draft.id)!!.stage)
    }

    @Test fun `canceled payment reminder allows a new invoice with a fresh deadline`() {
        val store = OrderStore(Files.createTempDirectory("payment-canceled-").resolve("orders.sqlite"))
        val draft = draft(); val time = Time(start); val gateway = Gateway(draft)
        store.transition(draft, "invoice", JsonObject()); val service = CheckoutService(config, store, null, gateway, null, time)
        gateway.value = gateway.value.copy(status = "canceled")
        time.advance(660); service.checkPendingPayments()
        assertEquals("CANCELED", store.draft(draft.id)!!.stage)
        val pay = rows(store.notifications().single().body)[0].asJsonArray[0].asJsonObject.get("payload").asString
        gateway.value = gateway.value.copy(status = "pending")
        service.callback(10, 20, pay, "new-invoice")
        val next = store.current(10, 20)!!
        assertEquals(1, gateway.creates); assertEquals("payment-new", next.paymentId)
        assertNotEquals(draft.paymentAttempt, next.paymentAttempt)
        assertEquals(time.instant().toString(), next.paymentIssuedAt); assertFalse(next.paymentReminderSent)
        time.advance(659); service.checkPendingPayments(); assertEquals(1, gateway.gets)
    }

    @Test fun `slow polling does not block conversation and stale result cannot undo webhook payment`() {
        val store = OrderStore(Files.createTempDirectory("payment-concurrent-").resolve("orders.sqlite"))
        val draft = draft(); val time = Time(start.plusSeconds(660))
        val entered = CountDownLatch(1); val release = CountDownLatch(1); val calls = AtomicInteger()
        val gateway = object : PaymentGateway {
            override fun create(draft: CheckoutDraft): Payment = throw AssertionError("No new charge")
            override fun get(id: String): Payment {
                if (calls.incrementAndGet() == 1) {
                    entered.countDown()
                    check(release.await(5, TimeUnit.SECONDS))
                    return Payment(id, "pending", false, draft.price, "RUB", draft.id)
                }
                return Payment(id, "succeeded", true, draft.price, "RUB", draft.id)
            }
        }
        store.transition(draft, "invoice", JsonObject())
        val service = CheckoutService(config, store, null, gateway, null, time)
        val workers = Executors.newFixedThreadPool(2)
        try {
            val polling = workers.submit { service.checkPendingPayments() }
            assertTrue(entered.await(3, TimeUnit.SECONDS))
            workers.submit {
                assertTrue(service.beginAgain(10, 20, "order:menu:${draft.id}:${draft.nonce}"))
                service.paymentNotification(notification())
            }.get(3, TimeUnit.SECONDS)
            release.countDown(); polling.get(3, TimeUnit.SECONDS)
            assertEquals("PAID", store.draft(draft.id)!!.stage)
            assertEquals(1, store.orders(LocalDate.parse("2020-01-01")).size)
            assertEquals("payment-1", store.notifications().single().paymentId)
        } finally { release.countDown(); workers.shutdownNow() }
    }
}
