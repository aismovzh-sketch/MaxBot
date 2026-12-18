import bot.MaxApiClient
import bot.MaxBot
import bot.MaxWebhook
import java.nio.file.Path
import web.WebService

fun main() {
    val configPath = Path.of(System.getenv("BOT_CONFIG_PATH") ?: "config/bot.json")
    val environmentToken = System.getenv("MAX_BOT_TOKEN")
    val secret = System.getenv("MAX_WEBHOOK_SECRET")
    val port = System.getenv("PORT")?.let { value ->
        requireNotNull(value.toIntOrNull()?.takeIf { it in 1..65535 }) {
            "PORT must be a number between 1 and 65535"
        }
    } ?: 8080

    val host = System.getenv("HOST") ?: "127.0.0.1"
    val service = WebService(configPath, host, port, validateConfig = { config ->
        if (config.effectiveToken(environmentToken) != null) {
            require(secret != null && secret.matches(Regex("[a-zA-Z0-9_-]{5,256}"))) {
                "Для включения бота задайте MAX_WEBHOOK_SECRET в настройках запуска (5–256 букв, цифр, символов _ или -)."
            }
        }
    }) { config ->
        config.effectiveToken(environmentToken)?.let { token ->
            MaxWebhook(MaxBot(config, MaxApiClient(token)), checkNotNull(secret))
        }
    }
    Runtime.getRuntime().addShutdownHook(Thread { service.close() })
    service.start()
    println("MaxMessenger is running at http://localhost:$port/")
    println("Scenario editor: http://localhost:$port/editor")
    println("Bot token: configure BotToken in the editor or MAX_BOT_TOKEN; webhook: /max/webhook")
}
