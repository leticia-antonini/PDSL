package dev.pdsl.reader.reader.page

import android.graphics.Bitmap
import android.util.LruCache
import android.util.Size
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.pdsl.reader.AppContainer
import dev.pdsl.reader.data.Annotation
import dev.pdsl.reader.data.DownloadState
import dev.pdsl.reader.data.Locator
import dev.pdsl.reader.data.Rect
import dev.pdsl.reader.data.Progress
import dev.pdsl.reader.data.PubFile
import dev.pdsl.reader.data.Publication
import dev.pdsl.reader.data.ReadingDirection
import dev.pdsl.reader.data.RemoteChange
import dev.pdsl.reader.reader.PagePosition
import dev.pdsl.reader.reader.ReadingPlan
import dev.pdsl.reader.reader.StartPosition
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Dispatchers

enum class ReaderMode { LTR, RTL, VERTICAL }

sealed interface PageReaderState {
    data object Loading : PageReaderState
    data class Error(val message: String) : PageReaderState
    data class Ready(
        val publication: Publication,
        val sequence: List<PubFile>,
        val partIndex: Int,
        val source: PageSource,
        val sizes: List<Size>,
        /** Posição inicial ao (re)abrir este arquivo. */
        val start: PagePosition,
        val mode: ReaderMode,
        /** Muda a cada arquivo aberto, para recriar o pager/lista. */
        val generation: Int,
    ) : PageReaderState {
        val file: PubFile get() = sequence[partIndex]
        val hasNextPart: Boolean get() = partIndex < sequence.lastIndex
        val hasPreviousPart: Boolean get() = partIndex > 0
    }
}

/** Pedido para o pager/lista pular para uma página (1-based). */
data class Jump(val page: Int, val pageProgression: Double = 0.0)

/**
 * Leitor paginado (PDF, CBZ, CBR) com sincronização de posição. Mangá (RTL), webtoon
 * (vertical) e publicações em partes (SPEC 4.5) são tratados aqui.
 */
