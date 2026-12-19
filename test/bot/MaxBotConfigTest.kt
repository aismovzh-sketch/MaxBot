package bot

import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Path
import java.math.BigDecimal

class MaxBotConfigTest {
    @Test fun `dadata switch defaults to enabled and roundtrips as a strict boolean`() {
        val legacy = """{"Steps":[{"Id":1,"Items":[{"Type":"Text","Content":"Привет"}]}]}"""
        val config = MaxBotConfigLoader.parse(legacy)
        assertTrue(config.dadataEnabled)
        val disabled = config.copy(dadataEnabled = false)
        assertEquals(disabled, MaxBotConfigLoader.parse(MaxBotConfigLoader.serialize(disabled)))
        for (invalid in listOf("null", "0", "\"false\"")) {
            assertThrows(IllegalArgumentException::class.java) { MaxBotConfigLoader.parse(legacy.replaceFirst("{", "{\"DadataEnabled\":$invalid,")) }
        }
        assertNull(DadataClient.fromConfig(disabled.copy(dadataApiKey = "test-key", dadataSecretKey = "test-secret")))
    }
    @Test fun `address steps reserve keyboard rows for manual and native location choices`() {
        val items = listOf(ChatItem(ChatItemType.Address, "Введите адрес")) + List(28) { ChatItem(ChatItemType.Button, "Кнопка") }
        MaxBotConfigLoader.validate(MaxBotConfig(listOf(BotStepConfig(1, items))))
        assertThrows(IllegalArgumentException::class.java) {
            MaxBotConfigLoader.validate(MaxBotConfig(listOf(BotStepConfig(1, items + ChatItem(ChatItemType.Button, "Ещё")))))
        }
    }
    @Test fun `address type and dadata credentials round trip and conflicting inputs are rejected`() {
        val address = ChatItem(ChatItemType.Address, "Введите адрес", nextStepId = 1)
        val config = MaxBotConfig(listOf(BotStepConfig(1, listOf(address))), dadataApiKey = "test-key", dadataSecretKey = "test-secret")
        assertEquals(config, MaxBotConfigLoader.parse(MaxBotConfigLoader.serialize(config)))
        assertThrows(IllegalArgumentException::class.java) { MaxBotConfigLoader.validate(config.copy(dadataSecretKey = "bad\nsecret")) }
        assertThrows(IllegalArgumentException::class.java) { MaxBotConfigLoader.validate(config.copy(steps = listOf(BotStepConfig(1, listOf(address, address))))) }
        assertThrows(IllegalArgumentException::class.java) { MaxBotConfigLoader.validate(config.copy(steps = listOf(BotStepConfig(1, listOf(address, ChatItem(ChatItemType.Text, "Ответ", nextStepId = 1)))))) }
        val withoutCredentials = """{"Steps":[{"Id":1,"Items":[{"Type":"Address","Content":"Введите адрес"}]}]}"""
        assertTrue(MaxBotConfigLoader.parse(withoutCredentials).dadataApiKey.isNullOrEmpty())
    }

    @Test fun `services are optional and decimal prices round trip exactly`() {
        val legacy = MaxBotConfig(listOf(BotStepConfig(1, listOf(ChatItem(ChatItemType.Text, "Текст")))))
        val config = legacy.copy(services = listOf(Service(0, "Консультация", BigDecimal("12345678901234567890123456.123")),
            Service(2, "Точная цена", BigDecimal("0.000000000000000001"))))
        assertEquals(config, MaxBotConfigLoader.parse(MaxBotConfigLoader.serialize(config)))
        val missingServices = """{"Steps":[{"Id":1,"Items":[{"Type":"Text","Content":"Текст"}]}]}"""
        assertTrue(MaxBotConfigLoader.parse(missingServices).services.isEmpty())
    }

