package bot

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.nio.file.Path
import java.math.BigDecimal

class RecordingApi : BotApi {
    val messages = mutableListOf<Pair<Long, JsonObject>>()
    val answers = mutableListOf<Pair<JsonObject?, String?>>()
    var failNext = false
    override fun sendMessage(chatId: Long, message: JsonObject) {
        if (failNext) { failNext = false; throw IOException("Simulated failure") }
        messages.add(chatId to message)
    }
    override fun answerCallback(callbackId: String, message: JsonObject?, notification: String?) {
        if (failNext) { failNext = false; throw IOException("Simulated failure") }
        answers.add(message to notification)
    }
}

class MaxBotTest {
    private val api = RecordingApi()
    private val bot = MaxBot(MaxBotConfigLoader.load(Path.of("config/bot.json")), api)

    private fun serviceConfig(textAction: Boolean = false) = MaxBotConfig(listOf(
        BotStepConfig(42, if (textAction) listOf(ChatItem(ChatItemType.Text, "Напишите ответ", serviceId = 0)) else listOf(
            ChatItem(ChatItemType.Text, "Выберите услугу"), ChatItem(ChatItemType.Button, "Консультация", serviceId = 0))),
        BotStepConfig(1, listOf(ChatItem(ChatItemType.Text, "Другой шаг")))
    ), services = listOf(Service(0, "Консультация", BigDecimal("1234.5600"))))

    @Test fun `service selection renders price and reorder returns to first configured step`() {
        val serviceBot = MaxBot(serviceConfig(), api)
        serviceBot.handle(start())
        val oldButton = payload(api.messages.last().second)
        serviceBot.handle(callback("service", oldButton))
        val payment = api.answers.last().first!!
        assertEquals("оплатите услугу Консультация 1234.5600", payment.get("text").asString)
        val reorder = payment.getAsJsonArray("attachments")[0].asJsonObject.requiredObject("payload")
            .getAsJsonArray("buttons")[0].asJsonArray[0].asJsonObject
        assertEquals("Заказать еще раз", reorder.get("text").asString)
        val restartPayload = reorder.get("payload").asString
        serviceBot.handle(callback("restart", restartPayload))
        assertEquals("Выберите услугу", api.answers.last().first!!.get("text").asString)
        assertTrue(payload(api.answers.last().first!!).startsWith("step:42:"))
        serviceBot.handle(callback("old-restart", restartPayload))
        assertTrue(api.answers.last().first!!.get("text").asString.contains("первому шагу"))
    }

    @Test fun `service selection and reorder return to first step after api failure`() {
        val serviceBot = MaxBot(serviceConfig(), api)
        serviceBot.handle(start())
        val select = callback("select", payload(api.messages.last().second))
        api.failNext = true
        serviceBot.handle(select)
        serviceBot.handle(select)
        serviceBot.handle(select)
        assertEquals(1, api.answers.size)
        assertTrue(api.answers.last().first!!.get("text").asString.contains("первому шагу"))
        serviceBot.handle(callback("select-new", payload(api.answers.last().first!!)))
        val reorder = callback("reorder", payload(api.answers.last().first!!))
        api.failNext = true
        serviceBot.handle(reorder)
        serviceBot.handle(reorder)
        serviceBot.handle(reorder)
        assertEquals(3, api.answers.size)
        assertTrue(api.answers.last().first!!.get("text").asString.contains("Выберите услугу"))
    }

    @Test fun `text answer can select a service and payment waits for reorder`() {
        val serviceBot = MaxBot(serviceConfig(textAction = true), api)
        serviceBot.handle(start())
        serviceBot.handle(message("answer", "Да"))
        val payment = api.messages.last().second
        assertEquals("оплатите услугу Консультация 1234.5600", payment.get("text").asString)
        serviceBot.handle(message("extra", "Еще текст"))
        assertEquals(3, api.messages.size)
        serviceBot.handle(callback("restart", payload(payment)))
        assertTrue(api.answers.last().first!!.get("text").asString.contains("Напишите ответ"))
    }