class PageReaderViewModel(
    private val container: AppContainer,
    private val publicationId: String,
    private val requestedFileId: String?,
) : ViewModel() {
    private val _state = MutableStateFlow<PageReaderState>(PageReaderState.Loading)
    val state: StateFlow<PageReaderState> = _state.asStateFlow()

    private val _position = MutableStateFlow(PagePosition(0, 1))
    val position: StateFlow<PagePosition> = _position.asStateFlow()

    private val _jumps = MutableSharedFlow<Jump>(extraBufferCapacity = 4)
    val jumps: SharedFlow<Jump> = _jumps

    /** Posição mais recente vinda de outro aparelho, aguardando o usuário decidir (SPEC 6.8). */
    private val _pendingRemote = MutableStateFlow<Progress?>(null)
    val pendingRemote: StateFlow<Progress?> = _pendingRemote.asStateFlow()

    val downloads: StateFlow<Map<String, DownloadState>> = container.downloads.states

    /** Marcadores, destaques e notas desta publicação (SPEC 7). */
    val annotations: StateFlow<List<Annotation>> = container.annotations.flow(publicationId)
        .stateIn(viewModelScope, SharingStarted.Eagerly, container.annotations.current(publicationId))
    val annotationsEnabled: Boolean get() = container.annotations.enabled
    val noteLimit: Int get() = container.sessions.current?.noteLimit ?: 10_000

    /** Próximo volume da série, oferecido no fim da última parte (SPEC 4.9). */
    private val _nextVolume = MutableStateFlow<Publication?>(null)
    val nextVolume: StateFlow<Publication?> = _nextVolume.asStateFlow()

    private val bitmaps = object : LruCache<String, Bitmap>((Runtime.getRuntime().maxMemory() / 6).toInt()) {
        override fun sizeOf(key: String, value: Bitmap) = value.allocationByteCount
    }
    private var generation = 0
    private var modeOverride: ReaderMode? = null

    init {
        viewModelScope.launch { load() }
        viewModelScope.launch {
            container.sync.remoteChanges
                .filter { it.publicationId == publicationId }
                .collect(::onRemoteChange)
        }
    }

    private suspend fun load() {
        val publication = container.store.value.publications[publicationId]
            ?: runCatching { container.api.publication(publicationId) }.getOrElse {
                _state.value = PageReaderState.Error("Não foi possível carregar a publicação: ${it.message}")
                return
            }
        val saved = container.sync.resolveOnOpen(publicationId)
        val plan = ReadingPlan.plan(publication, requestedFileId, saved, container.downloads::isDownloaded)
        if (plan == null) {
            _state.value = PageReaderState.Error("Baixe um arquivo desta publicação para ler.")
            return
        }
        val sequence = ReadingPlan.sequenceOf(publication, plan.file)
        openPart(publication, sequence, sequence.indexOf(plan.file), plan.start)
        _nextVolume.value = container.readers.nextVolume(publication)
    }

    private suspend fun openPart(publication: Publication, sequence: List<PubFile>, partIndex: Int, start: StartPosition) {
        val file = sequence[partIndex]
        val local = container.downloads.localFile(file.id)
        if (local == null) {
            _state.value = PageReaderState.Error("O arquivo não está baixado.")
            return
        }
        val previous = _state.value as? PageReaderState.Ready
        _state.value = PageReaderState.Loading
        previous?.source?.close()
        bitmaps.evictAll()
        try {
            val source = PageSource.open(local, file.mediaType, container.app.cacheDir, file.id)
            val sizes = withContext(Dispatchers.IO) { (0 until source.pageCount).map { source.pageSize(it) } }
            val mode = modeOverride ?: defaultMode(publication)
            val counts = pageCounts(sequence, file, source.pageCount)
            val pos = ReadingPlan.resolveStart(sequence, partIndex, start, mode == ReaderMode.VERTICAL, counts)
            _position.value = pos
            _state.value = PageReaderState.Ready(publication, sequence, partIndex, source, sizes, pos, mode, ++generation)
        } catch (e: Exception) {
            _state.value = PageReaderState.Error(e.message ?: "Não foi possível abrir o arquivo.")
        }
    }

    /** O total real de páginas do arquivo aberto prevalece sobre `files[].pages`. */
    private fun pageCounts(sequence: List<PubFile>, open: PubFile, openCount: Int): Map<String, Int> =
        sequence.associate { it.id to (it.pages ?: 0) } + (open.id to openCount)

    private fun defaultMode(publication: Publication) = when (publication.readingDirection) {
        ReadingDirection.LTR -> ReaderMode.LTR
        ReadingDirection.RTL -> ReaderMode.RTL
        ReadingDirection.TTB -> ReaderMode.VERTICAL
    }

    // ------------------------------------------------------------ Eventos da interface

    suspend fun bitmap(index: Int, width: Int): Bitmap {
        val ready = _state.value as? PageReaderState.Ready ?: error("Leitor fechado")
        val key = "${ready.generation}:$index:$width"
        bitmaps.get(key)?.let { return it }
        return ready.source.render(index, width).also { bitmaps.put(key, it) }
    }

    /** Chamado pelo pager/lista quando a página visível muda. */
    fun onPageVisible(page: Int, pageProgression: Double = 0.0) {
        val ready = _state.value as? PageReaderState.Ready ?: return
        val pos = PagePosition(ready.partIndex, page, pageProgression)
        if (pos == _position.value) return
        _position.value = pos
        record(ready, pos)
    }

    private fun record(ready: PageReaderState.Ready, pos: PagePosition) {
        val vertical = ready.mode == ReaderMode.VERTICAL
        val counts = pageCounts(ready.sequence, ready.file, ready.source.pageCount)
        val locator = ReadingPlan.pageLocator(ready.sequence, pos, vertical, counts)
        container.sync.record(publicationId, ready.file.id, ready.file.sha256, locator)
    }

    fun jumpTo(page: Int) {
        _jumps.tryEmit(Jump(page))
    }

    fun setMode(mode: ReaderMode) {
        val ready = _state.value as? PageReaderState.Ready ?: return
        if (mode == ready.mode) return
        modeOverride = mode
        _state.value = ready.copy(mode = mode, start = _position.value, generation = ++generation)
    }

    fun openPart(index: Int) {
        val ready = _state.value as? PageReaderState.Ready ?: return
        val file = ready.sequence.getOrNull(index) ?: return
        container.sync.flush(publicationId)
        viewModelScope.launch {
            if (!container.downloads.isDownloaded(file.id)) {
                container.downloads.enqueue(ready.publication, file).join()
                if (!container.downloads.isDownloaded(file.id)) return@launch
            }
            openPart(ready.publication, ready.sequence, index, StartPosition.Beginning)
            onPageVisible(1)
        }
    }

    // ------------------------------------------------------------ Anotações (SPEC 7)

    /** Localizador `page` de uma página do arquivo aberto, sem fração rolada. */
    private fun locatorFor(ready: PageReaderState.Ready, page: Int): Locator =
        ReadingPlan.pageLocator(
            ready.sequence, PagePosition(ready.partIndex, page), ready.mode == ReaderMode.VERTICAL,
            pageCounts(ready.sequence, ready.file, ready.source.pageCount),
        ).copy(pageProgression = null)

    private fun sameFile(a: Annotation, file: PubFile) =
        a.fileId == file.id || (a.fileSha256 != null && a.fileSha256 == file.sha256)

    /** Destaques desenháveis numa página do arquivo aberto (SPEC 7.7: só no mesmo arquivo). */
    fun highlightsOn(list: List<Annotation>, ready: PageReaderState.Ready, page: Int): List<Annotation> =
        list.filter { it.kind == Annotation.HIGHLIGHT && !it.rects.isNullOrEmpty() && it.locator?.page == page && sameFile(it, ready.file) }

    fun bookmarkOn(list: List<Annotation>, ready: PageReaderState.Ready, page: Int): Annotation? =
        list.firstOrNull { it.kind == Annotation.BOOKMARK && it.locator?.page == page && sameFile(it, ready.file) }

    fun toggleBookmark() {
        val ready = _state.value as? PageReaderState.Ready ?: return
        val page = _position.value.page
        val existing = bookmarkOn(annotations.value, ready, page)
        if (existing != null) container.annotations.delete(existing.id)
        else container.annotations.create(publicationId, ready.file, Annotation.BOOKMARK, locatorFor(ready, page))
    }

    fun addHighlight(page: Int, rects: List<Rect>, color: String?, note: String?) {
        val ready = _state.value as? PageReaderState.Ready ?: return
        container.annotations.create(
            publicationId, ready.file, Annotation.HIGHLIGHT, locatorFor(ready, page), rects = rects, color = color, note = note,
        )
    }

    fun addNote(page: Int, note: String) {
        val ready = _state.value as? PageReaderState.Ready ?: return
        container.annotations.create(publicationId, ready.file, Annotation.NOTE, locatorFor(ready, page), note = note)
    }

    fun editAnnotation(id: String, color: String?, note: String?) = container.annotations.edit(id, color, note)

    fun deleteAnnotation(id: String) = container.annotations.delete(id)

    /** Vai até a anotação: página exata no mesmo arquivo, a parte certa, ou a fração global. */
    fun goTo(a: Annotation) {
        val ready = _state.value as? PageReaderState.Ready ?: return
        val locator = a.locator ?: return
        val page = locator.page
        val index = ready.sequence.indexOfFirst { it.id == a.fileId }
        when {
            index == ready.partIndex && page != null && page in 1..ready.source.pageCount -> _jumps.tryEmit(Jump(page))
            index >= 0 && container.downloads.isDownloaded(ready.sequence[index].id) -> viewModelScope.launch {
                openPart(ready.publication, ready.sequence, index, StartPosition.Exact(locator))
            }
            else -> {
                val pos = ReadingPlan.positionFor(ready.sequence, locator.progression, ready.mode == ReaderMode.VERTICAL)
                if (pos.partIndex == ready.partIndex) _jumps.tryEmit(Jump(pos.page, pos.pageProgression)) else openPart(pos.partIndex)
            }
        }
    }

    // ------------------------------------------------------------ Posição de outro aparelho

    private fun onRemoteChange(change: RemoteChange) {
        if (change !is RemoteChange.Updated) return
        val remote = change.progress
        val ready = _state.value as? PageReaderState.Ready ?: return
        if (remote.deviceId != null && remote.deviceId == container.sessions.current?.deviceId) return
        val here = ReadingPlan.pageLocator(
            ready.sequence, _position.value, ready.mode == ReaderMode.VERTICAL,
            pageCounts(ready.sequence, ready.file, ready.source.pageCount),
        )
        if (remote.fileId == ready.file.id && remote.locator.page == here.page) return
        _pendingRemote.value = remote
    }

    fun acceptRemote() {
        val remote = _pendingRemote.value ?: return
        _pendingRemote.value = null
        val ready = _state.value as? PageReaderState.Ready ?: return
        val targetIndex = ready.sequence.indexOfFirst { it.id == remote.fileId }
        when {
            targetIndex == ready.partIndex -> {
                val page = remote.locator.page
                if (page != null && page in 1..ready.source.pageCount) {
                    _jumps.tryEmit(Jump(page, remote.locator.pageProgression ?: 0.0))
                } else {
                    val pos = ReadingPlan.resolveStart(
                        ready.sequence, ready.partIndex, StartPosition.Approximate(remote.locator.progression),
                        ready.mode == ReaderMode.VERTICAL,
                    )
                    _jumps.tryEmit(Jump(pos.page, pos.pageProgression))
                }
            }
            targetIndex >= 0 && container.downloads.isDownloaded(remote.fileId) -> viewModelScope.launch {
                openPart(ready.publication, ready.sequence, targetIndex, StartPosition.Exact(remote.locator))
            }
            else -> {
                // Outro formato ou parte não baixada: aproxima pela fração global (SPEC 6.7).
                val pos = ReadingPlan.positionFor(ready.sequence, remote.locator.progression, ready.mode == ReaderMode.VERTICAL)
                if (pos.partIndex == ready.partIndex) _jumps.tryEmit(Jump(pos.page, pos.pageProgression))
                else openPart(pos.partIndex)
            }
        }
    }

    /** Usuário preferiu ficar aqui: grava a posição atual como a mais recente. */
    fun declineRemote() {
        _pendingRemote.value = null
        val ready = _state.value as? PageReaderState.Ready ?: return
        record(ready, _position.value)
    }

    fun flush() = container.sync.flush(publicationId)

    override fun onCleared() {
        container.sync.flush(publicationId)
        (_state.value as? PageReaderState.Ready)?.source?.close()
        bitmaps.evictAll()
    }
}
