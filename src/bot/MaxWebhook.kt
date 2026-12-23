package bot

import com.google.gson.GsonBuilder
import com.google.gson.JsonObject
import com.google.gson.JsonParseException
import com.google.gson.Strictness
import com.sun.net.httpserver.HttpExchange
import java.io.IOException
import java.security.MessageDigest

class MaxWebhook(private val bot: MaxBot, private val secret: String, private val registerWebhook: (() -> Unit)? = null) {
    fun clearAllData(clearDatabase: () -> Unit) = bot.clearAllData(clearDatabase)
    private val gson = GsonBuilder().setStrictness(Strictness.STRICT).create()
    data class RegistrationStatus(val state: String, val message: String)

    @Volatile
    var registrationStatus = if (registerWebhook == null)
        RegistrationStatus("not_configured", "Заполните константу MAX_WEBHOOK_URL в Main.kt для автоматической регистрации webhook.")
    else RegistrationStatus("pending", "Ожидается регистрация webhook в MAX…")
        private set

    fun register() {
        val action = registerWebhook ?: return
        registrationStatus = RegistrationStatus("registering", "Регистрируем webhook в MAX…")
        try {
            action()
            registrationStatus = RegistrationStatus("registered", "Webhook зарегистрирован в MAX.")
            println("MAX webhook registration succeeded.")
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            registrationStatus = RegistrationStatus("error", "Регистрация webhook прервана. Перезапустите службу для повторной попытки.")
        } catch (_: Exception) {
            registrationStatus = RegistrationStatus("error", "Не удалось зарегистрировать webhook. Служба продолжает работать. Проверьте токен, публичный HTTPS-адрес и соединение с MAX, затем перезапустите службу.")
            System.err.println("MAX webhook registration failed. Check bot token, HTTPS endpoint and connectivity; restart to retry.")
        }
    }

    fun handle(exchange: HttpExchange) {
        exchange.use {
            when {
                exchange.requestURI.path != "/max/webhook" -> respond(exchange, 404)
                exchange.requestMethod != "POST" -> {
                    exchange.responseHeaders.set("Allow", "POST")
                    respond(exchange, 405)
                }
                !MessageDigest.isEqual(secret.toByteArray(Charsets.UTF_8),
                    (exchange.requestHeaders.getFirst("X-Max-Bot-Api-Secret") ?: "").toByteArray(Charsets.UTF_8)) -> respond(exchange, 403)
                else -> {
                    val bytes = exchange.requestBody.readNBytes(1_048_577)
                    if (bytes.size > 1_048_576) {
                        respond(exchange, 413)
                        return
                    }
                    try {
                        val update = gson.fromJson(bytes.toString(Charsets.UTF_8), JsonObject::class.java)
                        require(update != null) { "Empty update" }
                        bot.handle(update)
                        respond(exchange, 200)
                    } catch (_: JsonParseException) {
                        respond(exchange, 400)
                    } catch (_: IllegalArgumentException) {
                        respond(exchange, 400)
                    } catch (_: IllegalStateException) {
                        respond(exchange, 400)
                    } catch (_: IOException) {
                        System.err.println("MAX API request failed; webhook delivery can be retried.")
                        respond(exchange, 502)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        respond(exchange, 503)
                    }
                }
            }
        }
    }

    private fun respond(exchange: HttpExchange, status: Int) {
        exchange.sendResponseHeaders(status, -1)
    }
}
