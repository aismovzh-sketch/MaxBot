package orders

import bot.*
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files
import java.sql.DriverManager
import java.time.LocalDate

class ContactsTest {
    private val config=MaxBotConfig(listOf(BotStepConfig(1,listOf(ChatItem(ChatItemType.Button,"Заказать",serviceId=1)))),
        botToken=CONTACT_TEST_TOKEN,services=listOf(Service(1,"Услуга","100.00".toBigDecimal())),geocodingProvider=GeocodingProvider.None)
    private fun button(body:JsonObject,index:Int=0)=body.getAsJsonArray("attachments")[0].asJsonObject.getAsJsonObject("payload")
        .getAsJsonArray("buttons")[index].asJsonArray[0].asJsonObject.get("payload").asString
    private class Gateway:PaymentGateway {
        var creates=0
        var email=""
        override fun create(draft:CheckoutDraft):Payment { creates++;email=draft.email;return Payment("pay-${draft.id}","pending",false,draft.price,"RUB",draft.id,"https://payment.example/pay") }
        override fun get(id:String):Payment=throw AssertionError("Not needed")
    }
    private fun address(checkout:CheckoutService,key:String="first",chat:Long=10):JsonObject {
        checkout.select(chat,20,config.services.first(),"$key-select")
        val candidate=checkout.location(chat,20,GeoPoint(56.1,69.4),"$key-point")!!
        return checkout.callback(chat,20,button(candidate),"$key-confirm")!!
    }

    @Test fun `verified contact binds phone to sender and invalid unsigned or foreign contacts are rejected`() {
        val body=contactBody()
        assertEquals("+79991234567",ContactAttachment.phone(body,20,CONTACT_TEST_TOKEN))
        val payload=body.getAsJsonArray("attachments")[0].asJsonObject.getAsJsonObject("payload")
        val digest=java.util.HexFormat.of().parseHex(payload.get("hash").asString)
        payload.addProperty("hash",java.util.Base64.getEncoder().encodeToString(digest))
        assertEquals("+79991234567",ContactAttachment.phone(body,20,CONTACT_TEST_TOKEN))
        assertThrows(RestartConversation::class.java) { ContactAttachment.phone(body,21,CONTACT_TEST_TOKEN) }
        payload.addProperty("vcf_info",payload.get("vcf_info").asString.replace("79991234567","79997654321"))
        assertThrows(RestartConversation::class.java) { ContactAttachment.phone(body,20,CONTACT_TEST_TOKEN) }
        val unsigned=contactBody();unsigned.getAsJsonArray("attachments")[0].asJsonObject.getAsJsonObject("payload").remove("hash")
        assertThrows(RestartConversation::class.java) { ContactAttachment.phone(unsigned,20,CONTACT_TEST_TOKEN) }
        assertThrows(RestartConversation::class.java) { ContactAttachment.phone(contactBody("123"),20,CONTACT_TEST_TOKEN) }
        assertThrows(RestartConversation::class.java) { ContactAttachment.phone(contactBody(),20,"other-token") }
    }

    @Test fun `contact and email persist before order and are reused for ordinary orders across chats and restarts`() {
        val path=Files.createTempDirectory("contacts-flow-").resolve("orders.sqlite")
        val db=OrderStore(path);val gateway=Gateway();var checkout=CheckoutService(config,db,null,gateway,null)
        val phone=address(checkout)
        assertTrue(phone.get("text").asString.contains("Для связи с вами нам требуется ваш номер телефона"))
        assertTrue(phone.toString().contains("request_contact"))
        assertTrue(phone.get("text").asString.contains("Нажмите «Поделиться контактом»"))
        assertEquals("Поделиться контактом",phone.getAsJsonArray("attachments")[0].asJsonObject.getAsJsonObject("payload")
            .getAsJsonArray("buttons")[0].asJsonArray[0].asJsonObject.get("text").asString)
        val reminder=checkout.text(10,20,"+79991234567","typed-phone")!!
        assertTrue(reminder.get("text").asString.contains("нажмите кнопку «Поделиться контактом»"))
        assertTrue(reminder.toString().contains("request_contact"))
        assertNull(db.contact(20));assertEquals("PHONE",db.current(10,20)!!.stage)
        val response=sharePhone(checkout)
        assertEquals(response,sharePhone(checkout));assertEquals("+79991234567",db.contact(20)!!.PhoneNumber)
        chooseOnline(checkout);assertEquals("EMAIL",db.current(10,20)!!.stage)
        checkout.text(10,20,"receipt@example.ru","email")
        assertEquals("receipt@example.ru",db.contact(20)!!.email);assertEquals(1,gateway.creates)
        assertTrue(db.orders(LocalDate.parse("2020-01-01")).isEmpty())
        checkout=CheckoutService(config,OrderStore(path),null,gateway,null)
        val again=address(checkout,"ordinary",chat=30)
        assertTrue(again.toString().contains("Оплатить онлайн"));assertFalse(again.toString().contains("request_contact"))
        checkout.callback(30,20,button(again),"ordinary-online")
        assertEquals("AWAITING_PAYMENT",db.current(30,20)!!.stage)
        assertEquals(2,gateway.creates);assertEquals("receipt@example.ru",gateway.email)
    }

