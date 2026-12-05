package dev.pdsl.reader.reader.page

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.ImageDecoder
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import android.util.Size
import com.github.junrar.Junrar
import dev.pdsl.reader.data.MediaTypes
import dev.pdsl.reader.reader.ComicOrder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.util.zip.ZipFile

/** Fonte de páginas para PDF, CBZ e CBR. Índices começam em 0. */
interface PageSource : Closeable {
    val pageCount: Int
    /** Tamanho natural da página, para reservar espaço antes de renderizar. */
    suspend fun pageSize(index: Int): Size
    /** Renderiza a página com largura próxima de [targetWidth] pixels. */
    suspend fun render(index: Int, targetWidth: Int): Bitmap

    companion object {
        suspend fun open(file: File, mediaType: String, cacheDir: File, cacheKey: String): PageSource =
            withContext(Dispatchers.IO) {
                when (mediaType) {
                    MediaTypes.PDF -> PdfPageSource(file)
                    MediaTypes.CBZ -> ZipPageSource(file)
                    MediaTypes.CBR -> RarPageSource.open(file, File(cacheDir, "cbr/$cacheKey"))
                    else -> throw IOException("Formato não suportado: $mediaType")
                }
            }
    }
}

/** PDF via [PdfRenderer] do próprio Android. A página do localizador é o índice físico (SPEC 6.2). */
class PdfPageSource(file: File) : PageSource {
    private val fd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
    private val renderer = PdfRenderer(fd)
    // PdfRenderer só permite uma página aberta por vez.
    private val lock = Mutex()
    private val sizes = arrayOfNulls<Size>(renderer.pageCount)

    override val pageCount: Int = renderer.pageCount

    override suspend fun pageSize(index: Int): Size = sizes[index] ?: lock.withLock {
        withContext(Dispatchers.IO) {
            renderer.openPage(index).use { Size(it.width, it.height) }
        }
    }.also { sizes[index] = it }

    override suspend fun render(index: Int, targetWidth: Int): Bitmap = lock.withLock {
        withContext(Dispatchers.IO) {
            renderer.openPage(index).use { page ->
                sizes[index] = Size(page.width, page.height)
                val width = targetWidth.coerceIn(200, MAX_DIMENSION)
                val height = (width.toLong() * page.height / page.width).toInt().coerceIn(1, MAX_DIMENSION)
                val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
                bitmap.eraseColor(Color.WHITE)
                page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                bitmap
            }
        }
    }

    override fun close() {
        runCatching { renderer.close() }
        runCatching { fd.close() }
    }

    private companion object {
        const val MAX_DIMENSION = 4096
    }
}

/** Base para pacotes de imagens: só falta dizer quais são as páginas e como ler os bytes. */
abstract class ImagePageSource : PageSource {
    /** Caminhos das páginas, já na ordem da SPEC 5.1. */
    protected abstract val names: List<String>
    private val sizes by lazy { arrayOfNulls<Size>(names.size) }
    override val pageCount: Int get() = names.size

    protected abstract fun read(name: String): ByteArray

    override suspend fun pageSize(index: Int): Size = sizes[index] ?: withContext(Dispatchers.IO) {
        val bytes = read(names[index])
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
        if (options.outWidth > 0 && options.outHeight > 0) {
            Size(options.outWidth, options.outHeight)
        } else {
            // Formatos em que o BitmapFactory não lê só o cabeçalho (ex.: alguns AVIF).
            var size = Size(1, 1)
            ImageDecoder.decodeBitmap(ImageDecoder.createSource(ByteBuffer.wrap(bytes))) { decoder, info, _ ->
                size = info.size
                decoder.setTargetSampleSize(8)
            }
            size
        }
    }.also { sizes[index] = it }

    override suspend fun render(index: Int, targetWidth: Int): Bitmap = withContext(Dispatchers.IO) {
        val bytes = read(names[index])
        ImageDecoder.decodeBitmap(ImageDecoder.createSource(ByteBuffer.wrap(bytes))) { decoder, info, _ ->
            sizes[index] = info.size
            var sample = 1
            while (info.size.width / (sample * 2) >= targetWidth) sample *= 2
            decoder.setTargetSampleSize(sample)
        }
    }
}

/** CBZ: lido direto do ZIP, sem extrair. */
class ZipPageSource(file: File) : ImagePageSource() {
    private val zip = ZipFile(file)
    override val names: List<String> =
        ComicOrder.pages(zip.entries().asSequence().filter { !it.isDirectory }.map { it.name }.toList())

    override fun read(name: String): ByteArray = synchronized(zip) {
        zip.getInputStream(zip.getEntry(name)).use { it.readBytes() }
    }

    override fun close() {
        runCatching { zip.close() }
    }
}

/** CBR: extraído uma vez para o cache (RAR4, via junrar) e lido da pasta. */
class RarPageSource private constructor(
    private val dir: File,
    override val names: List<String>,
) : ImagePageSource() {
    override fun read(name: String): ByteArray = File(dir, name).readBytes()
    override fun close() = Unit

    companion object {
        fun open(file: File, dir: File): RarPageSource {
            val marker = File(dir, ".pdsl-extracted")
            if (!marker.exists()) {
                dir.deleteRecursively()
                dir.mkdirs()
                try {
                    Junrar.extract(file, dir)
                } catch (e: Exception) {
                    dir.deleteRecursively()
                    throw IOException("Não foi possível abrir o CBR (só RAR4 é suportado): ${e.message}", e)
                }
                marker.writeText("ok")
            }
            val names = dir.walkTopDown()
                .filter { it.isFile }
                .map { it.relativeTo(dir).invariantSeparatorsPath }
                .toList()
            return RarPageSource(dir, ComicOrder.pages(names))
        }
    }
}
