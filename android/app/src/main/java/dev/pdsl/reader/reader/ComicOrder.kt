package dev.pdsl.reader.reader

/**
 * Ordem das páginas em CBZ/CBR, exatamente como a SPEC 5.1 define, para que cliente e
 * servidor concordem sobre o que é "a página 12".
 */
object ComicOrder {
    private val imageExtensions = setOf("jpg", "jpeg", "png", "webp", "gif", "avif")

    fun isPage(path: String): Boolean {
        val normalized = path.replace('\\', '/')
        if (normalized.endsWith("/")) return false
        val segments = normalized.split('/').filter { it.isNotEmpty() }
        if (segments.isEmpty()) return false
        if (segments.any { it.startsWith(".") || it == "__MACOSX" }) return false
        val ext = segments.last().substringAfterLast('.', "").lowercase()
        return ext in imageExtensions
    }

    /** Filtra e ordena: ordem natural pelo caminho completo, sem diferenciar maiúsculas. */
    fun pages(paths: Collection<String>): List<String> =
        paths.filter(::isPage).sortedWith { a, b -> naturalCompare(a.replace('\\', '/'), b.replace('\\', '/')) }

    fun naturalCompare(a: String, b: String): Int {
        val x = a.lowercase()
        val y = b.lowercase()
        var i = 0
        var j = 0
        while (i < x.length && j < y.length) {
            val cx = x[i]
            val cy = y[j]
            if (cx.isAsciiDigit() && cy.isAsciiDigit()) {
                val si = i
                val sj = j
                while (i < x.length && x[i].isAsciiDigit()) i++
                while (j < y.length && y[j].isAsciiDigit()) j++
                val nx = x.substring(si, i).trimStart('0')
                val ny = y.substring(sj, j).trimStart('0')
                if (nx.length != ny.length) return nx.length - ny.length
                val c = nx.compareTo(ny)
                if (c != 0) return c
                // Mesmo valor numérico: menos zeros à esquerda vem antes ("2" < "02").
                val lenDiff = (i - si) - (j - sj)
                if (lenDiff != 0) return lenDiff
            } else {
                if (cx != cy) return cx.compareTo(cy)
                i++
                j++
            }
        }
        return (x.length - i) - (y.length - j)
    }

    private fun Char.isAsciiDigit() = this in '0'..'9'
}
