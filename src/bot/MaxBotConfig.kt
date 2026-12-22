package bot

import com.google.gson.GsonBuilder
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.Strictness
import com.google.gson.annotations.SerializedName
import java.net.URI
import java.math.BigDecimal
import java.nio.file.Files
import java.nio.file.Path

data class MaxBotConfig(
    @SerializedName("Steps") val steps: List<BotStepConfig>,
    @SerializedName("BotToken") val botToken: String? = null,
    @SerializedName("Services") val services: List<Service> = emptyList(),
    @SerializedName("DadataApiKey") val dadataApiKey: String? = null,
    @SerializedName("DadataSecretKey") val dadataSecretKey: String? = null,
    @SerializedName("City") val city: String = "",
    @SerializedName("YooKassaShopId") val yooKassaShopId: String? = null,
    @SerializedName("YooKassaSecretKey") val yooKassaSecretKey: String? = null,
    @SerializedName("YooKassaReturnUrl") val yooKassaReturnUrl: String? = null,
    @SerializedName("YooKassaVatCode") val yooKassaVatCode: Int = 1,
    @SerializedName("YooKassaTaxSystemCode") val yooKassaTaxSystemCode: Int? = null,
    @SerializedName("DadataEnabled") val dadataEnabled: Boolean = true,
    @SerializedName("GeocodingProvider") val geocodingProvider: GeocodingProvider? = null,
    @SerializedName("YandexApiKey") val yandexApiKey: String? = null,
    @SerializedName("ServiceArea") val serviceArea: ServiceAreaConfig = ServiceAreaConfig(),
    @SerializedName("YandexMapsApiKey") val yandexMapsApiKey: String? = null
) {
    fun effectiveGeocodingProvider() = geocodingProvider ?: if (dadataEnabled) GeocodingProvider.Dadata else GeocodingProvider.None
    fun geocodingEnabled() = effectiveGeocodingProvider() != GeocodingProvider.None
    fun effectiveToken(environmentToken: String?): String? =
        botToken?.takeIf { it.isNotBlank() } ?: environmentToken?.takeIf { it.isNotBlank() }
}

data class Service(
    @SerializedName("Id") val id: Int,
    @SerializedName("Name") val name: String,
    @SerializedName("Price") val price: BigDecimal
)

data class BotStepConfig(
    @SerializedName("Id") val id: Int,
    @SerializedName("Items") val items: List<ChatItem>
)

data class ChatItem(
    @SerializedName("Type") val type: ChatItemType,
    @SerializedName("Content") val content: String,
    @SerializedName("NextStepId") val nextStepId: Int? = null,
    @SerializedName("Url") val url: String? = null,
    @SerializedName("ServiceId") val serviceId: Int? = null
)

enum class ChatItemType { Text, Button, Link, Address }
enum class GeocodingProvider { Dadata, Yandex, None }

object MaxBotConfigLoader {
    private val gson = GsonBuilder().setStrictness(Strictness.STRICT).setPrettyPrinting().create()

    fun load(path: Path): MaxBotConfig = parse(Files.readString(path))

    fun serialize(config: MaxBotConfig): String = gson.toJson(config)

