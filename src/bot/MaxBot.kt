package bot

import com.google.gson.Gson
import com.google.gson.JsonObject
import java.util.UUID
import java.io.IOException
import orders.CheckoutService

class MaxBot(private val config: MaxBotConfig, private val api: BotApi, private val addressNormalizer: AddressNormalizer? = null,
    private val checkout: CheckoutService? = null) {
    init { MaxBotConfigLoader.validate(config) }

    private val steps = config.steps.associateBy { it.id }
    private val services = config.services.associateBy { it.id }
    private val firstStep = config.steps.first().id
    private val geocodingEnabled = config.geocodingEnabled()
    private data class Conversation(val chatId: Long, val userId: Long)
    private data class AddressState(val candidate: FormattedAddress, val itemIndex: Int, val confirmed: Boolean = false)
    private data class Session(val stepId: Int, val revision: String = UUID.randomUUID().toString(), val serviceId: Int? = null,
        val address: AddressState? = null, val confirmedAddresses: Map<Int, FormattedAddress> = emptyMap(), val addressManual: Boolean = false,
        val addressError: String? = null)
    private data class CachedAddress(val result: FormattedAddress?)
    private val normalized = object : LinkedHashMap<String, CachedAddress>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CachedAddress>?) = size > 128
    }
    private val sessions = mutableMapOf<Conversation, Session>()
    private val handled = object : LinkedHashMap<String, Boolean>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Boolean>?) = size > 4096
    }
    private val gson = Gson()
    @Synchronized fun clearAllData(clearDatabase: () -> Unit) {
        clearDatabase()
        sessions.clear(); normalized.clear(); handled.clear()
    }

    // Serialize updates so concurrent webhooks cannot race the same conversation.
    @Synchronized
    fun handle(update: JsonObject) {
        val type = update.requiredString("update_type")
        val key = when (type) {
            "message_callback" -> "callback:${update.requiredObject("callback").requiredString("callback_id")}"
            "message_created" -> {
                val message = update.requiredObject("message")
                "message:${message.requiredObject("recipient").requiredLong("chat_id")}:${message.requiredObject("body").requiredString("mid")}"
            }
            "bot_started", "bot_stopped" -> "$type:${update.requiredLong("chat_id")}:${update.requiredObject("user").requiredLong("user_id")}:${update.requiredLong("timestamp")}"
            else -> return
        }
        if (handled.containsKey(key) || checkout?.delivered(key) == true) return
        try { when (type) {
            "bot_started" -> {
                val conversation = Conversation(update.requiredLong("chat_id"), update.requiredObject("user").requiredLong("user_id"))
                checkout?.leave(conversation.chatId, conversation.userId)
                show(conversation, firstStep)
            }
            "bot_stopped" -> sessions.remove(Conversation(update.requiredLong("chat_id"), update.requiredObject("user").requiredLong("user_id")))
            "message_created" -> onMessage(update.requiredObject("message"), key)
            "message_callback" -> onCallback(update, key)
        } } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw e
        } catch (e: Exception) {
            val conversation = conversationOf(update) ?: throw e
            restart(conversation, key, update, e)
        }
        // Failed API calls remain retryable; MAX retries webhook delivery on non-200 responses.
        handled[key] = true
        checkout?.markDelivered(key)
        normalized.remove(key)
    }

    private fun conversationOf(update: JsonObject): Conversation? = runCatching {
        when (update.requiredString("update_type")) {
            "message_created" -> {
                val message = update.requiredObject("message")
                if (message.requiredObject("recipient").requiredString("chat_type") != "dialog") return@runCatching null
                Conversation(message.requiredObject("recipient").requiredLong("chat_id"), message.requiredObject("sender").requiredLong("user_id"))
            }
            "message_callback" -> {
                val recipient = update.requiredObject("message").requiredObject("recipient")
                if (recipient.requiredString("chat_type") != "dialog") return@runCatching null
                Conversation(recipient.requiredLong("chat_id"), update.requiredObject("callback").requiredObject("user").requiredLong("user_id"))
            }
            else -> Conversation(update.requiredLong("chat_id"), update.requiredObject("user").requiredLong("user_id"))
        }
    }.getOrNull()

    private fun restart(conversation: Conversation, key: String, update: JsonObject, error: Exception) {
        val next = Session(firstStep)
        sessions[conversation] = next
        normalized.remove(key)
        val body = render(next)
        val reason = if (error is RestartConversation) error.message else "Не удалось продолжить диалог."
        body.addProperty("text", "$reason Возвращаемся к первому шагу.\n\n${body.get("text")?.asString.orEmpty()}".take(4000))
        checkout?.store?.restart(conversation.chatId, conversation.userId, key, next.revision, body)
        // If MAX is unavailable, the saved first-step response is delivered on webhook retry.
        if (update.requiredString("update_type") == "message_callback") api.answerCallback(update.requiredObject("callback").requiredString("callback_id"), message = body)
        else api.sendMessage(conversation.chatId, body)
    }

    private fun replay(conversation: Conversation, key: String): JsonObject? {
        val body = checkout?.replay(key, conversation.chatId, conversation.userId) ?: return null
        checkout.store.restartRevision(key, conversation.chatId, conversation.userId)?.let { sessions[conversation] = Session(firstStep, revision = it) }
        return body
    }

    private fun onMessage(message: JsonObject, eventKey: String) {
        val sender = message.getAsJsonObject("sender") ?: return
        if (sender.get("is_bot")?.asBoolean == true) return
        val recipient = message.requiredObject("recipient")
        // This scenario engine currently handles personal dialogs only.
        if (recipient.requiredString("chat_type") != "dialog") return
        val conversation = Conversation(recipient.requiredLong("chat_id"), sender.requiredLong("user_id"))
        val body = message.requiredObject("body")
        val text = body.get("text")?.takeUnless { it.isJsonNull }?.asString.orEmpty()
        replay(conversation, eventKey)?.let { api.sendMessage(conversation.chatId, it); return }
        if(text.trim()!="/start" && body.get("attachments")?.takeIf { it.isJsonArray }?.asJsonArray?.any { it.isJsonObject && it.asJsonObject.get("type")?.asString=="contact" }==true) {
            val response=checkout?.contact(conversation.chatId,conversation.userId,body,eventKey)
                ?: throw RestartConversation("На этом шаге отправка контакта не ожидается.")
            api.sendMessage(conversation.chatId,response);return
        }
        val point = if (text.trim() == "/start") null else GeoPoint.fromBody(body)
        if (point != null) {
            checkout?.location(conversation.chatId, conversation.userId, point, eventKey)?.let { api.sendMessage(conversation.chatId, it); return }
            val current = sessions[conversation]
            if (current != null && current.serviceId == null && current.address?.confirmed != true) {
                val index = steps.getValue(current.stepId).items.indexOfFirst { it.type == ChatItemType.Address }
                if (index >= 0) { onAddressInput(conversation, current, index, eventKey = eventKey, location = point); return }
            }
            throw RestartConversation("На этом шаге местоположение не ожидается.")
        }
        if (text.isBlank()) throw RestartConversation("Не удалось распознать сообщение.")
        if (text.trim() == "/start") checkout?.leave(conversation.chatId, conversation.userId)
        else checkout?.text(conversation.chatId, conversation.userId, text.trim(), eventKey)?.let { api.sendMessage(conversation.chatId, it); return }
        val current = sessions[conversation]
        when {
            text.trim() == "/start" || current == null -> show(conversation, firstStep)
            else -> {
                if (current.serviceId != null || current.address?.confirmed == true) throw RestartConversation("Для продолжения используйте кнопки бота.")
                val addressIndex = steps.getValue(current.stepId).items.indexOfFirst { it.type == ChatItemType.Address }
                if (addressIndex >= 0 && text.isNotBlank()) {
                    onAddressInput(conversation, current, addressIndex, text.trim(), eventKey)
                    return
                }
                val action = steps.getValue(current.stepId).items.firstOrNull {
                    it.type == ChatItemType.Text && (it.nextStepId != null || it.serviceId != null)
                }
                if (action != null && text.isNotBlank()) {
                    if (action.serviceId != null && checkout != null) {
                        api.sendMessage(conversation.chatId, checkout.select(conversation.chatId, conversation.userId, services.getValue(action.serviceId), eventKey))
                        sessions[conversation] = Session(current.stepId, serviceId = action.serviceId)
                        return
                    }
                    val next = actionSession(current, action)
                    api.sendMessage(conversation.chatId, render(next))
                    sessions[conversation] = next
                    return
                }
                throw RestartConversation("Не удалось понять ответ. Выберите действие кнопкой.")
            }
        }
    }

    private fun onCallback(update: JsonObject, eventKey: String) {
        val callback = update.requiredObject("callback")
        val callbackId = callback.requiredString("callback_id")
        val message = update.get("message")?.takeIf { it.isJsonObject }?.asJsonObject
        if (message == null || message.requiredObject("recipient").requiredString("chat_type") != "dialog") {
            api.answerCallback(callbackId, notification = "Отправьте /start в личном диалоге с ботом.")
            return
        }
        val conversation = Conversation(message.requiredObject("recipient").requiredLong("chat_id"), callback.requiredObject("user").requiredLong("user_id"))
        replay(conversation, eventKey)?.let { api.answerCallback(callbackId, message = it); return }
        val current = sessions[conversation]
        val parts = callback.get("payload")?.takeUnless { it.isJsonNull }?.asString?.split(':').orEmpty()
        if (checkout != null && parts.firstOrNull() == "order") {
            val payload = callback.get("payload").asString
            if (checkout.beginAgain(conversation.chatId, conversation.userId, payload)) {
                if (parts.getOrNull(1) == "again") {
                    checkout.offerAgain(conversation.chatId, conversation.userId, eventKey)?.let {
                        api.answerCallback(callbackId, message = it); sessions.remove(conversation)
                        return
                    }
                }
                val next = Session(firstStep)
                api.answerCallback(callbackId, message = render(next)); sessions[conversation] = next
                return
            }
            val response = checkout.callback(conversation.chatId, conversation.userId, payload, eventKey)
            if (response == null) throw RestartConversation("Кнопка устарела.")
            else api.answerCallback(callbackId, message = response)
            return
        }
        if (geocodingEnabled && current != null && current.serviceId == null && current.address == null && parts == listOf("address", "manual", current.revision) &&
            steps.getValue(current.stepId).items.any { it.type == ChatItemType.Address }) {
            val next = current.copy(addressManual = true, addressError = null, revision = UUID.randomUUID().toString())
            api.answerCallback(callbackId, message = render(next)); sessions[conversation] = next
            return
        }
        if (current?.address != null && !current.address.confirmed && parts.size == 3 && parts[0] == "address" && parts[2] == current.revision) {
            val pending = current.address
            val next = when (parts[1]) {
                "retry" -> Session(current.stepId, confirmedAddresses = current.confirmedAddresses)
                "confirm" -> {
                    val addresses = current.confirmedAddresses + (current.stepId to pending.candidate)
                    val item = steps.getValue(current.stepId).items[pending.itemIndex]
                    if (item.serviceId != null && checkout != null) {
                        api.answerCallback(callbackId, message = checkout.select(conversation.chatId, conversation.userId, services.getValue(item.serviceId), eventKey))
                        sessions[conversation] = Session(current.stepId, serviceId = item.serviceId)
                        return
                    }
                    val confirmed = current.copy(confirmedAddresses = addresses)
                    if (item.nextStepId != null || item.serviceId != null) actionSession(confirmed, item)
                    else Session(current.stepId, address = pending.copy(confirmed = true), confirmedAddresses = addresses)
                }
                else -> null
            }
            if (next != null) {
                api.answerCallback(callbackId, message = render(next))
                sessions[conversation] = next
                return
            }
        }
        if (current?.serviceId != null && parts == listOf("restart", current.revision)) {
            val next = Session(firstStep)
            api.answerCallback(callbackId, message = render(next))
            sessions[conversation] = next
            return
        }
        val item = if (current != null && current.serviceId == null && current.address == null && parts.size == 4 && parts[0] == "step" &&
            parts[1].toIntOrNull() == current.stepId && parts[2] == current.revision) {
            parts[3].toIntOrNull()?.let { steps.getValue(current.stepId).items.getOrNull(it) }
        } else null
        if (item == null || item.type != ChatItemType.Button) {
            throw RestartConversation("Кнопка устарела.")
        }
        if (item.nextStepId == null && item.serviceId == null) {
            api.answerCallback(callbackId, notification = item.content.take(100))
            return
        }
        if (item.serviceId != null && checkout != null) {
            api.answerCallback(callbackId, message = checkout.select(conversation.chatId, conversation.userId, services.getValue(item.serviceId), eventKey))
            sessions[conversation] = Session(checkNotNull(current).stepId, serviceId = item.serviceId)
            return
        }
        val next = actionSession(checkNotNull(current), item)
        api.answerCallback(callbackId, message = render(next))
        sessions[conversation] = next
    }

    private fun actionSession(current: Session, item: ChatItem): Session =
        if (item.serviceId != null) Session(current.stepId, serviceId = item.serviceId, confirmedAddresses = current.confirmedAddresses)
        else Session(checkNotNull(item.nextStepId), confirmedAddresses = current.confirmedAddresses)

    @Synchronized
    internal fun confirmedAddress(chatId: Long, userId: Long, stepId: Int): FormattedAddress? =
        sessions[Conversation(chatId, userId)]?.confirmedAddresses?.get(stepId)

    private fun onAddressInput(conversation: Conversation, current: Session, index: Int, input: String? = null, eventKey: String, location: GeoPoint? = null) {
        if (location == null && !geocodingEnabled) throw RestartConversation("Ввод адреса текстом отключён. Укажите местоположение кнопкой бота.")
        var error: String? = null
        val candidate = when {
            location != null -> normalized.getOrPut(eventKey) { CachedAddress(locationAddress(location, if (geocodingEnabled) addressNormalizer else null)) }.result
            input != null && input.length > 300 -> { error = "Адрес слишком длинный. Введите не больше 300 символов."; null }
            addressNormalizer == null -> { error = "Проверка адреса временно недоступна. Попробуйте позже."; null }
            else -> try {
                // Reuse a successful paid lookup when MAX retries after a message-send failure.
                normalized.getOrPut(eventKey) { CachedAddress(addressNormalizer.normalize(requireNotNull(input))) }.result
            } catch (_: IOException) { error = "Не удалось проверить адрес. Попробуйте отправить его ещё раз позже."; null }
        }
        val outside = candidate?.let { config.areaRejection(it) }
        if (candidate == null || outside != null) {
            val explanation = outside ?: error ?: if (location != null) "Не удалось определить адрес дома по местоположению. Введите адрес вручную или отправьте другую точку."
                else "Не удалось распознать адрес. Укажите город, улицу и дом и введите адрес заново."
            val retry = current.copy(address = null, addressManual = false, addressError = "$explanation\n\nВведите адрес заново или укажите точку на карте.", revision = UUID.randomUUID().toString())
            api.sendMessage(conversation.chatId, render(retry))
            sessions[conversation] = retry
            return
        }
        val next = Session(current.stepId, address = AddressState(candidate, index), confirmedAddresses = current.confirmedAddresses)
        val body = render(next)
        api.sendMessage(conversation.chatId, body)
        sessions[conversation] = next
    }

    private fun show(conversation: Conversation, stepId: Int) {
        val next = Session(stepId)
        api.sendMessage(conversation.chatId, render(next))
        sessions[conversation] = next
    }

    private fun render(session: Session): JsonObject {
        session.address?.let { address ->
            if (address.confirmed) return message("Адрес подтверждён:\n\n${address.candidate.formatted}", emptyList())
            val warning = addressConfirmationHeading(address.candidate) + "\n\n"
            return message("$warning${address.candidate.formatted}\n\nВсё верно?", listOf(
                listOf(mapOf("type" to "callback", "text" to "Подтвердить", "payload" to "address:confirm:${session.revision}")),
                listOf(mapOf("type" to "callback", "text" to "Ввести заново", "payload" to "address:retry:${session.revision}"))
            )).withAddressLocation(address.candidate)
        }
        if (session.serviceId != null) {
            val service = services.getValue(session.serviceId)
            return message("оплатите услугу ${service.name} ${service.price.toPlainString()}", listOf(listOf(
                mapOf("type" to "callback", "text" to "Заказать еще раз", "payload" to "restart:${session.revision}")
            )))
        }
        val step = steps.getValue(session.stepId)
        val text = session.addressError ?: step.items.filter { it.type == ChatItemType.Text || it.type == ChatItemType.Address }.joinToString("\n\n") {
            if (it.type == ChatItemType.Address && !geocodingEnabled) "Укажите местоположение с помощью кнопки ниже." else it.content
        }
        val rows = step.items.mapIndexedNotNull { index, item ->
            when (item.type) {
                ChatItemType.Text, ChatItemType.Address -> null
                ChatItemType.Button -> listOf(mapOf("type" to "callback", "text" to item.content,
                    "payload" to "step:${step.id}:${session.revision}:$index"))
                ChatItemType.Link -> listOf(mapOf("type" to "link", "text" to item.content, "url" to item.url))
            }
        }
        val addressRows = if (step.items.any { it.type == ChatItemType.Address }) buildList {
            if (geocodingEnabled && !session.addressManual) add(listOf(mapOf("type" to "callback", "text" to if (session.addressError != null) "Ввести адрес заново" else "Ввести адрес", "payload" to "address:manual:${session.revision}")))
            if (!session.addressManual || !geocodingEnabled) add(listOf(requestLocationButton()))
        } else emptyList()
        return message(text, addressRows + rows)
    }

    private fun message(text: String, rows: List<List<Map<String, Any?>>>): JsonObject {
        val body = JsonObject()
        if (text.isNotEmpty()) body.addProperty("text", text)
        // An empty array also removes the old keyboard when answering a callback.
        body.add("attachments", gson.toJsonTree(if (rows.isEmpty()) emptyList<Any>() else listOf(
            mapOf("type" to "inline_keyboard", "payload" to mapOf("buttons" to rows))
        )))
        return body
    }
}

internal fun JsonObject.requiredString(name: String): String {
    val value = get(name)
    require(value != null && value.isJsonPrimitive && value.asJsonPrimitive.isString) { "Missing string: $name" }
    return value.asString
}

internal fun JsonObject.requiredObject(name: String): JsonObject {
    val value = get(name)
    require(value != null && value.isJsonObject) { "Missing object: $name" }
    return value.asJsonObject
}

internal fun JsonObject.requiredLong(name: String): Long {
    val value = get(name)
    require(value != null && value.isJsonPrimitive && value.asJsonPrimitive.isNumber) { "Missing integer: $name" }
    return requireNotNull(value.asString.toLongOrNull()) { "Invalid integer: $name" }
}
