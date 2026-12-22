package bot

import com.google.gson.JsonObject
import org.junit.Assert.*
import org.junit.Test
import orders.CheckoutService
import orders.OrderStore
import orders.CheckoutDraft
import orders.Payment
import orders.PaymentGateway
import java.nio.file.Files
import java.time.LocalDate

class ServiceAreaTest {
    private val zone = ServiceAreaConfig(true, 56.12, 69.46, 1000)
    private val config = MaxBotConfig(listOf(BotStepConfig(1, listOf(ChatItem(ChatItemType.Address, "Введите адрес", nextStepId = 2))),
        BotStepConfig(2, listOf(ChatItem(ChatItemType.Text, "Дальше")))), city = "Ишим", geocodingProvider = GeocodingProvider.None,
        botToken=orders.CONTACT_TEST_TOKEN, services = listOf(Service(1, "Услуга", "100.00".toBigDecimal())), serviceArea = zone)
    private fun store() = OrderStore(Files.createTempDirectory("service-area-").resolve("orders.sqlite"))
    private fun button(body: JsonObject, row: Int = 0) = body.getAsJsonArray("attachments")[0].asJsonObject.getAsJsonObject("payload")
        .getAsJsonArray("buttons")[row].asJsonArray[0].asJsonObject.get("payload").asString
    private class Gateway : PaymentGateway {
        var creates = 0
        var gets = 0
        lateinit var payment: Payment
        override fun create(draft: CheckoutDraft): Payment { creates++; throw AssertionError("Outside zone must not create invoices") }
        override fun get(id: String): Payment { gets++; return payment }
    }

    @Test fun `circle includes its boundary and handles negative coordinates and dateline`() {
        assertTrue(zone.contains(56.12, 69.46)); assertTrue(zone.contains(56.125, 69.46)); assertFalse(zone.contains(56.14, 69.46))
        val equator = ServiceAreaConfig(true,0.0,0.0,1000)
        val edgeLongitude = Math.toDegrees(1000.0 / 6_371_008.8)
        assertTrue(equator.contains(0.0,edgeLongitude)); assertFalse(equator.contains(0.0,edgeLongitude + 0.00001))
        assertTrue(ServiceAreaConfig(true,-33.0,-70.0,1000).contains(-33.001,-70.001))
        assertTrue(ServiceAreaConfig(true,0.0,179.999,500).contains(0.0,-179.999))
        assertFalse(zone.contains(null,null)); assertFalse(zone.contains(Double.NaN,69.46))
        assertTrue(zone.copy(enabled = false).contains(0.0,0.0))
    }

    @Test fun `config defaults disabled and strictly validates persisted circle and maps key`() {
        assertEquals(config,MaxBotConfigLoader.parse(MaxBotConfigLoader.serialize(config)))
        assertFalse(MaxBotConfigLoader.parse("""{"Steps":[{"Id":1,"Items":[{"Type":"Text","Content":"Привет"}]}]}""").serviceArea.enabled)
        val withKey = config.copy(yandexMapsApiKey = "maps-key")
        assertEquals(withKey,MaxBotConfigLoader.parse(MaxBotConfigLoader.serialize(withKey)))
        for (invalid in listOf(zone.copy(radiusMeters=0),zone.copy(radiusMeters=-1),zone.copy(centerLatitude=null),
            zone.copy(centerLatitude=91.0),zone.copy(centerLongitude=181.0),zone.copy(centerLatitude=Double.NaN),ServiceAreaConfig(enabled=true))) {
            assertThrows(IllegalArgumentException::class.java) { MaxBotConfigLoader.validate(config.copy(serviceArea=invalid)) }
        }
        for (area in listOf("""{"Enabled":"true"}""", """{"Enabled":true,"CenterLatitude":"56.12","CenterLongitude":69.46}""",
            """{"RadiusMeters":1.5}""", """{"Unknown":1}""")) {
            assertThrows(IllegalArgumentException::class.java) { MaxBotConfigLoader.parse("""{"Steps":[{"Id":1,"Items":[{"Type":"Text","Content":"Привет"}]}],"ServiceArea":$area}""") }
        }
    }

    @Test fun `outside location is rejected with city and another point can proceed to phone`() {
        val db=store(); val gateway=Gateway(); val checkout=CheckoutService(config,db,null,gateway,null)
        checkout.select(10,20,config.services.first(),"select")
        val reply=checkout.location(10,20,GeoPoint(56.2,69.46),"outside")!!
        assertTrue(reply.get("text").asString.contains("Услуги по этому адресу пока не оказываются"))
        assertTrue(reply.get("text").asString.contains("Ишим» или его ближайших окрестностях"))
        assertEquals("ADDRESS_CHOICE",db.current(10,20)!!.stage); assertNull(db.current(10,20)!!.address)
        assertTrue(reply.toString().contains("request_geo_location")); assertEquals(reply,checkout.location(10,20,GeoPoint(56.2,69.46),"outside"))
        val inside=checkout.location(10,20,GeoPoint(56.12,69.46),"inside")!!
        checkout.callback(10,20,button(inside),"confirm")
        assertEquals("PHONE",db.current(10,20)!!.stage); assertEquals(0,gateway.creates)
        assertTrue(db.orders(LocalDate.parse("2020-01-01")).isEmpty())
    }

