package bot

import com.google.gson.Gson
import com.google.gson.JsonArray
import java.io.IOException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

data class FormattedAddress(val formatted: String, val fiasId: String? = null, val needsReview: Boolean = false)

fun interface AddressNormalizer {
    fun normalize(address: String): FormattedAddress?
}

class DadataClient(
    private val apiKey: String,
    private val secretKey: String,
    private val endpoint: String = "https://cleaner.dadata.ru/api/v1/clean/address",
    private val client: HttpClient = sharedClient
) : AddressNormalizer {
    companion object {
        private val sharedClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()
        private var lastRequestNanos = 0L
        fun fromConfig(config: MaxBotConfig): AddressNormalizer? {
            val key = config.dadataApiKey?.takeIf { it.isNotBlank() } ?: return null
            val secret = config.dadataSecretKey?.takeIf { it.isNotBlank() } ?: return null
            return DadataClient(key, secret)
        }
        @Synchronized private fun throttle() {
            val wait = 55_000_000L - (System.nanoTime() - lastRequestNanos)
            if (wait > 0) Thread.sleep(Duration.ofNanos(wait))
            lastRequestNanos = System.nanoTime()
        }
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
            return FormattedAddress(formatted, result.get("fias_id")?.takeUnless { it.isJsonNull }?.asString, quality != 0)
        } catch (_: RuntimeException) {
            throw IOException("Invalid DaData response")
        }
    }
}
