package dev.pdsl.reader.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Cloud
import androidx.compose.material.icons.filled.CloudOff
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.DownloadDone
import androidx.compose.material.icons.filled.Explore
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.pdsl.reader.container
import dev.pdsl.reader.data.EventsStatus
import dev.pdsl.reader.data.LocalNetwork
import dev.pdsl.reader.data.Feed
import dev.pdsl.reader.data.Publication
import kotlinx.coroutines.async
import kotlinx.coroutines.launch

data class HomeData(val reading: List<Publication>, val recent: Feed, val root: Feed)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LibraryScreen(
    onOpenPublication: (String) -> Unit,
    onOpenFeed: (href: String, title: String) -> Unit,
    onSearch: () -> Unit,
    onDevices: () -> Unit,
) {
    val container = LocalContext.current.container
    val session by container.sessions.session.collectAsStateWithLifecycle()
    val eventsStatus by container.events.status.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    var tab by rememberSaveable { mutableIntStateOf(0) }

    // Android 17: a permissão de rede local pode ter sido negada ou revogada nas configurações.
    val context = LocalContext.current
    val localNetwork = rememberLocalNetworkRequester()
    var needsLocalNetwork by remember { mutableStateOf(false) }
    var reload by remember { mutableIntStateOf(0) }
    LifecycleResumeEffect(session?.api) {
        val api = session?.api
        val job = scope.launch { needsLocalNetwork = api != null && LocalNetwork.needsPermission(context, api) }
        onPauseOrDispose { job.cancel() }
    }

    AskNotificationPermissionOnce()

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(session?.serverName ?: "Biblioteca") },
                actions = {
                    // Indica se as atualizações em tempo real (WebSocket) estão ativas.
                    Icon(
                        if (eventsStatus == EventsStatus.Connected) Icons.Filled.Cloud else Icons.Filled.CloudOff,
                        contentDescription = if (eventsStatus == EventsStatus.Connected) "Sincronização ao vivo ativa" else "Sem sincronização ao vivo",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 8.dp),
                    )
                    if (session?.hasSearch == true) IconButton(onClick = onSearch) { Icon(Icons.Filled.Search, "Buscar") }
                    IconButton(onClick = onDevices) { Icon(Icons.Filled.Settings, "Conta e configurações") }
                },
            )
        },
        bottomBar = {
            NavigationBar {
                NavigationBarItem(tab == 0, { tab = 0 }, { Icon(Icons.Filled.Home, null) }, label = { Text("Início") })
                NavigationBarItem(tab == 1, { tab = 1 }, { Icon(Icons.Filled.Explore, null) }, label = { Text("Explorar") })
                NavigationBarItem(tab == 2, { tab = 2 }, { Icon(Icons.Filled.DownloadDone, null) }, label = { Text("Baixados") })
            }
        },
    ) { padding ->
        Column(Modifier.padding(padding).fillMaxSize()) {
            if (needsLocalNetwork) {
                Surface(color = MaterialTheme.colorScheme.errorContainer, modifier = Modifier.fillMaxWidth()) {
                    Row(Modifier.padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            "O app precisa da permissão de rede local para falar com o seu servidor.",
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.weight(1f),
                        )
                        TextButton(onClick = {
                            localNetwork.request { granted ->
                                if (granted) {
                                    needsLocalNetwork = false
                                    container.events.stop()
                                    container.onForeground()
                                    reload++ // recarrega a aba atual
                                }
                            }
                        }) { Text("Permitir") }
                    }
                }
            }
            Box(Modifier.weight(1f).fillMaxWidth()) {
                androidx.compose.runtime.key(reload) {
                    when (tab) {
                        0 -> HomeTab(onOpenPublication, onOpenFeed)
                        1 -> FeedContent(href = "/catalog", onOpenPublication = onOpenPublication, onOpenFeed = onOpenFeed)
                        else -> DownloadedTab(onOpenPublication)
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun HomeTab(onOpenPublication: (String) -> Unit, onOpenFeed: (String, String) -> Unit) {
    val container = LocalContext.current.container
    val scope = rememberCoroutineScope()
    var state by remember { mutableStateOf<Load<HomeData>>(Load.Loading) }
    var refreshing by remember { mutableStateOf(false) }
    val local by container.store.state.collectAsStateWithLifecycle()

    suspend fun load() {
        state = try {
            val reading = scope.async { container.api.feed("/catalog/reading") }
            val recent = scope.async { container.api.feed("/catalog/recent") }
            val root = scope.async { container.api.feed("/catalog") }
            Load.Ok(HomeData(reading.await().publications, recent.await(), root.await()))
        } catch (e: Exception) {
            Load.Error("Não foi possível carregar a biblioteca.\n${e.message}")
        }
    }
    LaunchedEffect(Unit) { load() }
    // Quando outra leitura chega (WebSocket), atualiza "Continuar lendo".
    LaunchedEffect(Unit) { container.sync.remoteChanges.collect { load() } }
    // Livro novo no servidor (tópico `catalog`): atualiza "Adicionados recentemente".
    LaunchedEffect(Unit) {
        container.events.events.collect { if (it is dev.pdsl.reader.data.ServerEvent.CatalogChanged) load() }
    }

    when (val s = state) {
        Load.Loading -> CenteredLoading()
        is Load.Error -> ErrorMessage(s.message, onRetry = { scope.launch { state = Load.Loading; load() } })
        is Load.Ok -> PullToRefreshBox(
            isRefreshing = refreshing,
            onRefresh = { scope.launch { refreshing = true; container.sync.syncAll(); load(); refreshing = false } },
        ) {
            LazyVerticalGrid(
                columns = GridCells.Adaptive(110.dp),
                contentPadding = PaddingValues(12.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.fillMaxSize(),
            ) {
                if (s.value.reading.isNotEmpty()) {
                    item(span = { GridItemSpan(maxLineSpan) }) { SectionTitle("Continuar lendo") }
                    item(span = { GridItemSpan(maxLineSpan) }) {
                        LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            items(s.value.reading, key = { it.id }) { pub ->
                                PublicationCard(
                                    pub, local.progress[pub.id]?.progress?.locator?.progression,
                                    onClick = { onOpenPublication(pub.id) }, width = 120.dp,
                                )
                            }
                        }
                    }
                }
                if (s.value.root.navigation.isNotEmpty()) {
                    item(span = { GridItemSpan(maxLineSpan) }) { SectionTitle("Coleções") }
                    items(s.value.root.navigation.filter { it.href != "/catalog/recent" && it.href != "/catalog/reading" }, span = { GridItemSpan(maxLineSpan) }) { link ->
                        ListItem(
                            headlineContent = { Text(link.title) },
                            trailingContent = { Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null) },
                            modifier = Modifier.clickableNoIndication { onOpenFeed(link.href, link.title) },
                        )
                    }
                }
                item(span = { GridItemSpan(maxLineSpan) }) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        SectionTitle("Adicionados recentemente")
                        TextButton(onClick = { onOpenFeed("/catalog/recent", "Adicionados recentemente") }) { Text("Ver tudo") }
                    }
                }
                items(s.value.recent.publications, key = { "recent:" + it.id }) { pub ->
                    PublicationCard(pub, local.progress[pub.id]?.progress?.locator?.progression, onClick = { onOpenPublication(pub.id) })
                }
                if (s.value.recent.publications.isEmpty()) {
                    item(span = { GridItemSpan(maxLineSpan) }) {
                        Text("A biblioteca ainda está vazia. Adicione livros pela interface de administração do servidor.")
                    }
                }
            }
        }
    }
}

@Composable
private fun DownloadedTab(onOpenPublication: (String) -> Unit) {
    val container = LocalContext.current.container
    val local by container.store.state.collectAsStateWithLifecycle()
    val pubs = local.publications.values.sortedBy { it.title.lowercase() }
    if (pubs.isEmpty()) {
        ErrorMessage("Nenhum livro baixado. Os livros baixados ficam disponíveis mesmo sem internet.")
        return
    }
    LazyVerticalGrid(
        columns = GridCells.Adaptive(110.dp),
        contentPadding = PaddingValues(12.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        items(pubs, key = { it.id }) { pub ->
            PublicationCard(pub, local.progress[pub.id]?.progress?.locator?.progression, onClick = { onOpenPublication(pub.id) })
        }
    }
}

@Composable
fun SectionTitle(text: String) {
    Text(text, style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(vertical = 8.dp))
}
