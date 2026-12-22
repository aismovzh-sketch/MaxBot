package bot

import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import java.io.IOException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

data class FormattedAddress(val formatted: String, val fiasId: String? = null, val needsReview: Boolean = false,
    val latitude: Double? = null, val longitude: Double? = null, val city: String? = null, val coordinateQuality: Int? = null,
    val fromLocation: Boolean = false)

internal fun addressConfirmationHeading(address: FormattedAddress): String {
    if (address.fromLocation) return "Проверьте указанное местоположение:"
    val accuracy = when (address.coordinateQuality) {
        1 -> "Координаты указывают на ближайший дом."
        2 -> "Координаты определены только до улицы."
        3 -> "Координаты определены только до населённого пункта."
        4 -> "Координаты определены только до города."
        else -> ""
    }
    return if (address.needsReview || accuracy.isNotEmpty()) "Адрес распознан неточно. $accuracy Проверьте адрес и точку на карте внимательно:"
        else "Проверьте адрес:"
}

class CityAddressNormalizer(private val delegate: AddressNormalizer, private val city: String, private val restrictCity: Boolean = true) : AddressNormalizer {
    override fun reverse(latitude: Double, longitude: Double): FormattedAddress? {
        val result = delegate.reverse(latitude, longitude) ?: return null
        val name = city.trim().removePrefix("г. ").removePrefix("г ")
        if (restrictCity && name.isNotBlank() && !result.city.equals(name, ignoreCase = true)) return null
        return result
    }
    override fun normalize(address: String): FormattedAddress? {
        val name = city.trim().removePrefix("г. ").removePrefix("г ")
        if (name.isBlank()) return delegate.normalize(address)
        val hasCity = address.contains(name, ignoreCase = true) || Regex("(?iu)(?:^|[,;]\\s*)(?:город|г\\.)\\s+\\p{L}").containsMatchIn(address)
        val input = if (hasCity) address else "$name, $address"
        if (input.length > 300) return null
        val result = delegate.normalize(input) ?: return null
        if (restrictCity && result.city != null && !result.city.equals(name, ignoreCase = true)) return null
        return result
    }
}

fun interface AddressNormalizer {
    fun normalize(address: String): FormattedAddress?
    fun reverse(latitude: Double, longitude: Double): FormattedAddress? = null
}