    @Test fun `orders contain only contact reference with foreign key and share one contact`() {
        val path=Files.createTempDirectory("contacts-schema-").resolve("orders.sqlite")
        val db=OrderStore(path);val checkout=CheckoutService(config,db,null,null,null)
        address(checkout);val methods=sharePhone(checkout)
        checkout.callback(10,20,button(methods,1),"onsite")
        val more=address(checkout,"more");checkout.callback(10,20,button(more,1),"more-onsite")
        val records=db.orders(LocalDate.parse("2020-01-01"))
        assertEquals(2,records.size);assertEquals(records[0].ContactId,records[1].ContactId)
        assertTrue(records.all { !it.IsPaid && it.Phone=="+79991234567" && it.Email.isEmpty() })
        DriverManager.getConnection("jdbc:sqlite:${path.toAbsolutePath()}").use { sql -> sql.createStatement().use { s ->
            s.executeQuery("PRAGMA table_info(Orders)").use { rs ->
                val fields=buildSet { while(rs.next()) add(rs.getString("name")) }
                assertFalse(fields.contains("Phone"));assertFalse(fields.contains("Email"));assertTrue(fields.contains("ContactId"))
            }
            s.executeQuery("SELECT COUNT(*) FROM Contacts").use { rs ->rs.next();assertEquals(1,rs.getInt(1)) }
            s.executeQuery("PRAGMA foreign_key_check").use { rs ->assertFalse(rs.next()) }
        } }
    }

    @Test fun `legacy migration merges known users keeps latest nonempty fields and preserves unknown identities`() {
        val path=Files.createTempDirectory("contacts-legacy-").resolve("orders.sqlite")
        Class.forName("org.sqlite.JDBC")
        DriverManager.getConnection("jdbc:sqlite:${path.toAbsolutePath()}").use { db ->db.createStatement().use { s ->
            s.execute("""CREATE TABLE Orders(Id INTEGER PRIMARY KEY AUTOINCREMENT,ServiceName TEXT NOT NULL,Price TEXT NOT NULL,
                Phone TEXT NOT NULL,Email TEXT NOT NULL,CreateDateTime TEXT NOT NULL,Address TEXT NOT NULL,AddressLatitude REAL NOT NULL,AddressLongitude REAL NOT NULL,
                PaymentId TEXT NOT NULL UNIQUE,CheckoutId TEXT NOT NULL UNIQUE,UserId INTEGER,ChatId INTEGER,ServiceId INTEGER)""")
            s.execute("INSERT INTO Orders VALUES(1,'Услуга','100.00','+79991111111','receipt@example.ru','2026-12-01T10:00:00Z','Адрес',56.1,69.4,'p1','d1',20,10,1)")
            s.execute("INSERT INTO Orders VALUES(2,'Услуга','100.00','+79992222222','','2026-12-02T10:00:00Z','Адрес',56.1,69.4,'p2','d2',20,10,1)")
            s.execute("INSERT INTO Orders VALUES(3,'Услуга','100.00','+79991111111','anonymous@example.ru','2026-12-03T10:00:00Z','Адрес',56.1,69.4,'p3','d3',NULL,NULL,1)")
            s.execute("INSERT INTO Orders VALUES(4,'Услуга','100.00','+79991111111','another@example.ru','2026-12-04T10:00:00Z','Адрес',56.1,69.4,'p4','d4',NULL,NULL,1)")
        } }
        val db=OrderStore(path);val records=db.orders(LocalDate.parse("2020-01-01"))
        assertEquals(4,records.size);assertEquals("+79992222222",db.contact(20)!!.PhoneNumber);assertEquals("receipt@example.ru",db.contact(20)!!.email)
        assertEquals(records[0].ContactId,records[1].ContactId);assertNotEquals(records[2].ContactId,records[3].ContactId)
        assertEquals("anonymous@example.ru",records[2].Email);assertTrue(records.all { it.IsPaid })
        assertEquals(records,OrderStore(path).orders(LocalDate.parse("2020-01-01")))
    }

    @Test fun `webhook processes contact attachment without text through MaxBot`() {
        val db=OrderStore(Files.createTempDirectory("contact-webhook-").resolve("orders.sqlite"))
        val api=RecordingApi();val checkout=CheckoutService(config,db,null,null,api)
        address(checkout)
        val bot=MaxBot(config,api,checkout=checkout)
        val update=JsonParser.parseString("""{"update_type":"message_created","message":{"sender":{"user_id":20},"recipient":{"chat_id":10,"chat_type":"dialog"},"body":{"mid":"contact-message","text":null}}}""").asJsonObject
        update.getAsJsonObject("message").getAsJsonObject("body").add("attachments",contactBody().get("attachments"))
        bot.handle(update);bot.handle(update)
        assertEquals("PAYMENT_METHOD",db.current(10,20)!!.stage);assertEquals("+79991234567",db.contact(20)!!.PhoneNumber)
        assertEquals(1,api.messages.size)
    }
}
