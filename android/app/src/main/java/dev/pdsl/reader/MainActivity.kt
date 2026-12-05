package dev.pdsl.reader

import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.foundation.layout.fillMaxSize
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.navigation3.rememberViewModelStoreNavEntryDecorator
import androidx.navigation3.runtime.NavKey
import androidx.navigation3.runtime.entryProvider
import androidx.navigation3.runtime.rememberNavBackStack
import androidx.navigation3.runtime.rememberSaveableStateHolderNavEntryDecorator
import androidx.navigation3.ui.NavDisplay
import dev.pdsl.reader.reader.page.PageReaderScreen
import dev.pdsl.reader.ui.ConnectScreen
import dev.pdsl.reader.ui.DevicesScreen
import dev.pdsl.reader.ui.FeedScreen
import dev.pdsl.reader.ui.LibraryScreen
import dev.pdsl.reader.ui.PdslTheme
import dev.pdsl.reader.ui.PublicationScreen
import dev.pdsl.reader.ui.SearchScreen
import dev.pdsl.reader.ui.SeriesScreen
import dev.pdsl.reader.data.SeriesOrder
import kotlinx.serialization.Serializable

// Destinos da navegação (Navigation 3).
@Serializable data object ConnectRoute : NavKey
@Serializable data object LibraryRoute : NavKey
@Serializable data class SearchRoute(val author: String? = null) : NavKey
@Serializable data object DevicesRoute : NavKey
@Serializable data class FeedRoute(val href: String, val title: String) : NavKey
@Serializable data class PublicationRoute(val id: String) : NavKey
@Serializable data class SeriesRoute(val id: String, val title: String) : NavKey
@Serializable data class PageReaderRoute(val publicationId: String, val fileId: String?) : NavKey

class MainActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null) handleIntent(intent)
        enableEdgeToEdge()
        setContent {
            PdslTheme {
                Surface(Modifier.fillMaxSize()) { App() }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIntent(intent)
    }

    private fun handleIntent(intent: Intent?) {
        intent?.getStringExtra(EXTRA_PUBLICATION)?.let { pendingPublication.value = it }
    }

    companion object {
        private const val EXTRA_PUBLICATION = "dev.pdsl.reader.PUBLICATION"

        /** Publicação a abrir, vinda de uma notificação ou do "próximo volume" do leitor EPUB. */
        val pendingPublication = kotlinx.coroutines.flow.MutableStateFlow<String?>(null)

        fun openPublicationIntent(context: Context, publicationId: String): Intent =
            Intent(context, MainActivity::class.java)
                .putExtra(EXTRA_PUBLICATION, publicationId)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
    }
}

@Composable
private fun App() {
    val container = androidx.compose.ui.platform.LocalContext.current.container
    val session by container.sessions.session.collectAsStateWithLifecycle()
    val backStack = rememberNavBackStack(if (session == null) ConnectRoute else LibraryRoute)

    // Login feito ou sessão revogada: troca a pilha inteira.
    LaunchedEffect(session == null) {
        val root: NavKey = if (session == null) ConnectRoute else LibraryRoute
        if (backStack.firstOrNull() != root) {
            backStack.clear()
            backStack.add(root)
        }
    }

    fun pop() {
        if (backStack.size > 1) backStack.removeAt(backStack.lastIndex)
    }

    // Notificação ou "próximo volume": abre a publicação por cima da pilha atual.
    val pending by MainActivity.pendingPublication.collectAsStateWithLifecycle()
    LaunchedEffect(pending, session == null) {
        val id = pending ?: return@LaunchedEffect
        if (session == null) return@LaunchedEffect
        MainActivity.pendingPublication.value = null
        if ((backStack.lastOrNull() as? PublicationRoute)?.id != id) backStack.add(PublicationRoute(id))
    }

    // Links de navegação para `/series/{id}/publications` abrem a tela da série.
    fun openFeed(href: String, title: String) {
        val seriesId = SeriesOrder.seriesIdFromHref(href)
        backStack.add(if (seriesId != null) SeriesRoute(seriesId, title) else FeedRoute(href, title))
    }

    NavDisplay(
        backStack = backStack,
        onBack = { pop() },
        entryDecorators = listOf(
            rememberSaveableStateHolderNavEntryDecorator(),
            rememberViewModelStoreNavEntryDecorator(),
        ),
        entryProvider = entryProvider {
            entry<ConnectRoute> { ConnectScreen() }
            entry<LibraryRoute> {
                LibraryScreen(
                    onOpenPublication = { backStack.add(PublicationRoute(it)) },
                    onOpenFeed = ::openFeed,
                    onSearch = { backStack.add(SearchRoute()) },
                    onDevices = { backStack.add(DevicesRoute) },
                )
            }
            entry<FeedRoute> { route ->
                FeedScreen(
                    href = route.href,
                    title = route.title,
                    onBack = ::pop,
                    onOpenPublication = { backStack.add(PublicationRoute(it)) },
                    onOpenFeed = ::openFeed,
                )
            }
            entry<SearchRoute> { route ->
                SearchScreen(
                    initialAuthor = route.author,
                    onBack = ::pop,
                    onOpenPublication = { backStack.add(PublicationRoute(it)) },
                    onOpenFeed = ::openFeed,
                )
            }
            entry<SeriesRoute> { route ->
                SeriesScreen(
                    seriesId = route.id,
                    title = route.title,
                    onBack = ::pop,
                    onOpenPublication = { backStack.add(PublicationRoute(it)) },
                )
            }
            entry<PublicationRoute> { route ->
                PublicationScreen(
                    publicationId = route.id,
                    onBack = ::pop,
                    onOpenPaged = { fileId -> backStack.add(PageReaderRoute(route.id, fileId)) },
                    onOpenSeries = { id, title -> backStack.add(SeriesRoute(id, title)) },
                    onSearchAuthor = { backStack.add(SearchRoute(author = it)) },
                )
            }
            entry<PageReaderRoute> { route ->
                PageReaderScreen(
                    route.publicationId, route.fileId, onBack = ::pop,
                    onOpenPublication = { id ->
                        pop()
                        backStack.add(PublicationRoute(id))
                    },
                )
            }
            entry<DevicesRoute> { DevicesScreen(onBack = ::pop) }
        },
    )
}
