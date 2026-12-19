package orders

import bot.AddressNormalizer
import bot.BotApi
import bot.MaxBotConfig
import bot.Service
import bot.requiredObject
import bot.requiredString
import bot.withAddressLocation
import bot.requestLocationButton
import bot.FormattedAddress
import bot.GeoPoint
import com.google.gson.Gson
import com.google.gson.JsonObject
import java.io.IOException
import java.math.RoundingMode
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.ResolverStyle
import java.util.UUID

class CheckoutService(private val config: MaxBotConfig, val store: OrderStore,
    private val normalizer: AddressNormalizer?, private val payments: PaymentGateway?, private val api: BotApi?,
    private val clock: Clock = Clock.system(ZoneId.of("Europe/Moscow"))) {
    private val gson = Gson()
    private val dateFormat = DateTimeFormatter.ofPattern("dd.MM.uuuu").withResolverStyle(ResolverStyle.STRICT)

    fun replay(key: String, chatId: Long, userId: Long) = store.response(key, chatId, userId)
    fun delivered(key: String) = store.delivered(key)
    fun markDelivered(key: String) = store.markDelivered(key)
    fun leave(chatId: Long, userId: Long) = store.leave(chatId, userId)

    @Synchronized fun select(chatId: Long, userId: Long, service: Service, eventKey: String): JsonObject {
        replay(eventKey, chatId, userId)?.let { return it }
        if (normalizer == null || payments == null || config.city.isBlank()) return message("Оформление заказа временно недоступно. Попробуйте позже.")
        val amount = runCatching { service.price.setScale(2, RoundingMode.UNNECESSARY) }.getOrNull()
        if (amount == null || amount.signum() <= 0) return message("Эту услугу пока нельзя оплатить. Свяжитесь с исполнителем.")
        val draft = CheckoutDraft(chatId = chatId, userId = userId, serviceName = service.name, price = amount.toPlainString(), serviceId = service.id)
        return commit(draft, eventKey, prompt(draft))
    }

    @Synchronized fun offerAgain(chatId: Long, userId: Long, eventKey: String): JsonObject? {
        replay(eventKey, chatId, userId)?.let { return it }
        val order = store.latestOrder(chatId, userId) ?: return null
        val service = config.services.singleOrNull { it.id == order.ServiceId } ?: return null
        if (normalizer == null || payments == null || config.city.isBlank()) return null
        val amount = runCatching { service.price.setScale(2, RoundingMode.UNNECESSARY) }.getOrNull() ?: return null
        if (amount.signum() <= 0) return null
        val previous = CheckoutDraft(chatId = chatId, userId = userId, serviceName = service.name, price = amount.toPlainString(),
            serviceId = service.id, stage = "REORDER_CONFIRM",
            address = FormattedAddress(order.Address, latitude = order.AddressLatitude, longitude = order.AddressLongitude))
        return commit(previous, eventKey, prompt(previous))
    }

    @Synchronized fun text(chatId: Long, userId: Long, text: String, eventKey: String): JsonObject? {
        replay(eventKey, chatId, userId)?.let { return it }
        val draft = store.current(chatId, userId) ?: return null
        return when (draft.stage) {
            "ADDRESS_CHOICE", "ADDRESS", "ADDRESS_CONFIRM" -> {
                if (text.isBlank() || text.length > 300) return commit(draft, eventKey, message("Введите город, улицу и дом, не больше 300 символов."))
                resolveAddress(draft, eventKey, false) { normalizer?.normalize(text) }
            }
            "EMAIL" -> {
                val email = text.trim()
                if (email.length > 254 || !email.matches(Regex("[^\\s@]+@[^\\s@]+\\.[^\\s@]+")))
                    return commit(draft, eventKey, message("Введите email для получения чека, например name@example.ru."))
                val next = draft.copy(email = email, stage = "PHONE", nonce = nonce())
                commit(next, eventKey, prompt(next))
            }
            "PHONE" -> {
                if (!text.matches(Regex("[+0-9() .-]+"))) return commit(draft, eventKey, message("Введите телефон для связи, например +7 999 123-45-67."))
                var digits = text.filter { it.isDigit() }
                if (digits.length == 10) digits = "7$digits"
                if (digits.length == 11 && digits.startsWith("8")) digits = "7" + digits.drop(1)
                if (digits.length !in 10..15 || digits.startsWith("0")) return commit(draft, eventKey, message("Проверьте номер телефона и введите его заново."))
                val next = draft.copy(phone = "+$digits", stage = "DATE", nonce = nonce())
                commit(next, eventKey, prompt(next))
            }
            "DATE" -> {
                val date = runCatching { LocalDate.parse(text.trim(), dateFormat) }.getOrElse {
                    runCatching { LocalDate.parse(text.trim()) }.getOrNull()
                }
                if (date == null || date < LocalDate.now(clock)) return commit(draft, eventKey,
                    message("Введите дату не раньше сегодняшнего дня в формате ДД.ММ.ГГГГ, например ${LocalDate.now(clock).format(dateFormat)}."))
                createPayment(draft.copy(serviceDate = date.toString(), stage = "PAYMENT_CREATING", nonce = nonce()), eventKey)
            }
            "PAYMENT_CREATING" -> createPayment(draft, eventKey)
            else -> commit(draft, eventKey, prompt(draft))
        }
    }

    @Synchronized fun location(chatId: Long, userId: Long, point: GeoPoint, eventKey: String): JsonObject? {
        replay(eventKey, chatId, userId)?.let { return it }
        val draft = store.current(chatId, userId) ?: return null
        if (draft.stage !in setOf("ADDRESS_CHOICE", "ADDRESS", "ADDRESS_CONFIRM")) return commit(draft, eventKey, prompt(draft))
        return resolveAddress(draft, eventKey, true) { normalizer?.reverse(point.latitude, point.longitude) }
    }

    private fun resolveAddress(draft: CheckoutDraft, key: String, fromLocation: Boolean, lookup: () -> FormattedAddress?): JsonObject {
        val nextInput = draft.copy(stage = "ADDRESS", address = null, nonce = nonce())
        val address = try { lookup() } catch (_: IOException) {
            return commit(nextInput, key, message("Не удалось проверить адрес. Попробуйте ещё раз позже или введите адрес вручную.", addressButtons(nextInput)))
        }
        if (address?.latitude == null || address.longitude == null || !address.latitude.isFinite() || !address.longitude.isFinite() ||
            address.latitude !in -90.0..90.0 || address.longitude !in -180.0..180.0 || (address.coordinateQuality != null && address.coordinateQuality !in 0..1)) {
            return commit(nextInput, key, message("Не удалось определить адрес дома в городе ${config.city}. Введите улицу и дом вручную или отправьте другое местоположение.", addressButtons(nextInput)))
        }
        val next = draft.copy(stage = "ADDRESS_CONFIRM", address = address, nonce = nonce())
        val heading = if (fromLocation) "Ближайший адрес по местоположению. Проверьте дом внимательно:" else "Проверьте адрес:"
        return commit(next, key, message("$heading\n\n${address.formatted}\n\nВсё верно?", listOf(
            callback("Подтвердить", next, "confirm"), callback("Ввести заново", next, "address"))).withAddressLocation(address))
    }

    private fun addressButtons(draft: CheckoutDraft): List<Map<String, Any>> = listOf(callback("Ввести адрес", draft, "manual"), requestLocationButton())

    @Synchronized fun callback(chatId: Long, userId: Long, payload: String, eventKey: String): JsonObject? {
        replay(eventKey, chatId, userId)?.let { return it }
        val parts = payload.split(':')
        if (parts.size != 4 || parts[0] != "order") return null
        val draft = store.current(chatId, userId) ?: return null
        if (draft.id != parts[2] || draft.nonce != parts[3]) return null
        return when {
            parts[1] == "repeat" && draft.stage == "REORDER_CONFIRM" -> {
                if (config.services.none { it.id == draft.serviceId }) return commit(draft, eventKey,
                    message("Эта услуга больше недоступна. Выберите другую услугу.", listOf(callback("Обычный выбор", draft, "menu"))))
                val next = draft.copy(stage = "EMAIL", nonce = nonce())
                commit(next, eventKey, prompt(next))
            }
            parts[1] == "manual" && draft.stage in setOf("ADDRESS_CHOICE", "ADDRESS") -> {
                val next = draft.copy(stage = "ADDRESS", address = null, nonce = nonce())
                commit(next, eventKey, prompt(next))
            }
            parts[1] == "address" && draft.stage == "ADDRESS_CONFIRM" -> {
                val next = draft.copy(stage = "ADDRESS_CHOICE", address = null, nonce = nonce())
                commit(next, eventKey, prompt(next))
            }
            parts[1] == "confirm" && draft.stage == "ADDRESS_CONFIRM" -> {
                val next = draft.copy(stage = "EMAIL", nonce = nonce())
                commit(next, eventKey, prompt(next))
            }
            parts[1] == "pay" && draft.stage == "PAYMENT_CREATING" -> createPayment(draft, eventKey)
            parts[1] == "pay" && draft.stage == "CANCELED" -> createPayment(draft.copy(stage = "PAYMENT_CREATING",
                paymentId = null, paymentUrl = null, paymentAttempt = nonce(), paymentCreatedAt = null, nonce = nonce()), eventKey)
            else -> null
        }
    }

    @Synchronized fun beginAgain(chatId: Long, userId: Long, payload: String): Boolean {
        val parts = payload.split(':')
        if (parts.size != 4 || parts[0] != "order" || parts[1] !in setOf("again", "menu")) return false
        val draft = store.draft(parts[2]) ?: return false
        val allowed = if (parts[1] == "menu") setOf("PAID", "CANCELED", "AWAITING_PAYMENT", "REORDER_CONFIRM") else setOf("PAID", "CANCELED", "AWAITING_PAYMENT")
        if (draft.chatId != chatId || draft.userId != userId || draft.nonce != parts[3] || draft.stage !in allowed) return false
        val active = store.current(chatId, userId)
        if (active != null && active.id != draft.id && active.stage !in setOf("PAID", "CANCELED")) return false
        store.leave(chatId, userId)
        return true
    }

    private fun createPayment(draft: CheckoutDraft, eventKey: String): JsonObject {
        val gateway = payments ?: return commit(draft, eventKey, message("Оплата временно недоступна. Попробуйте позже.", listOf(callback("Повторить", draft, "pay"))))
        // YooKassa retains idempotency keys for 24 hours. Never blindly issue a new charge after expiry.
        if (draft.paymentCreatedAt != null && Duration.between(Instant.parse(draft.paymentCreatedAt), clock.instant()) >= Duration.ofHours(23)) {
            return commit(draft, eventKey, message("Не удалось безопасно восстановить старую попытку оплаты. Свяжитесь с исполнителем; повторный платёж автоматически не создаётся."))
        }
        val pending = if (draft.paymentCreatedAt == null) draft.copy(paymentCreatedAt = clock.instant().toString()) else draft
        store.save(pending)
        val payment = try { gateway.create(pending) } catch (_: IOException) {
            return commit(pending, eventKey, message("Не удалось получить ссылку на оплату. Повторите попытку — новый платёж повторно не создастся.", listOf(callback("Повторить получение ссылки", pending, "pay"))))
        }
        require(payment.checkoutId == draft.id && payment.amount.toBigDecimal().compareTo(draft.price.toBigDecimal()) == 0 && payment.currency == "RUB") { "Payment details mismatch" }
        val next = pending.copy(paymentId = payment.id, paymentUrl = payment.confirmationUrl,
            stage = if (payment.status == "canceled") "CANCELED" else "AWAITING_PAYMENT")
        store.save(next)
        if (payment.status == "succeeded" && payment.paid) recordPaid(next, payment)
        val actual = store.draft(next.id) ?: next
        return commit(actual, eventKey, prompt(actual))
    }

    @Synchronized fun paymentNotification(update: JsonObject) {
        require(update.requiredString("type") == "notification") { "Invalid payment notification" }
        val event = update.requiredString("event")
        if (event !in setOf("payment.succeeded", "payment.canceled")) return
        val body = update.requiredObject("object")
        val id = body.requiredString("id")
        val checkoutId = if (body.has("metadata") && !body.get("metadata").isJsonNull) {
            val metadata = body.requiredObject("metadata")
            if (metadata.has("checkout_id")) metadata.requiredString("checkout_id") else null
        } else null
        val draft = if (checkoutId != null) store.draft(checkoutId) else store.findByPayment(id)
        if (draft == null || (draft.paymentId != null && draft.paymentId != id)) return
        if (draft.stage == "PAID") return
        // The webhook body is untrusted: verify everything against authenticated YooKassa GET.
        val payment = requireNotNull(payments) { "Payment gateway not configured" }.get(id)
        if (payment.id != id || payment.checkoutId != draft.id || payment.currency != "RUB" ||
            payment.amount.toBigDecimal().compareTo(draft.price.toBigDecimal()) != 0) throw IllegalArgumentException("Payment mismatch")
        if (payment.status == "succeeded" && payment.paid) recordPaid(draft, payment)
        else if (payment.status == "canceled") store.save(draft.copy(stage = "CANCELED", paymentId = id))
        else throw IOException("Payment status is not final; retry notification")
    }
    private fun recordPaid(draft: CheckoutDraft, payment: Payment) {
        require(draft.stage in setOf("PAYMENT_CREATING", "AWAITING_PAYMENT", "PAID")) { "Checkout is incomplete" }
        require(draft.email.isNotBlank() && draft.phone.isNotBlank() && draft.serviceDate.isNotBlank()) { "Checkout is incomplete" }
        val paid = draft.copy(stage = "PAID", paymentId = payment.id)
        store.recordPaid(paid, payment.id, prompt(paid))
    }
    @Synchronized fun flushNotifications() {
        val max = api ?: return
        for (notification in store.notifications()) {
            try { max.sendMessage(notification.chatId, notification.body); store.notificationDelivered(notification.paymentId) }
            catch (_: IOException) { return }
        }
    }
    private fun commit(draft: CheckoutDraft, key: String, body: JsonObject): JsonObject { store.transition(draft, key, body); return body }
    private fun prompt(draft: CheckoutDraft): JsonObject = when (draft.stage) {
        "REORDER_CONFIRM" -> message("Повторить последнюю услугу на тот же адрес?\n\nУслуга: ${draft.serviceName.take(500)}\nСтоимость: ${draft.price} ₽\nАдрес: ${draft.address!!.formatted}\n\nПосле подтверждения укажите контакты и новую дату.",
            listOf(callback("Да, заказать снова", draft, "repeat"), callback("Обычный выбор", draft, "menu"))).withAddressLocation(draft.address)
        "ADDRESS_CHOICE" -> message("Вы выбрали: ${draft.serviceName.take(500)}\nСтоимость: ${draft.price} ₽\n\nВведите адрес вручную или укажите местоположение. Как вам удобнее?", addressButtons(draft))
        "ADDRESS" -> message("Введите адрес: улицу и дом. Город ${config.city} добавится автоматически, если вы его не указали.", listOf(requestLocationButton()))
        "EMAIL" -> message("Адрес подтверждён: ${draft.address!!.formatted}\n\nВведите email для получения чека.")
        "PHONE" -> message("Введите номер телефона для связи, например +7 999 123-45-67.")
        "DATE" -> message("Когда нужна услуга? Введите дату в формате ДД.ММ.ГГГГ.")
        "PAID" -> message("Оплата получена. Заказ «${draft.serviceName.take(500)}» на ${draft.serviceDate} взят в работу.", listOf(callback("Заказать еще раз", draft, "again")))
        "CANCELED" -> message("Платёж отменён. Можно получить новую ссылку на оплату.", listOf(callback("Оплатить заново", draft, "pay"), callback("Выбрать другую услугу", draft, "menu")))
        "AWAITING_PAYMENT" -> message("Заказ: ${draft.serviceName.take(500)}\nАдрес: ${draft.address!!.formatted}\nДата: ${draft.serviceDate}\nК оплате: ${draft.price} ₽\n\nПосле оплаты придёт подтверждение.", buildList {
            draft.paymentUrl?.let { add(mapOf("type" to "link", "text" to "Оплатить ${draft.price} ₽", "url" to it)) }
            add(callback("Выбрать другую услугу", draft, "menu"))
        })
        else -> message("Получаем ссылку на оплату…", listOf(callback("Повторить получение ссылки", draft, "pay")))
    }
    private fun callback(text: String, draft: CheckoutDraft, action: String) = mapOf("type" to "callback", "text" to text, "payload" to "order:$action:${draft.id}:${draft.nonce}")
    private fun nonce() = UUID.randomUUID().toString()
    private fun message(text: String, buttons: List<Map<String, Any>> = emptyList()): JsonObject = gson.toJsonTree(mapOf(
        "text" to text.take(4000), "attachments" to if (buttons.isEmpty()) emptyList<Any>() else listOf(mapOf("type" to "inline_keyboard", "payload" to mapOf("buttons" to buttons.map { listOf(it) })))
    )).asJsonObject
}
