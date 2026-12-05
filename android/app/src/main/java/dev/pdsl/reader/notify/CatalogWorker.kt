package dev.pdsl.reader.notify

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import dev.pdsl.reader.container
import dev.pdsl.reader.data.ApiException

/**
 * Tarefa periódica (SPEC 8.7): com o app em segundo plano ou fechado, consulta
 * `GET /catalog/changes?since=…` e mostra as notificações. O WebSocket não fica aberto
 * em segundo plano só para isso.
 */
class CatalogWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val container = applicationContext.container
        if (container.sessions.current == null) return Result.success()
        return try {
            container.catalogNotifier.poll()
            Result.success()
        } catch (e: ApiException) {
            // 401 já desconecta a conta; outros erros do servidor esperam a próxima execução.
            if (e.status >= 500 || e.status == 429) Result.retry() else Result.success()
        } catch (_: Exception) {
            Result.retry()
        }
    }

    companion object {
        const val NAME = "pdsl-catalog-changes"
    }
}
