package dev.pdsl.reader.data

import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/** Datas RFC 3339 em UTC com milissegundos (SPEC 1.4). */
object Rfc3339 {
    private val formatter = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(ZoneOffset.UTC)

    fun format(instant: Instant): String = formatter.format(instant)

    fun parse(value: String?): Instant? = value?.let { runCatching { Instant.parse(it) }.getOrNull() }
}

/** `true` se [a] for estritamente mais recente que [b] pela regra do `readAt` (SPEC 6.4). */
fun isNewer(a: Progress?, b: Progress?): Boolean {
    if (a == null) return false
    if (b == null) return true
    val ta = Rfc3339.parse(a.readAt) ?: return false
    val tb = Rfc3339.parse(b.readAt) ?: return true
    return ta.isAfter(tb)
}
