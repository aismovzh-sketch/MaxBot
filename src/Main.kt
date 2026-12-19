import bot.MaxApiClient
import bot.MaxBot
import bot.MaxWebhook
import bot.WebhookSecret
import bot.DadataClient
import java.nio.file.Path
import web.WebService
import orders.OrderApplication

// Укажите публичный HTTPS-адрес, например https://example.ru/max/webhook.
private const val MAX_WEBHOOK_URL = ""
private const val MAX_WEBHOOK_SECRET_ENV = "MAX_WEBHOOK_SECRET"
private const val EDITOR_SID = "LUaxAb-Y0hpG5IVcggKITi_drXMAJtHCgfPmXlvLzW4"

fun main() {
    val configPath = Path.of(System.getenv("BOT_CONFIG_PATH") ?: "config/bot.json")
    val environmentToken = System.getenv("MAX_BOT_TOKEN")
    val secret = WebhookSecret.loadOrCreate(configPath.toAbsolutePath().resolveSibling("webhook.secret"), System.getenv(MAX_WEBHOOK_SECRET_ENV))
    val port = System.getenv("PORT")?.let { value ->
        requireNotNull(value.toIntOrNull()?.takeIf { it in 1..65535 }) {
            "PORT must be a number between 1 and 65535"
        }
    } ?: 8080

    val host = System.getenv("HOST") ?: "127.0.0.1"
    val orders = OrderApplication(Path.of(System.getenv("ORDERS_DB_PATH") ?: "data/orders.sqlite")) { it.effectiveToken(environmentToken) }
    val service = WebService(configPath, editorSid = EDITOR_SID, host = host, port = port, orders = orders, validateConfig = { config ->
        if (config.effectiveToken(environmentToken) != null && MAX_WEBHOOK_URL.isNotBlank()) {
            MaxApiClient.validateWebhookUrl(MAX_WEBHOOK_URL)
        }
    }) { config ->
        config.effectiveToken(environmentToken)?.let { token ->
            val api = MaxApiClient(token)
            val registration: (() -> Unit)? = if (MAX_WEBHOOK_URL.isBlank()) null else {
                { api.registerWebhook(MAX_WEBHOOK_URL, secret) }
            }
            MaxWebhook(MaxBot(config, api, DadataClient.fromConfig(config), orders.checkout), secret, registration)
        }
    }
    Runtime.getRuntime().addShutdownHook(Thread { service.close(); orders.close() })
    try { service.start() } catch (e: Exception) { service.close(); orders.close(); throw e }
    println("MaxMessenger is running at http://localhost:$port/")
    println("Scenario editor requires the sid query parameter configured in Main.kt")
    println("Bot token: configure BotToken in the editor or MAX_BOT_TOKEN; webhook: /max/webhook")
    if (MAX_WEBHOOK_URL.isBlank()) println("Automatic webhook registration is disabled: set MAX_WEBHOOK_URL in Main.kt")
}
