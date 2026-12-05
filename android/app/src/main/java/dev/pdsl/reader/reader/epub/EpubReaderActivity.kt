@file:OptIn(org.readium.r2.shared.ExperimentalReadiumApi::class)

package dev.pdsl.reader.reader.epub

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.ActionMode
import android.view.Menu
import android.view.MenuItem
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.widget.FrameLayout
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Bookmark
import androidx.compose.material.icons.filled.BookmarkBorder
import androidx.compose.material.icons.filled.Bookmarks
import androidx.compose.material.icons.filled.FormatListBulleted
import androidx.compose.material.icons.filled.TextFields
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.fragment.app.FragmentContainerView
import androidx.fragment.app.commitNow
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import dev.pdsl.reader.R
import dev.pdsl.reader.container
import dev.pdsl.reader.MainActivity
import dev.pdsl.reader.data.Annotation
import dev.pdsl.reader.data.Progress
import dev.pdsl.reader.data.Publication
import dev.pdsl.reader.reader.AnnotationDraft
import dev.pdsl.reader.reader.AnnotationEditorSheet
import dev.pdsl.reader.reader.AnnotationsListSheet
import dev.pdsl.reader.reader.annotationColor
import dev.pdsl.reader.reader.percentLabel
import dev.pdsl.reader.data.RemoteChange
import dev.pdsl.reader.reader.EpubSession
import dev.pdsl.reader.reader.ReaderRepository
import dev.pdsl.reader.ui.PdslTheme
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.launch
import androidx.compose.ui.graphics.toArgb
import androidx.compose.material3.Button
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.width
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import org.readium.r2.navigator.Decoration
import org.readium.r2.navigator.DecorableNavigator
import org.readium.r2.navigator.epub.EpubNavigatorFactory
import org.readium.r2.navigator.epub.EpubNavigatorFragment
import org.readium.r2.navigator.epub.EpubPreferences
import org.readium.r2.navigator.input.InputListener
import org.readium.r2.navigator.input.TapEvent
import org.readium.r2.navigator.util.DirectionalNavigationAdapter
import org.readium.r2.shared.publication.Link
import org.readium.r2.shared.publication.services.positions
import kotlin.math.roundToInt

/**
 * Leitor de EPUB com o navegador do Readium. A interface ao redor (barras, sumário,
 * diálogo de sincronização) é Compose, desenhada por cima do navegador.
 */
class EpubReaderActivity : AppCompatActivity() {

    private lateinit var session: EpubSession
    private lateinit var navigator: EpubNavigatorFragment

    private val chromeVisible = MutableStateFlow(true)
    private val pendingRemote = MutableStateFlow<Progress?>(null)
    private val preferencesStore by lazy { EpubPreferencesStore(this) }
    private val preferences = MutableStateFlow(EpubPreferences())
    private val progression = MutableStateFlow(0.0)
    private val brightness = MutableStateFlow<Float?>(null)
    private val annotations = MutableStateFlow<List<Annotation>>(emptyList())
    private val currentPdsl = MutableStateFlow<dev.pdsl.reader.data.Locator?>(null)
    /** Editor aberto: anotação existente ou destaque novo ainda não gravado. */
    private val editing = MutableStateFlow<Editing?>(null)
    private val atEnd = MutableStateFlow(false)
    private val nextVolume = MutableStateFlow<Publication?>(null)

    private class Editing(
        val draft: AnnotationDraft,
        /** Só para destaques novos: os localizadores do trecho selecionado. */
        val start: dev.pdsl.reader.data.Locator? = null,
        val end: dev.pdsl.reader.data.Locator? = null,
    )

    private val annotationsOn: Boolean get() = container.annotations.enabled

