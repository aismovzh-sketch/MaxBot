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
    @Test fun `Ishim street coordinates are parsed as an approximate recognized address without a configured city`() {
        val body = AtomicReference<String>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/api/v1/clean/address") { exchange -> exchange.use {
            assertEquals("POST", it.requestMethod)
            assertEquals("Token test-api", it.requestHeaders.getFirst("Authorization"))
            assertEquals("test-secret", it.requestHeaders.getFirst("X-Secret"))
            assertEquals("application/json", it.requestHeaders.getFirst("Accept"))
            body.set(it.requestBody.readAllBytes().toString(Charsets.UTF_8))
            val response = """[{"result":"Тюменская обл, г Ишим, ул Лермонтова, д 39","city":"Ишим","house":"39","qc":0,"qc_geo":2,"geo_lat":"56.1137662","geo_lon":"69.4664003"}]""".toByteArray()
            it.sendResponseHeaders(200, response.size.toLong()); it.responseBody.write(response)
        } }
        server.start()
        try {
            val client = DadataClient("test-api", "test-secret", "http://127.0.0.1:${server.address.port}/api/v1/clean/address")
            val result = CityAddressNormalizer(client, "").normalize("Ишим, Лермонтова 39")!!
            assertEquals("Ишим, Лермонтова 39", JsonParser.parseString(body.get()).asJsonArray.single().asString)
            assertTrue(result.needsReview); assertEquals(2, result.coordinateQuality)
            assertTrue(addressConfirmationHeading(result).contains("Адрес распознан неточно"))
            assertTrue(addressConfirmationHeading(result).contains("до улицы"))
        } finally { server.stop(0) }
    }

    @Test fun `reverse geocoding sends numeric coordinates and accepts only a house with reliable coordinates`() {
        val requestBody = AtomicReference<String>()
        val response = AtomicReference("""{"suggestions":[{"value":"г Москва, ул Тверская, д 10","data":{"house":"10","city":"Москва","geo_lat":"55.76","geo_lon":"37.61","qc_geo":"0","fias_id":"house-id"}}]}""")
        val token = AtomicReference<String>(); val secret = AtomicReference<String>()
        val status = AtomicInteger(200)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/geolocate") { exchange -> exchange.use {
            requestBody.set(it.requestBody.readAllBytes().toString(Charsets.UTF_8))
            token.set(it.requestHeaders.getFirst("Authorization")); secret.set(it.requestHeaders.getFirst("X-Secret"))
            val bytes = response.get().toByteArray(); it.sendResponseHeaders(status.get(), bytes.size.toLong()); it.responseBody.write(bytes)
        } }
        server.start()
        try {
            val client = DadataClient("api-key", "private-secret", geolocateEndpoint = "http://127.0.0.1:${server.address.port}/geolocate")
            val address = client.reverse(55.761, 37.611)!!
            assertEquals("г Москва, ул Тверская, д 10", address.formatted)
            assertEquals(55.76, address.latitude!!, 0.00001); assertEquals(37.61, address.longitude!!, 0.00001)
            assertEquals("Москва", address.city); assertTrue(address.needsReview)
            val sent = JsonParser.parseString(requestBody.get()).asJsonObject
            assertEquals(55.761, sent.get("lat").asDouble, 0.00001); assertEquals(1, sent.get("count").asInt)
            assertEquals(100, sent.get("radius_meters").asInt)
            assertEquals("Token api-key", token.get()); assertNull(secret.get())
            response.set("""{"suggestions":[{"value":"г Москва, ул Тверская, д 10","data":{"house":"10","city":"Москва","geo_lat":"55.76","geo_lon":"37.61","qc_geo":null}}]}""")
            assertNotNull(client.reverse(55.761, 37.611))
            response.set("""{"suggestions":[{"value":"г Москва","data":{"city":"Москва"}}]}""")
            assertNull(client.reverse(55.76, 37.61))
            response.set("""{"suggestions":[]}"""); assertNull(client.reverse(55.76, 37.61))
            response.set("private body")
            assertFalse(assertThrows(IOException::class.java) { client.reverse(55.76, 37.61) }.message!!.contains("private"))
            status.set(403); assertThrows(IOException::class.java) { client.reverse(55.76, 37.61) }
            assertThrows(IllegalArgumentException::class.java) { client.reverse(100.0, 37.61) }
        } finally { server.stop(0) }
    }

    @Test fun `clean api sends both credentials and one utf8 address and parses quality`() {
        val requestBody = AtomicReference<String>()
        val token = AtomicReference<String>()
        val secret = AtomicReference<String>()
        val responseBody = AtomicReference("""[{"result":"г Москва, ул Тверская, д 10","fias_id":"test-fias","qc":0,"geo_lat":"55.76","geo_lon":"37.61","city":"Москва","qc_geo":0}]""")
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
            assertEquals(FormattedAddress("г Москва, ул Тверская, д 10", "test-fias", latitude = 55.76, longitude = 37.61, city = "Москва", coordinateQuality = 0), client.normalize("москва тверская 10"))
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
