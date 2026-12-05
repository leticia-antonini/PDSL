package dev.pdsl.reader.reader

import dev.pdsl.reader.data.Locator
import dev.pdsl.reader.data.MediaTypes
import dev.pdsl.reader.data.Progress
import dev.pdsl.reader.data.PubFile
import dev.pdsl.reader.data.Publication
import kotlin.math.ceil
import kotlin.math.floor

/** Onde começar a leitura de um arquivo. */
sealed interface StartPosition {
    data object Beginning : StartPosition
    /** Localizador exato do mesmo arquivo (SPEC 6.7, "mesmo arquivo"). */
    data class Exact(val locator: Locator) : StartPosition
    /** Só a fração global serve (outro formato, arquivo substituído ou removido). */
    data class Approximate(val progression: Double) : StartPosition
}

data class OpenPlan(val file: PubFile, val start: StartPosition)

/** Posição dentro de uma sequência de arquivos paginados (PDF/CBZ/CBR). */
data class PagePosition(val partIndex: Int, val page: Int, val pageProgression: Double = 0.0)

object ReadingPlan {

    /**
     * Arquivos lidos em sequência com [file]: as partes do mesmo `mediaType`, em ordem de
     * `part.index` (SPEC 4.5, forma B), ou apenas o próprio arquivo.
     */
    fun sequenceOf(publication: Publication, file: PubFile): List<PubFile> {
        if (file.part == null) return listOf(file)
        return publication.files
            .filter { it.mediaType == file.mediaType && it.part != null }
            .sortedBy { it.part!!.index }
    }

    /**
     * Decide qual arquivo abrir e de onde começar, seguindo a tabela da SPEC 6.7.
     *
     * @param requestedFileId arquivo escolhido pelo usuário (ou `null` para "continuar lendo").
     * @param isAvailable se o arquivo está baixado e pode ser aberto.
     */
    fun plan(
        publication: Publication,
        requestedFileId: String?,
        saved: Progress?,
        isAvailable: (String) -> Boolean,
    ): OpenPlan? {
        val files = publication.files.filter { it.mediaType in MediaTypes.supported }
        val savedFile = saved?.let { s -> files.firstOrNull { it.id == s.fileId } }

        val chosen: PubFile = when {
            requestedFileId != null -> files.firstOrNull { it.id == requestedFileId } ?: return null
            savedFile != null && isAvailable(savedFile.id) -> savedFile
            else -> preferredFile(files, savedFile, isAvailable) ?: return null
        }

        if (saved == null) return OpenPlan(chosen, StartPosition.Beginning)

        // Mesmo arquivo: localizador exato; se o arquivo mudou, a validação fica com o leitor.
        if (savedFile?.id == chosen.id) return OpenPlan(chosen, exactOrApprox(chosen, saved))

        // Outra parte da mesma sequência.
        if (savedFile != null && savedFile.mediaType == chosen.mediaType && savedFile.part != null && chosen.part != null) {
            return if (requestedFileId != null) OpenPlan(chosen, StartPosition.Beginning)
            else OpenPlan(savedFile, exactOrApprox(savedFile, saved))
        }

        // Outro formato, ou a parte salva foi removida: só a fração global (SPEC 6.7).
        val approx = StartPosition.Approximate(saved.locator.progression)
        if (MediaTypes.isPaged(chosen.mediaType)) {
            val sequence = sequenceOf(publication, chosen)
            if (sequence.size > 1 && requestedFileId == null) {
                val pos = positionFor(sequence, saved.locator.progression, vertical = false)
                val target = sequence[pos.partIndex]
                if (isAvailable(target.id)) {
                    return OpenPlan(target, StartPosition.Approximate(saved.locator.progression))
                }
            }
        }
        return OpenPlan(chosen, approx)
    }

    private fun exactOrApprox(file: PubFile, saved: Progress): StartPosition {
        val loc = saved.locator
        val sameContent = saved.fileSha256 == null || file.sha256 == null || saved.fileSha256 == file.sha256
        if (sameContent) return StartPosition.Exact(loc)
        // Arquivo substituído: tenta o exato se ainda couber (SPEC 6.7).
        val page = loc.page
        val pages = file.pages
        return if (loc.type == Locator.TYPE_PAGE && page != null && pages != null && page > pages) {
            StartPosition.Approximate(loc.progression)
        } else StartPosition.Exact(loc)
    }

