package bot

import com.google.gson.Gson
import com.google.gson.JsonObject
import java.io.IOException
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

class YandexGeocoder(private val apiKey: String,
    private val endpoint: String = "https://geocode-maps.yandex.ru/v1/",
    private val client: HttpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()) : AddressNormalizer {
    override fun normalize(address: String): FormattedAddress? {
        require(address.isNotBlank() && address.length <= 300) { "Введите адрес длиной от 1 до 300 символов." }
        return lookup(address, false)
    }

    override fun reverse(latitude: Double, longitude: Double): FormattedAddress? {
        require(latitude.isFinite() && longitude.isFinite() && latitude in -90.0..90.0 && longitude in -180.0..180.0)
        return lookup("$longitude,$latitude", true)
    }

    private fun lookup(query: String, reverse: Boolean): FormattedAddress? {
        val parameters = linkedMapOf("apikey" to apiKey, "geocode" to query, "format" to "json", "lang" to "ru_RU", "results" to "1")
        if (reverse) { parameters["sco"] = "longlat"; parameters["kind"] = "house" }
        val encoded = parameters.entries.joinToString("&") { (key, value) -> "$key=${URLEncoder.encode(value, Charsets.UTF_8)}" }
        val request = HttpRequest.newBuilder(URI("$endpoint?$encoded")).timeout(Duration.ofSeconds(8)).header("Accept", "application/json").GET().build()
        val response = client.send(request, HttpResponse.BodyHandlers.ofString())
        // The URL contains the API key: never include it or a provider response body in errors.
        if (response.statusCode() != 200) throw IOException("Yandex geocoding failed: HTTP ${response.statusCode()}")
        try {
            val root = Gson().fromJson(response.body(), JsonObject::class.java)
            val members = root.getAsJsonObject("response").getAsJsonObject("GeoObjectCollection").getAsJsonArray("featureMember")
            if (members.isEmpty) return null
            val obj = members[0].asJsonObject.getAsJsonObject("GeoObject")
            val meta = obj.getAsJsonObject("metaDataProperty").getAsJsonObject("GeocoderMetaData")
            val address = meta.getAsJsonObject("Address")
            val formatted = address?.get("formatted")?.asString ?: meta.get("text")?.asString ?: return null
            if (formatted.isBlank() || formatted.length > 3000) return null
            val components = address?.getAsJsonArray("Components")
            val city = components?.map { it.asJsonObject }?.firstOrNull { it.get("kind")?.asString == "locality" }?.get("name")?.asString
            val position = obj.getAsJsonObject("Point").get("pos").asString.trim().split(Regex("\\s+"))
            if (position.size != 2) throw IOException("Invalid Yandex coordinates")
            val lon = position[0].toDoubleOrNull(); val lat = position[1].toDoubleOrNull()
            if (lat == null || lon == null || !lat.isFinite() || !lon.isFinite() || lat !in -90.0..90.0 || lon !in -180.0..180.0) return null
            val kind = meta.get("kind")?.asString
            if (kind !in setOf("house", "street", "locality", "district")) return null
            val precision = meta.get("precision")?.asString
            val quality = when (kind) { "house" -> if (precision == "exact") 0 else 1; "street" -> 2; "locality" -> 3; else -> 4 }
            if (reverse && kind != "house") return null
            return FormattedAddress(formatted, needsReview = quality != 0, latitude = lat, longitude = lon, city = city, coordinateQuality = quality)
        } catch (_: RuntimeException) { throw IOException("Invalid Yandex geocoding response") }
    }
}
