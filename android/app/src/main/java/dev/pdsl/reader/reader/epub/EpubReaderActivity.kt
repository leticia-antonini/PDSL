@file:OptIn(org.readium.r2.shared.ExperimentalReadiumApi::class)

package dev.pdsl.reader.reader.epub

import android.content.Context
import android.content.Intent
import android.os.Bundle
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
import androidx.compose.material.icons.filled.FormatListBulleted
import androidx.compose.material.icons.filled.TextFields
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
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
import dev.pdsl.reader.data.Progress
import dev.pdsl.reader.data.RemoteChange
import dev.pdsl.reader.reader.EpubSession
import dev.pdsl.reader.reader.ReaderRepository
import dev.pdsl.reader.ui.PdslTheme
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.launch
import org.readium.r2.navigator.epub.EpubNavigatorFactory
import org.readium.r2.navigator.epub.EpubNavigatorFragment
import org.readium.r2.navigator.epub.EpubPreferences
import org.readium.r2.navigator.input.InputListener
import org.readium.r2.navigator.input.TapEvent
import org.readium.r2.navigator.preferences.Theme
import org.readium.r2.navigator.util.DirectionalNavigationAdapter
import org.readium.r2.shared.publication.Link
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
        supportFragmentManager.fragmentFactory = EpubNavigatorFactory(session.readium).createFragmentFactory(
            initialLocator = session.initialLocator,
            initialPreferences = preferences.value,
        )
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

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
                        container.sync.record(publicationId, session.file.id, session.file.sha256, pdsl)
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

    private fun updatePreferences(transform: (EpubPreferences) -> EpubPreferences) {
        preferences.value = transform(preferences.value)
        navigator.submitPreferences(preferences.value)
        preferencesStore.save(preferences.value)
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

        Box(Modifier.fillMaxSize()) {
            AnimatedVisibility(visible, enter = fadeIn(), exit = fadeOut(), modifier = Modifier.align(Alignment.TopCenter)) {
                TopAppBar(
                    title = { Text(session.publication.title, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    navigationIcon = {
                        IconButton(onClick = { finish() }) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Voltar") }
                    },
                    actions = {
                        IconButton(onClick = { showToc = true }) { Icon(Icons.Filled.FormatListBulleted, "Sumário") }
                        Box {
                            IconButton(onClick = { showText = true }) { Icon(Icons.Filled.TextFields, "Texto") }
                            TextMenu(showText, onDismiss = { showText = false })
                        }
                    },
                )
            }
            AnimatedVisibility(visible, enter = fadeIn(), exit = fadeOut(), modifier = Modifier.align(Alignment.BottomCenter)) {
                Surface(tonalElevation = 3.dp, modifier = Modifier.fillMaxWidth()) {
                    Row(Modifier.navigationBarsPadding().padding(16.dp)) {
                        Text("${(percent * 100).roundToInt()}% lido", style = MaterialTheme.typography.bodyMedium)
                    }
                }
            }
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
    private fun TextMenu(expanded: Boolean, onDismiss: () -> Unit) {
        val prefs by preferences.collectAsState()
        DropdownMenu(expanded = expanded, onDismissRequest = onDismiss) {
            DropdownMenuItem(text = { Text("Aumentar letra") }, onClick = {
                updatePreferences { it.copy(fontSize = ((it.fontSize ?: 1.0) + 0.1).coerceAtMost(3.0)) }
            })
            DropdownMenuItem(text = { Text("Diminuir letra") }, onClick = {
                updatePreferences { it.copy(fontSize = ((it.fontSize ?: 1.0) - 0.1).coerceAtLeast(0.5)) }
            })
            listOf(Theme.LIGHT to "Tema claro", Theme.SEPIA to "Tema sépia", Theme.DARK to "Tema escuro").forEach { (theme, label) ->
                DropdownMenuItem(
                    text = { Text(if (prefs.theme == theme) "✓ $label" else label) },
                    onClick = { updatePreferences { it.copy(theme = theme) }; onDismiss() },
                )
            }
            DropdownMenuItem(
                text = { Text(if (prefs.scroll == true) "✓ Rolagem contínua" else "Rolagem contínua") },
                onClick = { updatePreferences { it.copy(scroll = it.scroll != true) }; onDismiss() },
            )
        }
    }

    private fun flatten(links: List<Link>, depth: Int): List<Pair<Link, Int>> =
        links.flatMap { listOf(it to depth) + flatten(it.children, depth + 1) }

    companion object {
        private const val NAVIGATOR_TAG = "epub-navigator"

        fun intent(context: Context) = Intent(context, EpubReaderActivity::class.java)
    }
}

