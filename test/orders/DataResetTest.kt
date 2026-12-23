package orders

import bot.*
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files
import java.nio.file.Path
import java.sql.DriverManager
import java.time.*
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class DataResetTest {
    private val config=MaxBotConfig(listOf(BotStepConfig(1,listOf(ChatItem(ChatItemType.Text,"Главное меню"),ChatItem(ChatItemType.Button,"Далее",nextStepId=2))),
        BotStepConfig(2,listOf(ChatItem(ChatItemType.Text,"Следующий шаг")))))
    private fun draft()=CheckoutDraft(chatId=10,userId=20,serviceId=1,serviceName="Услуга",price="100.00",phone="+79991234567",email="a@b.ru",address=GeoPoint(56.1,69.4).asAddress())
    private fun seed(store:OrderStore) {
        val draft=draft();store.transition(draft,"event",JsonObject());store.markDelivered("event")
        store.recordPaid(draft,"payment",JsonObject())
    }
    private fun counts(path:Path)=DriverManager.getConnection("jdbc:sqlite:${path.toAbsolutePath()}").use { db ->
        val tables=db.createStatement().use { it.executeQuery("SELECT name FROM sqlite_schema WHERE type='table' AND name NOT GLOB 'sqlite_*'").use { rs -> buildList { while(rs.next()) add(rs.getString(1)) } } }
        tables.associateWith { name -> db.createStatement().use { it.executeQuery("SELECT COUNT(*) FROM \"${name.replace("\"","\"\"")}\"").use { rs ->rs.next();rs.getLong(1) } } }
    }

    @Test fun `reset empties every table and counters while keeping schema usable`() {
        val path=Files.createTempDirectory("reset-store-").resolve("orders.sqlite");val store=OrderStore(path);seed(store)
        DriverManager.getConnection("jdbc:sqlite:${path.toAbsolutePath()}").use { db ->db.createStatement().use {
            it.execute("CREATE TABLE AdditionalData(Id INTEGER PRIMARY KEY AUTOINCREMENT,Value TEXT)");it.execute("INSERT INTO AdditionalData(Value) VALUES('test')")
        } }
        val before=counts(path);assertTrue(before.values.all { it>0 })
        store.clearAllData();val after=counts(path)
        assertEquals(before.keys,after.keys);assertTrue(after.values.all { it==0L });assertNull(store.contact(20));assertNull(store.current(10,20))
        assertTrue(store.notifications().isEmpty());assertTrue(store.pendingPayments().isEmpty())
        seed(store)
        val order=store.orders(LocalDate.parse("2020-01-01")).single();assertEquals(1L,order.Id);assertEquals(1L,order.ContactId)
        DriverManager.getConnection("jdbc:sqlite:${path.toAbsolutePath()}").use { db ->db.createStatement().use { it.executeQuery("PRAGMA foreign_key_check").use { rs ->assertFalse(rs.next()) } } }
    }

    @Test fun `failed reset rolls back all previously deleted rows`() {
        val path=Files.createTempDirectory("reset-rollback-").resolve("orders.sqlite");val store=OrderStore(path);seed(store)
        DriverManager.getConnection("jdbc:sqlite:${path.toAbsolutePath()}").use { db ->db.createStatement().use {
            it.execute("CREATE TRIGGER BlockReset BEFORE DELETE ON Contacts BEGIN SELECT RAISE(ABORT,'blocked'); END")
        } }
        val before=counts(path)
        assertThrows(java.sql.SQLException::class.java) { store.clearAllData() }
        assertEquals(before,counts(path));assertNotNull(store.contact(20));assertNotNull(store.current(10,20))
    }

    @Test fun `reset drops in memory dialogs and processed message cache`() {
        val path=Files.createTempDirectory("reset-dialog-").resolve("orders.sqlite");val store=OrderStore(path);seed(store)
        val api=RecordingApi();val checkout=CheckoutService(config,store,null,null,api);val bot=MaxBot(config,api,checkout=checkout)
        val start=JsonParser.parseString("""{"update_type":"message_created","message":{"sender":{"user_id":20},"recipient":{"chat_id":10,"chat_type":"dialog"},"body":{"mid":"start","text":"/start"}}}""").asJsonObject
        bot.handle(start)
        val oldButton=api.messages.last().second.getAsJsonArray("attachments")[0].asJsonObject.getAsJsonObject("payload").getAsJsonArray("buttons")[0].asJsonArray[0].asJsonObject.get("payload").asString
        bot.clearAllData { checkout.clearAllData() }
        val click=JsonParser.parseString("""{"update_type":"message_callback","callback":{"callback_id":"old","payload":"$oldButton","user":{"user_id":20}},"message":{"recipient":{"chat_id":10,"chat_type":"dialog"}}}""").asJsonObject
        bot.handle(click);assertTrue(api.answers.last().first!!.get("text").asString.contains("Главное меню"))
        val size=api.messages.size;bot.handle(start);assertEquals(size+1,api.messages.size)
    }

    @Test fun `payment check finishing after reset cannot restore old order or notification`() {
        val path=Files.createTempDirectory("reset-payment-").resolve("orders.sqlite");val store=OrderStore(path)
        val time=Instant.parse("2026-12-23T10:00:00Z")
        val draft=draft().copy(stage="AWAITING_PAYMENT",paymentId="pending-payment",paymentIssuedAt=time.minusSeconds(720).toString())
        store.save(draft)
        val entered=CountDownLatch(1);val release=CountDownLatch(1)
        val gateway=object:PaymentGateway {
            override fun create(draft:CheckoutDraft):Payment=throw AssertionError("Not needed")
            override fun get(id:String):Payment { entered.countDown();check(release.await(5,TimeUnit.SECONDS));return Payment(id,"succeeded",true,draft.price,"RUB",draft.id) }
        }
        val checkout=CheckoutService(config,store,null,gateway,null,Clock.fixed(time,ZoneId.of("Europe/Moscow")))
        val worker=Executors.newSingleThreadExecutor()
        try {
            val pending=worker.submit { checkout.checkPendingPayments() }
            assertTrue(entered.await(3,TimeUnit.SECONDS));checkout.clearAllData();release.countDown();pending.get(3,TimeUnit.SECONDS)
            assertTrue(counts(path).values.all { it==0L })
            checkout.paymentNotification(JsonParser.parseString("""{"type":"notification","event":"payment.succeeded","object":{"id":"pending-payment","metadata":{"checkout_id":"${draft.id}"}}}""").asJsonObject)
            assertTrue(counts(path).values.all { it==0L })
        } finally { release.countDown();worker.shutdownNow() }
    }
}
