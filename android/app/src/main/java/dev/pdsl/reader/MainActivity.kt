package dev.pdsl.reader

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
import kotlinx.serialization.Serializable

// Destinos da navegação (Navigation 3).
@Serializable data object ConnectRoute : NavKey
@Serializable data object LibraryRoute : NavKey
@Serializable data object SearchRoute : NavKey
@Serializable data object DevicesRoute : NavKey
@Serializable data class FeedRoute(val href: String, val title: String) : NavKey
@Serializable data class PublicationRoute(val id: String) : NavKey
@Serializable data class PageReaderRoute(val publicationId: String, val fileId: String?) : NavKey

class MainActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            PdslTheme {
                Surface(Modifier.fillMaxSize()) { App() }
            }
        }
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
                    onOpenFeed = { href, title -> backStack.add(FeedRoute(href, title)) },
                    onSearch = { backStack.add(SearchRoute) },
                    onDevices = { backStack.add(DevicesRoute) },
                )
            }
            entry<FeedRoute> { route ->
                FeedScreen(
                    href = route.href,
                    title = route.title,
                    onBack = ::pop,
                    onOpenPublication = { backStack.add(PublicationRoute(it)) },
                    onOpenFeed = { href, title -> backStack.add(FeedRoute(href, title)) },
                )
            }
            entry<SearchRoute> {
                SearchScreen(
                    onBack = ::pop,
                    onOpenPublication = { backStack.add(PublicationRoute(it)) },
                    onOpenFeed = { href, title -> backStack.add(FeedRoute(href, title)) },
                )
            }
            entry<PublicationRoute> { route ->
                PublicationScreen(
                    publicationId = route.id,
                    onBack = ::pop,
                    onOpenPaged = { fileId -> backStack.add(PageReaderRoute(route.id, fileId)) },
                )
            }
            entry<PageReaderRoute> { route ->
                PageReaderScreen(route.publicationId, route.fileId, onBack = ::pop)
            }
            entry<DevicesRoute> { DevicesScreen(onBack = ::pop) }
        },
    )
}