    @OptIn(FlowPreview::class)
    override fun onCreate(savedInstanceState: Bundle?) {
        val prepared = container.readers.epub
        if (prepared == null) {
            // Processo recriado sem o livro em memória: volta para a tela anterior.
            supportFragmentManager.fragmentFactory = EpubNavigatorFragment.createDummyFactory()
            super.onCreate(savedInstanceState)
            finish()
            return
        }
        session = prepared
        preferences.value = preferencesStore.load()
        brightness.value = preferencesStore.brightness
        supportFragmentManager.fragmentFactory = EpubNavigatorFactory(session.readium).createFragmentFactory(
            initialLocator = session.initialLocator,
            initialPreferences = preferences.value,
            // Menu da seleção de texto com "Destacar" e "Nota" (SPEC 7).
            configuration = EpubNavigatorFragment.Configuration(
                selectionActionModeCallback = if (container.annotations.enabled) selectionCallback else null,
            ),
        )
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        applyBrightness(brightness.value)

        val navigatorContainer = FragmentContainerView(this).apply { id = R.id.epub_navigator_container }
        val overlay = ComposeView(this).apply {
            setContent { PdslTheme { Overlay() } }
        }
        setContentView(FrameLayout(this).apply {
            addView(navigatorContainer, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
            addView(overlay, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        })

        if (savedInstanceState == null) {
            supportFragmentManager.commitNow {
                add(R.id.epub_navigator_container, EpubNavigatorFragment::class.java, Bundle(), NAVIGATOR_TAG)
            }
        }
        navigator = supportFragmentManager.findFragmentByTag(NAVIGATOR_TAG) as EpubNavigatorFragment

        // Tocar num destaque abre o editor.
        navigator.addDecorationListener(DECORATION_GROUP, object : DecorableNavigator.Listener {
            override fun onDecorationActivated(event: DecorableNavigator.OnActivatedEvent): Boolean {
                val a = annotations.value.firstOrNull { it.id == event.decoration.id } ?: return false
                editing.value = Editing(draftOf(a))
                return true
            }
        })
        lifecycleScope.launch { nextVolume.value = container.readers.nextVolume(session.publication) }

        // Toque nas bordas vira a página; no centro mostra/esconde as barras.
        navigator.addInputListener(DirectionalNavigationAdapter(navigator, animatedTransition = true))
        navigator.addInputListener(object : InputListener {
            override fun onTap(event: TapEvent): Boolean {
                chromeVisible.value = !chromeVisible.value
                return true
            }
        })

        val publicationId = session.publication.id
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    // O navegador emite a cada virada de página; o SyncManager agrupa os envios.
                    navigator.currentLocator.debounce(500).collect { locator ->
                        val pdsl = ReaderRepository.fromReadium(locator)
                        progression.value = pdsl.progression
                        currentPdsl.value = pdsl
                        atEnd.value = isLastPage(locator)
                        container.sync.record(publicationId, session.file.id, session.file.sha256, pdsl)
                    }
                }
                launch {
                    // Anotações deste livro: a lista local muda com edições daqui, do WebSocket e da sincronização.
                    container.annotations.flow(publicationId).collect { list ->
                        annotations.value = list
                        applyDecorations(list)
                    }
                }
                launch {
                    container.sync.remoteChanges
                        .filter { it.publicationId == publicationId }
                        .collect { change -> if (change is RemoteChange.Updated) onRemote(change.progress) }
                }
            }
        }
    }

    override fun onStop() {
        super.onStop()
        if (::session.isInitialized) container.sync.flush(session.publication.id)
    }

    override fun onDestroy() {
        super.onDestroy()
        if (isFinishing && ::session.isInitialized && container.readers.epub === session) container.readers.clear()
    }

    private fun onRemote(remote: Progress) {
        if (remote.deviceId != null && remote.deviceId == container.sessions.current?.deviceId) return
        val here = ReaderRepository.fromReadium(navigator.currentLocator.value)
        if (remote.locator.href == here.href &&
            kotlin.math.abs((remote.locator.chapterProgression ?: 0.0) - (here.chapterProgression ?: 0.0)) < 0.01
        ) return
        pendingRemote.value = remote
    }

    private fun acceptRemote() {
        val remote = pendingRemote.value ?: return
        pendingRemote.value = null
        lifecycleScope.launch {
            val target = if (remote.fileId == session.file.id) ReaderRepository.toReadium(session.readium, remote.locator) else null
            val locator = target ?: ReaderRepository.approximate(session.readium, remote.locator.progression) ?: return@launch
            navigator.go(locator, animated = false)
        }
    }

    private fun declineRemote() {
        pendingRemote.value = null
        // Fica aqui: grava a posição atual como a mais recente.
        val pdsl = ReaderRepository.fromReadium(navigator.currentLocator.value)
        container.sync.record(session.publication.id, session.file.id, session.file.sha256, pdsl)
    }

    private fun setPreferences(value: EpubPreferences) {
        preferences.value = value
        navigator.submitPreferences(value)
        preferencesStore.save(value)
    }

    private fun resetAppearance() {
        preferencesStore.clear()
        setPreferences(EpubPreferences())
        setBrightness(null)
    }

    private fun setBrightness(value: Float?) {
        brightness.value = value
        preferencesStore.brightness = value
        applyBrightness(value)
    }

    /** Brilho só desta janela; `null` volta ao brilho do sistema. */
    private fun applyBrightness(value: Float?) {
        window.attributes = window.attributes.apply {
            screenBrightness = value ?: android.view.WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
        }
    }

    // ---------------------------------------------------------------- Anotações (SPEC 7)

    private val selectionCallback = object : ActionMode.Callback {
        override fun onCreateActionMode(mode: ActionMode, menu: Menu): Boolean {
            menu.add(Menu.NONE, MENU_HIGHLIGHT, 0, "Destacar")
            menu.add(Menu.NONE, MENU_NOTE, 1, "Nota")
            return true
        }

        override fun onPrepareActionMode(mode: ActionMode, menu: Menu) = false

        override fun onActionItemClicked(mode: ActionMode, item: MenuItem): Boolean {
            if (item.itemId != MENU_HIGHLIGHT && item.itemId != MENU_NOTE) return false
            lifecycleScope.launch {
                val selection = navigator.currentSelection() ?: return@launch
                val limit = container.sessions.current?.textLimit ?: 4000
                val (start, end) = ReaderRepository.highlightFromSelection(selection.locator, limit)
                if (start.text?.highlight.isNullOrBlank()) return@launch
                if (item.itemId == MENU_HIGHLIGHT) {
                    container.annotations.create(
                        session.publication.id, session.file, Annotation.HIGHLIGHT, start, end, color = "yellow",
                    )
                } else {
                    // Nota sobre um trecho = destaque com nota (SPEC 7.2).
                    editing.value = Editing(
                        AnnotationDraft(Annotation.HIGHLIGHT, color = "yellow", excerpt = start.text?.highlight),
                        start, end,
                    )
                }
                navigator.clearSelection()
                mode.finish()
            }
            return true
        }

        override fun onDestroyActionMode(mode: ActionMode) = Unit
    }

    /** Desenha os destaques deste arquivo. Os de outro formato aparecem só na lista (SPEC 7.7). */
    private suspend fun applyDecorations(list: List<Annotation>) {
        val decorations = list.filter { a ->
            a.kind == Annotation.HIGHLIGHT && a.locator?.type == dev.pdsl.reader.data.Locator.TYPE_EPUB && sameFile(a)
        }.mapNotNull { a ->
            val locator = ReaderRepository.toReadium(session.readium, a.locator!!) ?: return@mapNotNull null
            val tint = annotationColor(a.color).toArgb()
            val style = when (a.style) {
                "underline", "strikeout" -> Decoration.Style.Underline(tint = tint)
                else -> Decoration.Style.Highlight(tint = tint)
            }
            Decoration(id = a.id, locator = locator, style = style)
        }
        navigator.applyDecorations(decorations, DECORATION_GROUP)
    }

    private fun sameFile(a: Annotation) =
        a.fileId == session.file.id || (a.fileSha256 != null && a.fileSha256 == session.file.sha256)

    /** Marcador desta página: mesmo capítulo e posição bem próxima. */
    private fun bookmarkHere(list: List<Annotation>, here: dev.pdsl.reader.data.Locator?): Annotation? {
        if (here == null) return null
        return list.firstOrNull { a ->
            a.kind == Annotation.BOOKMARK && sameFile(a) && a.locator?.href == here.href &&
                kotlin.math.abs((a.locator?.chapterProgression ?: -1.0) - (here.chapterProgression ?: 0.0)) < 0.02
        }
    }

    private fun toggleBookmark() {
        val here = currentPdsl.value ?: ReaderRepository.fromReadium(navigator.currentLocator.value)
        val existing = bookmarkHere(annotations.value, here)
        if (existing != null) container.annotations.delete(existing.id)
        else container.annotations.create(session.publication.id, session.file, Annotation.BOOKMARK, here)
    }

    private fun goTo(a: Annotation) {
        val locator = a.locator ?: return
        lifecycleScope.launch {
            val target = if (sameFile(a)) ReaderRepository.toReadium(session.readium, locator) else null
            val readium = target ?: ReaderRepository.approximate(session.readium, locator.progression) ?: return@launch
            navigator.go(readium, animated = false)
        }
    }

    private fun draftOf(a: Annotation) = AnnotationDraft(
        kind = a.kind, color = a.color ?: "yellow", note = a.note, excerpt = a.locator?.text?.highlight, existingId = a.id,
    )

    private fun saveEditing(color: String?, note: String?) {
        val e = editing.value ?: return
        editing.value = null
        val id = e.draft.existingId
        if (id != null) {
            container.annotations.edit(id, color, note)
        } else if (e.start != null) {
            container.annotations.create(session.publication.id, session.file, Annotation.HIGHLIGHT, e.start, e.end, color = color, note = note)
        } else {
            val here = currentPdsl.value ?: return
            container.annotations.create(session.publication.id, session.file, Annotation.NOTE, here, note = note)
        }
    }

    private fun describe(a: Annotation): String {
        val href = a.locator?.href
        val chapter = href?.let { h -> flatten(session.readium.tableOfContents, 0).firstOrNull { (l, _) -> l.href.toString().substringBefore('#').endsWith(h) }?.first?.title }
        return listOfNotNull(chapter, percentLabel(a.locator?.progression)).joinToString(" · ")
    }

    private suspend fun isLastPage(locator: org.readium.r2.shared.publication.Locator): Boolean {
        val total = locator.locations.totalProgression ?: return false
        if (total >= 0.995) return true
        val positions = session.readium.positions()
        val position = locator.locations.position ?: return false
        return positions.isNotEmpty() && position >= positions.size
    }

    private fun openPublication(id: String) {
        startActivity(MainActivity.openPublicationIntent(this, id))
        finish()
    }

    // ---------------------------------------------------------------- Interface Compose

    @OptIn(ExperimentalMaterial3Api::class)
    @Composable
    private fun Overlay() {
        val visible by chromeVisible.collectAsState()
        val remote by pendingRemote.collectAsState()
        val percent by progression.collectAsState()
        var showToc by remember { mutableStateOf(false) }
        var showText by remember { mutableStateOf(false) }
        var showAnnotations by remember { mutableStateOf(false) }
        val end by atEnd.collectAsState()
        val next by nextVolume.collectAsState()
        val edit by editing.collectAsState()

        Box(Modifier.fillMaxSize()) {
            AnimatedVisibility(visible, enter = fadeIn(), exit = fadeOut(), modifier = Modifier.align(Alignment.TopCenter)) {
                TopAppBar(
                    title = { Text(session.publication.title, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    navigationIcon = {
                        IconButton(onClick = { finish() }) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Voltar") }
                    },
                    actions = {
                        if (annotationsOn) {
                            val list by annotations.collectAsState()
                            val here by currentPdsl.collectAsState()
                            val marked = bookmarkHere(list, here) != null
                            IconButton(onClick = ::toggleBookmark) {
                                Icon(
                                    if (marked) Icons.Filled.Bookmark else Icons.Filled.BookmarkBorder,
                                    if (marked) "Tirar marcador" else "Marcar esta página",
                                )
                            }
                            IconButton(onClick = { showAnnotations = true }) { Icon(Icons.Filled.Bookmarks, "Marcadores e anotações") }
                        }
                        IconButton(onClick = { showToc = true }) { Icon(Icons.Filled.FormatListBulleted, "Sumário") }
                        IconButton(onClick = { showText = true }) { Icon(Icons.Filled.TextFields, "Aparência") }
                    },
                )
            }
            Column(Modifier.align(Alignment.BottomCenter).fillMaxWidth()) {
                // Fim do livro: oferece o próximo volume da série (SPEC 4.9).
                val nextPub = next
                if (end && nextPub != null) NextVolumeCard(nextPub)
                AnimatedVisibility(visible, enter = fadeIn(), exit = fadeOut()) {
                    Surface(tonalElevation = 3.dp, modifier = Modifier.fillMaxWidth()) {
                        Row(Modifier.navigationBarsPadding().padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text("${(percent * 100).roundToInt()}% lido", style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                            if (annotationsOn) {
                                TextButton(onClick = {
                                    editing.value = Editing(AnnotationDraft(Annotation.NOTE, color = null))
                                }) { Text("Nota nesta página") }
                            }
                        }
                    }
                }
            }
        }

        if (showAnnotations) {
            val list by annotations.collectAsState()
            AnnotationsListSheet(
                annotations = list,
                currentFileId = session.file.id,
                describe = ::describe,
                onOpen = { a -> showAnnotations = false; goTo(a) },
                onEdit = { a -> showAnnotations = false; editing.value = Editing(draftOf(a)) },
                onDismiss = { showAnnotations = false },
            )
        }

        edit?.let { e ->
            AnnotationEditorSheet(
                draft = e.draft,
                noteLimit = container.sessions.current?.noteLimit ?: 10_000,
                onSave = ::saveEditing,
                onDelete = e.draft.existingId?.let { id -> { editing.value = null; container.annotations.delete(id) } },
                onDismiss = { editing.value = null },
            )
        }

        if (showToc) {
            ModalBottomSheet(onDismissRequest = { showToc = false }) {
                val entries = remember { flatten(session.readium.tableOfContents, 0) }
                LazyColumn(Modifier.fillMaxWidth().padding(bottom = 24.dp)) {
                    if (entries.isEmpty()) item { Text("Este livro não tem sumário.", Modifier.padding(16.dp)) }
                    items(entries) { (link, depth) ->
                        ListItem(
                            headlineContent = { Text(link.title ?: link.href.toString()) },
                            modifier = Modifier
                                .padding(start = (depth * 16).dp)
                                .clickable {
                                    navigator.go(link, animated = false)
                                    showToc = false
                                },
                        )
                    }
                }
            }
        }

        if (showText) {
            val prefs by preferences.collectAsState()
            val level by brightness.collectAsState()
            AppearanceSheet(
                preferences = prefs,
                brightness = level,
                onChange = ::setPreferences,
                onBrightness = ::setBrightness,
                onReset = ::resetAppearance,
                onDismiss = { showText = false },
            )
        }

        remote?.let { r ->
            AlertDialog(
                onDismissRequest = ::declineRemote,
                title = { Text("Leitura em outro dispositivo") },
                text = { Text("Você leu até ${(r.locator.progression * 100).roundToInt()}% deste livro em outro dispositivo. Ir para lá?") },
                confirmButton = { TextButton(onClick = ::acceptRemote) { Text("Ir para lá") } },
                dismissButton = { TextButton(onClick = ::declineRemote) { Text("Ficar aqui") } },
            )
        }
    }

    @Composable
    private fun NextVolumeCard(next: Publication) {
        Surface(
            color = MaterialTheme.colorScheme.secondaryContainer,
            shape = MaterialTheme.shapes.large,
            modifier = Modifier.fillMaxWidth().padding(12.dp),
        ) {
            Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Próximo volume", style = MaterialTheme.typography.titleSmall)
                    Text(next.title, style = MaterialTheme.typography.bodyMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
                Spacer(Modifier.width(12.dp))
                Button(onClick = { openPublication(next.id) }) { Text("Abrir") }
            }
        }
    }

    private fun flatten(links: List<Link>, depth: Int): List<Pair<Link, Int>> =
        links.flatMap { listOf(it to depth) + flatten(it.children, depth + 1) }

    companion object {
        private const val NAVIGATOR_TAG = "epub-navigator"
        private const val DECORATION_GROUP = "annotations"
        private const val MENU_HIGHLIGHT = 1001
        private const val MENU_NOTE = 1002

        fun intent(context: Context) = Intent(context, EpubReaderActivity::class.java)
    }
}

