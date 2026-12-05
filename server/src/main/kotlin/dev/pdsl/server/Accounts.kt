package dev.pdsl.server

import at.favre.lib.crypto.bcrypt.BCrypt
import java.sql.ResultSet

data class User(val id: String, val username: String, val isAdmin: Boolean, val createdAt: Long) {
    fun dto() = AccountDto(id, username, formatTime(createdAt))
}

data class DeviceSession(
    val deviceId: String,
    val userId: String,
    val name: String,
    val client: String?,
    val createdAt: Long,
    val lastSeenAt: Long,
    val expiresAt: Long?,
)

data class Invite(val code: String, val note: String?, val createdAt: Long, val usedBy: String?, val usedAt: Long?)

/** A request authenticated with a device token. */
data class Principal(val user: User, val deviceId: String)

object Registration {
    const val OPEN = "open"
    const val INVITE = "invite"
    const val CLOSED = "closed"
    val ALL = listOf(OPEN, INVITE, CLOSED)
}

class Accounts(private val db: Db, private val config: Config) {

    // ------------------------------------------------------------ settings

    fun setting(key: String): String? = db.tx { query("SELECT value FROM settings WHERE key = ?", key) { it.getString(1) }.firstOrNull() }

    fun setSetting(key: String, value: String) = db.tx {
        update("INSERT INTO settings (key, value) VALUES (?, ?) ON CONFLICT(key) DO UPDATE SET value = excluded.value", key, value)
    }

    val serverName: String get() = setting("server_name") ?: config.defaultServerName
    val registration: String get() = setting("registration")?.takeIf { it in Registration.ALL } ?: Registration.INVITE

    // ------------------------------------------------------------ users

    private fun userOf(rs: ResultSet) = User(rs.getString("id"), rs.getString("username"), rs.getInt("is_admin") == 1, rs.getLong("created_at"))

    fun userCount(): Int = db.tx { query("SELECT COUNT(*) FROM users") { it.getInt(1) }.first() }

    fun listUsers(): List<User> = db.tx { query("SELECT * FROM users ORDER BY username COLLATE NOCASE", map = ::userOf) }

    fun user(id: String): User? = db.tx { query("SELECT * FROM users WHERE id = ?", id, map = ::userOf).firstOrNull() }

    fun validateUsername(username: String): String? = when {
        username.length !in 2..64 -> "O nome de usuário deve ter entre 2 e 64 caracteres."
        !username.matches(Regex("[\\p{L}\\p{N}._-]+")) -> "Use apenas letras, números, ponto, hífen e sublinhado no nome de usuário."
        else -> null
    }

    fun validatePassword(password: String): String? =
        if (password.length < 8) "A senha deve ter pelo menos 8 caracteres." else null

    /** Creates a user. Throws IllegalArgumentException with a user-facing message on invalid input. */
    fun createUser(username: String, password: String, isAdmin: Boolean, invite: String? = null): User {
        val name = username.trim()
        validateUsername(name)?.let { throw IllegalArgumentException(it) }
        validatePassword(password)?.let { throw IllegalArgumentException(it) }
        val hash = BCrypt.withDefaults().hashToString(12, password.toCharArray())
        return db.tx {
            if (query("SELECT 1 FROM users WHERE username = ?", name) { 1 }.isNotEmpty()) {
                throw IllegalStateException("Já existe uma conta com esse nome de usuário.")
            }
            if (invite != null) {
                val ok = query("SELECT 1 FROM invites WHERE code = ? AND used_by IS NULL", invite) { 1 }.isNotEmpty()
                if (!ok) throw SecurityException("Convite inválido ou já usado.")
            }
            val u = User(newId("usr"), name, isAdmin, nowMs())
            update("INSERT INTO users (id, username, password_hash, is_admin, created_at) VALUES (?, ?, ?, ?, ?)", u.id, u.username, hash, u.isAdmin, u.createdAt)
            if (invite != null) update("UPDATE invites SET used_by = ?, used_at = ? WHERE code = ?", u.id, u.createdAt, invite)
            u
        }
    }

    /** Returns the user if the password matches. Runs bcrypt even for unknown users to keep timing uniform. */
    fun checkPassword(username: String, password: String): User? {
        val row = db.tx {
            query("SELECT * FROM users WHERE username = ?", username.trim()) { userOf(it) to it.getString("password_hash") }.firstOrNull()
        }
        val hash = row?.second ?: DUMMY_HASH
        val ok = BCrypt.verifyer().verify(password.toCharArray(), hash).verified
        return if (ok && row != null) row.first else null
    }

    fun setPassword(userId: String, password: String) {
        validatePassword(password)?.let { throw IllegalArgumentException(it) }
        val hash = BCrypt.withDefaults().hashToString(12, password.toCharArray())
        db.tx { update("UPDATE users SET password_hash = ? WHERE id = ?", hash, userId) }
    }

    fun setAdmin(userId: String, admin: Boolean) = db.tx { update("UPDATE users SET is_admin = ? WHERE id = ?", admin, userId) }

    fun deleteUser(userId: String) = db.tx { update("DELETE FROM users WHERE id = ?", userId) }

    fun adminCount(): Int = db.tx { query("SELECT COUNT(*) FROM users WHERE is_admin = 1") { it.getInt(1) }.first() }

    // ------------------------------------------------------------ device sessions (spec 3.2, 3.3)

    private fun sessionOf(rs: ResultSet) = DeviceSession(
        rs.getString("device_id"), rs.getString("user_id"), rs.getString("name"), rs.getString("client"),
        rs.getLong("created_at"), rs.getLong("last_seen_at"), rs.longOrNull("expires_at"),
    )

