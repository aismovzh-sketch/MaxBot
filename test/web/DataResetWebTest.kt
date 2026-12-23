package web

import bot.*
import orders.*
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.junit.Assert.*
import org.junit.Test
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.time.LocalDate

class DataResetWebTest {
    @Test fun `clear endpoint requires admin csrf and explicit confirmation and preserves config`() {
        val directory=Files.createTempDirectory("reset-http-");val path=directory.resolve("bot.json")
        val config=MaxBotConfig(listOf(BotStepConfig(1,listOf(ChatItem(ChatItemType.Text,"Привет")))))
        val source=MaxBotConfigLoader.serialize(config);Files.writeString(path,source)
        val app=OrderApplication(directory.resolve("orders.sqlite")) { null }
        val draft=CheckoutDraft(chatId=10,userId=20,serviceName="Услуга",price="100.00",phone="+79991234567",email="a@b.ru",address=GeoPoint(56.1,69.4).asAddress())
        app.store.save(draft);app.store.recordPaid(draft,"payment",JsonObject())
        val sid="clear-data-test-sid-0123456789-abcdefghijk";val service=WebService(path,editorSid=sid,port=0,orders=app)
        try {
            service.start();val client=HttpClient.newHttpClient();val base="http://127.0.0.1:${service.boundPort}"
            fun get(route:String)=client.send(HttpRequest.newBuilder(URI(base+route)).header("X-Editor-Sid",sid).GET().build(),HttpResponse.BodyHandlers.ofString())
            val settings=JsonParser.parseString(get("/api/config").body()).asJsonObject
            val csrf=settings.get("csrfToken").asString
            fun clear(body:String="""{"confirmation":"CLEAR_ALL_DATA"}""",token:String?=sid,csrfToken:String?=csrf,origin:String?=base):Int {
                val request=HttpRequest.newBuilder(URI("$base/api/data/clear")).header("Content-Type","application/json")
                if(token!=null)request.header("X-Editor-Sid",token)
                if(csrfToken!=null)request.header("X-CSRF-Token",csrfToken)
                if(origin!=null)request.header("Origin",origin)
                return client.send(request.POST(HttpRequest.BodyPublishers.ofString(body)).build(),HttpResponse.BodyHandlers.ofString()).statusCode()
            }
            assertEquals(405,get("/api/data/clear").statusCode());assertEquals(403,clear(token=null));assertEquals(403,clear(csrfToken=null))
            assertEquals(403,clear(origin="https://foreign.test"));assertEquals(400,clear("""{"confirmation":"NO"}"""));assertEquals(400,clear("{}"))
            assertNotNull(app.store.contact(20));assertEquals(1,app.store.orders(LocalDate.parse("2020-01-01")).size)
            assertEquals(200,clear());assertNull(app.store.contact(20));assertTrue(app.store.orders(LocalDate.parse("2020-01-01")).isEmpty())
            assertTrue(app.store.notifications().isEmpty());assertEquals(source,Files.readString(path))
            val after=JsonParser.parseString(get("/api/config").body()).asJsonObject
            assertEquals(settings.get("version"),after.get("version"));assertEquals(settings.get("config"),after.get("config"))
            assertTrue(get("/editor?sid=$sid").body().contains("clear-data-dialog"));assertEquals(200,get("/data-reset.js").statusCode())
        } finally { service.close();app.close() }
    }
}