    @Test fun `typed address is checked by coordinates and disabled zone accepts it`() {
        val outside=FormattedAddress("Ишим, другой дом",latitude=56.2,longitude=69.46)
        val db=store(); val textConfig=config.copy(geocodingProvider=GeocodingProvider.Dadata,city="")
        var checkout=CheckoutService(textConfig,db,AddressNormalizer { outside },Gateway(),null)
        checkout.select(10,20,config.services.first(),"select")
        val rejected=checkout.text(10,20,"Другой дом","outside")!!
        assertTrue(rejected.get("text").asString.contains("зоне обслуживания")); assertFalse(rejected.get("text").asString.contains("«»"))
        checkout=CheckoutService(textConfig.copy(serviceArea=zone.copy(enabled=false)),db,AddressNormalizer { outside },Gateway(),null)
        val accepted=checkout.text(10,20,"Другой дом","disabled")!!
        assertEquals("ADDRESS_CONFIRM",db.current(10,20)!!.stage)
        checkout.callback(10,20,button(accepted),"confirm"); assertEquals("PHONE",db.current(10,20)!!.stage)
    }

    @Test fun `circle permits surrounding settlements while city still prefixes a short address`() {
        var input=""
        val normalizer=CityAddressNormalizer(AddressNormalizer { input=it; FormattedAddress("Ближайший посёлок, дом 1",latitude=56.12,longitude=69.46,city="Ближайший посёлок") },"Ишим",restrictCity=false)
        val db=store();val checkout=CheckoutService(config.copy(geocodingProvider=GeocodingProvider.Dadata),db,normalizer,Gateway(),null)
        checkout.select(10,20,config.services.first(),"select")
        checkout.text(10,20,"Дом 1","address")
        assertEquals("Ишим, Дом 1",input);assertEquals("ADDRESS_CONFIRM",db.current(10,20)!!.stage)
    }

    @Test fun `new zone also blocks pending confirmations repeats and existing contact drafts`() {
        val db=store(); val gateway=Gateway()
        val old=CheckoutService(config.copy(serviceArea=zone.copy(enabled=false)),db,null,gateway,null)
        old.select(10,20,config.services.first(),"select")
        val pending=old.location(10,20,GeoPoint(56.2,69.46),"point")!!
        val current=CheckoutService(config,db,null,gateway,null)
        current.callback(10,20,button(pending),"confirm-after-change")
        assertEquals("ADDRESS_CHOICE",db.current(10,20)!!.stage)
        val address=GeoPoint(56.2,69.46).asAddress()
        val paid=CheckoutDraft(chatId=10,userId=20,serviceId=1,serviceName="Услуга",price="100.00",phone="+79991234567",email="a@b.ru",address=address)
        db.save(paid); db.recordPaid(paid,"old-order",JsonObject())
        assertTrue(current.offerAgain(10,20,"repeat")!!.get("text").asString.contains("пока не оказываются"))
        assertEquals("ADDRESS_CHOICE",db.current(10,20)!!.stage)
        for ((stage,action) in listOf("ADDRESS_CONFIRM" to "confirm","REORDER_CONFIRM" to "repeat","PAYMENT_METHOD" to "onsite","PAYMENT_METHOD" to "online")) {
            val draft=paid.copy(id=java.util.UUID.randomUUID().toString(),stage=stage,paymentId=null)
            db.transition(draft,"prepare-$stage-$action",JsonObject())
            current.callback(10,20,"order:$action:${draft.id}:${draft.nonce}","retry-$action")
            assertEquals("ADDRESS_CHOICE",db.current(10,20)!!.stage)
        }
        assertEquals(0,gateway.creates); assertEquals(1,db.orders(LocalDate.parse("2020-01-01")).size)
    }

    @Test fun `standalone address step checks raw coordinates without geocoding`() {
        val api=RecordingApi(); val bot=MaxBot(config,api)
        fun input(id:String,lat:Double)=com.google.gson.JsonParser.parseString("""{"update_type":"message_created","message":{"sender":{"user_id":20},"recipient":{"chat_id":10,"chat_type":"dialog"},"body":{"mid":"$id","attachments":[{"type":"location","latitude":$lat,"longitude":69.46}]}}}""").asJsonObject
        val start=com.google.gson.JsonParser.parseString("""{"update_type":"message_created","message":{"sender":{"user_id":20},"recipient":{"chat_id":10,"chat_type":"dialog"},"body":{"mid":"start","text":"/start"}}}""").asJsonObject
        bot.handle(start);bot.handle(input("outside",56.2))
        assertTrue(api.messages.last().second.get("text").asString.contains("пока не оказываются"))
        assertNull(bot.confirmedAddress(10,20,1));bot.handle(input("inside",56.12))
        assertTrue(api.messages.last().second.get("text").asString.contains("Всё верно"))
    }

    @Test fun `already issued payment is still verified after zone changes`() {
        val db=store();val gateway=Gateway()
        val draft=CheckoutDraft(chatId=10,userId=20,serviceName="Услуга",price="100.00",address=GeoPoint(56.2,69.46).asAddress(),
            phone="+79991234567",email="a@b.ru",stage="AWAITING_PAYMENT",paymentId="issued-payment",paymentCreatedAt=java.time.Instant.now().toString())
        db.save(draft);gateway.payment=Payment("issued-payment","succeeded",true,"100.00","RUB",draft.id)
        CheckoutService(config,db,null,gateway,null).paymentNotification(com.google.gson.JsonParser.parseString("""{"type":"notification","event":"payment.succeeded","object":{"id":"issued-payment"}}""").asJsonObject)
        assertTrue(db.orders(LocalDate.parse("2020-01-01")).single().IsPaid);assertEquals(1,gateway.gets)
    }
}