    fun parse(json: String): MaxBotConfig {
        // Explicit parsing prevents Gson from bypassing Kotlin's non-null constructor contracts.
        val root = gson.fromJson(json, JsonElement::class.java).obj("config")
        root.only("Steps", "BotToken", "Services", "DadataApiKey", "DadataSecretKey", "DadataEnabled", "GeocodingProvider", "YandexApiKey", "ServiceArea", "YandexMapsApiKey", "City", "YooKassaShopId", "YooKassaSecretKey", "YooKassaReturnUrl", "YooKassaVatCode", "YooKassaTaxSystemCode")
        val area = if (!root.has("ServiceArea")) ServiceAreaConfig() else root.get("ServiceArea").obj("ServiceArea").let {
            it.only("Enabled", "CenterLatitude", "CenterLongitude", "RadiusMeters")
            ServiceAreaConfig(if (it.has("Enabled")) it.boolean("Enabled") else false,
                it.optionalDouble("CenterLatitude"), it.optionalDouble("CenterLongitude"), it.optionalInt("RadiusMeters") ?: 5000)
        }
        val services = if (!root.has("Services")) emptyList() else root.array("Services").mapIndexed { index, element ->
            val service = element.obj("Services[$index]")
            service.only("Id", "Name", "Price")
            Service(service.int("Id"), service.string("Name"), service.decimal("Price"))
        }
        val steps = root.array("Steps").mapIndexed { stepIndex, element ->
            val step = element.obj("Steps[$stepIndex]")
            step.only("Id", "Items")
            BotStepConfig(step.int("Id"), step.array("Items").mapIndexed { itemIndex, itemElement ->
                val item = itemElement.obj("Steps[$stepIndex].Items[$itemIndex]")
                item.only("Type", "Content", "NextStepId", "Url", "ServiceId")
                val typeName = item.string("Type")
                val type = ChatItemType.entries.find { it.name == typeName }
                    ?: throw IllegalArgumentException("Unknown ChatItemType: $typeName")
                ChatItem(type, item.string("Content"), item.optionalInt("NextStepId"), item.optionalString("Url"), item.optionalInt("ServiceId"))
            })
        }
        return MaxBotConfig(steps, root.optionalString("BotToken"), services,
            root.optionalString("DadataApiKey"), root.optionalString("DadataSecretKey"), root.optionalString("City") ?: "",
            root.optionalString("YooKassaShopId"), root.optionalString("YooKassaSecretKey"), root.optionalString("YooKassaReturnUrl"),
            root.optionalInt("YooKassaVatCode") ?: 1, root.optionalInt("YooKassaTaxSystemCode"),
            if (root.has("DadataEnabled")) root.boolean("DadataEnabled") else true,
            root.optionalString("GeocodingProvider")?.let { name -> GeocodingProvider.entries.find { it.name == name }
                ?: throw IllegalArgumentException("Неизвестный сервис геокодирования: $name") }, root.optionalString("YandexApiKey"), area, root.optionalString("YandexMapsApiKey")).also(::validate)
    }

