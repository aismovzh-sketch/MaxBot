package bot

import com.google.gson.annotations.SerializedName
import kotlin.math.*

data class ServiceAreaConfig(
    @SerializedName("Enabled") val enabled: Boolean = false,
    @SerializedName("CenterLatitude") val centerLatitude: Double? = null,
    @SerializedName("CenterLongitude") val centerLongitude: Double? = null,
    @SerializedName("RadiusMeters") val radiusMeters: Int = 5000
) {
    fun validate() {
        require(radiusMeters > 0) { "Радиус зоны должен быть положительным целым числом метров." }
        require((centerLatitude == null) == (centerLongitude == null)) { "Укажите обе координаты центра зоны." }
        require(centerLatitude == null || (centerLatitude.isFinite() && centerLatitude in -90.0..90.0)) { "Некорректная широта центра зоны." }
        require(centerLongitude == null || (centerLongitude.isFinite() && centerLongitude in -180.0..180.0)) { "Некорректная долгота центра зоны." }
        require(!enabled || centerLatitude != null) { "Выберите центр зоны обслуживания на карте." }
    }

    fun contains(latitude: Double?, longitude: Double?): Boolean {
        if (!enabled) return true
        if (latitude == null || longitude == null || !latitude.isFinite() || !longitude.isFinite() || latitude !in -90.0..90.0 || longitude !in -180.0..180.0) return false
        val lat1 = Math.toRadians(requireNotNull(centerLatitude)); val lat2 = Math.toRadians(latitude)
        val dLat = lat2 - lat1; val dLon = Math.toRadians(longitude - requireNotNull(centerLongitude))
        val a = (sin(dLat / 2).pow(2) + cos(lat1) * cos(lat2) * sin(dLon / 2).pow(2)).coerceIn(0.0, 1.0)
        val distance = 6_371_008.8 * 2 * atan2(sqrt(a), sqrt(1 - a))
        return distance <= radiusMeters + 0.000001
    }
}

internal fun MaxBotConfig.areaRejection(address: FormattedAddress?): String? {
    if (serviceArea.contains(address?.latitude, address?.longitude)) return null
    return "Услуги по этому адресу пока не оказываются. " + if (city.isNotBlank())
        "Выберите адрес в городе «${city.trim()}» или его ближайших окрестностях."
    else "Выберите другой адрес или укажите точку в зоне обслуживания."
}
