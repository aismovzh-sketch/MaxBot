package web

import bot.MaxBotConfig
import bot.MaxBotConfigLoader
import bot.MaxWebhook
import bot.AddressNormalizer
import bot.DadataClient
import bot.requiredString
import com.google.gson.GsonBuilder
import com.google.gson.JsonPrimitive
import com.google.gson.JsonSerializer
import com.google.gson.JsonParseException
import com.google.gson.JsonObject
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.io.IOException
import java.math.BigDecimal
import java.net.InetSocketAddress
import java.net.URI
import java.net.URLDecoder
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit
import java.time.LocalDate
import orders.OrderApplication
import orders.NavigatorRoutes

/** Restarts the HTTP listener and bot together, without spawning a second JVM or needing a supervisor. */
class WebService(
    configPath: Path,
    private val editorSid: String,
    private val host: String = "127.0.0.1",
    private val port: Int = 8080,
    private val validateConfig: (MaxBotConfig) -> Unit = {},
    private val orders: OrderApplication? = null,
    private val addressNormalizerFactory: (String, String) -> AddressNormalizer = { key, secret -> DadataClient(key, secret) },
    private val yandexNormalizerFactory: (String) -> AddressNormalizer = { bot.YandexGeocoder(it) },
    private val webhookFactory: (MaxBotConfig) -> MaxWebhook? = { null }
) : AutoCloseable {
    init {
        require(editorSid.matches(Regex("[A-Za-z0-9_-]{32,256}"))) { "EDITOR_SID должен содержать 32–256 букв, цифр, символов _ или -." }
    }
    private val path = configPath.toAbsolutePath().normalize()
    private val lock = Any()
    // Send decimal prices to the editor as strings so JavaScript never rounds them through Double.
    private val gson = GsonBuilder().registerTypeAdapter(BigDecimal::class.java,
        JsonSerializer<BigDecimal> { value, _, _ -> JsonPrimitive(value.toPlainString()) }).create()
    private val csrfToken = UUID.randomUUID().toString()
    private val restarter = Executors.newSingleThreadScheduledExecutor()
    private val registrations = Executors.newSingleThreadExecutor()
    private var activeWebhook: MaxWebhook? = null
    private var server: HttpServer? = null
    private var workers: ExecutorService? = null
    private var listenPort = port
    private var closed = false
    private var restarting = false
    private var restartError: String? = null
    private lateinit var snapshot: Snapshot

    private data class Snapshot(val source: String, val config: MaxBotConfig, val version: String, val instanceId: String = UUID.randomUUID().toString())
    private data class Pending(val previous: Snapshot, val next: Snapshot)
    private class ApiError(val status: Int, override val message: String) : RuntimeException(message)

    val boundPort: Int get() = synchronized(lock) { listenPort }

    fun start() = synchronized(lock) {
        check(!closed && server == null) { "Service already started or closed" }
        val source = Files.readString(path)
        val config = MaxBotConfigLoader.parse(source)
        startRuntime(Snapshot(source, config, hash(source)))
    }

    private fun startRuntime(next: Snapshot) {
        validateConfig(next.config)
        orders?.configure(next.config)
        val webhook = webhookFactory(next.config)
        val http = HttpServer.create(InetSocketAddress(host, listenPort), 0)
        val pool = Executors.newFixedThreadPool(4)
        try {
            http.executor = pool
            http.createContext("/max/webhook") { exchange ->
                if (webhook == null) exchange.use { it.sendResponseHeaders(503, -1) } else webhook.handle(exchange)
            }
            http.createContext("/") { exchange -> handle(exchange) }
            http.start()
            listenPort = http.address.port
            server = http
            workers = pool
            snapshot = next
            activeWebhook = webhook
            println("Loaded ${next.config.steps.size} steps; service instance ${next.instanceId}")
            // Register only after the endpoint is listening; keep the editor usable during network calls.
            webhook?.let { registrations.submit { it.register() } }
        } catch (e: Exception) {
            http.stop(0)
            pool.shutdownNow()
            throw e
        }
    }

    private fun handle(exchange: HttpExchange) {
        exchange.use {
            try {
                when (exchange.requestURI.path) {
                    "/" -> static(exchange, "/index.html", "text/html; charset=UTF-8")
                    "/editor", "/editor/" -> { requireEditorAccess(exchange, queryOnly = true); static(exchange, "/editor.html", "text/html; charset=UTF-8") }
                    "/editor.css" -> static(exchange, "/editor.css", "text/css; charset=UTF-8")
                    "/editor.js" -> static(exchange, "/editor.js", "text/javascript; charset=UTF-8")
                    "/data-reset.js" -> static(exchange, "/data-reset.js", "text/javascript; charset=UTF-8")
                    "/service-area", "/service-area/" -> { requireEditorAccess(exchange, queryOnly = true); static(exchange, "/service-area.html", "text/html; charset=UTF-8") }
                    "/service-area.js" -> static(exchange, "/service-area.js", "text/javascript; charset=UTF-8")
                    "/service-area.css" -> static(exchange, "/service-area.css", "text/css; charset=UTF-8")
                    "/orders", "/orders/" -> { requireEditorAccess(exchange, queryOnly = true); static(exchange, "/orders.html", "text/html; charset=UTF-8") }
                    "/orders.js" -> static(exchange, "/orders.js", "text/javascript; charset=UTF-8")
                    "/orders.css" -> static(exchange, "/orders.css", "text/css; charset=UTF-8")
                    "/payment/return" -> static(exchange, "/payment-return.html", "text/html; charset=UTF-8")
                    "/api/data/clear" -> {
                        requireEditorAccess(exchange)
                        if(exchange.requestMethod!="POST") { methodNotAllowed(exchange,"POST");return }
                        checkWriteHeaders(exchange)
                        val bytes=exchange.requestBody.readNBytes(1025)
                        if(bytes.size>1024) throw ApiError(413,"Слишком большой запрос.")
                        val input=gson.fromJson(bytes.toString(Charsets.UTF_8),JsonObject::class.java)
                        if(input==null || input.requiredString("confirmation")!="CLEAR_ALL_DATA") throw ApiError(400,"Подтвердите удаление всех данных.")
                        synchronized(lock) {
                            if(closed || restarting) throw ApiError(409,"Служба перезапускается. Повторите после завершения.")
                            val application=orders ?: throw ApiError(503,"Хранилище данных не подключено.")
                            val webhook=activeWebhook
                            try { if(webhook==null) application.clearAllData() else webhook.clearAllData { application.clearAllData() } }
                            catch(_:java.sql.SQLException) { throw ApiError(500,"Не удалось очистить данные. Проверьте доступность базы и повторите операцию позже.") }
                        }
                        json(exchange,200,mapOf("cleared" to true))
                    }
                    "/api/orders" -> {
                        requireEditorAccess(exchange)
                        val repository = orders?.store ?: throw ApiError(503, "Хранилище заказов не подключено.")
                        when (exchange.requestMethod) {
                            "GET" -> {
                                val query = exchange.requestURI.rawQuery.orEmpty().split('&').filter { it.isNotBlank() }.map {
                                    URLDecoder.decode(it.substringBefore('='), Charsets.UTF_8) to URLDecoder.decode(it.substringAfter('=', ""), Charsets.UTF_8)
                                }.groupBy({ it.first }, { it.second })
                                require(query.values.all { it.size == 1 }) { "Укажите каждое условие фильтра один раз." }
                                val from = query["from"]?.single()?.let {
                                    runCatching { LocalDate.parse(it) }.getOrElse { throw ApiError(400, "Укажите дату в формате ГГГГ-ММ-ДД.") }
                                } ?: LocalDate.now(java.time.ZoneId.of("Europe/Moscow")).minusDays(10)
                                val onlyUncompleted = query["onlyUncompleted"]?.single()?.let {
                                    it.toBooleanStrictOrNull() ?: throw ApiError(400, "Фильтр выполнения должен быть true или false.")
                                } ?: true
                                val records = repository.orders(from, onlyUncompleted)
                                json(exchange, 200, mapOf("from" to from.toString(), "onlyUncompleted" to onlyUncompleted,
                                    "orders" to records, "csrfToken" to csrfToken,
                                    "navigatorUrl" to NavigatorRoutes.navigator(records), "mapsUrl" to NavigatorRoutes.maps(records)))
                            }
                            "PATCH" -> {
                                checkWriteHeaders(exchange)
                                val bytes = exchange.requestBody.readNBytes(4097)
                                if (bytes.size > 4096) throw ApiError(413, "Слишком большой запрос.")
                                val input = gson.fromJson(bytes.toString(Charsets.UTF_8), JsonObject::class.java)
                                require(input != null) { "Пустой запрос." }
                                val idValue = input.get("Id")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }
                                val id = idValue?.asString?.toLongOrNull()?.takeIf { it > 0 } ?: throw ApiError(400, "Укажите номер заказа.")
                                val completed = input.get("IsCompleted")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isBoolean }?.asBoolean
                                    ?: throw ApiError(400, "Укажите признак выполнения заказа.")
                                if (!repository.setCompleted(id, completed)) throw ApiError(404, "Заказ не найден.")
                                json(exchange, 200, mapOf("Id" to id, "IsCompleted" to completed))
                            }
                            else -> methodNotAllowed(exchange, "GET, PATCH")
                        }
                    }
                    "/yookassa/webhook" -> {
                        if (exchange.requestMethod != "POST") { methodNotAllowed(exchange, "POST"); return }
                        val bytes = exchange.requestBody.readNBytes(65537)
                        if (bytes.size > 65536) throw ApiError(413, "Payment notification too large")
                        val body = gson.fromJson(bytes.toString(Charsets.UTF_8), JsonObject::class.java)
                        require(body != null) { "Missing payment notification" }
                        val application = orders ?: throw ApiError(503, "Payment processing is unavailable")
                        try { application.paymentNotification(body) }
                        catch (_: IOException) { throw ApiError(502, "Payment verification unavailable; retry notification") }
                        exchange.sendResponseHeaders(200, -1)
                    }
                    "/api/address/normalize" -> {
                        requireEditorAccess(exchange)
                        if (exchange.requestMethod != "POST") { methodNotAllowed(exchange, "POST"); return }
                        checkWriteHeaders(exchange)
                        if (!snapshot.config.geocodingEnabled()) throw ApiError(409, "Геокодирование отключено. Выберите сервис и сохраните настройки.")
                        val bytes = exchange.requestBody.readNBytes(8193)
                        if (bytes.size > 8192) throw ApiError(413, "Слишком большой запрос проверки адреса.")
                        val input = gson.fromJson(bytes.toString(Charsets.UTF_8), JsonObject::class.java)
                        require(input != null) { "Пустой запрос проверки адреса." }
                        val address = input.requiredString("Address").trim()
                        require(address.isNotEmpty() && address.length <= 300) { "Введите адрес длиной от 1 до 300 символов." }
                        val provider = if (input.has("GeocodingProvider")) {
                            val name = input.requiredString("GeocodingProvider")
                            bot.GeocodingProvider.entries.find { it.name == name } ?: throw ApiError(400, "Неизвестный геокодер.")
                        } else snapshot.config.effectiveGeocodingProvider()
                        fun key(name: String): String = input.requiredString(name).also { value ->
                            require(value.isNotBlank() && value.none { it.isWhitespace() || it.isISOControl() }) { "Укажите ключи выбранного геокодера в настройках." }
                        }
                        try {
                            val normalizer = when (provider) {
                                bot.GeocodingProvider.Dadata -> addressNormalizerFactory(key("DadataApiKey"), key("DadataSecretKey"))
                                bot.GeocodingProvider.Yandex -> yandexNormalizerFactory(key("YandexApiKey"))
                                bot.GeocodingProvider.None -> throw ApiError(409, "Геокодирование отключено.")
                            }
                            val city = input.get("City")?.takeUnless { it.isJsonNull }?.asString ?: ""
                            val formatted = bot.CityAddressNormalizer(normalizer, city, restrictCity = !snapshot.config.serviceArea.enabled).normalize(address)
                            json(exchange, 200, mapOf("matched" to (formatted != null), "address" to formatted))
                        } catch (_: IOException) {
                            throw ApiError(502, "Геокодер не смог обработать запрос. Проверьте ключи, баланс и соединение; попробуйте позже.")
                        } catch (_: InterruptedException) {
                            Thread.currentThread().interrupt()
                            throw ApiError(503, "Проверка адреса прервана. Попробуйте позже.")
                        }
                    }
                    "/api/config" -> {
                        requireEditorAccess(exchange)
                        when (exchange.requestMethod) {
                            "GET" -> synchronized(lock) {
                                json(exchange, 200, mapOf("config" to snapshot.config, "version" to snapshot.version,
                                    "instanceId" to snapshot.instanceId, "csrfToken" to csrfToken,
                                    "restarting" to restarting, "restartError" to restartError,
                                    "webhookRegistration" to (activeWebhook?.registrationStatus ?: MaxWebhook.RegistrationStatus("disabled", "Бот выключен: укажите токен бота."))))
                            }
                            "PUT" -> {
                                checkWriteHeaders(exchange)
                                val bytes = exchange.requestBody.readNBytes(1_048_577)
                                if (bytes.size > 1_048_576) throw ApiError(413, "Сценарий слишком большой. Максимальный размер — 1 МБ.")
                                val pending = save(bytes.toString(Charsets.UTF_8), exchange.requestHeaders.getFirst("If-Match"))
                                // Enqueue even if the browser disconnects after the file was committed.
                                try {
                                    json(exchange, 202, mapOf("version" to pending.next.version, "previousInstanceId" to pending.previous.instanceId))
                                } finally {
                                    restarter.schedule({ restart(pending) }, 150, TimeUnit.MILLISECONDS)
                                }
                            }
                            else -> methodNotAllowed(exchange, "GET, PUT")
                        }
                    }
                    else -> json(exchange, 404, mapOf("error" to "Страница не найдена."))
                }
            } catch (e: ApiError) {
                json(exchange, e.status, mapOf("error" to e.message))
            } catch (_: JsonParseException) {
                json(exchange, 400, mapOf("error" to "Не удалось прочитать сценарий. Проверьте заполненные поля."))
            } catch (e: IllegalArgumentException) {
                json(exchange, 400, mapOf("error" to "Сценарий не прошёл проверку: ${e.message}"))
            } catch (_: IOException) {
                System.err.println("Editor request failed: file or connection unavailable.")
                if (exchange.responseCode == -1) json(exchange, 500, mapOf("error" to "Не удалось записать файл. Проверьте права доступа и свободное место."))
            }
        }
    }

    private fun requireEditorAccess(exchange: HttpExchange, queryOnly: Boolean = false) {
        val queryTokens = runCatching {
            exchange.requestURI.rawQuery.orEmpty().split('&').mapNotNull { part ->
                val pair = part.split('=', limit = 2)
                if (URLDecoder.decode(pair[0], Charsets.UTF_8) == "sid") URLDecoder.decode(pair.getOrElse(1) { "" }, Charsets.UTF_8) else null
            }
        }.getOrElse { throw ApiError(403, "Нет доступа к редактору.") }
        val headerTokens = if (queryOnly) emptyList() else exchange.requestHeaders["X-Editor-Sid"].orEmpty()
        val supplied = queryTokens + headerTokens
        if (queryTokens.size > 1 || headerTokens.size > 1 || supplied.isEmpty() || supplied.any {
                !MessageDigest.isEqual(editorSid.toByteArray(Charsets.UTF_8), it.toByteArray(Charsets.UTF_8))
            }) throw ApiError(403, "Нет доступа к редактору.")
    }

    private fun checkWriteHeaders(exchange: HttpExchange) {
        if (exchange.requestHeaders.getFirst("X-CSRF-Token") != csrfToken) throw ApiError(403, "Откройте редактор заново и повторите сохранение.")
        if (exchange.requestHeaders.getFirst("Content-Type")?.substringBefore(';')?.trim() != "application/json") {
            throw ApiError(415, "Ожидается сценарий в формате JSON.")
        }
        val origin = exchange.requestHeaders.getFirst("Origin")
        if (origin != null) {
            val uri = runCatching { URI(origin) }.getOrNull()
            if (uri == null || uri.scheme !in setOf("http", "https") || uri.rawUserInfo != null ||
                !uri.rawAuthority.equals(exchange.requestHeaders.getFirst("Host"), ignoreCase = true)) {
                throw ApiError(403, "Запрос с другого сайта отклонён.")
            }
        }
    }

    private fun save(source: String, expectedVersion: String?): Pending = synchronized(lock) {
        if (closed || restarting) throw ApiError(409, "Служба перезапускается. Дождитесь завершения.")
        if (expectedVersion == null || expectedVersion != snapshot.version) {
            throw ApiError(409, "Сценарий уже изменён в другой вкладке. Перезагрузите страницу, чтобы открыть актуальную версию.")
        }
        if (expectedVersion != hash(Files.readString(path))) {
            throw ApiError(409, "Файл сценария изменён вне редактора. Перезапустите приложение, затем откройте редактор заново.")
        }
        val config = MaxBotConfigLoader.parse(source)
        val normalized = MaxBotConfigLoader.serialize(config) + "\n"
        validateConfig(config)
        val next = Snapshot(normalized, config, hash(normalized))
        atomicWrite(normalized)
        restarting = true
        restartError = null
        Pending(snapshot, next)
    }

    private fun restart(pending: Pending) = synchronized(lock) {
        if (closed) return@synchronized
        stopRuntime()
        try {
            // Read the committed file again, rather than reusing the old bot configuration.
            val source = Files.readString(path)
            check(hash(source) == pending.next.version) { "Configuration changed during restart" }
            startRuntime(Snapshot(source, MaxBotConfigLoader.parse(source), hash(source)))
            println("Web service and MAX bot restarted after saving the scenario.")
        } catch (_: Exception) {
            System.err.println("Restart failed; restoring the previous configuration.")
            try {
                val changedExternally = runCatching { hash(Files.readString(path)) != pending.next.version }.getOrDefault(false)
                if (!changedExternally) atomicWrite(pending.previous.source)
                startRuntime(pending.previous.copy(instanceId = UUID.randomUUID().toString()))
                restartError = if (changedExternally) "Файл изменён вне редактора во время перезапуска. Предыдущая служба восстановлена, внешние изменения в файле сохранены. Перезапустите приложение вручную."
                    else "Не удалось запустить новый сценарий. Восстановлены предыдущий файл и служба."
            } catch (_: Exception) {
                System.err.println("Could not restore the web service. Restart the application manually.")
            }
        } finally {
            restarting = false
        }
    }

    private fun atomicWrite(source: String) {
        val temporary = Files.createTempFile(path.parent, ".bot-config-", ".tmp")
        try {
            Files.writeString(temporary, source)
            try {
                Files.move(temporary, path, ATOMIC_MOVE, REPLACE_EXISTING)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(temporary, path, REPLACE_EXISTING)
            }
        } finally { Files.deleteIfExists(temporary) }
    }

    private fun stopRuntime() {
        server?.stop(1)
        workers?.shutdownNow()
        server = null
        workers = null
    }

    override fun close() = synchronized(lock) {
        closed = true
        restarter.shutdownNow()
        registrations.shutdownNow()
        stopRuntime()
    }

    private fun static(exchange: HttpExchange, resource: String, type: String) {
        if (exchange.requestMethod !in setOf("GET", "HEAD")) { methodNotAllowed(exchange, "GET, HEAD"); return }
        val bytes = checkNotNull(javaClass.getResourceAsStream(resource)) { "Missing resource $resource" }.use { it.readAllBytes() }
        send(exchange, 200, bytes, type)
    }

    private fun methodNotAllowed(exchange: HttpExchange, allow: String) {
        exchange.responseHeaders.set("Allow", allow)
        json(exchange, 405, mapOf("error" to "Метод не поддерживается."))
    }

    private fun json(exchange: HttpExchange, status: Int, body: Any) = send(exchange, status, gson.toJson(body).toByteArray(Charsets.UTF_8), "application/json; charset=UTF-8")

    private fun send(exchange: HttpExchange, status: Int, bytes: ByteArray, type: String) {
        exchange.responseHeaders.set("Content-Type", type)
        exchange.responseHeaders.set("Cache-Control", "no-store")
        exchange.responseHeaders.set("X-Content-Type-Options", "nosniff")
        exchange.responseHeaders.set("Referrer-Policy", "no-referrer")
        exchange.responseHeaders.set("Content-Security-Policy", "default-src 'self'; style-src 'self' 'unsafe-inline'; frame-ancestors 'none'; base-uri 'none'; form-action 'self'")
        if (exchange.requestURI.path in setOf("/service-area", "/service-area/")) {
            // Domain-restricted browser keys need the origin, while sid must never be in the Referer.
            exchange.responseHeaders.set("Referrer-Policy", "strict-origin-when-cross-origin")
            // Only the dedicated map window loads the external SDK and its modules/tiles.
            val domains = "https://api-maps.yandex.ru https://*.api-maps.yandex.ru https://*.maps.yandex.net https://yandex.ru"
            exchange.responseHeaders.set("Content-Security-Policy", "default-src 'self'; " +
                "script-src 'self' 'unsafe-eval' $domains https://suggest-maps.yandex.ru https://yastatic.net; " +
                "connect-src 'self' $domains https://suggest-maps.yandex.ru https://*.taxi.yandex.net; " +
                "img-src 'self' data: blob: $domains; style-src 'self' 'unsafe-inline' blob:; " +
                "frame-src https://api-maps.yandex.ru; child-src https://api-maps.yandex.ru; " +
                "frame-ancestors 'none'; base-uri 'none'; form-action 'self'")
        }
        if (exchange.requestMethod == "HEAD") {
            exchange.responseHeaders.set("Content-Length", bytes.size.toString())
            exchange.sendResponseHeaders(status, -1)
        } else {
            exchange.sendResponseHeaders(status, bytes.size.toLong())
            exchange.responseBody.write(bytes)
        }
    }

    private fun hash(source: String) = MessageDigest.getInstance("SHA-256").digest(source.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
}
