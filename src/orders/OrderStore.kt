package orders

import bot.FormattedAddress
import com.google.gson.Gson
import com.google.gson.JsonObject
import java.nio.file.Files
import java.nio.file.Path
import java.sql.Connection
import java.sql.DriverManager
import java.sql.ResultSet
import java.sql.Types
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID

data class CheckoutDraft(
    val id: String = UUID.randomUUID().toString(), val chatId: Long, val userId: Long,
    val serviceName: String, val price: String, val stage: String = "ADDRESS_CHOICE",
    val nonce: String = UUID.randomUUID().toString(), val address: FormattedAddress? = null,
    val email: String = "", val phone: String = "",
    val paymentId: String? = null, val paymentUrl: String? = null,
    val paymentAttempt: String = UUID.randomUUID().toString(), val paymentCreatedAt: String? = null,
    val createdAt: String = Instant.now().toString(), val serviceId: Int? = null,
    val paymentIssuedAt: String? = null, val paymentLastCheckedAt: String? = null, val paymentReminderSent: Boolean = false,
    val reuseContacts: Boolean = false
)

data class OrderRecord(val Id: Long, val ServiceName: String, val Price: String, val Phone: String,
    val CreateDateTime: String, val Address: String,
    val AddressLatitude: Double, val AddressLongitude: Double, val Email: String, val PaymentId: String,
    val UserId: Long? = null, val ChatId: Long? = null, val ServiceId: Int? = null, val IsCompleted: Boolean = false, val IsPaid: Boolean = true,
    val ContactId: Long? = null)

data class ContactRecord(val Id: Long, val MaxUserId: Long?, val PhoneNumber: String, val email: String)

data class PendingNotification(val paymentId: String, val chatId: Long, val body: JsonObject)

