package dev.pdsl.server

import java.io.File
import java.sql.Connection
import java.sql.DriverManager
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Tiny SQLite wrapper. A single connection guarded by a lock is plenty for a self-hosted
 * reading server and avoids SQLITE_BUSY surprises.
 */
class Db(file: File) {
    private val lock = ReentrantLock()
    private val file: File = file
    private val conn: Connection

    /** Schema version found when the server started (0 = new database). */
    var previousVersion = 0
        private set

    init {
        file.absoluteFile.parentFile?.mkdirs()
        conn = open()
        migrate()
    }

    private fun open(): Connection = DriverManager.getConnection("jdbc:sqlite:${file.absolutePath}").also { c ->
        c.createStatement().use {
            it.execute("PRAGMA journal_mode=WAL")
            it.execute("PRAGMA foreign_keys=ON")
            it.execute("PRAGMA busy_timeout=5000")
        }
    }

    fun <T> tx(block: Connection.() -> T): T = lock.withLock {
        conn.autoCommit = false
        try {
            val r = conn.block()
            conn.commit()
            r
        } catch (e: Throwable) {
            conn.rollback()
            throw e
        } finally {
            conn.autoCommit = true
        }
    }

    fun close() = lock.withLock { conn.close() }

    private fun migrate() = tx {
        createStatement().use { st ->
            st.execute("CREATE TABLE IF NOT EXISTS schema_version (version INTEGER NOT NULL)")
        }
        val current = query("SELECT version FROM schema_version") { it.getInt(1) }.firstOrNull() ?: 0
        previousVersion = current
        val steps = MIGRATIONS.drop(current)
        steps.forEach { sql -> createStatement().use { st -> sql.split(";").filter { it.isNotBlank() }.forEach(st::execute) } }
        if (current == 0) update("INSERT INTO schema_version (version) VALUES (?)", MIGRATIONS.size)
        else if (steps.isNotEmpty()) update("UPDATE schema_version SET version = ?", MIGRATIONS.size)
    }

