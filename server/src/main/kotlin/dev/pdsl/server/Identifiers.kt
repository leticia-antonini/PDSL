package dev.pdsl.server

/** External identifiers (spec 4.10): normalization and validation of the registered schemes. */
object Identifiers {
    val REGISTERED = listOf(
        "isbn", "issn", "asin", "doi", "openlibrary", "google-books", "goodreads",
        "anilist", "myanimelist", "mangadex", "mangaupdates", "kitsu", "comicvine",
    )

    /** Schemes that identify a work (series) rather than an edition. */
    val WORK_SCHEMES = setOf("anilist", "myanimelist", "mangadex", "mangaupdates", "kitsu", "issn")

    private val DIGITS = Regex("\\d+")

    /** Returns the normalized identifier, or an error message in Portuguese. */
    fun normalize(schemeRaw: String, valueRaw: String): Result<Identifier> {
        val scheme = schemeRaw.trim().lowercase()
        val v = valueRaw.trim()
        fun ok(value: String) = Result.success(Identifier(scheme, value))
        fun bad(msg: String) = Result.failure<Identifier>(IllegalArgumentException("$scheme:$v — $msg"))
        if (!scheme.matches(Regex("[a-z0-9-]+"))) return bad("esquema inválido (use letras, dígitos e hífen)")
        if (v.isEmpty()) return bad("valor vazio")
        return when (scheme) {
            "isbn" -> isbn13(v)?.let(::ok) ?: bad("ISBN inválido (dígito verificador errado ou tamanho incorreto)")
            "issn" -> issn(v)?.let(::ok) ?: bad("ISSN inválido")
            "asin" -> v.uppercase().takeIf { it.matches(Regex("[A-Z0-9]{10}")) }?.let(::ok) ?: bad("ASIN deve ter 10 letras ou dígitos")
            "doi" -> v.lowercase().removePrefix("https://doi.org/").removePrefix("http://doi.org/").removePrefix("https://dx.doi.org/")
                .removePrefix("http://dx.doi.org/").removePrefix("doi:").trim()
                .takeIf { it.matches(Regex("10\\.\\d{4,9}/\\S+")) }?.let(::ok) ?: bad("DOI deve começar com 10.")
            "openlibrary" -> v.uppercase().takeIf { it.matches(Regex("OL\\d+[MW]")) }?.let(::ok) ?: bad("use OL…M (edição) ou OL…W (obra)")
            "google-books" -> v.takeIf { it.matches(Regex("[A-Za-z0-9_-]+")) }?.let(::ok) ?: bad("ID de volume inválido")
            "goodreads" -> DIGITS.find(v)?.takeIf { it.range.first == 0 }?.value?.let(::ok) ?: bad("use o número do livro")
            "anilist", "myanimelist", "mangaupdates", "kitsu" -> v.takeIf { it.matches(DIGITS) }?.trimStart('0')?.ifEmpty { null }?.let(::ok) ?: bad("use só dígitos")
            "mangadex" -> v.lowercase().takeIf { it.matches(Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")) }?.let(::ok) ?: bad("use o UUID do título")
            "comicvine" -> v.takeIf { it.matches(Regex("40[05]0-\\d+")) && (it.startsWith("4050-") || it.startsWith("4000-")) }?.let(::ok)
                ?: bad("use 4050-N (volume) ou 4000-N (edição)")
            else -> if (scheme.startsWith("x-")) ok(v) else bad("esquema desconhecido; esquemas próprios devem começar com x-")
        }
    }

    /** Parses "scheme:value". */
    fun parse(text: String): Result<Identifier> {
        val i = text.indexOf(':')
        if (i <= 0) return Result.failure(IllegalArgumentException("$text — use esquema:valor"))
        return normalize(text.substring(0, i), text.substring(i + 1))
    }

    /** Best-effort normalization of identifiers found inside files; drops what cannot be normalized. */
    fun lenient(list: List<Identifier>): List<Identifier> = list.mapNotNull { id ->
        normalize(id.scheme, id.value).getOrNull()
            ?: normalize("x-" + id.scheme.lowercase().replace(Regex("[^a-z0-9-]"), ""), id.value).getOrNull()?.takeIf { id.scheme.lowercase() !in REGISTERED }
    }.distinct()

    fun isbn13(raw: String): String? {
        val s = raw.replace(Regex("[\\s-]"), "").uppercase().removePrefix("ISBN").removePrefix(":")
        return when {
            s.matches(Regex("\\d{13}")) -> s.takeIf { isbn13Check(it.substring(0, 12)) == it[12] }
            s.matches(Regex("\\d{9}[\\dX]")) -> {
                val sum = (0 until 9).sumOf { (10 - it) * (s[it] - '0') } + (if (s[9] == 'X') 10 else s[9] - '0')
                if (sum % 11 != 0) null else "978" + s.substring(0, 9) + isbn13Check("978" + s.substring(0, 9))
            }
            else -> null
        }
    }

    private fun isbn13Check(first12: String): Char {
        val sum = first12.mapIndexed { i, c -> (c - '0') * (if (i % 2 == 0) 1 else 3) }.sum()
        return '0' + (10 - sum % 10) % 10
    }

    private fun issn(raw: String): String? {
        val s = raw.replace(Regex("[\\s-]"), "").uppercase()
        if (!s.matches(Regex("\\d{7}[\\dX]"))) return null
        val sum = (0 until 7).sumOf { (8 - it) * (s[it] - '0') }
        val check = (11 - sum % 11) % 11
        val c = if (check == 10) 'X' else '0' + check
        return if (c == s[7]) s.substring(0, 4) + "-" + s.substring(4) else null
    }
}
