package orders

import bot.MaxBotConfig
import com.google.gson.Gson
import com.google.gson.JsonObject
import java.io.IOException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.Base64

data class Payment(val id: String, val status: String, val paid: Boolean, val amount: String, val currency: String,
    val checkoutId: String, val confirmationUrl: String? = null, val test: Boolean = false)

interface PaymentGateway {
    fun create(draft: CheckoutDraft): Payment
    fun get(id: String): Payment
}

class YooKassaClient(private val config: MaxBotConfig, private val baseUrl: String = "https://api.yookassa.ru/v3",
    private val client: HttpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()) : PaymentGateway {
    private val gson = Gson()
    override fun create(draft: CheckoutDraft): Payment {
        val amount = mapOf("value" to draft.price, "currency" to "RUB")
        val receipt = mutableMapOf<String, Any>("customer" to mapOf("email" to draft.email), "items" to listOf(mapOf(
            "description" to draft.serviceName.take(128), "quantity" to "1.00", "amount" to amount,
            "vat_code" to config.yooKassaVatCode, "payment_subject" to "service", "payment_mode" to "full_prepayment"
        )))
        config.yooKassaTaxSystemCode?.let { receipt["tax_system_code"] = it }
        val body = mapOf("amount" to amount, "capture" to true, "confirmation" to mapOf("type" to "redirect", "return_url" to config.yooKassaReturnUrl),
            "description" to "Заказ ${draft.id}: ${draft.serviceName}".take(128), "metadata" to mapOf("checkout_id" to draft.id), "receipt" to receipt)
        val payment = request("/payments", gson.toJson(body), draft.paymentAttempt)
        if (payment.status == "pending" && payment.confirmationUrl == null) throw IOException("Missing payment link")
        return payment
    }
    override fun get(id: String): Payment {
        require(id.matches(Regex("[A-Za-z0-9_-]{1,100}"))) { "Invalid payment id" }
        return request("/payments/$id")
    }
    private fun request(path: String, body: String? = null, idempotencyKey: String? = null): Payment {
        val credentials = "${config.yooKassaShopId}:${config.yooKassaSecretKey}"
        val builder = HttpRequest.newBuilder(URI(baseUrl.trimEnd('/') + path)).timeout(Duration.ofSeconds(10))
            .header("Authorization", "Basic " + Base64.getEncoder().encodeToString(credentials.toByteArray(Charsets.UTF_8)))
            .header("Content-Type", "application/json")
        if (body != null) builder.header("Idempotence-Key", requireNotNull(idempotencyKey)).POST(HttpRequest.BodyPublishers.ofString(body)) else builder.GET()
        val response = client.send(builder.build(), HttpResponse.BodyHandlers.ofString())
        if (response.statusCode() !in 200..299) throw IOException("YooKassa HTTP ${response.statusCode()}")
        try {
            val json = gson.fromJson(response.body(), JsonObject::class.java)
            val confirmation = json.getAsJsonObject("confirmation")?.get("confirmation_url")?.asString
            if (confirmation != null) {
                val uri = URI(confirmation)
                if (uri.scheme != "https" || uri.host.isNullOrBlank() || uri.userInfo != null) throw IOException("Invalid payment link")
            }
            return Payment(json.get("id").asString, json.get("status").asString, json.get("paid")?.asBoolean ?: false,
                json.getAsJsonObject("amount").get("value").asString, json.getAsJsonObject("amount").get("currency").asString,
                json.getAsJsonObject("metadata")?.get("checkout_id")?.asString ?: "", confirmation, json.get("test")?.asBoolean ?: false)
        } catch (_: RuntimeException) { throw IOException("Invalid YooKassa response") }
    }
}
