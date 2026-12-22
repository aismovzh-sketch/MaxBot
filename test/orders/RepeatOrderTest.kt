package orders

import bot.*
import com.google.gson.Gson
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.math.BigDecimal
import java.nio.file.Files
import java.nio.file.Path
import java.sql.DriverManager
import java.time.LocalDate

class RepeatOrderTest {
    private val config = MaxBotConfig(listOf(BotStepConfig(1, listOf(ChatItem(ChatItemType.Text, "Выберите услугу"),
        ChatItem(ChatItemType.Button, "Уборка", serviceId = 1)))), city = "Москва", services = listOf(Service(1, "Уборка", BigDecimal("2500.00"))))
    private val address = FormattedAddress("г Москва, ул Тверская, д 10", latitude = 55.76, longitude = 37.61)
    private val normalizer = AddressNormalizer { throw AssertionError("Saved address must not be looked up again") }
    private val gateway = object : PaymentGateway {
        override fun create(draft: CheckoutDraft) = Payment("new-payment", "pending", false, draft.price, "RUB", draft.id, "https://payment.example/pay")
        override fun get(id: String): Payment = throw AssertionError("No payment verification expected yet")
    }
    private fun path() = Files.createTempDirectory("repeat-order-test-").resolve("orders.sqlite")
    private fun paid(db: OrderStore, payment: String, chat: Long = 10, user: Long = 20, serviceId: Int? = 1): CheckoutDraft {
        val draft = CheckoutDraft(chatId = chat, userId = user, serviceId = serviceId, serviceName = "Старая услуга", price = "1500.00",
            stage = "PAID", address = address, email = "old@example.ru", phone = "+79991234567", paymentId = payment)
        db.transition(draft, "paid-$payment", JsonObject()); db.recordPaid(draft, payment, JsonObject())
        return draft
    }
    private fun button(body: JsonObject, row: Int = 0): String = body.getAsJsonArray("attachments")[0].asJsonObject.getAsJsonObject("payload")
        .getAsJsonArray("buttons")[row].asJsonArray[0].asJsonObject.get("payload").asString
    private fun updateTime(path: Path, payment: String, time: String) {
        DriverManager.getConnection("jdbc:sqlite:${path.toAbsolutePath()}").use { db -> db.prepareStatement("UPDATE Orders SET CreateDateTime=? WHERE PaymentId=?").use {
            it.setString(1, time); it.setString(2, payment); it.executeUpdate()
        } }
    }

    @Test fun `latest order uses creation time and isolates both customer and chat`() {
        val path = path(); val db = OrderStore(path)
        paid(db, "old"); updateTime(path, "old", "2026-12-19T10:00:00Z")
        paid(db, "latest"); updateTime(path, "latest", "2026-12-19T10:00:00.100Z")
        paid(db, "foreign-user", user = 99); updateTime(path, "foreign-user", "2027-01-01T00:00:00Z")
        paid(db, "foreign-chat", chat = 99); updateTime(path, "foreign-chat", "2027-01-01T00:00:00Z")
        assertEquals("latest", db.latestOrder(10, 20)!!.PaymentId)
        assertNull(db.latestOrder(10, 100))
        assertEquals("foreign-user", db.latestOrder(10, 99)!!.PaymentId)
        assertEquals("foreign-chat", OrderStore(path).latestOrder(99, 20)!!.PaymentId)
    }

    @Test fun `repeat proposes current service price and saved address then pays with saved contacts`() {
        val path = path(); val db = OrderStore(path); paid(db, "old")
        val checkout = CheckoutService(config, db, normalizer, gateway, null)
        val offer = checkout.offerAgain(10, 20, "offer")!!
        assertTrue(offer.get("text").asString.contains("2500.00")); assertTrue(offer.get("text").asString.contains(address.formatted))
        assertEquals("REORDER_CONFIRM", db.current(10, 20)!!.stage)
        val restored = CheckoutService(config, OrderStore(path), normalizer, gateway, null)
        assertEquals(offer, restored.offerAgain(10, 20, "offer"))
        val repeat = button(offer)
        assertNull(restored.callback(10, 99, repeat, "foreign"))
        val methods = restored.callback(10, 20, repeat, "repeat")!!
        assertTrue(methods.toString().contains("Оплатить онлайн"))
        assertEquals(methods, restored.callback(10, 20, repeat, "repeat"))
        assertNull(restored.callback(10, 20, repeat, "stale"))
        assertTrue(chooseOnline(restored).toString().contains("https://payment.example/pay"))
        val draft = db.current(10, 20)!!
        assertEquals(1, draft.serviceId); assertEquals("Уборка", draft.serviceName); assertEquals(address, draft.address)
        assertEquals("old@example.ru", draft.email); assertEquals("+79991234567", draft.phone)
        assertEquals("new-payment", draft.paymentId)
        assertEquals("AWAITING_PAYMENT", db.current(10, 20)!!.stage)
        assertEquals("2500.00", db.current(10, 20)!!.price)
        assertEquals(1, db.orders(LocalDate.parse("2020-01-01")).size)
    }

    @Test fun `ordinary choice after repeat menu requests new contacts`() {
        val db = OrderStore(path()); paid(db, "old")
        val checkout = CheckoutService(config, db, normalizer, gateway, null)
        val offer = checkout.offerAgain(10, 20, "offer")!!
        assertTrue(checkout.beginAgain(10, 20, button(offer, 1)))
        checkout.select(10, 20, config.services.first(), "ordinary")
        assertEquals("", db.current(10, 20)!!.email); assertEquals("", db.current(10, 20)!!.phone)
        val candidate = checkout.location(10, 20, GeoPoint(55.76, 37.61), "location")!!
        assertTrue(checkout.callback(10, 20, button(candidate), "confirm")!!.get("text").asString.contains("телефона"))
        assertEquals("PHONE", db.current(10, 20)!!.stage)
        checkout.text(10, 20, "+79997654321", "phone")
        chooseOnline(checkout); checkout.text(10, 20, "new@example.ru", "email")
        assertEquals("AWAITING_PAYMENT", db.current(10, 20)!!.stage)
        assertEquals("new@example.ru", db.current(10, 20)!!.email); assertEquals("+79997654321", db.current(10, 20)!!.phone)
    }

