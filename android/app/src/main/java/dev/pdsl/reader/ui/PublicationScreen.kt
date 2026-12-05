package dev.pdsl.reader.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.pdsl.reader.container
import dev.pdsl.reader.data.DownloadState
import dev.pdsl.reader.data.ExternalIds
import dev.pdsl.reader.data.SeriesOrder
import dev.pdsl.reader.data.MediaTypes
import dev.pdsl.reader.data.PubFile
import dev.pdsl.reader.data.Publication
import dev.pdsl.reader.data.ReadingDirection
import dev.pdsl.reader.reader.OpenDecision
import dev.pdsl.reader.reader.epub.EpubReaderActivity
import dev.pdsl.reader.reader.page.partLabel
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PublicationScreen(
    publicationId: String,
    onBack: () -> Unit,
    onOpenPaged: (fileId: String) -> Unit,
    onOpenSeries: (id: String, title: String) -> Unit,
    onSearchAuthor: (String) -> Unit,
) {
    val context = LocalContext.current
    val container = context.container
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }
    var state by remember { mutableStateOf<Load<Publication>>(Load.Loading) }
    var opening by remember { mutableStateOf(false) }
    var menu by remember { mutableStateOf(false) }

    suspend fun load() {
        state = try {
            Load.Ok(container.api.publication(publicationId))
        } catch (e: Exception) {
            // Sem rede: usa a cópia guardada junto com o download.
            container.store.value.publications[publicationId]?.let { Load.Ok(it) }
                ?: Load.Error(e.message ?: "Erro ao carregar")
        }
        (state as? Load.Ok)?.value?.let { pub ->
            // Mantém os metadados locais atualizados (ex.: novas partes de um mangá em andamento).
            if (pub.id in container.store.value.publications) {
                container.store.update { it.copy(publications = it.publications + (pub.id to pub)) }
            }
        }
    }
    LaunchedEffect(publicationId) {
        load()
        container.sync.resolveOnOpen(publicationId)
    }

    fun open(fileId: String?) {
        if (opening) return
        opening = true
        scope.launch {
            try {
                when (val decision = container.readers.prepare(publicationId, fileId)) {
                    OpenDecision.Epub -> context.startActivity(EpubReaderActivity.intent(context))
                    is OpenDecision.Paged -> onOpenPaged(decision.fileId)
                }
            } catch (e: Exception) {
                snackbar.showSnackbar(e.message ?: "Não foi possível abrir")
            } finally {
                opening = false
            }
        }
    }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbar) },
        topBar = {
            TopAppBar(
                title = {},
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Voltar") } },
                actions = {
                    Box {
                        IconButton(onClick = { menu = true }) { Icon(Icons.Filled.MoreVert, "Mais") }
                        DropdownMenu(menu, onDismissRequest = { menu = false }) {
                            DropdownMenuItem(
                                text = { Text("Ler de novo do zero") },
                                onClick = {
                                    menu = false
                                    scope.launch {
                                        container.sync.reset(publicationId)
                                        snackbar.showSnackbar("Posição apagada em todos os dispositivos.")
                                    }
                                },
                            )
                        }
                    }
                },
            )
        },
    ) { padding ->
        Box(Modifier.padding(padding).fillMaxSize()) {
            when (val s = state) {
                Load.Loading -> CenteredLoading()
                is Load.Error -> ErrorMessage(s.message, onRetry = { scope.launch { state = Load.Loading; load() } })
                is Load.Ok -> PublicationDetails(s.value, opening, onRead = ::open, onOpenSeries, onSearchAuthor)
            }
        }
    }
}

