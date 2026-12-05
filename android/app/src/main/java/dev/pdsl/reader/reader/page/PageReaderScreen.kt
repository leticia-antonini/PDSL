package dev.pdsl.reader.reader.page

import android.app.Activity
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.rememberTransformableState
import androidx.compose.foundation.gestures.transformable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.FormatListBulleted
import androidx.compose.material.icons.filled.ViewDay
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import dev.pdsl.reader.container
import dev.pdsl.reader.data.DownloadState
import dev.pdsl.reader.data.Progress
import dev.pdsl.reader.data.PubFile
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

@Composable
fun PageReaderScreen(publicationId: String, fileId: String?, onBack: () -> Unit) {
    val context = LocalContext.current
    val vm: PageReaderViewModel = viewModel(key = "page:$publicationId:$fileId") {
        PageReaderViewModel(context.container, publicationId, fileId)
    }
    val state by vm.state.collectAsStateWithLifecycle()

    // Envia a posição ao ir para segundo plano (SPEC 6.4).
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { vm.flush() }
    ImmersiveMode()

    Box(Modifier.fillMaxSize().background(Color.Black)) {
        when (val s = state) {
            PageReaderState.Loading -> CircularProgressIndicator(Modifier.align(Alignment.Center))
            is PageReaderState.Error -> Column(
                Modifier.align(Alignment.Center).padding(32.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(s.message, color = Color.White)
                Spacer(Modifier.size(16.dp))
                Button(onClick = onBack) { Text("Voltar") }
            }
            is PageReaderState.Ready -> ReaderContent(vm, s, onBack)
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ReaderContent(vm: PageReaderViewModel, ready: PageReaderState.Ready, onBack: () -> Unit) {
    var chromeVisible by remember { mutableStateOf(true) }
    var showContents by remember { mutableStateOf(false) }
    val position by vm.position.collectAsState()
    val pendingRemote by vm.pendingRemote.collectAsState()
    val toggleChrome = { chromeVisible = !chromeVisible }

    androidx.compose.runtime.key(ready.generation) {
        if (ready.mode == ReaderMode.VERTICAL) {
            WebtoonView(vm, ready, onTap = toggleChrome)
        } else {
            PagedView(vm, ready, onTapCenter = toggleChrome)
        }
    }

    val atEnd = position.page >= ready.source.pageCount
    Box(Modifier.fillMaxSize()) {
        AnimatedVisibility(chromeVisible, enter = fadeIn(), exit = fadeOut(), modifier = Modifier.align(Alignment.TopCenter)) {
            ReaderTopBar(vm, ready, onBack, onContents = { showContents = true })
        }
        Column(Modifier.align(Alignment.BottomCenter).fillMaxWidth()) {
            if (atEnd && ready.hasNextPart) NextPartCard(vm, ready)
            AnimatedVisibility(chromeVisible, enter = fadeIn(), exit = fadeOut()) {
                ReaderBottomBar(vm, ready, position.page)
            }
        }
    }

    if (showContents) ContentsSheet(vm, ready, position.page, onDismiss = { showContents = false })
    pendingRemote?.let { RemotePositionDialog(it, ready, vm) }
}

// ---------------------------------------------------------------- Modo paginado (LTR e mangá RTL)

@Composable
private fun PagedView(vm: PageReaderViewModel, ready: PageReaderState.Ready, onTapCenter: () -> Unit) {
    val rtl = ready.mode == ReaderMode.RTL
    val pagerState = rememberPagerState(initialPage = ready.start.page - 1) { ready.source.pageCount }
    var zoomed by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    LaunchedEffect(pagerState) {
        snapshotFlow { pagerState.settledPage }.distinctUntilChanged().collect { vm.onPageVisible(it + 1) }
    }
    LaunchedEffect(pagerState) {
        vm.jumps.collect { pagerState.scrollToPage(it.page - 1) }
    }

    BoxWithConstraints(Modifier.fillMaxSize()) {
        val targetWidth = (constraints.maxWidth * 1.5f).roundToInt()
        // reverseLayout: no mangá a próxima página fica à esquerda.
        HorizontalPager(
            state = pagerState,
            reverseLayout = rtl,
            beyondViewportPageCount = 1,
            userScrollEnabled = !zoomed,
            key = { it },
            modifier = Modifier.fillMaxSize(),
        ) { index ->
            ZoomablePage(
                vm = vm,
                index = index,
                targetWidth = targetWidth,
                onZoomChanged = { zoomed = it },
                onTap = { offset, size ->
                    val third = size.width / 3f
                    val step = when {
                        offset.x < third -> if (rtl) 1 else -1
                        offset.x > size.width - third -> if (rtl) -1 else 1
                        else -> 0
                    }
                    if (step == 0) onTapCenter()
                    else scope.launch {
                        val target = (pagerState.currentPage + step).coerceIn(0, ready.source.pageCount - 1)
                        pagerState.animateScrollToPage(target)
                    }
                },
            )
        }
    }
}

@Composable
private fun ZoomablePage(
    vm: PageReaderViewModel,
    index: Int,
    targetWidth: Int,
    onZoomChanged: (Boolean) -> Unit,
    onTap: (Offset, IntSize) -> Unit,
) {
    val bitmap = rememberPageBitmap(vm, index, targetWidth)
    var scale by remember { mutableFloatStateOf(1f) }
    var offset by remember { mutableStateOf(Offset.Zero) }
    var size by remember { mutableStateOf(IntSize.Zero) }
    val transform = rememberTransformableState { zoomChange, panChange, _ ->
        scale = (scale * zoomChange).coerceIn(1f, 5f)
        val maxX = size.width * (scale - 1) / 2
        val maxY = size.height * (scale - 1) / 2
        offset = if (scale <= 1f) Offset.Zero else Offset(
            (offset.x + panChange.x).coerceIn(-maxX, maxX),
            (offset.y + panChange.y).coerceIn(-maxY, maxY),
        )
    }
    LaunchedEffect(scale > 1f) { onZoomChanged(scale > 1f) }

    Box(
        Modifier
            .fillMaxSize()
            .onSizeChanged { size = it }
            .pointerInput(Unit) {
                detectTapGestures(
                    onDoubleTap = {
                        if (scale > 1f) { scale = 1f; offset = Offset.Zero } else scale = 2.5f
                    },
                    onTap = { onTap(it, size) },
                )
            }
            .transformable(transform, canPan = { scale > 1f }),
        contentAlignment = Alignment.Center,
    ) {
        if (bitmap == null) {
            CircularProgressIndicator()
        } else {
            Image(
                bitmap = bitmap,
                contentDescription = "Página ${index + 1}",
                contentScale = ContentScale.Fit,
                modifier = Modifier.fillMaxSize().graphicsLayer {
                    scaleX = scale
                    scaleY = scale
                    translationX = offset.x
                    translationY = offset.y
                },
            )
        }
    }
}

// ---------------------------------------------------------------- Modo vertical (webtoon)

@OptIn(FlowPreview::class)
@Composable
private fun WebtoonView(vm: PageReaderViewModel, ready: PageReaderState.Ready, onTap: () -> Unit) {
    val listState = rememberLazyListState(initialFirstVisibleItemIndex = ready.start.page - 1)

    BoxWithConstraints(Modifier.fillMaxSize()) {
        val widthPx = constraints.maxWidth

        fun itemHeightPx(index: Int): Int {
            val s = ready.sizes[index]
            return (widthPx.toLong() * s.height / s.width.coerceAtLeast(1)).toInt().coerceAtLeast(1)
        }

        // Restaura a fração rolada da página do topo (pageProgression, SPEC 6.2).
        LaunchedEffect(Unit) {
            val index = ready.start.page - 1
            listState.scrollToItem(index, (ready.start.pageProgression * itemHeightPx(index)).roundToInt())
        }
        LaunchedEffect(listState) {
            vm.jumps.collect { jump ->
                val index = jump.page - 1
                listState.scrollToItem(index, (jump.pageProgression * itemHeightPx(index)).roundToInt())
            }
        }
        LaunchedEffect(listState) {
            snapshotFlow { listState.firstVisibleItemIndex to listState.firstVisibleItemScrollOffset }
                .debounce(400)
                .collect { (index, offsetPx) ->
                    val fraction = (offsetPx.toDouble() / itemHeightPx(index)).coerceIn(0.0, 1.0)
                    vm.onPageVisible(index + 1, fraction)
                }
        }

        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize().pointerInput(Unit) { detectTapGestures(onTap = { onTap() }) },
        ) {
            items(count = ready.source.pageCount, key = { it }) { index ->
                val s = ready.sizes[index]
                val bitmap = rememberPageBitmap(vm, index, widthPx)
                Box(
                    Modifier.fillMaxWidth().aspectRatio(s.width.toFloat() / s.height.coerceAtLeast(1)),
                    contentAlignment = Alignment.Center,
                ) {
                    if (bitmap == null) {
                        CircularProgressIndicator()
                    } else {
                        Image(bitmap, "Página ${index + 1}", Modifier.fillMaxSize(), contentScale = ContentScale.FillWidth)
                    }
                }
            }
        }
    }
}

@Composable
private fun rememberPageBitmap(vm: PageReaderViewModel, index: Int, width: Int): ImageBitmap? {
    val bitmap by produceState<ImageBitmap?>(null, index, width) {
        value = runCatching { vm.bitmap(index, width).asImageBitmap() }.getOrNull()
    }
    return bitmap
}

// ---------------------------------------------------------------- Barras e diálogos

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ReaderTopBar(vm: PageReaderViewModel, ready: PageReaderState.Ready, onBack: () -> Unit, onContents: () -> Unit) {
    var modeMenu by remember { mutableStateOf(false) }
    TopAppBar(
        title = {
            Column {
                Text(ready.publication.title, maxLines = 1, overflow = TextOverflow.Ellipsis)
                partLabel(ready.file)?.let {
                    Text(it, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        },
        navigationIcon = {
            IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Voltar") }
        },
        actions = {
            IconButton(onClick = onContents) { Icon(Icons.Filled.FormatListBulleted, "Capítulos") }
            Box {
                IconButton(onClick = { modeMenu = true }) { Icon(Icons.Filled.ViewDay, "Modo de leitura") }
                DropdownMenu(expanded = modeMenu, onDismissRequest = { modeMenu = false }) {
                    listOf(
                        ReaderMode.LTR to "Esquerda → direita",
                        ReaderMode.RTL to "Direita → esquerda (mangá)",
                        ReaderMode.VERTICAL to "Rolagem vertical (webtoon)",
                    ).forEach { (mode, label) ->
                        DropdownMenuItem(
                            text = { Text(label) },
                            leadingIcon = { RadioButton(selected = ready.mode == mode, onClick = null) },
                            onClick = { modeMenu = false; vm.setMode(mode) },
                        )
                    }
                }
            }
        },
        colors = TopAppBarDefaults.topAppBarColors(
            containerColor = Color.Black.copy(alpha = 0.75f),
            titleContentColor = Color.White,
            navigationIconContentColor = Color.White,
            actionIconContentColor = Color.White,
        ),
    )
}

@Composable
private fun ReaderBottomBar(vm: PageReaderViewModel, ready: PageReaderState.Ready, page: Int) {
    val total = ready.source.pageCount
    var dragging by remember(page) { mutableStateOf<Float?>(null) }
    Surface(color = Color.Black.copy(alpha = 0.75f), contentColor = Color.White) {
        Column(Modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = 16.dp, vertical = 8.dp)) {
            if (total > 1) {
                // No mangá o slider também anda da direita para a esquerda.
                val direction = if (ready.mode == ReaderMode.RTL) LayoutDirection.Rtl else LayoutDirection.Ltr
                CompositionLocalProvider(LocalLayoutDirection provides direction) {
                    Slider(
                        value = dragging ?: page.toFloat(),
                        onValueChange = { dragging = it },
                        onValueChangeFinished = { dragging?.let { vm.jumpTo(it.roundToInt()) }; dragging = null },
                        valueRange = 1f..total.toFloat(),
                    )
                }
            }
            val shown = dragging?.roundToInt() ?: page
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text("Página $shown de $total", style = MaterialTheme.typography.bodyMedium)
                if (ready.sequence.size > 1) {
                    Text("Parte ${ready.partIndex + 1} de ${ready.sequence.size}", style = MaterialTheme.typography.bodyMedium)
                }
            }
        }
    }
}

@Composable
private fun NextPartCard(vm: PageReaderViewModel, ready: PageReaderState.Ready) {
    val next = ready.sequence[ready.partIndex + 1]
    val downloads by vm.downloads.collectAsState()
    val state = downloads[next.id]
    Surface(
        color = MaterialTheme.colorScheme.secondaryContainer,
        shape = MaterialTheme.shapes.large,
        modifier = Modifier.fillMaxWidth().padding(12.dp),
    ) {
        Column(Modifier.padding(16.dp)) {
            Text("Fim de ${partLabel(ready.file) ?: "esta parte"}", style = MaterialTheme.typography.titleSmall)
            Text("Próximo: ${partLabel(next) ?: "parte ${ready.partIndex + 2}"}", style = MaterialTheme.typography.bodyMedium)
            Spacer(Modifier.size(8.dp))
            when (state) {
                is DownloadState.Running -> {
                    val fraction = state.fraction
                    if (fraction != null) LinearProgressIndicator(progress = { fraction }, modifier = Modifier.fillMaxWidth())
                    else LinearProgressIndicator(Modifier.fillMaxWidth())
                }
                else -> Button(onClick = { vm.openPart(ready.partIndex + 1) }) {
                    Text(if (LocalContext.current.container.downloads.isDownloaded(next.id)) "Ler próximo" else "Baixar e ler")
                }
            }
            if (state is DownloadState.Failed) Text(state.message, color = MaterialTheme.colorScheme.error)
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ContentsSheet(vm: PageReaderViewModel, ready: PageReaderState.Ready, page: Int, onDismiss: () -> Unit) {
    val context = LocalContext.current
    ModalBottomSheet(onDismissRequest = onDismiss) {
        LazyColumn(Modifier.fillMaxWidth().padding(bottom = 24.dp)) {
            // Forma A: capítulos dentro do arquivo aberto.
            if (ready.file.chapters.isNotEmpty()) {
                item { Text("Capítulos", style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(16.dp)) }
                itemsIndexed(ready.file.chapters) { i, chapter ->
                    val start = chapter.page ?: return@itemsIndexed
                    val end = ready.file.chapters.getOrNull(i + 1)?.page ?: Int.MAX_VALUE
                    ListItem(
                        headlineContent = { Text(chapterTitle(chapter.number, chapter.title, i + 1)) },
                        supportingContent = { Text("Página $start") },
                        trailingContent = { if (page in start until end) Icon(Icons.Filled.CheckCircle, "Atual") },
                        modifier = Modifier.clickable { vm.jumpTo(start); onDismiss() },
                    )
                }
            }
            // Forma B: um arquivo por capítulo.
            if (ready.sequence.size > 1) {
                item { Text("Partes", style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(16.dp)) }
                itemsIndexed(ready.sequence) { i, file ->
                    val downloaded = context.container.downloads.isDownloaded(file.id)
                    ListItem(
                        headlineContent = { Text(partLabel(file) ?: "Parte ${i + 1}") },
                        supportingContent = { file.pages?.let { Text("$it páginas") } },
                        trailingContent = {
                            when {
                                i == ready.partIndex -> Icon(Icons.Filled.CheckCircle, "Atual")
                                !downloaded -> Icon(Icons.Filled.Download, "Não baixado")
                            }
                        },
                        modifier = Modifier.clickable { if (i != ready.partIndex) vm.openPart(i); onDismiss() },
                    )
                }
            }
            if (ready.file.chapters.isEmpty() && ready.sequence.size <= 1) {
                item { Text("Este arquivo não tem lista de capítulos.", modifier = Modifier.padding(16.dp)) }
            }
        }
    }
}

@Composable
private fun RemotePositionDialog(remote: Progress, ready: PageReaderState.Ready, vm: PageReaderViewModel) {
    val part = ready.sequence.firstOrNull { it.id == remote.fileId }
    val where = buildString {
        val page = remote.locator.page
        if (page != null) append("a página $page") else append("${(remote.locator.progression * 100).roundToInt()}%")
        if (part != null && part.id != ready.file.id) partLabel(part)?.let { append(" de $it") }
    }
    AlertDialog(
        onDismissRequest = vm::declineRemote,
        title = { Text("Leitura em outro dispositivo") },
        text = { Text("Você leu até $where em outro dispositivo. Ir para lá?") },
        confirmButton = { TextButton(onClick = vm::acceptRemote) { Text("Ir para lá") } },
        dismissButton = { TextButton(onClick = vm::declineRemote) { Text("Ficar aqui") } },
    )
}

fun partLabel(file: PubFile): String? {
    val part = file.part ?: return null
    return chapterTitle(part.number, part.title, part.index)
}

fun chapterTitle(number: Double?, title: String?, fallbackIndex: Int): String {
    val n = number?.let { if (it % 1.0 == 0.0) it.toInt().toString() else it.toString() }
    return when {
        n != null && title != null -> "Capítulo $n: $title"
        n != null -> "Capítulo $n"
        title != null -> title
        else -> "Capítulo $fallbackIndex"
    }
}

/** Esconde as barras do sistema enquanto o leitor está aberto. */
@Composable
private fun ImmersiveMode() {
    val activity = LocalContext.current as? Activity ?: return
    androidx.compose.runtime.DisposableEffect(Unit) {
        val controller = WindowCompat.getInsetsController(activity.window, activity.window.decorView)
        controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller.hide(WindowInsetsCompat.Type.systemBars())
        onDispose { controller.show(WindowInsetsCompat.Type.systemBars()) }
    }
}
