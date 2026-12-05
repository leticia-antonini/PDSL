package dev.pdsl.reader.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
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
import dev.pdsl.reader.data.Feed
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.filter
import androidx.compose.runtime.snapshotFlow
import kotlinx.coroutines.launch

fun Modifier.clickableNoIndication(onClick: () -> Unit) = clickable(onClick = onClick)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun FeedScreen(
    href: String,
    title: String,
    onBack: () -> Unit,
    onOpenPublication: (String) -> Unit,
    onOpenFeed: (String, String) -> Unit,
) {
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(title) },
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Voltar") } },
            )
        },
    ) { padding ->
        Box(Modifier.padding(padding)) { FeedContent(href, onOpenPublication, onOpenFeed) }
    }
}

/** Lista um feed (SPEC 4.1): navegação + publicações, carregando as próximas páginas ao rolar. */
@Composable
fun FeedContent(
    href: String,
    onOpenPublication: (String) -> Unit,
    onOpenFeed: (String, String) -> Unit,
    loader: (suspend (String) -> Feed)? = null,
) {
    val container = LocalContext.current.container
    val load: suspend (String) -> Feed = loader ?: { container.api.feed(it) }
    val scope = rememberCoroutineScope()
    var state by remember(href) { mutableStateOf<Load<Feed>>(Load.Loading) }
    var loadingMore by remember(href) { mutableStateOf(false) }
    val local by container.store.state.collectAsStateWithLifecycle()
    val gridState = rememberLazyGridState()

    suspend fun first() {
        state = try { Load.Ok(load(href)) } catch (e: Exception) { Load.Error(e.message ?: "Erro ao carregar") }
    }
    LaunchedEffect(href) { first() }

    val nearEnd by remember {
        derivedStateOf {
            val info = gridState.layoutInfo
            info.totalItemsCount > 0 && (info.visibleItemsInfo.lastOrNull()?.index ?: 0) >= info.totalItemsCount - 6
        }
    }
    LaunchedEffect(nearEnd, state) {
        val feed = (state as? Load.Ok)?.value ?: return@LaunchedEffect
        val next = feed.page?.next ?: return@LaunchedEffect
        if (!nearEnd || loadingMore) return@LaunchedEffect
        loadingMore = true
        try {
            val more = container.api.feed(next)
            state = Load.Ok(feed.copy(publications = feed.publications + more.publications, page = more.page))
        } catch (_: Exception) {
        } finally {
            loadingMore = false
        }
    }

    when (val s = state) {
        Load.Loading -> CenteredLoading()
        is Load.Error -> ErrorMessage(s.message, onRetry = { scope.launch { state = Load.Loading; first() } })
        is Load.Ok -> LazyVerticalGrid(
            state = gridState,
            columns = GridCells.Adaptive(110.dp),
            contentPadding = PaddingValues(12.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.fillMaxSize(),
        ) {
            items(s.value.navigation, span = { GridItemSpan(maxLineSpan) }) { link ->
                ListItem(
                    headlineContent = { Text(link.title) },
                    supportingContent = if (link.count != null) {
                        { Text("${link.count} itens") }
                    } else null,
                    trailingContent = { Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null) },
                    modifier = Modifier.clickable { onOpenFeed(link.href, link.title) },
                )
            }
            items(s.value.publications, key = { it.id }) { pub ->
                PublicationCard(pub, local.progress[pub.id]?.progress?.locator?.progression, onClick = { onOpenPublication(pub.id) })
            }
            if (s.value.navigation.isEmpty() && s.value.publications.isEmpty()) {
                item(span = { GridItemSpan(maxLineSpan) }) { Text("Nada por aqui.", Modifier.padding(16.dp)) }
            }
            if (loadingMore) {
                item(span = { GridItemSpan(maxLineSpan) }) {
                    Box(Modifier.fillMaxWidth().padding(16.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class, FlowPreview::class)
@Composable
fun SearchScreen(onBack: () -> Unit, onOpenPublication: (String) -> Unit, onOpenFeed: (String, String) -> Unit) {
    val container = LocalContext.current.container
    var query by remember { mutableStateOf("") }
    var submitted by remember { mutableStateOf("") }
    LaunchedEffect(Unit) {
        snapshotFlow { query.trim() }.debounce(400).filter { it.length >= 2 }.collect { submitted = it }
    }
    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    OutlinedTextField(
                        value = query, onValueChange = { query = it },
                        placeholder = { Text("Título, autor ou série") },
                        singleLine = true, modifier = Modifier.fillMaxWidth().padding(end = 8.dp),
                    )
                },
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Voltar") } },
            )
        },
    ) { padding ->
        Box(Modifier.padding(padding)) {
            if (submitted.isNotEmpty()) {
                FeedContent(
                    href = "search:$submitted",
                    onOpenPublication = onOpenPublication,
                    onOpenFeed = onOpenFeed,
                    loader = { container.api.search(submitted) },
                )
            }
        }
    }
}

