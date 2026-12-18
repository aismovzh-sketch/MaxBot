package bot

import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.WRITE
import java.security.SecureRandom
import java.util.Base64

object WebhookSecret {
    fun validate(value: String) {
        require(value.matches(Regex("[a-zA-Z0-9_-]{5,256}"))) {
            "Секрет webhook должен содержать 5–256 букв, цифр, символов _ или -."
        }
    }

    fun loadOrCreate(path: Path, environmentSecret: String? = null): String {
        if (!environmentSecret.isNullOrBlank()) return environmentSecret.also(::validate)
        if (Files.exists(path)) return Files.readString(path).trim().also(::validate)
        Files.createDirectories(path.toAbsolutePath().parent)
        val secret = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32).also { SecureRandom().nextBytes(it) })
        try {
            Files.writeString(path, secret + "\n", CREATE_NEW, WRITE)
        } catch (_: FileAlreadyExistsException) {
            // Another instance created the persistent secret first; use that same value.
            return Files.readString(path).trim().also(::validate)
        }
        return secret
    }
}
