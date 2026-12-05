package dev.pdsl.reader.notify

import android.Manifest
import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import dev.pdsl.reader.MainActivity
import dev.pdsl.reader.R
import dev.pdsl.reader.data.CatalogAlert
import dev.pdsl.reader.data.NotificationPrefs
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.TimeUnit

/** Preferências de notificação, guardadas no aparelho. */
class NotificationSettings(context: Context) {
    private val prefs = context.getSharedPreferences("notifications", Context.MODE_PRIVATE)
    private val _value = MutableStateFlow(load())
    val value: StateFlow<NotificationPrefs> = _value.asStateFlow()

    /** Se o app já pediu a permissão de notificações uma vez (Android 13+). */
    var askedPermission: Boolean
        get() = prefs.getBoolean("askedPermission", false)
        set(v) = prefs.edit().putBoolean("askedPermission", v).apply()

    fun update(transform: (NotificationPrefs) -> NotificationPrefs) {
        val next = transform(_value.value).let { it.copy(intervalMinutes = it.intervalMinutes.coerceAtLeast(15)) }
        prefs.edit()
            .putBoolean("newParts", next.newParts)
            .putBoolean("newVolumes", next.newVolumes)
            .putBoolean("otherAdditions", next.otherAdditions)
            .putInt("intervalMinutes", next.intervalMinutes)
            .apply()
        _value.value = next
    }

    private fun load(): NotificationPrefs {
        val d = NotificationPrefs()
        return NotificationPrefs(
            newParts = prefs.getBoolean("newParts", d.newParts),
            newVolumes = prefs.getBoolean("newVolumes", d.newVolumes),
            otherAdditions = prefs.getBoolean("otherAdditions", d.otherAdditions),
            intervalMinutes = prefs.getInt("intervalMinutes", d.intervalMinutes),
        )
    }
}

/** Canal, permissão e envio das notificações de catálogo (SPEC 8.7). */
class Notifications(private val context: Context) {

    init {
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_CATALOG, "Novidades do catálogo", NotificationManager.IMPORTANCE_DEFAULT).apply {
                description = "Capítulos e volumes novos das séries que você lê."
            },
        )
    }

    fun canPost(): Boolean =
        Build.VERSION.SDK_INT < 33 ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

    @SuppressLint("MissingPermission") // checado em canPost()
    fun post(alerts: List<CatalogAlert>) {
        if (!canPost()) return
        val manager = NotificationManagerCompat.from(context)
        alerts.forEach { alert ->
            val notification = NotificationCompat.Builder(context, CHANNEL_CATALOG)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(alert.title)
                .setContentText(alert.text)
                .setStyle(NotificationCompat.BigTextStyle().bigText(alert.text))
                .setGroup(GROUP)
                .setAutoCancel(true)
                .setContentIntent(openPublication(alert.publicationId, alert.key.hashCode()))
                .build()
            try {
                // A mesma chave (publicação ou série) substitui o aviso anterior.
                manager.notify(alert.key, NOTIFICATION_ID, notification)
            } catch (_: SecurityException) {
                // Permissão revogada entre a checagem e o envio.
            }
        }
    }

    private fun openPublication(publicationId: String, requestCode: Int): PendingIntent =
        PendingIntent.getActivity(
            context,
            requestCode,
            MainActivity.openPublicationIntent(context, publicationId),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

    /** Agenda (ou cancela) a consulta periódica de `/catalog/changes`. */
    fun schedule(enabled: Boolean, prefs: NotificationPrefs) {
        val work = WorkManager.getInstance(context)
        if (!enabled || !prefs.anyOn) {
            work.cancelUniqueWork(CatalogWorker.NAME)
            return
        }
        val request = PeriodicWorkRequestBuilder<CatalogWorker>(prefs.intervalMinutes.toLong().coerceAtLeast(15), TimeUnit.MINUTES)
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .build()
        // UPDATE mantém o horário da próxima execução e aplica o intervalo novo.
        work.enqueueUniquePeriodicWork(CatalogWorker.NAME, ExistingPeriodicWorkPolicy.UPDATE, request)
    }

    companion object {
        const val CHANNEL_CATALOG = "catalog"
        private const val GROUP = "dev.pdsl.reader.CATALOG"
        private const val NOTIFICATION_ID = 1
    }
}
