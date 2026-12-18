package bot

import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files

class WebhookSecretTest {
    @Test fun `secret is generated once and survives subsequent application starts`() {
        val directory = Files.createTempDirectory("max-secret-test-")
        val file = directory.resolve("webhook.secret")
        try {
            val first = WebhookSecret.loadOrCreate(file)
            assertEquals(43, first.length)
            WebhookSecret.validate(first)
            assertEquals(first, Files.readString(file).trim())
            assertEquals(first, WebhookSecret.loadOrCreate(file))
        } finally { Files.deleteIfExists(file); Files.deleteIfExists(directory) }
    }

    @Test fun `explicit environment value overrides the persistent file without replacing it`() {
        val directory = Files.createTempDirectory("max-secret-test-")
        val file = directory.resolve("webhook.secret")
        try {
            val generated = WebhookSecret.loadOrCreate(file)
            assertEquals("environment-secret", WebhookSecret.loadOrCreate(file, "environment-secret"))
            assertEquals(generated, WebhookSecret.loadOrCreate(file))
            assertThrows(IllegalArgumentException::class.java) { WebhookSecret.loadOrCreate(file, "invalid secret") }
            Files.writeString(file, "invalid secret")
            assertThrows(IllegalArgumentException::class.java) { WebhookSecret.loadOrCreate(file) }
        } finally { Files.deleteIfExists(file); Files.deleteIfExists(directory) }
    }
}