@Composable
private fun PublicationDetails(
    pub: Publication,
    opening: Boolean,
    onRead: (String?) -> Unit,
    onOpenSeries: (String, String) -> Unit,
    onSearchAuthor: (String) -> Unit,
) {
    val container = LocalContext.current.container
    val session by container.sessions.session.collectAsStateWithLifecycle()

    val local by container.store.state.collectAsStateWithLifecycle()
    val downloads by container.downloads.states.collectAsStateWithLifecycle()
    val progress = local.progress[pub.id]?.progress
    val annotationCount = local.annotations.values.count { it.annotation.publicationId == pub.id && !it.annotation.deleted }
    val files = pub.files.filter { it.mediaType in MediaTypes.supported }
    val wholeFiles = files.filter { it.part == null }
    val partGroups = files.filter { it.part != null }.groupBy { it.mediaType }
        .mapValues { (_, list) -> list.sortedBy { it.part!!.index } }
    val anyDownloaded = files.any { it.id in local.downloads }

    LazyColumn(Modifier.fillMaxSize(), contentPadding = androidx.compose.foundation.layout.PaddingValues(16.dp)) {
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                CoverImage(pub, Modifier.width(120.dp), thumbnail = false)
                Column(Modifier.weight(1f)) {
                    Text(pub.title, style = MaterialTheme.typography.titleLarge)
                    pub.subtitle?.let { Text(it, style = MaterialTheme.typography.titleSmall) }
                    if (pub.authors.isNotEmpty()) {
                        // Tocar num autor busca os outros livros dele (filtro `author`, SPEC 4.3).
                        val canFilter = session?.searchFilters?.contains("author") == true
                        Text(
                            pub.authors.joinToString { it.name },
                            style = MaterialTheme.typography.bodyMedium,
                            color = if (canFilter) MaterialTheme.colorScheme.primary else androidx.compose.ui.graphics.Color.Unspecified,
                            modifier = if (canFilter) Modifier.clickable { onSearchAuthor(pub.authors.first().name) } else Modifier,
                        )
                    }
                    pub.series?.let { series ->
                        val pos = SeriesOrder.positionLabel(series.position)?.let { " · volume $it" } ?: ""
                        val seriesId = series.id
                        Text(
                            "Série: ${series.name}$pos",
                            style = MaterialTheme.typography.bodySmall,
                            color = if (seriesId != null) MaterialTheme.colorScheme.primary else androidx.compose.ui.graphics.Color.Unspecified,
                            modifier = if (seriesId != null) Modifier.clickable { onOpenSeries(seriesId, series.name) } else Modifier,
                        )
                    }
                    listOfNotNull(pub.publisher, pub.published?.take(4), pub.language).takeIf { it.isNotEmpty() }?.let {
                        Text(it.joinToString(" · "), style = MaterialTheme.typography.bodySmall)
                    }
                    Spacer(Modifier.height(8.dp))
                    when (pub.readingDirection) {
                        ReadingDirection.RTL -> AssistChip(onClick = {}, label = { Text("Direita → esquerda") })
                        ReadingDirection.TTB -> AssistChip(onClick = {}, label = { Text("Rolagem vertical") })
                        ReadingDirection.LTR -> Unit
                    }
                }
            }
        }
        item {
            Spacer(Modifier.height(16.dp))
            if (progress != null) {
                val pct = (progress.locator.progression * 100).roundToInt()
                Text("$pct% lido", style = MaterialTheme.typography.labelLarge)
                LinearProgressIndicator(
                    progress = { progress.locator.progression.toFloat() },
                    modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                )
            }
            Button(
                onClick = { onRead(null) },
                enabled = anyDownloaded && !opening,
                modifier = Modifier.fillMaxWidth(),
            ) {
                if (opening) CircularProgressIndicator(Modifier.size(20.dp))
                else {
                    Icon(Icons.Filled.PlayArrow, null)
                    Spacer(Modifier.width(8.dp))
                    Text(if (progress != null) "Continuar lendo" else "Ler")
                }
            }
            if (!anyDownloaded) {
                Text(
                    "Baixe um dos arquivos abaixo para ler.",
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(top = 4.dp),
                )
            }
            if (annotationCount > 0) {
                Text(
                    if (annotationCount == 1) "1 marcador ou anotação" else "$annotationCount marcadores e anotações",
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(top = 4.dp),
                )
            }
        }
        if (ExternalIds.known(pub.identifiers).isNotEmpty()) {
            item { Box(Modifier.padding(top = 12.dp)) { IdentifierChips(pub.identifiers) } }
        }

        if (wholeFiles.isNotEmpty()) {
            item { SectionTitle("Formatos") }
            items(wholeFiles, key = { it.id }) { file ->
                FileRow(pub, file, title = MediaTypes.label(file.mediaType), downloads[file.id], file.id in local.downloads, onRead)
            }
        }
        partGroups.forEach { (mediaType, parts) ->
            item(key = "header:$mediaType") {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    SectionTitle("Capítulos (${MediaTypes.label(mediaType)})")
                    Spacer(Modifier.weight(1f))
                    val missing = parts.filter { it.id !in local.downloads }
                    if (missing.isNotEmpty()) {
                        TextButton(onClick = { missing.forEach { container.downloads.enqueue(pub, it) } }) {
                            Text("Baixar todos (${missing.size})")
                        }
                    }
                }
            }
            items(parts, key = { it.id }) { file ->
                FileRow(pub, file, title = partLabel(file) ?: "Parte ${file.part?.index}", downloads[file.id], file.id in local.downloads, onRead)
            }
        }

        pub.description?.let { description ->
            item {
                HorizontalDivider(Modifier.padding(vertical = 12.dp))
                Text(description, style = MaterialTheme.typography.bodyMedium)
            }
        }
        if (pub.subjects.isNotEmpty()) {
            item { Text(pub.subjects.joinToString(" · "), style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 8.dp)) }
        }
    }
}