/** Durable drafts, paid orders and outgoing messages share the same SQLite transaction. */
class OrderStore(path: Path) {
    private val url: String
    private val gson = Gson()
    init {
        val absolute = path.toAbsolutePath().normalize()
        Files.createDirectories(absolute.parent)
        Class.forName("org.sqlite.JDBC")
        url = "jdbc:sqlite:$absolute"
        connection().use { db -> db.createStatement().use { s ->
            s.execute("PRAGMA journal_mode=WAL")
            s.execute("""CREATE TABLE IF NOT EXISTS CheckoutDrafts (Id TEXT PRIMARY KEY, ChatId INTEGER NOT NULL,
                UserId INTEGER NOT NULL, Status TEXT NOT NULL, PaymentId TEXT, Json TEXT NOT NULL)""")
            s.execute("CREATE UNIQUE INDEX IF NOT EXISTS IX_Drafts_Payment ON CheckoutDrafts(PaymentId) WHERE PaymentId IS NOT NULL")
            s.execute("CREATE TABLE IF NOT EXISTS Conversations (ChatId INTEGER, UserId INTEGER, DraftId TEXT NOT NULL, PRIMARY KEY(ChatId,UserId))")
            s.execute("CREATE TABLE IF NOT EXISTS CheckoutEvents (EventKey TEXT PRIMARY KEY, ChatId INTEGER NOT NULL, UserId INTEGER NOT NULL, Response TEXT NOT NULL, Delivered INTEGER NOT NULL DEFAULT 0)")
            s.execute("CREATE TABLE IF NOT EXISTS Contacts (Id INTEGER PRIMARY KEY AUTOINCREMENT, MaxUserId INTEGER UNIQUE, PhoneNumber TEXT NOT NULL DEFAULT '', email TEXT NOT NULL DEFAULT '')")
            s.execute("""CREATE TABLE IF NOT EXISTS Orders (Id INTEGER PRIMARY KEY AUTOINCREMENT, ServiceName TEXT NOT NULL,
                Price TEXT NOT NULL, ContactId INTEGER NOT NULL REFERENCES Contacts(Id), CreateDateTime TEXT NOT NULL,
                Address TEXT NOT NULL, AddressLatitude REAL NOT NULL, AddressLongitude REAL NOT NULL,
                PaymentId TEXT NOT NULL UNIQUE, CheckoutId TEXT NOT NULL UNIQUE)""")
            s.execute("CREATE TABLE IF NOT EXISTS OrderNotifications (PaymentId TEXT PRIMARY KEY, ChatId INTEGER NOT NULL, Body TEXT NOT NULL, Delivered INTEGER NOT NULL DEFAULT 0)")
        } }
        migrateOrderIdentity()
        migrateContacts()
        transaction { db ->
            val columns = db.createStatement().use { s -> s.executeQuery("PRAGMA table_info(CheckoutEvents)").use { rs -> buildSet {
                while (rs.next()) add(rs.getString("name"))
            } } }
            if ("RestartRevision" !in columns) db.createStatement().use { it.execute("ALTER TABLE CheckoutEvents ADD COLUMN RestartRevision TEXT") }
        }
    }
    private fun migrateOrderIdentity() = transaction { db ->
        val columns = db.createStatement().use { s -> s.executeQuery("PRAGMA table_info(Orders)").use { rs -> buildSet {
            while (rs.next()) add(rs.getString("name"))
        } } }
        db.createStatement().use { s ->
            s.execute("DROP INDEX IF EXISTS IX_Orders_ServiceDate")
            if ("ServiceDate" in columns) s.execute("ALTER TABLE Orders DROP COLUMN ServiceDate")
            if ("IsCompleted" !in columns) s.execute("ALTER TABLE Orders ADD COLUMN IsCompleted INTEGER NOT NULL DEFAULT 0 CHECK(IsCompleted IN (0,1))")
            // Before on-site payment was introduced every accepted order was paid (including demo orders).
            if ("IsPaid" !in columns) s.execute("ALTER TABLE Orders ADD COLUMN IsPaid INTEGER NOT NULL DEFAULT 1 CHECK(IsPaid IN (0,1))")
            s.execute("CREATE INDEX IF NOT EXISTS IX_Orders_Created ON Orders(CreateDateTime,Id)")
            for (name in listOf("UserId", "ChatId", "ServiceId")) {
                if (name !in columns) s.execute("ALTER TABLE Orders ADD COLUMN $name INTEGER")
            }
            s.execute("CREATE INDEX IF NOT EXISTS IX_Orders_CustomerLatest ON Orders(UserId,ChatId,CreateDateTime DESC,Id DESC)")
        }
        // Historical identities can be restored from their own draft; never guess a service by its name.
        db.createStatement().use { s -> s.executeQuery("""SELECT o.Id,d.Json FROM Orders o JOIN CheckoutDrafts d ON d.Id=o.CheckoutId
            WHERE o.UserId IS NULL OR o.ChatId IS NULL OR o.ServiceId IS NULL""").use { rs ->
            val recovered = buildList {
                while (rs.next()) {
                    val json = runCatching { gson.fromJson(rs.getString("Json"), JsonObject::class.java) }.getOrNull() ?: continue
                    fun number(name: String) = json.get(name)?.takeUnless { it.isJsonNull }?.asString?.toLongOrNull()
                    add(listOf(rs.getLong("Id"), number("userId"), number("chatId"), number("serviceId")))
                }
            }
            db.prepareStatement("UPDATE Orders SET UserId=COALESCE(UserId,?),ChatId=COALESCE(ChatId,?),ServiceId=COALESCE(ServiceId,?) WHERE Id=?").use { q ->
                for (row in recovered) {
                    for (i in 1..3) { val value = row[i]; if (value == null) q.setNull(i, Types.INTEGER) else q.setLong(i, value) }
                    q.setLong(4, requireNotNull(row[0])); q.addBatch()
                }
                q.executeBatch()
            }
        } }
    }
    private fun connection(): Connection = DriverManager.getConnection(url).also { db ->
        db.createStatement().use { it.execute("PRAGMA busy_timeout=10000") }
        db.createStatement().use { it.execute("PRAGMA foreign_keys=ON") }
    }
    private fun migrateContacts() = transaction { db ->
        val columns=db.createStatement().use { it.executeQuery("PRAGMA table_info(Orders)").use { rs -> buildSet { while(rs.next()) add(rs.getString("name")) } } }
        if ("Phone" in columns) {
            data class Legacy(val id:Long,val user:Long?,val phone:String,val email:String)
            val rows=db.createStatement().use { it.executeQuery("SELECT Id,UserId,Phone,Email FROM Orders ORDER BY julianday(CreateDateTime),Id").use { rs -> buildList {
                while(rs.next()) add(Legacy(rs.getLong("Id"),rs.getLong("UserId").let { if(rs.wasNull()) null else it },rs.getString("Phone"),rs.getString("Email")))
            } } }
            db.createStatement().use { it.execute("""CREATE TABLE Orders_ContactsMigration (Id INTEGER PRIMARY KEY AUTOINCREMENT,ServiceName TEXT NOT NULL,
                Price TEXT NOT NULL,ContactId INTEGER NOT NULL REFERENCES Contacts(Id),CreateDateTime TEXT NOT NULL,Address TEXT NOT NULL,
                AddressLatitude REAL NOT NULL,AddressLongitude REAL NOT NULL,PaymentId TEXT NOT NULL UNIQUE,CheckoutId TEXT NOT NULL UNIQUE,
                UserId INTEGER,ChatId INTEGER,ServiceId INTEGER,IsCompleted INTEGER NOT NULL DEFAULT 0 CHECK(IsCompleted IN (0,1)),
                IsPaid INTEGER NOT NULL DEFAULT 1 CHECK(IsPaid IN (0,1)))""") }
            for(row in rows) {
                val contact=upsertContact(db,row.user,row.phone,row.email,overwrite=true)
                db.prepareStatement("""INSERT INTO Orders_ContactsMigration SELECT Id,ServiceName,Price,?,CreateDateTime,Address,
                    AddressLatitude,AddressLongitude,PaymentId,CheckoutId,UserId,ChatId,ServiceId,IsCompleted,IsPaid FROM Orders WHERE Id=?""").use {
                    it.setLong(1,contact.Id);it.setLong(2,row.id);it.executeUpdate()
                }
            }
            db.createStatement().use { it.execute("DROP TABLE Orders");it.execute("ALTER TABLE Orders_ContactsMigration RENAME TO Orders") }
        }
        db.createStatement().use {
            it.execute("CREATE INDEX IF NOT EXISTS IX_Orders_Created ON Orders(CreateDateTime,Id)")
            it.execute("CREATE INDEX IF NOT EXISTS IX_Orders_CustomerLatest ON Orders(UserId,ChatId,CreateDateTime DESC,Id DESC)")
            it.execute("CREATE INDEX IF NOT EXISTS IX_Orders_Contact ON Orders(ContactId)")
        }
    }
    private fun contact(db:Connection,userId:Long):ContactRecord?=db.prepareStatement("SELECT * FROM Contacts WHERE MaxUserId=?").use {
        it.setLong(1,userId);it.executeQuery().use { rs -> if(rs.next()) readContact(rs) else null }
    }
    fun contact(userId:Long):ContactRecord?=connection().use { contact(it,userId) }
    /** Delete records atomically while preserving tables, indexes and foreign keys. */
    fun clearAllData() = transaction { db ->
        db.createStatement().use { it.execute("PRAGMA defer_foreign_keys=ON") }
        val tables=db.createStatement().use { it.executeQuery("SELECT name FROM sqlite_schema WHERE type='table' AND name NOT GLOB 'sqlite_*'").use { rs ->
            buildList { while(rs.next()) add(rs.getString(1)) }
        } }
        db.createStatement().use { statement ->
            for(table in tables) statement.executeUpdate("DELETE FROM \"${table.replace("\"","\"\"")}\"")
            statement.executeUpdate("DELETE FROM sqlite_sequence")
        }
        Unit
    }
    private fun readContact(rs:ResultSet)=ContactRecord(rs.getLong("Id"),rs.getLong("MaxUserId").let { if(rs.wasNull()) null else it },rs.getString("PhoneNumber"),rs.getString("email"))
    private fun upsertContact(db:Connection,userId:Long?,phone:String,email:String,overwrite:Boolean=false):ContactRecord {
        db.prepareStatement("""INSERT INTO Contacts(MaxUserId,PhoneNumber,email) VALUES(?,?,?) ON CONFLICT(MaxUserId) DO UPDATE SET
            PhoneNumber=CASE WHEN Contacts.PhoneNumber='' OR ? THEN COALESCE(NULLIF(excluded.PhoneNumber,''),Contacts.PhoneNumber) ELSE Contacts.PhoneNumber END,
            email=CASE WHEN Contacts.email='' OR ? THEN COALESCE(NULLIF(excluded.email,''),Contacts.email) ELSE Contacts.email END""").use {
            if(userId==null) it.setNull(1,Types.INTEGER) else it.setLong(1,userId)
            it.setString(2,phone);it.setString(3,email);it.setBoolean(4,overwrite);it.setBoolean(5,overwrite);it.executeUpdate()
        }
        return if(userId!=null) requireNotNull(contact(db,userId)) else db.createStatement().use { it.executeQuery("SELECT * FROM Contacts WHERE Id=last_insert_rowid()").use { rs -> check(rs.next());readContact(rs) } }
    }
    fun saveContact(userId:Long,phone:String,email:String=""):ContactRecord=transaction { upsertContact(it,userId,phone,email) }
    @Synchronized private fun <T> transaction(action: (Connection) -> T): T = connection().use { db ->
        db.autoCommit = false
        try { action(db).also { db.commit() } } catch (e: Exception) { db.rollback(); throw e }
    }
    private fun put(db: Connection, draft: CheckoutDraft) {
        db.prepareStatement("""INSERT INTO CheckoutDrafts(Id,ChatId,UserId,Status,PaymentId,Json) VALUES(?,?,?,?,?,?)
            ON CONFLICT(Id) DO UPDATE SET Status=excluded.Status,PaymentId=excluded.PaymentId,Json=excluded.Json
            WHERE CheckoutDrafts.Status NOT IN ('PAID','ON_SITE')""").use { q ->
            q.setString(1, draft.id); q.setLong(2, draft.chatId); q.setLong(3, draft.userId)
            q.setString(4, draft.stage); q.setString(5, draft.paymentId); q.setString(6, gson.toJson(draft)); q.executeUpdate()
        }
    }
    fun save(draft: CheckoutDraft) = transaction { put(it, draft) }
    fun transition(draft: CheckoutDraft, eventKey: String, response: JsonObject) = transaction { db ->
        transition(db, draft, eventKey, response)
    }
    private fun transition(db: Connection, draft: CheckoutDraft, eventKey: String, response: JsonObject) {
        put(db, draft)
        db.prepareStatement("INSERT INTO Conversations VALUES(?,?,?) ON CONFLICT(ChatId,UserId) DO UPDATE SET DraftId=excluded.DraftId").use {
            it.setLong(1, draft.chatId); it.setLong(2, draft.userId); it.setString(3, draft.id); it.executeUpdate()
        }
        db.prepareStatement("INSERT OR IGNORE INTO CheckoutEvents(EventKey,ChatId,UserId,Response) VALUES(?,?,?,?)").use {
            it.setString(1, eventKey); it.setLong(2, draft.chatId); it.setLong(3, draft.userId); it.setString(4, response.toString()); it.executeUpdate()
        }
    }
    fun draft(id: String): CheckoutDraft? = connection().use { db ->
        db.prepareStatement("SELECT Json FROM CheckoutDrafts WHERE Id=?").use { q ->
            q.setString(1, id); q.executeQuery().use { if (it.next()) gson.fromJson(it.getString(1), CheckoutDraft::class.java) else null }
        }
    }
    fun current(chatId: Long, userId: Long): CheckoutDraft? = connection().use { db ->
        db.prepareStatement("SELECT d.Json FROM Conversations c JOIN CheckoutDrafts d ON d.Id=c.DraftId WHERE c.ChatId=? AND c.UserId=?").use { q ->
            q.setLong(1, chatId); q.setLong(2, userId); q.executeQuery().use { if (it.next()) gson.fromJson(it.getString(1), CheckoutDraft::class.java) else null }
        }
    }
    fun findByPayment(id: String): CheckoutDraft? = connection().use { db ->
        db.prepareStatement("SELECT Json FROM CheckoutDrafts WHERE PaymentId=?").use { q ->
            q.setString(1, id); q.executeQuery().use { if (it.next()) gson.fromJson(it.getString(1), CheckoutDraft::class.java) else null }
        }
    }
    fun leave(chatId: Long, userId: Long) = transaction { db ->
        db.prepareStatement("DELETE FROM Conversations WHERE ChatId=? AND UserId=?").use { it.setLong(1, chatId); it.setLong(2, userId); it.executeUpdate() }
    }
    fun restart(chatId: Long, userId: Long, key: String, revision: String, response: JsonObject) = transaction { db ->
        db.prepareStatement("DELETE FROM Conversations WHERE ChatId=? AND UserId=?").use {
            it.setLong(1, chatId); it.setLong(2, userId); it.executeUpdate()
        }
        db.prepareStatement("""INSERT INTO CheckoutEvents(EventKey,ChatId,UserId,Response,RestartRevision) VALUES(?,?,?,?,?)
            ON CONFLICT(EventKey) DO UPDATE SET Response=excluded.Response,Delivered=0,RestartRevision=excluded.RestartRevision""").use {
            it.setString(1, key); it.setLong(2, chatId); it.setLong(3, userId); it.setString(4, response.toString()); it.setString(5, revision); it.executeUpdate()
        }
    }
    fun restartRevision(key: String, chatId: Long, userId: Long): String? = connection().use { db ->
        db.prepareStatement("SELECT RestartRevision FROM CheckoutEvents WHERE EventKey=? AND ChatId=? AND UserId=?").use {
            it.setString(1, key); it.setLong(2, chatId); it.setLong(3, userId)
            it.executeQuery().use { rs -> if (rs.next()) rs.getString(1) else null }
        }
    }
    fun response(key: String, chatId: Long, userId: Long): JsonObject? = connection().use { db ->
        db.prepareStatement("SELECT Response FROM CheckoutEvents WHERE EventKey=? AND ChatId=? AND UserId=?").use { q ->
            q.setString(1, key); q.setLong(2, chatId); q.setLong(3, userId)
            q.executeQuery().use { if (it.next()) gson.fromJson(it.getString(1), JsonObject::class.java) else null }
        }
    }
    fun delivered(key: String): Boolean = connection().use { db ->
        db.prepareStatement("SELECT Delivered FROM CheckoutEvents WHERE EventKey=?").use { q ->
            q.setString(1, key); q.executeQuery().use { it.next() && it.getInt(1) == 1 }
        }
    }
    fun markDelivered(key: String) = transaction { db ->
        db.prepareStatement("UPDATE CheckoutEvents SET Delivered=1 WHERE EventKey=?").use { it.setString(1, key); it.executeUpdate() }
    }
    fun recordPaid(draft: CheckoutDraft, paymentId: String, notification: JsonObject): Boolean = transaction { db ->
        recordAccepted(db, draft, paymentId, notification, isPaid = true)
    }
    fun recordOnSite(draft: CheckoutDraft, eventKey: String, response: JsonObject, notification: JsonObject) = transaction { db ->
        require(draft.stage == "ON_SITE" && draft.paymentId == null && draft.paymentCreatedAt == null)
        recordAccepted(db, draft, "onsite-${draft.id}", notification, isPaid = false)
        transition(db, draft.copy(paymentId = "onsite-${draft.id}"), eventKey, response)
    }
    private fun recordAccepted(db: Connection, draft: CheckoutDraft, paymentId: String, notification: JsonObject, isPaid: Boolean): Boolean {
        val contact=upsertContact(db,draft.userId,draft.phone,draft.email)
        val address = requireNotNull(draft.address)
        val lat = requireNotNull(address.latitude); val lon = requireNotNull(address.longitude)
        db.prepareStatement("""INSERT OR IGNORE INTO Orders(ServiceName,Price,ContactId,CreateDateTime,Address,
            AddressLatitude,AddressLongitude,PaymentId,CheckoutId,UserId,ChatId,ServiceId,IsPaid) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?)""").use { q ->
            q.setString(1, draft.serviceName); q.setString(2, draft.price); q.setLong(3,contact.Id)
            q.setString(4, draft.createdAt); q.setString(5, address.formatted)
            q.setDouble(6, lat); q.setDouble(7, lon); q.setString(8, paymentId); q.setString(9, draft.id)
            q.setLong(10, draft.userId); q.setLong(11, draft.chatId)
            if (draft.serviceId == null) q.setNull(12, Types.INTEGER) else q.setInt(12, draft.serviceId)
            q.setInt(13, if (isPaid) 1 else 0)
            val inserted = q.executeUpdate() == 1
            val accepted = draft.copy(stage = if (isPaid) "PAID" else "ON_SITE", paymentId = paymentId)
            db.prepareStatement("UPDATE CheckoutDrafts SET Status=?,PaymentId=?,Json=? WHERE Id=?").use {
                it.setString(1, accepted.stage); it.setString(2, paymentId); it.setString(3, gson.toJson(accepted)); it.setString(4, draft.id); it.executeUpdate()
            }
            db.prepareStatement("INSERT OR IGNORE INTO OrderNotifications(PaymentId,ChatId,Body) VALUES(?,?,?)").use {
                it.setString(1, paymentId); it.setLong(2, draft.chatId); it.setString(3, notification.toString()); it.executeUpdate()
            }
            db.prepareStatement("UPDATE OrderNotifications SET Delivered=1 WHERE PaymentId IN (?,?)").use {
                it.setString(1, "unpaid:$paymentId"); it.setString(2, "canceled:$paymentId"); it.executeUpdate()
            }
            return inserted
        }
    }
    fun orders(from: LocalDate, onlyUncompleted: Boolean = true): List<OrderRecord> = connection().use { db ->
        db.prepareStatement("SELECT o.*,c.PhoneNumber AS Phone,c.email AS Email FROM Orders o JOIN Contacts c ON c.Id=o.ContactId WHERE julianday(o.CreateDateTime)>=julianday(?) AND (?=0 OR o.IsCompleted=0) ORDER BY julianday(o.CreateDateTime),o.Id").use { q ->
            q.setString(1, from.atStartOfDay(ZoneId.of("Europe/Moscow")).toInstant().toString()); q.setInt(2, if (onlyUncompleted) 1 else 0)
            q.executeQuery().use { rs -> buildList {
                while (rs.next()) add(readOrder(rs))
            } }
        }
    }
    fun setCompleted(id: Long, completed: Boolean): Boolean = transaction { db ->
        db.prepareStatement("UPDATE Orders SET IsCompleted=? WHERE Id=?").use {
            it.setInt(1, if (completed) 1 else 0); it.setLong(2, id); it.executeUpdate() == 1
        }
    }
    fun pendingPayments(): List<CheckoutDraft> = connection().use { db ->
        db.prepareStatement("SELECT Json FROM CheckoutDrafts WHERE Status='AWAITING_PAYMENT' AND PaymentId IS NOT NULL").use { q ->
            q.executeQuery().use { rs -> buildList { while (rs.next()) add(gson.fromJson(rs.getString(1), CheckoutDraft::class.java)) } }
        }
    }
    fun saveWithNotification(draft: CheckoutDraft, key: String, body: JsonObject) = transaction { db ->
        val applicable = db.prepareStatement("SELECT Status,PaymentId FROM CheckoutDrafts WHERE Id=?").use {
            it.setString(1, draft.id); it.executeQuery().use { rs -> rs.next() && rs.getString(1) != "PAID" && rs.getString(2) == draft.paymentId }
        }
        if (applicable) {
            put(db, draft)
            db.prepareStatement("INSERT OR IGNORE INTO OrderNotifications(PaymentId,ChatId,Body) VALUES(?,?,?)").use {
                it.setString(1, key); it.setLong(2, draft.chatId); it.setString(3, body.toString()); it.executeUpdate()
            }
        }
    }
    fun latestOrder(chatId: Long, userId: Long): OrderRecord? = connection().use { db ->
        db.prepareStatement("SELECT o.*,c.PhoneNumber AS Phone,c.email AS Email FROM Orders o JOIN Contacts c ON c.Id=o.ContactId WHERE o.UserId=? AND o.ChatId=? ORDER BY julianday(o.CreateDateTime) DESC,o.Id DESC LIMIT 1").use { q ->
            q.setLong(1, userId); q.setLong(2, chatId)
            q.executeQuery().use { rs -> if (rs.next()) readOrder(rs) else null }
        }
    }
    private fun readOrder(rs: ResultSet): OrderRecord = OrderRecord(rs.getLong("Id"), rs.getString("ServiceName"), rs.getString("Price"), rs.getString("Phone"),
        rs.getString("CreateDateTime"), rs.getString("Address"), rs.getDouble("AddressLatitude"),
        rs.getDouble("AddressLongitude"), rs.getString("Email"), rs.getString("PaymentId"),
        rs.getLong("UserId").let { if (rs.wasNull()) null else it }, rs.getLong("ChatId").let { if (rs.wasNull()) null else it },
        rs.getInt("ServiceId").let { if (rs.wasNull()) null else it }, rs.getInt("IsCompleted") != 0, rs.getInt("IsPaid") != 0,rs.getLong("ContactId"))
    fun notifications(): List<PendingNotification> = connection().use { db ->
        db.prepareStatement("SELECT * FROM OrderNotifications WHERE Delivered=0 LIMIT 20").use { q -> q.executeQuery().use { rs -> buildList {
            while (rs.next()) add(PendingNotification(rs.getString("PaymentId"), rs.getLong("ChatId"), gson.fromJson(rs.getString("Body"), JsonObject::class.java)))
        } } }
    }
    fun notificationDelivered(id: String) = transaction { db ->
        db.prepareStatement("UPDATE OrderNotifications SET Delivered=1 WHERE PaymentId=?").use { it.setString(1, id); it.executeUpdate() }
    }
}
