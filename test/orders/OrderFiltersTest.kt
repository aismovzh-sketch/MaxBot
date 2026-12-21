package orders

import bot.FormattedAddress
import com.google.gson.JsonObject
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files
import java.time.LocalDate

class OrderFiltersTest {
    @Test fun `creation filter includes Moscow midnight orders ascending and completion persists`() {
        val path = Files.createTempDirectory("orders-filter-").resolve("orders.sqlite")
        val store = OrderStore(path)
        fun add(time: String, payment: String) {
            val draft = CheckoutDraft(chatId = 10, userId = 20, serviceName = "Услуга", price = "100.00", phone = "+79991234567",
                email = "receipt@example.ru", address = FormattedAddress("Адрес", latitude = 56.1, longitude = 69.4), createdAt = time)
            store.save(draft); store.recordPaid(draft, payment, JsonObject())
        }
        add("2026-12-21T12:00:00Z", "newer")
        add("2026-12-20T20:59:59Z", "outside")
        add("2026-12-20T21:00:00Z", "midnight")
        add("2026-12-21T12:00:00.001Z", "newest")
        val date = LocalDate.parse("2026-12-21")
        val records = store.orders(date)
        assertEquals(listOf("midnight", "newer", "newest"), records.map { it.PaymentId })
        assertTrue(records.all { !it.IsCompleted && it.Email == "receipt@example.ru" })
        assertTrue(store.setCompleted(records[1].Id, true))
        assertEquals(listOf("midnight", "newest"), OrderStore(path).orders(date).map { it.PaymentId })
        val all = OrderStore(path).orders(date, onlyUncompleted = false)
        assertEquals(3, all.size); assertTrue(all[1].IsCompleted)
        assertTrue(store.setCompleted(records[1].Id, false)); assertEquals(3, store.orders(date).size)
        assertFalse(store.setCompleted(999999, true))
    }
}