class DadataClient(
    private val apiKey: String,
    private val secretKey: String,
    private val endpoint: String = "https://cleaner.dadata.ru/api/v1/clean/address",
    private val client: HttpClient = sharedClient,
    private val geolocateEndpoint: String = "https://suggestions.dadata.ru/suggestions/api/4_1/rs/geolocate/address"
) : AddressNormalizer {
    companion object {
        private val sharedClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()
        private var lastRequestNanos = 0L
        fun fromConfig(config: MaxBotConfig): AddressNormalizer? {
            if (config.effectiveGeocodingProvider() != GeocodingProvider.Dadata) return null
            val key = config.dadataApiKey?.takeIf { it.isNotBlank() } ?: return null
            val secret = config.dadataSecretKey?.takeIf { it.isNotBlank() } ?: return null
            return CityAddressNormalizer(DadataClient(key, secret), config.city, restrictCity = !config.serviceArea.enabled)
        }
        @Synchronized private fun throttle() {
            val wait = 55_000_000L - (System.nanoTime() - lastRequestNanos)
            if (wait > 0) Thread.sleep(Duration.ofNanos(wait))
            lastRequestNanos = System.nanoTime()
        }
    }

    override fun reverse(latitude: Double, longitude: Double): FormattedAddress? {
        require(latitude.isFinite() && longitude.isFinite() && latitude in -90.0..90.0 && longitude in -180.0..180.0) { "Invalid location coordinates" }
        throttle()
        val request = HttpRequest.newBuilder(URI(geolocateEndpoint)).timeout(Duration.ofSeconds(8))
            .header("Content-Type", "application/json; charset=UTF-8").header("Accept", "application/json")
            .header("Authorization", "Token $apiKey")
            .POST(HttpRequest.BodyPublishers.ofString(Gson().toJson(mapOf("lat" to latitude, "lon" to longitude, "count" to 1, "radius_meters" to 100)))).build()
        val response = client.send(request, HttpResponse.BodyHandlers.ofString())
        if (response.statusCode() != 200) throw IOException("DaData geolocation failed: HTTP ${response.statusCode()}")
        try {
            val root = Gson().fromJson(response.body(), JsonObject::class.java)
            val suggestions = root.getAsJsonArray("suggestions") ?: throw IOException("Invalid DaData response")
            if (suggestions.isEmpty) return null
            val suggestion = suggestions[0].asJsonObject
            val data = suggestion.getAsJsonObject("data") ?: throw IOException("Invalid DaData response")
            fun text(name: String) = data.get(name)?.takeUnless { it.isJsonNull }?.asString
            val formatted = suggestion.get("value")?.asString ?: return null
            if (formatted.isBlank() || formatted.length > 3000 || text("house").isNullOrBlank()) return null
            val lat = text("geo_lat")?.toDoubleOrNull() ?: return null
            val lon = text("geo_lon")?.toDoubleOrNull() ?: return null
            val quality = text("qc_geo")?.toIntOrNull()
            if (!lat.isFinite() || !lon.isFinite() || lat !in -90.0..90.0 || lon !in -180.0..180.0 || (quality != null && quality !in 0..1)) return null
            return FormattedAddress(formatted, text("fias_id"), true, lat, lon, text("city"), quality)
        } catch (_: RuntimeException) { throw IOException("Invalid DaData response") }
    }

    override fun normalize(address: String): FormattedAddress? {
        require(address.isNotBlank() && address.length <= 300) { "Введите адрес длиной от 1 до 300 символов." }
        require(apiKey.isNotBlank() && secretKey.isNotBlank()) { "Укажите оба ключа DaData." }
        throttle()
        val request = HttpRequest.newBuilder(URI(endpoint)).timeout(Duration.ofSeconds(8))
            .header("Content-Type", "application/json; charset=UTF-8").header("Accept", "application/json")
            .header("Authorization", "Token $apiKey").header("X-Secret", secretKey)
            .POST(HttpRequest.BodyPublishers.ofString(Gson().toJson(listOf(address)))).build()
        val response = client.send(request, HttpResponse.BodyHandlers.ofString())
        // Never log keys, submitted addresses or provider response bodies.
        if (response.statusCode() != 200) throw IOException("DaData request failed: HTTP ${response.statusCode()}")
        try {
            val results = Gson().fromJson(response.body(), JsonArray::class.java)
            if (results == null || results.isEmpty) return null
            val result = results[0].asJsonObject
            val quality = result.get("qc")?.takeUnless { it.isJsonNull }?.asInt
            val formatted = result.get("result")?.takeUnless { it.isJsonNull }?.asString
            if (quality == 2 || formatted.isNullOrBlank()) return null
            if (formatted.length > 3000 || quality !in setOf(0, 1, 3)) throw IOException("Invalid DaData response")
            fun text(name: String) = result.get(name)?.takeUnless { it.isJsonNull }?.asString
            val lat = text("geo_lat")?.toDoubleOrNull()?.takeIf { it.isFinite() && it in -90.0..90.0 }
            val lon = text("geo_lon")?.toDoubleOrNull()?.takeIf { it.isFinite() && it in -180.0..180.0 }
            val geoQuality = text("qc_geo")?.toIntOrNull()
            return FormattedAddress(formatted, text("fias_id"), quality != 0 || (geoQuality != null && geoQuality > 0), lat, lon, text("city"), geoQuality)
        } catch (_: RuntimeException) {
            throw IOException("Invalid DaData response")
        }
    }
}
