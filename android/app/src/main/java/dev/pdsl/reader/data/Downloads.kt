package dev.pdsl.reader.data

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest

sealed interface DownloadState {
    data class Running(val downloaded: Long, val total: Long?) : DownloadState {
        val fraction: Float? get() = total?.takeIf { it > 0 }?.let { downloaded.toFloat() / it }
    }
    data class Failed(val message: String) : DownloadState
}

/**
 * Baixa arquivos com `GET /files/{fileId}` (SPEC 4.6). Downloads interrompidos são
 * retomados com `Range`, e o `sha256` é conferido no fim quando o servidor o informa.
 */
class DownloadManager(
    private val baseDir: File,
    private val ok: OkHttpClient,
    private val api: PdslApi,
    private val store: LocalStore,
    private val scope: CoroutineScope,
) {
    private val _states = MutableStateFlow<Map<String, DownloadState>>(emptyMap())
    val states: StateFlow<Map<String, DownloadState>> = _states.asStateFlow()
    private val jobs = mutableMapOf<String, Job>()
    private val cancelled = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    fun isDownloaded(fileId: String): Boolean =
        store.value.downloads[fileId]?.let { File(it.path).exists() } == true

    fun localFile(fileId: String): File? =
        store.value.downloads[fileId]?.let { File(it.path) }?.takeIf { it.exists() }

    fun enqueue(publication: Publication, file: PubFile): Job = synchronized(jobs) {
        jobs[file.id]?.takeIf { it.isActive }?.let { return it }
        cancelled.remove(file.id)
        val job = scope.launch(Dispatchers.IO) {
            setState(file.id, DownloadState.Running(0, file.size))
            try {
                val target = download(file)
                store.update { s ->
                    s.copy(
                        downloads = s.downloads + (file.id to DownloadedFile(
                            fileId = file.id,
                            publicationId = publication.id,
                            mediaType = file.mediaType,
                            path = target.absolutePath,
                            sha256 = file.sha256,
                            pages = file.pages,
                        )),
                        publications = s.publications + (publication.id to publication),
                    )
                }
                setState(file.id, null)
            } catch (e: Exception) {
                if (!isActive || file.id in cancelled) setState(file.id, null)
                else setState(file.id, DownloadState.Failed(e.message ?: "Falha no download"))
            }
        }
        jobs[file.id] = job
        job
    }

    fun cancel(fileId: String) {
        cancelled.add(fileId)
        synchronized(jobs) { jobs.remove(fileId)?.cancel() }
        setState(fileId, null)
    }

    fun delete(fileId: String) {
        cancel(fileId)
        store.value.downloads[fileId]?.let { File(it.path).delete() }
        File(baseDir, "$fileId.part").delete()
        store.update { s ->
            val downloads = s.downloads - fileId
            val stillUsed = downloads.values.map { it.publicationId }.toSet()
            s.copy(downloads = downloads, publications = s.publications.filterKeys { it in stillUsed })
        }
    }

    fun deleteAll() {
        synchronized(jobs) { jobs.values.forEach { it.cancel() }; jobs.clear() }
        baseDir.deleteRecursively()
        _states.value = emptyMap()
    }

    private fun download(file: PubFile): File {
        baseDir.mkdirs()
        val target = File(baseDir, "${file.id}.${MediaTypes.extension(file.mediaType)}")
        val partial = File(baseDir, "${file.id}.part")
        var offset = if (partial.exists()) partial.length() else 0L

        val request = Request.Builder().url(api.url(file.href)).apply {
            if (offset > 0) header("Range", "bytes=$offset-")
        }.build()

        ok.newCall(request).execute().use { response ->
            if (response.code == 416) {
                // O parcial já está completo ou é inválido: recomeça do zero.
                partial.delete()
                return download(file)
            }
            if (!response.isSuccessful) throw IOException("Erro ${response.code} ao baixar")
            val resumed = response.code == 206
            if (!resumed) offset = 0
            val body = response.body
            val total = if (resumed) offset + body.contentLength() else body.contentLength().takeIf { it > 0 } ?: file.size
            FileOutputStream(partial, resumed).use { out ->
                body.byteStream().use { input ->
                    val buffer = ByteArray(64 * 1024)
                    var done = offset
                    var lastReport = 0L
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        if (file.id in cancelled) throw IOException("Cancelado")
                        out.write(buffer, 0, n)
                        done += n
                        if (done - lastReport > 256 * 1024) {
                            lastReport = done
                            setState(file.id, DownloadState.Running(done, total))
                        }
                    }
                }
            }
        }

        file.sha256?.let { expected ->
            val actual = sha256(partial)
            if (!actual.equals(expected, ignoreCase = true)) {
                partial.delete()
                throw IOException("Arquivo corrompido (sha256 não confere)")
            }
        }
        target.delete()
        if (!partial.renameTo(target)) throw IOException("Não foi possível salvar o arquivo")
        return target
    }

    private fun setState(fileId: String, state: DownloadState?) {
        _states.update { if (state == null) it - fileId else it + (fileId to state) }
    }

    companion object {
        fun sha256(file: File): String {
            val digest = MessageDigest.getInstance("SHA-256")
            file.inputStream().use { input ->
                val buffer = ByteArray(256 * 1024)
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    digest.update(buffer, 0, n)
                }
            }
            return digest.digest().joinToString("") { "%02x".format(it) }
        }
    }
}
