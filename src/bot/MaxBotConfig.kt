package bot

import com.google.gson.GsonBuilder
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.Strictness
import com.google.gson.annotations.SerializedName
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path

data class MaxBotConfig(
    @SerializedName("Steps") val steps: List<BotStepConfig>,
    @SerializedName("BotToken") val botToken: String? = null
) {
    fun effectiveToken(environmentToken: String?): String? =
        botToken?.takeIf { it.isNotBlank() } ?: environmentToken?.takeIf { it.isNotBlank() }
}

data class BotStepConfig(
    @SerializedName("Id") val id: Int,
    @SerializedName("Items") val items: List<ChatItem>
)

data class ChatItem(
    @SerializedName("Type") val type: ChatItemType,
    @SerializedName("Content") val content: String,
    @SerializedName("NextStepId") val nextStepId: Int? = null,
    @SerializedName("Url") val url: String? = null
)

enum class ChatItemType { Text, Button, Link }

object MaxBotConfigLoader {
    private val gson = GsonBuilder().setStrictness(Strictness.STRICT).setPrettyPrinting().create()

    fun load(path: Path): MaxBotConfig = parse(Files.readString(path))

    fun serialize(config: MaxBotConfig): String = gson.toJson(config)

    fun parse(json: String): MaxBotConfig {
        // Explicit parsing prevents Gson from bypassing Kotlin's non-null constructor contracts.
        val root = gson.fromJson(json, JsonElement::class.java).obj("config")
        root.only("Steps", "BotToken")
        val steps = root.array("Steps").mapIndexed { stepIndex, element ->
            val step = element.obj("Steps[$stepIndex]")
            step.only("Id", "Items")
            BotStepConfig(step.int("Id"), step.array("Items").mapIndexed { itemIndex, itemElement ->
                val item = itemElement.obj("Steps[$stepIndex].Items[$itemIndex]")
                item.only("Type", "Content", "NextStepId", "Url")
                val typeName = item.string("Type")
                val type = ChatItemType.entries.find { it.name == typeName }
                    ?: throw IllegalArgumentException("Unknown ChatItemType: $typeName")
                ChatItem(type, item.string("Content"), item.optionalInt("NextStepId"), item.optionalString("Url"))
            })
        }
        return MaxBotConfig(steps, root.optionalString("BotToken")).also(::validate)
    }

    fun validate(config: MaxBotConfig) {
        require(config.botToken.isNullOrEmpty() || config.botToken.none { it.isWhitespace() || it.isISOControl() }) {
            "Токен бота не должен содержать пробелы или переносы строк."
        }
        require(config.steps.isNotEmpty()) { "Steps must not be empty" }
        val ids = config.steps.map { it.id }.toSet()
        require(ids.size == config.steps.size) { "Step Id must be unique" }
        config.steps.forEach { step ->
            require(step.items.isNotEmpty()) { "Step ${step.id}: Items must not be empty" }
            require(step.items.count { it.type == ChatItemType.Text && it.nextStepId != null } <= 1) {
                "Step ${step.id}: only one Text item may define NextStepId"
            }
            require(step.items.count { it.type != ChatItemType.Text } <= 30) {
                "Step ${step.id}: maximum 30 buttons (one per row)"
            }
            require(step.items.filter { it.type == ChatItemType.Text }.joinToString("\n\n") { it.content }.length <= 4000) {
                "Step ${step.id}: combined text exceeds 4000 characters"
            }
            step.items.forEach { item ->
                require(item.content.isNotBlank()) { "Step ${step.id}: Content must not be blank" }
                require(item.nextStepId == null || item.nextStepId in ids) {
                    "Step ${step.id}: unknown NextStepId ${item.nextStepId}"
                }
                if (item.type == ChatItemType.Link) {
                    val uri = item.url?.let { runCatching { URI(it) }.getOrNull() }
                    require(uri != null && uri.scheme in setOf("http", "https") && !uri.host.isNullOrBlank()) {
                        "Step ${step.id}: Link requires an absolute http(s) Url"
                    }
                    require(item.nextStepId == null) { "Link cannot have NextStepId: MAX sends no click event for links" }
                } else {
                    require(item.url == null) { "Url is supported only for Link" }
                }
            }
        }
    }
}

private fun JsonElement?.obj(label: String): JsonObject {
    require(this != null && isJsonObject) { "$label must be an object" }
    return asJsonObject
}

private fun JsonObject.only(vararg names: String) {
    require(keySet().all { it in names }) { "Unknown fields: ${keySet() - names.toSet()}" }
}

private fun JsonObject.array(name: String) = get(name).let {
    require(it != null && it.isJsonArray) { "$name must be an array" }
    it.asJsonArray
}

private fun JsonObject.string(name: String): String {
    val value = get(name)
    require(value != null && value.isJsonPrimitive && value.asJsonPrimitive.isString) { "$name must be a string" }
    return value.asString
}

private fun JsonObject.int(name: String): Int {
    val value = get(name)
    require(value != null && value.isJsonPrimitive && value.asJsonPrimitive.isNumber) { "$name must be an integer" }
    return requireNotNull(value.asString.toIntOrNull()) { "$name must be a 32-bit integer" }
}

private fun JsonObject.optionalInt(name: String): Int? = if (!has(name) || get(name).isJsonNull) null else int(name)
private fun JsonObject.optionalString(name: String): String? = if (!has(name) || get(name).isJsonNull) null else string(name)