    @Test fun `start renders text callback and link buttons`() {
        bot.handle(start())
        val message = api.messages.single().second
        assertTrue(message.get("text").asString.contains("Добро пожаловать"))
        assertTrue(payload(message).startsWith("step:1:"))
        val link = message.getAsJsonArray("attachments")[0].asJsonObject.getAsJsonObject("payload").getAsJsonArray("buttons")[2].asJsonArray[0].asJsonObject
        assertEquals("https://max.ru", link.get("url").asString)
    }

    @Test fun `button moves to destination and old keyboard cannot be reused`() {
        bot.handle(start())
        val oldPayload = payload(api.messages.last().second)
        bot.handle(callback("a", oldPayload))
        assertTrue(api.answers.last().first!!.get("text").asString.contains("сценарий"))
        bot.handle(callback("b", oldPayload))
        assertTrue(api.answers.last().first!!.get("text").asString.contains("первому шагу"))
    }

    @Test fun `text reply advances once and repeated updates are ignored`() {
        bot.handle(start())
        bot.handle(callback("a", payload(api.messages.last().second, 1)))
        val reply = message("m1", "Мой вопрос")
        bot.handle(reply)
        bot.handle(reply)
        assertEquals(2, api.messages.size)
        assertTrue(api.messages.last().second.get("text").asString.contains("Ответ получен"))
    }

    @Test fun `start resets session and chat state is isolated`() {
        bot.handle(start())
        val oldPayload = payload(api.messages.last().second)
        bot.handle(message("restart", "/start"))
        bot.handle(callback("a", oldPayload))
        assertTrue(api.answers.last().first!!.get("text").asString.contains("первому шагу"))
        bot.handle(callback("b", payload(api.messages.last().second), chatId = 99))
        assertTrue(api.answers.last().first!!.get("text").asString.contains("Добро пожаловать"))
    }

    @Test fun `failed callback resets to first step and duplicate update is ignored`() {
        bot.handle(start())
        val click = callback("a", payload(api.messages.last().second))
        api.failNext = true
        bot.handle(click)
        bot.handle(click)
        bot.handle(click)
        assertEquals(1, api.answers.size)
        assertTrue(api.answers.single().first!!.get("text").asString.contains("первому шагу"))
    }

    @Test fun `bot messages do not start conversations`() {
        val update = message("m1", "hello")
        update.getAsJsonObject("message").getAsJsonObject("sender").addProperty("is_bot", true)
        bot.handle(update)
        assertTrue(api.messages.isEmpty())
    }

    @Test fun `missing state recovers on a normal message`() {
        bot.handle(message("m1", "hello"))
        assertTrue(api.messages.single().second.get("text").asString.contains("Добро пожаловать"))
    }

    private fun start() = json("""{"update_type":"bot_started","timestamp":123,"chat_id":10,"user":{"user_id":20}}""")
    private fun message(id: String, text: String) = json("""{"update_type":"message_created","message":{"sender":{"user_id":20,"is_bot":false},"recipient":{"chat_id":10,"chat_type":"dialog"},"body":{"mid":"$id","text":"$text"}}}""")
    private fun callback(id: String, payload: String, chatId: Long = 10) = json("""{"update_type":"message_callback","callback":{"callback_id":"$id","payload":"$payload","user":{"user_id":20}},"message":{"recipient":{"chat_id":$chatId,"chat_type":"dialog"}}}""")
    private fun payload(message: JsonObject, row: Int = 0) = message.getAsJsonArray("attachments")[0].asJsonObject
        .getAsJsonObject("payload").getAsJsonArray("buttons")[row].asJsonArray[0].asJsonObject.get("payload").asString
    private fun json(text: String) = JsonParser.parseString(text).asJsonObject
}
