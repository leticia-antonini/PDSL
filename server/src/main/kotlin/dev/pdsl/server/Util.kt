package dev.pdsl.server

import kotlinx.serialization.json.Json
import java.io.File
import java.io.InputStream
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Base64

val json = Json {
    ignoreUnknownKeys = true
    explicitNulls = true
    encodeDefaults = true
}

private val random = SecureRandom()

private const val ID_ALPHABET = "0123456789ABCDEFGHJKMNPQRSTVWXYZabcdefghjkmnpqrstvwxyz"

/** Generates an opaque identifier such as `pub_9QkX…`. */
fun newId(prefix: String, length: Int = 20): String {
    val sb = StringBuilder(prefix).append('_')
    repeat(length) { sb.append(ID_ALPHABET[random.nextInt(ID_ALPHABET.length)]) }
    return sb.toString()
}

fun randomToken(bytes: Int = 32): String {
    val buf = ByteArray(bytes)
    random.nextBytes(buf)
    return Base64.getUrlEncoder().withoutPadding().encodeToString(buf)
}

fun sha256Hex(text: String): String = sha256Hex(text.toByteArray())

fun sha256Hex(bytes: ByteArray): String =
    MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

fun sha256Hex(file: File): String = file.inputStream().use { sha256Hex(it) }

fun sha256Hex(input: InputStream): String {
    val md = MessageDigest.getInstance("SHA-256")
    val buf = ByteArray(1 shl 16)
    while (true) {
        val n = input.read(buf)
        if (n < 0) break
        md.update(buf, 0, n)
    }
    return md.digest().joinToString("") { "%02x".format(it) }
}

private val RFC3339_MS: DateTimeFormatter =
    DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(ZoneOffset.UTC)

/** Formats as RFC 3339 in UTC with milliseconds, as required by the spec (1.4). */
fun formatTime(ms: Long): String = RFC3339_MS.format(Instant.ofEpochMilli(ms))

fun nowMs(): Long = System.currentTimeMillis()

/** Parses an RFC 3339 timestamp (any offset) into epoch milliseconds, or null if invalid. */
fun parseTime(text: String?): Long? {
    if (text.isNullOrBlank()) return null
    return try {
        OffsetDateTime.parse(text).toInstant().toEpochMilli()
    } catch (_: Exception) {
        try { Instant.parse(text).toEpochMilli() } catch (_: Exception) { null }
    }
}

/**
 * Natural, case-insensitive comparison ("2.jpg" before "10.jpg"), as required by spec 5.1
 * for the page order of CBZ/CBR files.
 */
object NaturalOrder : Comparator<String> {
    override fun compare(a: String, b: String): Int {
        val x = a.lowercase()
        val y = b.lowercase()
        var i = 0
        var j = 0
        while (i < x.length && j < y.length) {
            val cx = x[i]
            val cy = y[j]
            if (cx.isDigit() && cy.isDigit()) {
                var ei = i
                while (ei < x.length && x[ei].isDigit()) ei++
                var ej = j
                while (ej < y.length && y[ej].isDigit()) ej++
                val nx = x.substring(i, ei).trimStart('0')
                val ny = y.substring(j, ej).trimStart('0')
                if (nx.length != ny.length) return nx.length - ny.length
                val c = nx.compareTo(ny)
                if (c != 0) return c
                // Same value: fewer leading zeros first, for a total order.
                val lz = (ei - i) - (ej - j)
                if (lz != 0) return lz
                i = ei
                j = ej
            } else {
                if (cx != cy) return cx - cy
                i++
                j++
            }
        }
        val rest = (x.length - i) - (y.length - j)
        return if (rest != 0) rest else a.compareTo(b)
    }
}

fun slugify(text: String): String {
    val normalized = java.text.Normalizer.normalize(text, java.text.Normalizer.Form.NFD)
        .replace(Regex("\\p{M}+"), "")
        .lowercase()
        .replace(Regex("[^a-z0-9]+"), "-")
        .trim('-')
    return normalized.ifEmpty { "colecao" }
}

/** Last number in a file name, e.g. "Berserk - Cap 10.5.pdf" -> 10.5. Used to guess part numbers. */
fun guessNumber(name: String): Double? {
    val base = name.substringBeforeLast('.')
    return Regex("(\\d+(?:[.,]\\d+)?)").findAll(base).lastOrNull()?.value?.replace(',', '.')?.toDoubleOrNull()
}

fun formatNumber(n: Double?): String = when {
    n == null -> ""
    n == Math.floor(n) && !n.isInfinite() -> n.toLong().toString()
    else -> n.toString()
}

/** Lowercase, accent-free form used for case- and accent-insensitive comparisons (spec 4.3). */
fun fold(text: String?): String = if (text == null) "" else
    java.text.Normalizer.normalize(text, java.text.Normalizer.Form.NFD).replace(Regex("\\p{M}+"), "").lowercase().trim()

/** Sort key for natural order ("Vol 2" before "Vol 10"), case- and accent-insensitive. */
fun naturalKey(text: String?): String =
    Regex("\\d+").replace(fold(text)) { m -> m.value.trimStart('0').ifEmpty { "0" }.padStart(12, '0') }

/**
 * Server clock for incremental lists (spec 4.2.1). Timestamps handed out are strictly increasing, and a list read at
 * time t reports `until = t - 1`, so anything written after the response gets a larger timestamp.
 */
object ServerClock {
    private var last = 0L

    @Synchronized
    fun next(): Long {
        val now = System.currentTimeMillis()
        last = if (now > last) now else last + 1
        return last
    }

    /** `until` for a read happening now: every timestamp already handed out is <= it, every later one is > it. */
    @Synchronized
    fun until(): Long {
        val now = System.currentTimeMillis()
        // Make sure the next write is strictly after the value we return.
        if (last < now) last = now
        return last
    }
}

/** Same as [json] but omits null fields, for objects whose fields are "present only in …" (e.g. catalog changes). */
val jsonOmitNulls = Json {
    ignoreUnknownKeys = true
    explicitNulls = false
    encodeDefaults = true
}
