package bot

import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Path

class MaxBotConfigTest {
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