    companion object {
        internal val MIGRATIONS = listOf(
            """
            CREATE TABLE users (
                id TEXT PRIMARY KEY,
                username TEXT NOT NULL UNIQUE COLLATE NOCASE,
                password_hash TEXT NOT NULL,
                is_admin INTEGER NOT NULL DEFAULT 0,
                created_at INTEGER NOT NULL
            );
            CREATE TABLE sessions (
                device_id TEXT PRIMARY KEY,
                user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
                token_hash TEXT NOT NULL UNIQUE,
                name TEXT NOT NULL,
                client TEXT,
                created_at INTEGER NOT NULL,
                last_seen_at INTEGER NOT NULL,
                expires_at INTEGER
            );
            CREATE TABLE admin_sessions (
                id_hash TEXT PRIMARY KEY,
                user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
                csrf TEXT NOT NULL,
                created_at INTEGER NOT NULL,
                expires_at INTEGER NOT NULL
            );
            CREATE TABLE invites (
                code TEXT PRIMARY KEY,
                note TEXT,
                created_at INTEGER NOT NULL,
                used_by TEXT REFERENCES users(id) ON DELETE SET NULL,
                used_at INTEGER
            );
            CREATE TABLE settings (
                key TEXT PRIMARY KEY,
                value TEXT NOT NULL
            );
            CREATE TABLE publications (
                id TEXT PRIMARY KEY,
                title TEXT NOT NULL,
                subtitle TEXT,
                authors_json TEXT NOT NULL DEFAULT '[]',
                series_name TEXT,
                series_position REAL,
                language TEXT,
                publisher TEXT,
                published TEXT,
                description TEXT,
                subjects_json TEXT NOT NULL DEFAULT '[]',
                identifiers_json TEXT NOT NULL DEFAULT '[]',
                reading_direction TEXT NOT NULL DEFAULT 'ltr',
                layout TEXT NOT NULL DEFAULT 'reflowable',
                has_cover INTEGER NOT NULL DEFAULT 0,
                custom_cover INTEGER NOT NULL DEFAULT 0,
                added_at INTEGER NOT NULL,
                updated_at INTEGER NOT NULL
            );
            CREATE INDEX publications_added ON publications(added_at DESC);
            CREATE TABLE files (
                id TEXT PRIMARY KEY,
                publication_id TEXT NOT NULL REFERENCES publications(id) ON DELETE CASCADE,
                media_type TEXT NOT NULL,
                path TEXT NOT NULL,
                original_name TEXT NOT NULL,
                size INTEGER NOT NULL,
                pages INTEGER,
                sha256 TEXT NOT NULL,
                part_index INTEGER,
                part_number REAL,
                part_title TEXT,
                chapters_json TEXT,
                added_at INTEGER NOT NULL
            );
            CREATE INDEX files_publication ON files(publication_id);
            CREATE TABLE collections (
                id TEXT PRIMARY KEY,
                slug TEXT NOT NULL UNIQUE,
                title TEXT NOT NULL
            );
            CREATE TABLE publication_collections (
                publication_id TEXT NOT NULL REFERENCES publications(id) ON DELETE CASCADE,
                collection_id TEXT NOT NULL REFERENCES collections(id) ON DELETE CASCADE,
                PRIMARY KEY (publication_id, collection_id)
            );
            CREATE TABLE progress (
                user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
                publication_id TEXT NOT NULL REFERENCES publications(id) ON DELETE CASCADE,
                file_id TEXT NOT NULL,
                file_sha256 TEXT,
                locator_json TEXT NOT NULL,
                read_at INTEGER NOT NULL,
                device_id TEXT NOT NULL,
                received_at INTEGER NOT NULL,
                PRIMARY KEY (user_id, publication_id)
            );
            CREATE INDEX progress_received ON progress(user_id, received_at);
            CREATE TABLE progress_deletions (
                user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
                publication_id TEXT NOT NULL,
                device_id TEXT NOT NULL,
                deleted_at INTEGER NOT NULL,
                PRIMARY KEY (user_id, publication_id)
            );
            CREATE TABLE imports (
                source TEXT PRIMARY KEY,
                publication_id TEXT NOT NULL REFERENCES publications(id) ON DELETE CASCADE,
                imported_at INTEGER NOT NULL
            )
            """.trimIndent(),
            // ---- 0.2: series, sort/search keys, annotations, catalog changes
            """
            CREATE TABLE series (
                id TEXT PRIMARY KEY,
                name TEXT NOT NULL,
                name_fold TEXT NOT NULL,
                name_sort TEXT NOT NULL,
                description TEXT,
                authors_json TEXT NOT NULL DEFAULT '[]',
                language TEXT,
                status TEXT,
                total_volumes INTEGER,
                identifiers_json TEXT NOT NULL DEFAULT '[]',
                custom_cover INTEGER NOT NULL DEFAULT 0,
                added_at INTEGER NOT NULL,
                updated_at INTEGER NOT NULL
            );
            CREATE INDEX series_name ON series(name_sort, id);
            ALTER TABLE publications ADD COLUMN series_id TEXT REFERENCES series(id) ON DELETE SET NULL;
            ALTER TABLE publications ADD COLUMN title_sort TEXT NOT NULL DEFAULT '';
            ALTER TABLE publications ADD COLUMN search_fold TEXT NOT NULL DEFAULT '';
            ALTER TABLE publications ADD COLUMN authors_fold TEXT NOT NULL DEFAULT '';
            CREATE INDEX publications_series ON publications(series_id);
            CREATE TABLE annotations (
                user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
                id TEXT NOT NULL,
                publication_id TEXT NOT NULL,
                body_json TEXT NOT NULL,
                deleted INTEGER NOT NULL DEFAULT 0,
                progression REAL NOT NULL DEFAULT 0,
                created_at TEXT NOT NULL,
                updated_at INTEGER NOT NULL,
                device_id TEXT NOT NULL,
                received_at INTEGER NOT NULL,
                PRIMARY KEY (user_id, id)
            );
            CREATE INDEX annotations_received ON annotations(user_id, received_at, id);
            CREATE INDEX annotations_publication ON annotations(user_id, publication_id);
            CREATE TABLE catalog_changes (
                seq INTEGER PRIMARY KEY AUTOINCREMENT,
                id TEXT NOT NULL UNIQUE,
                at INTEGER NOT NULL,
                first_at INTEGER NOT NULL,
                type TEXT NOT NULL,
                publication_id TEXT NOT NULL,
                publication_json TEXT,
                fields_json TEXT NOT NULL DEFAULT '[]',
                new_parts_json TEXT NOT NULL DEFAULT '[]',
                sealed INTEGER NOT NULL DEFAULT 0,
                sent INTEGER NOT NULL DEFAULT 0
            );
            CREATE INDEX catalog_changes_at ON catalog_changes(at, id)
            """.trimIndent(),
        )
    }
}

fun Connection.bind(st: PreparedStatement, args: Array<out Any?>) {
    args.forEachIndexed { i, a ->
        when (a) {
            null -> st.setObject(i + 1, null)
            is Boolean -> st.setInt(i + 1, if (a) 1 else 0)
            else -> st.setObject(i + 1, a)
        }
    }
}

fun <T> Connection.query(sql: String, vararg args: Any?, map: (ResultSet) -> T): List<T> =
    prepareStatement(sql).use { st ->
        bind(st, args)
        st.executeQuery().use { rs ->
            val out = ArrayList<T>()
            while (rs.next()) out += map(rs)
            out
        }
    }

fun Connection.update(sql: String, vararg args: Any?): Int =
    prepareStatement(sql).use { st ->
        bind(st, args)
        st.executeUpdate()
    }

fun ResultSet.longOrNull(col: String): Long? = getLong(col).let { if (wasNull()) null else it }
fun ResultSet.intOrNull(col: String): Int? = getInt(col).let { if (wasNull()) null else it }
fun ResultSet.doubleOrNull(col: String): Double? = getDouble(col).let { if (wasNull()) null else it }
