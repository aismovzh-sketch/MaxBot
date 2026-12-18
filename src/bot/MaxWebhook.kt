package bot

import com.google.gson.GsonBuilder
import com.google.gson.JsonObject
import com.google.gson.JsonParseException
import com.google.gson.Strictness
import com.sun.net.httpserver.HttpExchange
import java.io.IOException
import java.security.MessageDigest

class MaxWebhook(private val bot: MaxBot, private val secret: String) {
    private val gson = GsonBuilder().setStrictness(Strictness.STRICT).create()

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