    @Test fun `missing historical service or removed service falls back to ordinary selection`() {
        val db = OrderStore(path()); paid(db, "legacy", serviceId = null)
        val checkout = CheckoutService(config, db, normalizer, gateway, null)
        assertNull(checkout.offerAgain(10, 20, "offer"))
        paid(db, "removed", serviceId = 999)
        assertNull(checkout.offerAgain(10, 20, "removed-offer"))
        assertNull(checkout.offerAgain(11, 20, "other-chat"))
    }

    @Test fun `old paid button offers latest order and menu works after failure and bot restart`() {
        val path = path(); val db = OrderStore(path); val old = paid(db, "old")
        updateTime(path, "old", "2025-01-01T00:00:00Z")
        val latest = paid(db, "latest").copy(address = address.copy(formatted = "г Москва, ул Другая, д 1"))
        // The newer order has a different saved address; ordinary selection must stay available.
        DriverManager.getConnection("jdbc:sqlite:${path.toAbsolutePath()}").use { c -> c.prepareStatement("UPDATE Orders SET Address=? WHERE PaymentId='latest'").use {
            it.setString(1, latest.address!!.formatted); it.executeUpdate()
        } }
        val api = RecordingApi()
        fun checkout() = CheckoutService(config, OrderStore(path), normalizer, gateway, api)
        fun click(id: String, payload: String) = JsonParser.parseString("""{"update_type":"message_callback","callback":{"callback_id":"$id","payload":"$payload","user":{"user_id":20}},"message":{"recipient":{"chat_id":10,"chat_type":"dialog"}}}""").asJsonObject
        var bot = MaxBot(config, api, checkout = checkout())
        val again = click("again", "order:again:${old.id}:${old.nonce}")
        bot.handle(again)
        val offerId = db.current(10, 20)!!.id
        bot = MaxBot(config, api, checkout = checkout()); bot.handle(again)
        assertEquals(offerId, db.current(10, 20)!!.id)
        val offer = api.answers.last().first!!
        assertTrue(offer.get("text").asString.contains("ул Другая"))
        bot.handle(click("menu", button(offer, 1)))
        assertNull(db.current(10, 20))
        assertTrue(api.answers.last().first!!.get("text").asString.contains("Выберите услугу"))
    }

    @Test fun `old database is migrated without losing orders and identities recovered from drafts`() {
        val path = path(); Class.forName("org.sqlite.JDBC")
        val legacy = CheckoutDraft(chatId = 10, userId = 20, serviceName = "Уборка", price = "1500.00")
        DriverManager.getConnection("jdbc:sqlite:${path.toAbsolutePath()}").use { db ->
            db.createStatement().use { s ->
                s.execute("""CREATE TABLE Orders (Id INTEGER PRIMARY KEY AUTOINCREMENT,ServiceName TEXT NOT NULL,Price TEXT NOT NULL,Phone TEXT NOT NULL,
                    ServiceDate TEXT NOT NULL,CreateDateTime TEXT NOT NULL,Address TEXT NOT NULL,AddressLatitude REAL NOT NULL,AddressLongitude REAL NOT NULL,
                    Email TEXT NOT NULL,PaymentId TEXT NOT NULL UNIQUE,CheckoutId TEXT NOT NULL UNIQUE)""")
                s.execute("CREATE TABLE CheckoutDrafts (Id TEXT PRIMARY KEY,ChatId INTEGER NOT NULL,UserId INTEGER NOT NULL,Status TEXT NOT NULL,PaymentId TEXT,Json TEXT NOT NULL)")
            }
            db.prepareStatement("INSERT INTO CheckoutDrafts VALUES(?,10,20,'PAID','legacy',?)").use {
                it.setString(1, legacy.id); it.setString(2, Gson().toJson(legacy)); it.executeUpdate()
            }
            db.prepareStatement("INSERT INTO Orders VALUES(1,'Уборка','1500.00','+79991234567','2026-12-20','2026-12-19T10:00:00Z','Старый адрес',55.76,37.61,'old@example.ru','legacy',?)").use {
                it.setString(1, legacy.id); it.executeUpdate()
            }
        }
        val restored = OrderStore(path).latestOrder(10, 20)!!
        assertEquals(1L, restored.Id); assertEquals("1500.00", restored.Price); assertEquals("Старый адрес", restored.Address)
        assertEquals(10L, restored.ChatId); assertEquals(20L, restored.UserId); assertNull(restored.ServiceId)
        assertEquals("old@example.ru", restored.Email); assertFalse(restored.IsCompleted); assertTrue(restored.IsPaid)
        assertEquals("2026-12-19T10:00:00Z", restored.CreateDateTime)
        DriverManager.getConnection("jdbc:sqlite:${path.toAbsolutePath()}").use { db -> db.createStatement().use { s ->
            s.executeQuery("PRAGMA table_info(Orders)").use { rs ->
                val columns = buildSet { while (rs.next()) add(rs.getString("name")) }
                assertFalse(columns.contains("ServiceDate")); assertTrue(columns.contains("IsCompleted"))
            }
        } }
        assertEquals(restored, OrderStore(path).latestOrder(10, 20))
    }
}
