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
import bot.RestartConversation
import bot.addressConfirmationHeading
import bot.areaRejection
import com.google.gson.Gson
import com.google.gson.JsonObject
import java.io.IOException
import java.math.RoundingMode
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.util.UUID

class CheckoutService(private val config: MaxBotConfig, val store: OrderStore,
    private val normalizer: AddressNormalizer?, private val payments: PaymentGateway?, private val api: BotApi?,
    private val clock: Clock = Clock.system(ZoneId.of("Europe/Moscow")), private val contactToken:String? = config.botToken) {
    private val gson = Gson()

    fun replay(key: String, chatId: Long, userId: Long) = store.response(key, chatId, userId)
    fun delivered(key: String) = store.delivered(key)
    fun markDelivered(key: String) = store.markDelivered(key)
    fun leave(chatId: Long, userId: Long) = store.leave(chatId, userId)
    @Synchronized fun clearAllData() = store.clearAllData()

    @Synchronized fun select(chatId: Long, userId: Long, service: Service, eventKey: String): JsonObject {
        replay(eventKey, chatId, userId)?.let { return it }
        val amount = runCatching { service.price.setScale(2, RoundingMode.UNNECESSARY) }.getOrNull()
        if (amount == null || amount.signum() <= 0) throw RestartConversation("Эту услугу пока нельзя заказать.")
        val draft = CheckoutDraft(chatId = chatId, userId = userId, serviceName = service.name, price = amount.toPlainString(), serviceId = service.id, createdAt = clock.instant().toString())
        return commit(draft, eventKey, prompt(draft))
    }

    @Synchronized fun offerAgain(chatId: Long, userId: Long, eventKey: String): JsonObject? {
        replay(eventKey, chatId, userId)?.let { return it }
        val order = store.latestOrder(chatId, userId) ?: return null
        val service = config.services.singleOrNull { it.id == order.ServiceId } ?: return null
        val amount = runCatching { service.price.setScale(2, RoundingMode.UNNECESSARY) }.getOrNull() ?: return null
        if (amount.signum() <= 0) return null
        val source = store.findByPayment(order.PaymentId)?.address
        val previous = CheckoutDraft(chatId = chatId, userId = userId, serviceName = service.name, price = amount.toPlainString(),
            serviceId = service.id, stage = "REORDER_CONFIRM", email = order.Email, phone = order.Phone, reuseContacts = true, createdAt = clock.instant().toString(),
            address = FormattedAddress(order.Address, latitude = order.AddressLatitude, longitude = order.AddressLongitude,
                needsReview = source?.needsReview ?: false, coordinateQuality = source?.coordinateQuality, fromLocation = source?.fromLocation ?: false))
        config.areaRejection(previous.address)?.let { return addressRetry(previous, eventKey, it) }
        return commit(previous, eventKey, prompt(previous))
    }

    @Synchronized fun text(chatId: Long, userId: Long, text: String, eventKey: String): JsonObject? {
        replay(eventKey, chatId, userId)?.let { return it }
        val draft = store.current(chatId, userId) ?: return null
        return when (draft.stage) {
            "ADDRESS_CHOICE", "ADDRESS", "ADDRESS_CONFIRM" -> {
                if (!config.geocodingEnabled()) throw RestartConversation("Ввод адреса текстом отключён. Укажите местоположение кнопкой бота.")
                if (text.isBlank() || text.length > 300) throw RestartConversation("Адрес должен содержать от 1 до 300 символов.")
                if (normalizer == null) return addressRetry(draft, eventKey, "Проверка адреса недоступна. Укажите ключи выбранного геокодера в настройках.")
                resolveAddress(draft, eventKey) { normalizer.normalize(text) }
            }
            "EMAIL" -> {
                val email = text.trim()
                if (email.length > 254 || !email.matches(Regex("[^\\s@]+@[^\\s@]+\\.[^\\s@]+")))
                    throw RestartConversation("Не удалось распознать email.")
                if(draft.phone.isNotBlank()) store.saveContact(userId,draft.phone,email)
                if (draft.phone.isNotBlank()) createPayment(draft.copy(email = email, stage = "PAYMENT_CREATING", nonce = nonce()), eventKey)
                else {
                    // Finish contact collection for drafts created before the phone-first flow.
                    val next = draft.copy(email = email, stage = "PHONE", nonce = nonce())
                    commit(next, eventKey, prompt(next))
                }
            }
            "PHONE" -> {
                config.areaRejection(draft.address)?.let { return addressRetry(draft, eventKey, it) }
                commit(draft,eventKey,phoneRequest(reminder = true))
            }
            // Resume drafts written by versions that still asked for a service date.
            "DATE" -> createPayment(draft.copy(stage = "PAYMENT_CREATING", nonce = nonce()), eventKey)
            "PAYMENT_CREATING" -> createPayment(draft, eventKey)
            else -> throw RestartConversation("Для продолжения используйте кнопки бота.")
        }
    }

    @Synchronized fun contact(chatId:Long,userId:Long,body:JsonObject,eventKey:String):JsonObject? {
        replay(eventKey,chatId,userId)?.let { return it }
        val draft=store.current(chatId,userId) ?: return null
        if(draft.stage!="PHONE") throw RestartConversation("На этом шаге отправка контакта не ожидается.")
        config.areaRejection(draft.address)?.let { return addressRetry(draft,eventKey,it) }
        val phone=bot.ContactAttachment.phone(body,userId,contactToken)
        val contact=store.saveContact(userId,phone,draft.email)
        val next=draft.copy(phone=contact.PhoneNumber,email=contact.email,stage="PAYMENT_METHOD",nonce=nonce())
        return commit(next,eventKey,prompt(next))
    }

    private fun afterAddress(draft:CheckoutDraft,key:String):JsonObject {
        val saved=store.contact(draft.userId)
        val next=if(saved!=null && saved.PhoneNumber.isNotBlank()) draft.copy(phone=saved.PhoneNumber,email=saved.email,stage="PAYMENT_METHOD",nonce=nonce())
            else draft.copy(phone="",stage="PHONE",nonce=nonce())
        return commit(next,key,prompt(next))
    }

    @Synchronized fun location(chatId: Long, userId: Long, point: GeoPoint, eventKey: String): JsonObject? {
        replay(eventKey, chatId, userId)?.let { return it }
        val draft = store.current(chatId, userId) ?: return null
        if (draft.stage !in setOf("ADDRESS_CHOICE", "ADDRESS", "ADDRESS_CONFIRM")) throw RestartConversation("На этом шаге местоположение не ожидается.")
        return resolveAddress(draft, eventKey) { bot.locationAddress(point, if (config.geocodingEnabled()) normalizer else null) }
    }

    private fun resolveAddress(draft: CheckoutDraft, key: String, lookup: () -> FormattedAddress?): JsonObject {
        val address = try { lookup() } catch (_: IOException) {
            return addressRetry(draft, key, "Не удалось проверить адрес.")
        }
        if (address?.latitude == null || address.longitude == null || !address.latitude.isFinite() || !address.longitude.isFinite() ||
            address.latitude !in -90.0..90.0 || address.longitude !in -180.0..180.0 || (address.coordinateQuality != null && address.coordinateQuality !in 0..4)) {
            val place = config.city.trim().takeIf { it.isNotEmpty() }?.let { " в городе $it" }.orEmpty()
            return addressRetry(draft, key, "Не удалось распознать адрес с координатами$place.")
        }
        val next = draft.copy(stage = "ADDRESS_CONFIRM", address = address, nonce = nonce())
        config.areaRejection(address)?.let { return addressRetry(draft, key, it) }
        val heading = addressConfirmationHeading(address)
        return commit(next, key, message("$heading\n\n${address.formatted}\n\nВсё верно?", listOf(
            callback("Подтвердить", next, "confirm"), callback("Ввести заново", next, "address"))).withAddressLocation(address))
    }

    private fun addressRetry(draft: CheckoutDraft, key: String, explanation: String): JsonObject {
        val next = draft.copy(stage = "ADDRESS_CHOICE", address = null, email = "", phone = "", reuseContacts = false, nonce = nonce())
        return commit(next, key, message("$explanation\n\nВведите адрес заново или укажите точку на карте.", addressButtons(next, retry = true)))
    }

    private fun addressButtons(draft: CheckoutDraft, retry: Boolean = false): List<Map<String, Any>> = buildList {
        if (config.geocodingEnabled()) add(callback(if (retry) "Ввести адрес заново" else "Ввести адрес", draft, "manual"))
        add(requestLocationButton())
    }

    @Synchronized fun callback(chatId: Long, userId: Long, payload: String, eventKey: String): JsonObject? {
        replay(eventKey, chatId, userId)?.let { return it }
        val parts = payload.split(':')
        if (parts.size != 4 || parts[0] != "order") return null
        val draft = store.current(chatId, userId) ?: return null
        if (draft.id != parts[2] || draft.nonce != parts[3]) return null
        return when {
            parts[1] == "repeat" && draft.stage == "REORDER_CONFIRM" -> {
                config.areaRejection(draft.address)?.let { return addressRetry(draft, eventKey, it) }
                if (config.services.none { it.id == draft.serviceId }) throw RestartConversation("Эта услуга больше недоступна.")
                afterAddress(draft,eventKey)
            }
            parts[1] == "manual" && config.geocodingEnabled() && draft.stage in setOf("ADDRESS_CHOICE", "ADDRESS") -> {
                val next = draft.copy(stage = "ADDRESS", address = null, nonce = nonce())
                commit(next, eventKey, prompt(next))
            }
            parts[1] == "address" && draft.stage == "ADDRESS_CONFIRM" -> {
                val next = draft.copy(stage = "ADDRESS_CHOICE", address = null, nonce = nonce())
                commit(next, eventKey, prompt(next))
            }
            parts[1] == "confirm" && draft.stage == "ADDRESS_CONFIRM" -> {
                config.areaRejection(draft.address)?.let { return addressRetry(draft, eventKey, it) }
                afterAddress(draft,eventKey)
            }
            parts[1] == "online" && draft.stage == "PAYMENT_METHOD" -> {
                config.areaRejection(draft.address)?.let { return addressRetry(draft, eventKey, it) }
                require(draft.phone.isNotBlank()) { "Checkout is incomplete" }
                val saved=store.contact(userId)
                if (!saved?.email.isNullOrBlank()) createPayment(draft.copy(email=saved!!.email,stage = "PAYMENT_CREATING", nonce = nonce()), eventKey)
                else {
                    val next = draft.copy(stage = "EMAIL", email = "", nonce = nonce())
                    commit(next, eventKey, prompt(next))
                }
            }
            parts[1] == "onsite" && draft.stage == "PAYMENT_METHOD" -> {
                config.areaRejection(draft.address)?.let { return addressRetry(draft, eventKey, it) }
                require(draft.phone.isNotBlank()) { "Checkout is incomplete" }
                val next = draft.copy(stage = "ON_SITE", nonce = nonce())
                val response = message("Заказ оформлен с оплатой на месте. Подтверждение придёт отдельным сообщением.")
                store.recordOnSite(next, eventKey, response, prompt(next))
                response
            }
            parts[1] == "pay" && draft.stage == "PAYMENT_CREATING" -> createPayment(draft, eventKey)
            parts[1] == "pay" && draft.stage == "AWAITING_PAYMENT" -> commit(draft, eventKey, prompt(draft))
            parts[1] == "pay" && draft.stage == "CANCELED" -> createPayment(draft.copy(stage = "PAYMENT_CREATING",
                paymentId = null, paymentUrl = null, paymentAttempt = nonce(), paymentCreatedAt = null,
                paymentIssuedAt = null, paymentLastCheckedAt = null, paymentReminderSent = false, nonce = nonce()), eventKey)
            else -> null
        }
    }

    @Synchronized fun beginAgain(chatId: Long, userId: Long, payload: String): Boolean {
        val parts = payload.split(':')
        if (parts.size != 4 || parts[0] != "order" || parts[1] !in setOf("again", "menu")) return false
        val draft = store.draft(parts[2]) ?: return false
        val allowed = if (parts[1] == "menu") setOf("PAID", "ON_SITE", "CANCELED", "AWAITING_PAYMENT", "REORDER_CONFIRM") else setOf("PAID", "ON_SITE", "CANCELED", "AWAITING_PAYMENT")
        if (draft.chatId != chatId || draft.userId != userId || draft.nonce != parts[3] || draft.stage !in allowed) return false
        val active = store.current(chatId, userId)
        if (active != null && active.id != draft.id && active.stage !in setOf("PAID", "ON_SITE", "CANCELED")) return false
        store.leave(chatId, userId)
        return true
    }

    private fun createPayment(draft: CheckoutDraft, eventKey: String): JsonObject {
        if (draft.paymentCreatedAt == null && draft.paymentId == null) {
            config.areaRejection(draft.address)?.let { return addressRetry(draft, eventKey, it) }
        }
        val gateway = payments
        if (gateway == null) {
            if (draft.paymentId != null || draft.paymentCreatedAt != null) throw RestartConversation("Настройки оплаты изменились. Начните новый заказ.")
            store.save(draft)
            val payment = Payment("demo-${draft.id}", "succeeded", true, draft.price, "RUB", draft.id)
            recordPaid(draft, payment)
            val paid = requireNotNull(store.draft(draft.id))
            return commit(paid, eventKey, message("<здесь будет ссылка на оплату>\n\nПодтверждение заказа придёт отдельным сообщением."))
        }
        // YooKassa retains idempotency keys for 24 hours. Never blindly issue a new charge after expiry.
        if (draft.paymentCreatedAt != null && Duration.between(Instant.parse(draft.paymentCreatedAt), clock.instant()) >= Duration.ofHours(23)) {
            throw RestartConversation("Не удалось безопасно восстановить старую попытку оплаты. Свяжитесь с исполнителем.")
        }
        val pending = if (draft.paymentCreatedAt == null) draft.copy(paymentCreatedAt = clock.instant().toString()) else draft
        store.save(pending)
        val payment = try { gateway.create(pending) } catch (_: IOException) {
            throw RestartConversation("Не удалось получить ссылку на оплату.")
        }
        require(payment.checkoutId == draft.id && payment.amount.toBigDecimal().compareTo(draft.price.toBigDecimal()) == 0 && payment.currency == "RUB") { "Payment details mismatch" }
        val next = pending.copy(paymentId = payment.id, paymentUrl = payment.confirmationUrl, paymentIssuedAt = clock.instant().toString(),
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
        if (draft.stage in setOf("PAID", "ON_SITE")) return
        // The webhook body is untrusted: verify everything against authenticated YooKassa GET.
        val payment = requireNotNull(payments) { "Payment gateway not configured" }.get(id)
        verifyPayment(draft, id, payment)
        if (payment.status == "succeeded" && payment.paid) recordPaid(draft, payment)
        else if (payment.status == "canceled") unpaid(draft.copy(stage = "CANCELED", paymentId = id))
        else throw IOException("Payment status is not final; retry notification")
    }
    private fun verifyPayment(draft: CheckoutDraft, id: String, payment: Payment) {
        require(payment.id == id && payment.checkoutId == draft.id && payment.currency == "RUB" &&
            payment.amount.toBigDecimal().compareTo(draft.price.toBigDecimal()) == 0) { "Payment mismatch" }
    }

    /** Deadlines live in SQLite, so missed webhooks are also recovered after a restart. */
    fun checkPendingPayments() {
        val gateway = payments ?: return
        for (candidate in store.pendingPayments()) {
            try {
                val checking = synchronized(this) {
                    val draft = store.draft(candidate.id) ?: return@synchronized null
                    if (draft.stage != "AWAITING_PAYMENT") return@synchronized null
                    val issued = draft.paymentIssuedAt ?: draft.paymentCreatedAt ?: draft.createdAt
                    if (Duration.between(Instant.parse(issued), clock.instant()) < Duration.ofMinutes(11)) return@synchronized null
                    if (draft.paymentLastCheckedAt != null && Duration.between(Instant.parse(draft.paymentLastCheckedAt), clock.instant()) < Duration.ofMinutes(1)) return@synchronized null
                    draft.copy(paymentLastCheckedAt = clock.instant().toString()).also { store.save(it) }
                } ?: continue
                val id = requireNotNull(checking.paymentId)
                // Network I/O must not hold the conversation lock.
                val payment = gateway.get(id)
                synchronized(this) {
                    val current = store.draft(checking.id) ?: return@synchronized
                    if (current.stage != "AWAITING_PAYMENT" || current.paymentId != id) return@synchronized
                    verifyPayment(current, id, payment)
                    when {
                        payment.status == "succeeded" && payment.paid -> recordPaid(current, payment)
                        payment.status == "canceled" -> unpaid(current.copy(stage = "CANCELED"))
                        payment.status in setOf("pending", "waiting_for_capture") -> unpaid(current)
                        else -> throw IOException("Unknown payment status")
                    }
                }
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return
            } catch (_: Exception) {
                // A failed check is not evidence that the payment was unsuccessful.
                System.err.println("Payment status check will be retried.")
            }
        }
    }

    private fun unpaid(draft: CheckoutDraft) {
        if (draft.paymentReminderSent && draft.stage != "CANCELED") { store.save(draft); return }
        val next = draft.copy(paymentReminderSent = true)
        val pay = if (next.stage == "AWAITING_PAYMENT" && next.paymentUrl != null)
            mapOf("type" to "link", "text" to "Оплатить", "url" to next.paymentUrl) else callback("Оплатить", next, "pay")
        val prefix = if (next.stage == "CANCELED") "canceled" else "unpaid"
        store.saveWithNotification(next, "$prefix:${requireNotNull(draft.paymentId)}", message(
            "Заказ «${draft.serviceName.take(500)}» не оплачен. Вы можете перейти к оплате или вернуться в главное меню.",
            listOf(pay, callback("В главное меню", next, "menu"))))
    }
    private fun recordPaid(draft: CheckoutDraft, payment: Payment) {
        require(draft.stage in setOf("PAYMENT_CREATING", "AWAITING_PAYMENT", "PAID")) { "Checkout is incomplete" }
        require(draft.email.isNotBlank() && draft.phone.isNotBlank()) { "Checkout is incomplete" }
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
        "REORDER_CONFIRM" -> message("Повторить последнюю услугу на тот же адрес?\n\nУслуга: ${draft.serviceName.take(500)}\nСтоимость: ${draft.price} ₽\nАдрес: ${draft.address!!.formatted}\nТелефон: ${draft.phone}\nEmail для чека: ${draft.email}\n\n${if (draft.address.needsReview || (draft.address.coordinateQuality ?: 0) > 0) addressConfirmationHeading(draft.address) + "\n\n" else ""}После подтверждения выберите способ оплаты.",
            listOf(callback("Да, заказать снова", draft, "repeat"), callback("Обычный выбор", draft, "menu"))).withAddressLocation(draft.address)
        "ADDRESS_CHOICE" -> message("Вы выбрали: ${draft.serviceName.take(500)}\nСтоимость: ${draft.price} ₽\n\n${if (config.geocodingEnabled()) "Введите адрес вручную или укажите местоположение. Как вам удобнее?" else "Укажите местоположение с помощью кнопки ниже."}", addressButtons(draft))
        "ADDRESS" -> message(when {
            !config.geocodingEnabled() -> "Укажите местоположение с помощью кнопки ниже."
            config.city.isBlank() -> "Введите адрес: город, улицу и дом."
            else -> "Введите адрес: улицу и дом. Город ${config.city.trim()} добавится автоматически, если вы его не указали."
        })
        "EMAIL" -> message("Для онлайн-оплаты введите email для получения чека.")
        "PHONE" -> phoneRequest()
        "PAYMENT_METHOD" -> message("Заказ: ${draft.serviceName.take(500)}\nК оплате: ${draft.price} ₽\n\nКак вам удобно оплатить?", listOf(
            callback("Оплатить онлайн", draft, "online"), callback("Оплатить на месте", draft, "onsite")))
        "ON_SITE" -> message("Заказ «${draft.serviceName.take(500)}» взят в работу.\n\nЗаказ не оплачен. Оплатите ${draft.price} ₽ на месте наличными или банковским переводом.", listOf(callback("Заказать еще раз", draft, "again")))
        "PAID" -> message("${if (draft.paymentId?.startsWith("demo-") == true) "Заказ считается оплаченным (касса не настроена)." else "Оплата получена."} Заказ «${draft.serviceName.take(500)}» взят в работу.", listOf(callback("Заказать еще раз", draft, "again")))
        "CANCELED" -> message("Платёж отменён. Можно получить новую ссылку на оплату.", listOf(callback("Оплатить заново", draft, "pay"), callback("Выбрать другую услугу", draft, "menu")))
        "AWAITING_PAYMENT" -> message("Заказ: ${draft.serviceName.take(500)}\nАдрес: ${draft.address!!.formatted}\nК оплате: ${draft.price} ₽\n\nПосле оплаты придёт подтверждение.", buildList {
            draft.paymentUrl?.let { add(mapOf("type" to "link", "text" to "Оплатить ${draft.price} ₽", "url" to it)) }
            add(callback("Выбрать другую услугу", draft, "menu"))
        })
        else -> message("Получаем ссылку на оплату…", listOf(callback("Повторить получение ссылки", draft, "pay")))
    }
    private fun phoneRequest(reminder: Boolean = false): JsonObject = message(
        if (reminder) "Пожалуйста, нажмите кнопку «Поделиться контактом» под этим сообщением 👇\n\nНомер нужно отправить кнопкой, а не вводить текстом."
        else "Для связи с вами нам требуется ваш номер телефона.\n\n👇 Нажмите «Поделиться контактом» — кнопку под этим сообщением.\nВводить номер вручную не нужно.",
        listOf(mapOf("type" to "request_contact", "text" to "Поделиться контактом")))
    private fun callback(text: String, draft: CheckoutDraft, action: String) = mapOf("type" to "callback", "text" to text, "payload" to "order:$action:${draft.id}:${draft.nonce}")
    private fun nonce() = UUID.randomUUID().toString()
    private fun message(text: String, buttons: List<Map<String, Any>> = emptyList()): JsonObject = gson.toJsonTree(mapOf(
        "text" to text.take(4000), "attachments" to if (buttons.isEmpty()) emptyList<Any>() else listOf(mapOf("type" to "inline_keyboard", "payload" to mapOf("buttons" to buttons.map { listOf(it) })))
    )).asJsonObject
}
