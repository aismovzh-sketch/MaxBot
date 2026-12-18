package bot

import com.google.gson.JsonParser
import com.sun.net.httpserver.HttpServer
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class DadataClientTest {
    @Test fun `clean api sends both credentials and one utf8 address and parses quality`() {
        val requestBody = AtomicReference<String>()
        val token = AtomicReference<String>()
        val secret = AtomicReference<String>()
        val responseBody = AtomicReference("""[{"result":"г Москва, ул Тверская, д 10","fias_id":"test-fias","qc":0}]""")
        val status = AtomicInteger(200)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/api/v1/clean/address") { exchange ->
            exchange.use {
                requestBody.set(it.requestBody.readAllBytes().toString(Charsets.UTF_8))
                token.set(it.requestHeaders.getFirst("Authorization"))
                secret.set(it.requestHeaders.getFirst("X-Secret"))
                val body = responseBody.get().toByteArray(Charsets.UTF_8)
                it.sendResponseHeaders(status.get(), body.size.toLong())
                it.responseBody.write(body)
            }
        }
        server.start()
        try {
            val client = DadataClient("test-api-key", "test-secret-key", "http://127.0.0.1:${server.address.port}/api/v1/clean/address")
            assertEquals(FormattedAddress("г Москва, ул Тверская, д 10", "test-fias"), client.normalize("москва тверская 10"))
            assertEquals("Token test-api-key", token.get())
            assertEquals("test-secret-key", secret.get())
            assertEquals(listOf("москва тверская 10"), JsonParser.parseString(requestBody.get()).asJsonArray.map { it.asString })
            responseBody.set("""[{"result":"г Москва, ул Тверская","qc":3}]""")
            assertTrue(client.normalize("Москва Тверская")!!.needsReview)
            responseBody.set("""[{"result":null,"qc":2}]""")
            assertNull(client.normalize("???"))
            responseBody.set("[]")
            assertNull(client.normalize("Адрес"))
            responseBody.set("provider private response")
            val error = assertThrows(IOException::class.java) { client.normalize("Адрес") }
            assertFalse(error.message!!.contains("provider private response"))
            status.set(403)
            assertThrows(IOException::class.java) { client.normalize("Адрес") }
        } finally { server.stop(0) }
    }
}
