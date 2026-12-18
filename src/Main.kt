import bot.MaxApiClient
import bot.MaxBot
import bot.MaxWebhook
import bot.WebhookSecret
import java.nio.file.Path
import web.WebService

// Укажите публичный HTTPS-адрес, например https://example.ru/max/webhook.
private const val MAX_WEBHOOK_URL = ""

fun main() {
    val configPath = Path.of(System.getenv("BOT_CONFIG_PATH") ?: "config/bot.json")
    val environmentToken = System.getenv("MAX_BOT_TOKEN")
    val secret = WebhookSecret.loadOrCreate(configPath.toAbsolutePath().resolveSibling("webhook.secret"), System.getenv("MAX_WEBHOOK_SECRET"))
    val port = System.getenv("PORT")?.let { value ->
        requireNotNull(value.toIntOrNull()?.takeIf { it in 1..65535 }) {
            "PORT must be a number between 1 and 65535"
        }
    } ?: 8080

    val host = System.getenv("HOST") ?: "127.0.0.1"
    val service = WebService(configPath, host, port, validateConfig = { config ->
        if (config.effectiveToken(environmentToken) != null && MAX_WEBHOOK_URL.isNotBlank()) {
            MaxApiClient.validateWebhookUrl(MAX_WEBHOOK_URL)
        }
    }) { config ->
        config.effectiveToken(environmentToken)?.let { token ->
            val api = MaxApiClient(token)
            val registration: (() -> Unit)? = if (MAX_WEBHOOK_URL.isBlank()) null else {
                { api.registerWebhook(MAX_WEBHOOK_URL, secret) }
            }
            MaxWebhook(MaxBot(config, api), secret, registration)
        }
    }
    Runtime.getRuntime().addShutdownHook(Thread { service.close() })
    service.start()
    println("MaxMessenger is running at http://localhost:$port/")
    println("Scenario editor: http://localhost:$port/editor")
    println("Bot token: configure BotToken in the editor or MAX_BOT_TOKEN; webhook: /max/webhook")
    if (MAX_WEBHOOK_URL.isBlank()) println("Automatic webhook registration is disabled: set MAX_WEBHOOK_URL in Main.kt")
}
