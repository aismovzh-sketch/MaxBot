package orders

import bot.Geocoders
import bot.MaxApiClient
import bot.MaxBotConfig
import com.google.gson.JsonObject
import java.nio.file.Path
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class OrderApplication(path: Path,
    private val gatewayFactory: (MaxBotConfig) -> PaymentGateway? = { config ->
        if (!config.yooKassaShopId.isNullOrBlank() && !config.yooKassaSecretKey.isNullOrBlank() && !config.yooKassaReturnUrl.isNullOrBlank()) YooKassaClient(config) else null
    },
    private val tokenProvider: (MaxBotConfig) -> String?) : AutoCloseable {
    val store = OrderStore(path)
    @Volatile var checkout: CheckoutService? = null
        private set
    private val notifications = Executors.newScheduledThreadPool(2)
    init {
        notifications.scheduleWithFixedDelay({
            try { checkout?.checkPendingPayments() } catch (_: Exception) { System.err.println("Payment checks will be retried.") }
        }, 2, 10, TimeUnit.SECONDS)
        notifications.scheduleWithFixedDelay({
            try { checkout?.flushNotifications() } catch (_: Exception) { System.err.println("Order notification delivery will be retried.") }
        }, 2, 10, TimeUnit.SECONDS)
    }
    @Synchronized fun configure(config: MaxBotConfig) {
        val gateway = gatewayFactory(config)
        checkout = CheckoutService(config, store, Geocoders.fromConfig(config), gateway, tokenProvider(config)?.let { MaxApiClient(it) }, contactToken=tokenProvider(config) ?: config.botToken)
    }
    fun paymentNotification(body: JsonObject) = requireNotNull(checkout).paymentNotification(body)
    @Synchronized fun clearAllData() {
        val current=checkout
        if(current==null) store.clearAllData() else current.clearAllData()
    }
    override fun close() { notifications.shutdownNow() }
}