    fun validate(config: MaxBotConfig) {
        config.serviceArea.validate()
        require(config.city.length <= 150 && config.city.none { it.isISOControl() }) { "Укажите название города длиной до 150 символов." }
        require(config.yooKassaVatCode in 1..12) { "Некорректный код НДС ЮKassa." }
        require(config.yooKassaTaxSystemCode == null || config.yooKassaTaxSystemCode in 1..6) { "Некорректная система налогообложения ЮKassa." }
        listOf(config.yooKassaShopId, config.yooKassaSecretKey).forEach { value ->
            require(value.isNullOrEmpty() || value.none { it.isWhitespace() || it.isISOControl() }) { "Данные доступа ЮKassa не должны содержать пробелы." }
        }
        if (!config.yooKassaReturnUrl.isNullOrBlank()) {
            val uri = runCatching { URI(config.yooKassaReturnUrl) }.getOrNull()
            require(uri?.scheme == "https" && !uri.host.isNullOrBlank() && uri.userInfo == null) { "Укажите полный HTTPS-адрес возврата после оплаты." }
        }
        listOf("API-ключ DaData" to config.dadataApiKey, "Секретный ключ DaData" to config.dadataSecretKey, "API-ключ Яндекса" to config.yandexApiKey, "API-ключ карты Яндекса" to config.yandexMapsApiKey).forEach { (name, value) ->
            require(value.isNullOrEmpty() || value.none { it.isWhitespace() || it.isISOControl() }) { "$name не должен содержать пробелы или переносы строк." }
        }
        require(config.botToken.isNullOrEmpty() || config.botToken.none { it.isWhitespace() || it.isISOControl() }) {
            "Токен бота не должен содержать пробелы или переносы строк."
        }
        require(config.steps.isNotEmpty()) { "Steps must not be empty" }
        val serviceIds = config.services.map { it.id }.toSet()
        require(serviceIds.size == config.services.size) { "Идентификаторы услуг должны быть уникальными." }
        config.services.forEach { service ->
            require(service.name.isNotBlank() && service.name.length <= 3900) { "Услуга ${service.id}: укажите название длиной до 3900 символов." }
            require(service.price.signum() >= 0 && service.price.precision() <= 29 && service.price.scale() in 0..28) {
                "Услуга ${service.id}: цена должна быть неотрицательной, до 29 значащих цифр и до 28 знаков после запятой."
            }
        }
        val ids = config.steps.map { it.id }.toSet()
        require(ids.size == config.steps.size) { "Step Id must be unique" }
        config.steps.forEach { step ->
            require(step.items.isNotEmpty()) { "Step ${step.id}: Items must not be empty" }
            require(step.items.count { it.type == ChatItemType.Address || (it.type == ChatItemType.Text && (it.nextStepId != null || it.serviceId != null)) } <= 1) {
                "Шаг ${step.id}: допускается один ввод адреса или одно действие после текстового ответа."
            }
            val buttonLimit = if (step.items.any { it.type == ChatItemType.Address }) 28 else 30
            require(step.items.count { it.type == ChatItemType.Button || it.type == ChatItemType.Link } <= buttonLimit) {
                "Шаг ${step.id}: максимум $buttonLimit кнопок; в шаге с адресом две строки заняты выбором способа ввода."
            }
            require(step.items.filter { it.type == ChatItemType.Text || it.type == ChatItemType.Address }.joinToString("\n\n") { it.content }.length <= 4000) {
                "Step ${step.id}: combined text exceeds 4000 characters"
            }
            step.items.forEach { item ->
                require(item.content.isNotBlank()) { "Step ${step.id}: Content must not be blank" }
                require(item.nextStepId == null || item.serviceId == null) {
                    "Шаг ${step.id}: выберите что-то одно — следующий шаг или услугу."
                }
                require(item.serviceId == null || item.serviceId in serviceIds) { "Шаг ${step.id}: услуга ${item.serviceId} не найдена." }
                require(item.nextStepId == null || item.nextStepId in ids) {
                    "Step ${step.id}: unknown NextStepId ${item.nextStepId}"
                }
                if (item.type == ChatItemType.Link) {
                    val uri = item.url?.let { runCatching { URI(it) }.getOrNull() }
                    require(uri != null && uri.scheme in setOf("http", "https") && !uri.host.isNullOrBlank()) {
                        "Step ${step.id}: Link requires an absolute http(s) Url"
                    }
                    require(item.nextStepId == null) { "Link cannot have NextStepId: MAX sends no click event for links" }
                    require(item.serviceId == null) { "Кнопка-ссылка не может выбирать услугу: MAX не присылает событие нажатия." }
                } else {
                    require(item.url == null) { "Url is supported only for Link" }
                }
            }
        }
    }
}

private fun JsonObject.boolean(name: String): Boolean {
    val value = get(name)
    require(value != null && value.isJsonPrimitive && value.asJsonPrimitive.isBoolean) { "$name must be a boolean" }
    return value.asBoolean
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
private fun JsonObject.optionalDouble(name: String): Double? {
    if (!has(name) || get(name).isJsonNull) return null
    val value = get(name)
    require(value.isJsonPrimitive && value.asJsonPrimitive.isNumber) { "$name must be a number" }
    return value.asDouble.also { require(it.isFinite()) { "$name must be finite" } }
}
private fun JsonObject.optionalString(name: String): String? = if (!has(name) || get(name).isJsonNull) null else string(name)

private fun JsonObject.decimal(name: String): BigDecimal {
    val value = get(name)
    require(value != null && value.isJsonPrimitive && (value.asJsonPrimitive.isNumber || value.asJsonPrimitive.isString)) {
        "$name must be a decimal number"
    }
    val number = value.asString
    require(number.matches(Regex("[0-9]+(?:\\.[0-9]+)?(?:[eE][+-]?[0-9]+)?"))) { "$name must be a non-negative decimal number" }
    return number.toBigDecimal()
}
