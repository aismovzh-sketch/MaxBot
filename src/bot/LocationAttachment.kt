package bot

import com.google.gson.JsonObject
import java.math.RoundingMode

data class GeoPoint(val latitude: Double, val longitude: Double) {
    init {
        require(latitude.isFinite() && longitude.isFinite() && latitude in -90.0..90.0 && longitude in -180.0..180.0) { "Invalid location coordinates" }
    }
    fun asAddress() = FormattedAddress("Указанное местоположение: $latitude, $longitude", latitude = latitude, longitude = longitude, fromLocation = true)
    companion object {
        fun fromBody(body: JsonObject): GeoPoint? {
            val attachments = body.get("attachments")?.takeUnless { it.isJsonNull } ?: return null
            require(attachments.isJsonArray) { "Invalid message attachments" }
            val locations = attachments.asJsonArray.filter { it.isJsonObject && it.asJsonObject.get("type")?.asString == "location" }
            require(locations.size <= 1) { "Send one location" }
            val location = locations.firstOrNull()?.asJsonObject ?: return null
            fun coordinate(name: String): Double {
                val value = location.get(name)
                require(value != null && value.isJsonPrimitive && value.asJsonPrimitive.isNumber) { "Missing location coordinate" }
                return value.asDouble
            }
            return GeoPoint(coordinate("latitude"), coordinate("longitude"))
        }
    }
}

internal fun requestLocationButton(): Map<String, Any> = mapOf("type" to "request_geo_location", "text" to "Указать место", "quick" to false)

/** Adds MAX's native map pin alongside the existing confirmation keyboard. */
internal fun JsonObject.withAddressLocation(address: FormattedAddress): JsonObject {
    val latitude = address.latitude ?: return this
    val longitude = address.longitude ?: return this
    if (!latitude.isFinite() || !longitude.isFinite() || latitude !in -90.0..90.0 || longitude !in -180.0..180.0) return this
    val location = JsonObject().apply {
        addProperty("type", "location")
        // MAX limits coordinates to 15 characters. Keep sub-metre precision for the map.
        addProperty("latitude", latitude.toBigDecimal().setScale(6, RoundingMode.HALF_UP))
        addProperty("longitude", longitude.toBigDecimal().setScale(6, RoundingMode.HALF_UP))
    }
    getAsJsonArray("attachments").add(location)
    return this
}