    /** Creates a device session and returns (token, session). Only the token's hash is stored (spec 9). */
    fun createSession(user: User, name: String, client: String?): Pair<String, DeviceSession> {
        val token = "pdsl_" + randomToken(32)
        val now = nowMs()
        val s = DeviceSession(newId("dev"), user.id, name, client, now, now, null)
        db.tx {
            update(
                "INSERT INTO sessions (device_id, user_id, token_hash, name, client, created_at, last_seen_at, expires_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
                s.deviceId, s.userId, sha256Hex(token), s.name, s.client, s.createdAt, s.lastSeenAt, s.expiresAt,
            )
        }
        return token to s
    }

    fun authenticate(token: String): Principal? {
        if (!token.startsWith("pdsl_")) return null
        val now = nowMs()
        return db.tx {
            val row = query(
                "SELECT s.*, u.id AS uid, u.username, u.is_admin, u.created_at AS ucreated FROM sessions s JOIN users u ON u.id = s.user_id WHERE s.token_hash = ?",
                sha256Hex(token),
            ) { rs ->
                Triple(
                    sessionOf(rs),
                    User(rs.getString("uid"), rs.getString("username"), rs.getInt("is_admin") == 1, rs.getLong("ucreated")),
                    rs.getLong("last_seen_at"),
                )
            }.firstOrNull() ?: return@tx null
            val (session, user, lastSeen) = row
            if (session.expiresAt != null && session.expiresAt < now) return@tx null
            // Avoid a write on every request: refresh last_seen_at at most once a minute.
            if (now - lastSeen > 60_000) update("UPDATE sessions SET last_seen_at = ? WHERE device_id = ?", now, session.deviceId)
            Principal(user, session.deviceId)
        }
    }

    fun sessions(userId: String): List<DeviceSession> =
        db.tx { query("SELECT * FROM sessions WHERE user_id = ? ORDER BY last_seen_at DESC", userId, map = ::sessionOf) }

    fun allSessions(): List<DeviceSession> = db.tx { query("SELECT * FROM sessions ORDER BY last_seen_at DESC", map = ::sessionOf) }

    /** Revokes a device. Returns false if it does not exist or (when userId is given) belongs to someone else. */
    fun revokeSession(deviceId: String, userId: String? = null): Boolean = db.tx {
        if (userId == null) update("DELETE FROM sessions WHERE device_id = ?", deviceId) > 0
        else update("DELETE FROM sessions WHERE device_id = ? AND user_id = ?", deviceId, userId) > 0
    }

    // ------------------------------------------------------------ invites

    private fun inviteOf(rs: ResultSet) = Invite(rs.getString("code"), rs.getString("note"), rs.getLong("created_at"), rs.getString("used_by"), rs.longOrNull("used_at"))

    fun createInvite(note: String?): Invite {
        val inv = Invite(randomToken(9).replace('-', 'x').replace('_', 'y'), note?.takeIf { it.isNotBlank() }, nowMs(), null, null)
        db.tx { update("INSERT INTO invites (code, note, created_at) VALUES (?, ?, ?)", inv.code, inv.note, inv.createdAt) }
        return inv
    }

    fun invites(): List<Invite> = db.tx { query("SELECT * FROM invites ORDER BY created_at DESC", map = ::inviteOf) }

    fun deleteInvite(code: String) = db.tx { update("DELETE FROM invites WHERE code = ?", code) }

    // ------------------------------------------------------------ admin web sessions

    data class AdminSession(val user: User, val csrf: String)

    fun createAdminSession(user: User): String {
        val id = randomToken(32)
        val now = nowMs()
        db.tx {
            update("DELETE FROM admin_sessions WHERE expires_at < ?", now)
            update(
                "INSERT INTO admin_sessions (id_hash, user_id, csrf, created_at, expires_at) VALUES (?, ?, ?, ?, ?)",
                sha256Hex(id), user.id, randomToken(24), now, now + ADMIN_SESSION_TTL,
            )
        }
        return id
    }

    fun adminSession(id: String): AdminSession? = db.tx {
        query(
            "SELECT a.csrf, u.* FROM admin_sessions a JOIN users u ON u.id = a.user_id WHERE a.id_hash = ? AND a.expires_at > ?",
            sha256Hex(id), nowMs(),
        ) { AdminSession(userOf(it), it.getString("csrf")) }.firstOrNull()
    }

    fun deleteAdminSession(id: String) = db.tx { update("DELETE FROM admin_sessions WHERE id_hash = ?", sha256Hex(id)) }

    companion object {
        const val ADMIN_SESSION_TTL = 7L * 24 * 3600 * 1000
        private val DUMMY_HASH = BCrypt.withDefaults().hashToString(12, "dummy-password".toCharArray())
    }
}

/** Simple in-memory limiter for login attempts (spec 9: limit attempts per account and per IP). */
class LoginLimiter(private val maxFailures: Int = 10, private val windowMs: Long = 15 * 60 * 1000) {
    private val failures = java.util.concurrent.ConcurrentHashMap<String, MutableList<Long>>()

    /** Seconds to wait, or 0 if allowed. */
    fun retryAfter(vararg keys: String): Long {
        val now = nowMs()
        return keys.maxOf { key ->
            val list = failures[key] ?: return@maxOf 0L
            synchronized(list) {
                list.removeIf { it < now - windowMs }
                if (list.size >= maxFailures) ((list.first() + windowMs - now) / 1000).coerceAtLeast(1) else 0L
            }
        }
    }

    fun fail(vararg keys: String) {
        val now = nowMs()
        keys.forEach { key -> failures.computeIfAbsent(key) { mutableListOf() }.let { synchronized(it) { it += now } } }
    }

    fun success(vararg keys: String) = keys.forEach { failures.remove(it) }
}
