package web

import bot.*
import com.google.gson.JsonParser
import org.junit.Assert.*
import org.junit.Test
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files

class ServiceAreaWebTest {
    @Test fun `map window is protected and editor loads no yandex SDK while circle persists on save`() {
        val directory=Files.createTempDirectory("area-web-");val path=directory.resolve("bot.json")
        val config=MaxBotConfig(listOf(BotStepConfig(1,listOf(ChatItem(ChatItemType.Text,"Привет")))))
        Files.writeString(path,MaxBotConfigLoader.serialize(config))
        val sid="area-settings-test-0123456789-abcdefghijk"
        val service=WebService(path,editorSid=sid,port=0)
        try {
            service.start();val client=HttpClient.newHttpClient();val base="http://127.0.0.1:${service.boundPort}"
            fun get(route:String,auth:Boolean=false):HttpResponse<String> {
                val request=HttpRequest.newBuilder(URI(base+route))
                if(auth)request.header("X-Editor-Sid",sid)
                return client.send(request.GET().build(),HttpResponse.BodyHandlers.ofString())
            }
            assertEquals(403,get("/service-area").statusCode());assertEquals(403,get("/service-area",true).statusCode())
            val map=get("/service-area?sid=$sid")
            assertEquals(200,map.statusCode());assertTrue(map.body().contains("/service-area.js"))
            assertTrue(map.headers().firstValue("Content-Security-Policy").orElse("").contains("api-maps.yandex.ru"))
            assertEquals("strict-origin-when-cross-origin",map.headers().firstValue("Referrer-Policy").orElse(""))
            val editor=get("/editor?sid=$sid")
            assertFalse(editor.body().contains("api-maps.yandex.ru"));assertTrue(editor.body().contains("service-area-link"))
            assertFalse(editor.headers().firstValue("Content-Security-Policy").orElse("").contains("yandex"))
            assertEquals("no-referrer",editor.headers().firstValue("Referrer-Policy").orElse(""))
            assertFalse(get("/editor.js").body().contains("api-maps.yandex.ru"))
            assertTrue(get("/service-area.js").body().contains("https://api-maps.yandex.ru/2.1/"))
            assertEquals(200,get("/service-area.css").statusCode())
            val settings=JsonParser.parseString(get("/api/config",true).body()).asJsonObject
            val updated=config.copy(serviceArea=ServiceAreaConfig(true,56.12,69.46,2500),yandexMapsApiKey="browser-key")
            fun save(value:MaxBotConfig)=client.send(HttpRequest.newBuilder(URI("$base/api/config"))
                .header("X-Editor-Sid",sid).header("X-CSRF-Token",settings.get("csrfToken").asString)
                .header("Content-Type","application/json").header("If-Match",settings.get("version").asString)
                .PUT(HttpRequest.BodyPublishers.ofString(MaxBotConfigLoader.serialize(value))).build(),HttpResponse.BodyHandlers.ofString())
            assertEquals(400,save(updated.copy(serviceArea=ServiceAreaConfig(enabled=true))).statusCode())
            assertEquals(202,save(updated).statusCode());assertEquals(updated,MaxBotConfigLoader.load(path))
        } finally { service.close() }
    }
}
