package bot

import com.google.gson.Gson
import com.google.gson.JsonObject
import java.util.UUID

class MaxBot(config: MaxBotConfig, private val api: BotApi) {
    init { MaxBotConfigLoader.validate(config) }

    private val steps = config.steps.associateBy { it.id }
    private val services = config.services.associateBy { it.id }
    private val firstStep = config.steps.first().id
    private data class Conversation(val chatId: Long, val userId: Long)
    private data class Session(val stepId: Int, val revision: String = UUID.randomUUID().toString(), val serviceId: Int? = null)
    private val sessions = mutableMapOf<Conversation, Session>()
    private val handled = object : LinkedHashMap<String, Boolean>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Boolean>?) = size > 4096
    }
    private val gson = Gson()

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
        if (handled.containsKey(key)) return
        when (type) {
            "bot_started" -> {
                val conversation = Conversation(update.requiredLong("chat_id"), update.requiredObject("user").requiredLong("user_id"))
                show(conversation, firstStep)
            }
            "bot_stopped" -> sessions.remove(Conversation(update.requiredLong("chat_id"), update.requiredObject("user").requiredLong("user_id")))
            "message_created" -> onMessage(update.requiredObject("message"))
            "message_callback" -> onCallback(update)
        }
        // Failed API calls remain retryable; MAX retries webhook delivery on non-200 responses.
        handled[key] = true
    }

    private fun onMessage(message: JsonObject) {
        val sender = message.getAsJsonObject("sender") ?: return
        if (sender.get("is_bot")?.asBoolean == true) return
        val recipient = message.requiredObject("recipient")
        // This scenario engine currently handles personal dialogs only.
        if (recipient.requiredString("chat_type") != "dialog") return
        val conversation = Conversation(recipient.requiredLong("chat_id"), sender.requiredLong("user_id"))
        val text = message.requiredObject("body").get("text")?.takeUnless { it.isJsonNull }?.asString ?: return
        val current = sessions[conversation]
        when {
            text.trim() == "/start" || current == null -> show(conversation, firstStep)
            else -> {
                if (current.serviceId != null) return
                val action = steps.getValue(current.stepId).items.firstOrNull {
                    it.type == ChatItemType.Text && (it.nextStepId != null || it.serviceId != null)
                }
                if (action != null && text.isNotBlank()) {
                    val next = actionSession(current, action)
                    api.sendMessage(conversation.chatId, render(next))
                    sessions[conversation] = next
                }
            }
        }
    }

    private fun onCallback(update: JsonObject) {
        val callback = update.requiredObject("callback")
        val callbackId = callback.requiredString("callback_id")
        val message = update.get("message")?.takeIf { it.isJsonObject }?.asJsonObject
        if (message == null || message.requiredObject("recipient").requiredString("chat_type") != "dialog") {
            api.answerCallback(callbackId, notification = "Отправьте /start в личном диалоге с ботом.")
            return
        }
        val conversation = Conversation(message.requiredObject("recipient").requiredLong("chat_id"), callback.requiredObject("user").requiredLong("user_id"))
        val current = sessions[conversation]
        val parts = callback.get("payload")?.takeUnless { it.isJsonNull }?.asString?.split(':').orEmpty()
        if (current?.serviceId != null && parts == listOf("restart", current.revision)) {
            val next = Session(firstStep)
            api.answerCallback(callbackId, message = render(next))
            sessions[conversation] = next
            return
        }
        val item = if (current != null && current.serviceId == null && parts.size == 4 && parts[0] == "step" &&
            parts[1].toIntOrNull() == current.stepId && parts[2] == current.revision) {
            parts[3].toIntOrNull()?.let { steps.getValue(current.stepId).items.getOrNull(it) }
        } else null
        if (item == null || item.type != ChatItemType.Button) {
            api.answerCallback(callbackId, notification = "Кнопка устарела. Отправьте /start, чтобы начать заново.")
            return
        }
        if (item.nextStepId == null && item.serviceId == null) {
            api.answerCallback(callbackId, notification = item.content.take(100))
            return
        }
        val next = actionSession(checkNotNull(current), item)
        api.answerCallback(callbackId, message = render(next))
        sessions[conversation] = next
    }

    private fun actionSession(current: Session, item: ChatItem): Session =
        if (item.serviceId != null) Session(current.stepId, serviceId = item.serviceId)
        else Session(checkNotNull(item.nextStepId))

    private fun show(conversation: Conversation, stepId: Int) {
        val next = Session(stepId)
        api.sendMessage(conversation.chatId, render(next))
        sessions[conversation] = next
    }

    private fun render(session: Session): JsonObject {
        if (session.serviceId != null) {
            val service = services.getValue(session.serviceId)
            return message("оплатите услугу ${service.name} ${service.price.toPlainString()}", listOf(listOf(
                mapOf("type" to "callback", "text" to "Заказать еще раз", "payload" to "restart:${session.revision}")
            )))
        }
        val step = steps.getValue(session.stepId)
        val text = step.items.filter { it.type == ChatItemType.Text }.joinToString("\n\n") { it.content }
        val rows = step.items.mapIndexedNotNull { index, item ->
            when (item.type) {
                ChatItemType.Text -> null
                ChatItemType.Button -> listOf(mapOf("type" to "callback", "text" to item.content,
                    "payload" to "step:${step.id}:${session.revision}:$index"))
                ChatItemType.Link -> listOf(mapOf("type" to "link", "text" to item.content, "url" to item.url))
            }
        }
        return message(text, rows)
    }

    private fun message(text: String, rows: List<List<Map<String, String?>>>): JsonObject {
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
