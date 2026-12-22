package bot

/** All address entry points use the same provider selection and city rules. */
object Geocoders {
    fun fromConfig(config: MaxBotConfig): AddressNormalizer? = when (config.effectiveGeocodingProvider()) {
        GeocodingProvider.None -> null
        GeocodingProvider.Dadata -> DadataClient.fromConfig(config)
        GeocodingProvider.Yandex -> config.yandexApiKey?.takeIf { it.isNotBlank() }?.let {
            CityAddressNormalizer(YandexGeocoder(it), config.city, restrictCity = !config.serviceArea.enabled)
        }
    }
}

/** Reverse geocoding supplies a label only: the user's point always remains authoritative. */
internal fun locationAddress(point: GeoPoint, normalizer: AddressNormalizer?): FormattedAddress {
    val result = try { normalizer?.reverse(point.latitude, point.longitude) }
        catch (_: java.io.IOException) { null }
        catch (_: IllegalArgumentException) { null }
    return result?.takeIf { it.formatted.isNotBlank() && it.formatted.length <= 3000 }?.copy(
        latitude = point.latitude, longitude = point.longitude, fromLocation = true, coordinateQuality = null
    ) ?: point.asAddress()
}