    @Test fun `service actions reject ambiguous and invalid references`() {
        val service = Service(0, "Консультация", BigDecimal("19.90"))
        fun config(vararg items: ChatItem) = MaxBotConfig(listOf(BotStepConfig(1, items.toList())), services = listOf(service))
        val valid = config(ChatItem(ChatItemType.Button, "Заказать", serviceId = 0))
        assertEquals(valid, MaxBotConfigLoader.parse(MaxBotConfigLoader.serialize(valid)))
        listOf(
            config(ChatItem(ChatItemType.Button, "Заказать", nextStepId = 1, serviceId = 0)),
            config(ChatItem(ChatItemType.Button, "Заказать", serviceId = 999)),
            config(ChatItem(ChatItemType.Link, "Заказать", url = "https://max.ru", serviceId = 0)),
            config(ChatItem(ChatItemType.Text, "Ответ", nextStepId = 1), ChatItem(ChatItemType.Text, "Ответ 2", serviceId = 0)),
            valid.copy(services = listOf(service, service)),
            valid.copy(services = listOf(service.copy(name = " "))),
            valid.copy(services = listOf(service.copy(price = BigDecimal("-1")))),
            valid.copy(services = listOf(service.copy(price = BigDecimal("0.00000000000000000000000000001"))))
        ).forEach { invalid -> assertThrows(IllegalArgumentException::class.java) { MaxBotConfigLoader.validate(invalid) } }
        listOf("null", "true", "\"not-a-price\"").forEach { price ->
            assertThrows(RuntimeException::class.java) {
                MaxBotConfigLoader.parse("""{"Services":[{"Id":0,"Name":"Услуга","Price":$price}],"Steps":[{"Id":1,"Items":[{"Type":"Text","Content":"Текст"}]}]}""")
            }
        }
    }

    @Test fun `token is optional round trips and takes priority over environment`() {
        val legacy = MaxBotConfigLoader.parse("""{"Steps":[{"Id":1,"Items":[{"Type":"Text","Content":"Привет"}]}]}""")
        assertNull(legacy.botToken)
        assertEquals("environment-test-token", legacy.effectiveToken("environment-test-token"))
        val config = legacy.copy(botToken = "config-test-token")
        assertEquals(config, MaxBotConfigLoader.parse(MaxBotConfigLoader.serialize(config)))
        assertEquals("config-test-token", config.effectiveToken("environment-test-token"))
        assertEquals("environment-test-token", legacy.copy(botToken = "").effectiveToken("environment-test-token"))
        assertNull(legacy.copy(botToken = "").effectiveToken(null))
        assertThrows(IllegalArgumentException::class.java) {
            MaxBotConfigLoader.validate(legacy.copy(botToken = "token\nwith-newline"))
        }
        assertThrows(IllegalArgumentException::class.java) {
            MaxBotConfigLoader.parse("""{"BotToken":123,"Steps":[{"Id":1,"Items":[{"Type":"Text","Content":"Привет"}]}]}""")
        }
    }

    @Test fun `example loads and round trips through the public model`() {
        val config = MaxBotConfigLoader.load(Path.of("config/bot.json"))
        assertEquals(4, config.steps.size)
        assertEquals(config, MaxBotConfigLoader.parse(MaxBotConfigLoader.serialize(config)))
        assertTrue(MaxBotConfigLoader.serialize(config).contains("\"Steps\""))
    }

    @Test fun `invalid configurations are rejected before the bot starts`() {
        val invalid = listOf(
            "{}", "null", "{\"Steps\":null}", "{\"Steps\":[]}",
            """{"Steps":[{"Items":[]}]}""",
            """{"Steps":[{"Id":1.5,"Items":[]}]}""",
            """{"Steps":[{"Id":"1","Items":[]}]}""",
            """{"Steps":[{"Id":1,"Items":null}]}""",
            """{"Steps":[{"Id":1,"Items":[null]}]}""",
            """{"Steps":[{"Id":1,"Items":[{"Type":"Unknown","Content":"x"}]}]}""",
            """{"Steps":[{"Id":1,"Items":[{"Type":"Text","Content":null}]}]}""",
            """{"Steps":[{"Id":1,"Items":[{"Type":"Text","Content":" "}]}]}""",
            """{"Steps":[{"Id":1,"Items":[{"Type":"Button","Content":"x","NextStepId":2}]}]}""",
            """{"Steps":[{"Id":1,"Items":[{"Type":"Link","Content":"x","Url":"javascript:alert(1)"}]}]}""",
            """{"Steps":[{"Id":1,"Items":[{"Type":"Link","Content":"x","Url":"https://max.ru","NextStepId":1}]}]}""",
            """{"Steps":[{"Id":1,"Items":[{"Type":"Text","Content":"x","NextStepID":1}]}]}"""
        )
        invalid.forEach { json -> assertThrows("Accepted invalid config: $json", RuntimeException::class.java) { MaxBotConfigLoader.parse(json) } }
    }

    @Test fun `ambiguous text transitions and duplicate step ids are rejected`() {
        val text = ChatItem(ChatItemType.Text, "hello", 1)
        assertThrows(IllegalArgumentException::class.java) {
            MaxBotConfigLoader.validate(MaxBotConfig(listOf(BotStepConfig(1, listOf(text, text)))))
        }
        assertThrows(IllegalArgumentException::class.java) {
            MaxBotConfigLoader.validate(MaxBotConfig(listOf(BotStepConfig(1, listOf(text)), BotStepConfig(1, listOf(text)))))
        }
    }
}