@Composable
private fun FileRow(
    pub: Publication,
    file: PubFile,
    title: String,
    download: DownloadState?,
    downloaded: Boolean,
    onRead: (String) -> Unit,
) {
    val container = LocalContext.current.container
    val details = listOfNotNull(
        file.pages?.let { "$it páginas" },
        file.chapters.takeIf { it.isNotEmpty() }?.let { "${it.size} capítulos" },
        file.size?.let { formatSize(it) },
    ).joinToString(" · ")
    ListItem(
        headlineContent = { Text(title) },
        supportingContent = {
            Column {
                if (details.isNotEmpty()) Text(details)
                when (download) {
                    is DownloadState.Running -> {
                        val f = download.fraction
                        if (f != null) LinearProgressIndicator(progress = { f }, modifier = Modifier.fillMaxWidth().padding(top = 4.dp))
                        else LinearProgressIndicator(Modifier.fillMaxWidth().padding(top = 4.dp))
                    }
                    is DownloadState.Failed -> Text(download.message, color = MaterialTheme.colorScheme.error)
                    null -> Unit
                }
            }
        },
        trailingContent = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                when {
                    download is DownloadState.Running ->
                        IconButton(onClick = { container.downloads.cancel(file.id) }) { Icon(Icons.Filled.Close, "Cancelar") }
                    downloaded -> {
                        IconButton(onClick = { container.downloads.delete(file.id) }) { Icon(Icons.Filled.Delete, "Apagar do aparelho") }
                        OutlinedButton(onClick = { onRead(file.id) }) { Text("Ler") }
                    }
                    else -> IconButton(onClick = { container.downloads.enqueue(pub, file) }) { Icon(Icons.Filled.Download, "Baixar") }
                }
            }
        },
    )
}

private fun formatSize(bytes: Long): String = when {
    bytes >= 1_000_000_000 -> "%.1f GB".format(bytes / 1e9)
    bytes >= 1_000_000 -> "%.1f MB".format(bytes / 1e6)
    else -> "${(bytes / 1000).coerceAtLeast(1)} KB"
}