    private fun preferredFile(files: List<PubFile>, hint: PubFile?, isAvailable: (String) -> Boolean): PubFile? {
        val available = files.filter { isAvailable(it.id) }
        if (available.isEmpty()) return null
        hint?.let { h -> available.firstOrNull { it.mediaType == h.mediaType }?.let { return it } }
        // Numa sequência, começa pela primeira parte baixada.
        return available.minWith(compareBy<PubFile>({ it.part == null }, { it.part?.index ?: 0 }))
    }

    // ------------------------------------------------------------ Contas de páginas

    private fun pagesOf(file: PubFile, override: Map<String, Int>) = override[file.id] ?: file.pages ?: 0

    /**
     * Fração lida da publicação inteira (SPEC 6.2). Em leitura paginada a página visível conta
     * como lida (pág. 42 de 232 = 0,181, como no exemplo da SPEC); na rolagem vertical conta a
     * fração já rolada.
     */
    fun progression(
        sequence: List<PubFile>,
        position: PagePosition,
        vertical: Boolean,
        pageCounts: Map<String, Int> = emptyMap(),
    ): Double {
        val total = sequence.sumOf { pagesOf(it, pageCounts) }
        if (total <= 0) return 0.0
        val before = sequence.take(position.partIndex).sumOf { pagesOf(it, pageCounts) }
        val read = if (vertical) before + position.page - 1 + position.pageProgression else (before + position.page).toDouble()
        return (read / total).coerceIn(0.0, 1.0)
    }

    /** Inverso de [progression]: de uma fração global para parte + página. */
    fun positionFor(
        sequence: List<PubFile>,
        progression: Double,
        vertical: Boolean,
        pageCounts: Map<String, Int> = emptyMap(),
    ): PagePosition {
        val counts = sequence.map { pagesOf(it, pageCounts) }
        val total = counts.sum()
        if (total <= 0) return PagePosition(0, 1)
        val global = progression.coerceIn(0.0, 1.0) * total
        // Página global (1..total) e fração dentro dela.
        val (globalPage, fraction) = if (vertical) {
            val g = floor(global).toInt()
            if (g >= total) total to 0.0 else (g + 1) to (global - g)
        } else {
            ceil(global).toInt().coerceIn(1, total) to 0.0
        }
        var remaining = globalPage
        counts.forEachIndexed { i, c ->
            if (remaining <= c) return PagePosition(i, remaining.coerceAtLeast(1), fraction)
            remaining -= c
        }
        return PagePosition(counts.lastIndex, counts.last().coerceAtLeast(1))
    }

    /** Localizador `page` (SPEC 6.2) para uma posição. */
    fun pageLocator(
        sequence: List<PubFile>,
        position: PagePosition,
        vertical: Boolean,
        pageCounts: Map<String, Int> = emptyMap(),
    ): Locator {
        val file = sequence[position.partIndex]
        return Locator(
            type = Locator.TYPE_PAGE,
            progression = round4(progression(sequence, position, vertical, pageCounts)),
            page = position.page,
            pages = pagesOf(file, pageCounts),
            pageProgression = if (vertical) round4(position.pageProgression) else null,
        )
    }

    /**
     * Resolve onde abrir dentro de [sequence] a partir de um [StartPosition].
     * [fileIndex] é o arquivo escolhido pelo plano.
     */
    fun resolveStart(
        sequence: List<PubFile>,
        fileIndex: Int,
        start: StartPosition,
        vertical: Boolean,
        pageCounts: Map<String, Int> = emptyMap(),
    ): PagePosition {
        val pages = pagesOf(sequence[fileIndex], pageCounts).coerceAtLeast(1)
        return when (start) {
            StartPosition.Beginning -> PagePosition(fileIndex, 1)
            is StartPosition.Exact -> {
                val loc = start.locator
                val page = loc.page
                if (loc.type == Locator.TYPE_PAGE && page != null && page in 1..pages) {
                    PagePosition(fileIndex, page, loc.pageProgression ?: 0.0)
                } else {
                    resolveStart(sequence, fileIndex, StartPosition.Approximate(loc.progression), vertical, pageCounts)
                }
            }
            is StartPosition.Approximate -> {
                val pos = positionFor(sequence, start.progression, vertical, pageCounts)
                // Se a fração cai em outra parte, fica no início/fim da parte aberta.
                when {
                    pos.partIndex == fileIndex -> pos
                    pos.partIndex < fileIndex -> PagePosition(fileIndex, 1)
                    else -> PagePosition(fileIndex, pages)
                }
            }
        }
    }

    private fun round4(v: Double) = Math.round(v * 10_000) / 10_000.0
}
