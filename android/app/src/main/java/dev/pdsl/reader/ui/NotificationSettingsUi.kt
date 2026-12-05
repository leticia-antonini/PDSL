@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package dev.pdsl.reader.ui

import android.Manifest
import android.content.Intent
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.FilterChip
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.pdsl.reader.container

/** Pede a permissão de notificações uma vez, quando o servidor oferece eventos de catálogo. */
@Composable
fun AskNotificationPermissionOnce() {
    if (Build.VERSION.SDK_INT < 33) return
    val container = LocalContext.current.container
    val session by container.sessions.session.collectAsStateWithLifecycle()
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { }
    LaunchedEffect(session?.hasCatalogEvents) {
        val settings = container.notificationSettings
        if (session?.hasCatalogEvents == true && !settings.askedPermission && !container.notifications.canPost()) {
            settings.askedPermission = true
            launcher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }
}

/** Opções de notificação (SPEC 8.7): cada tipo pode ser ligado ou desligado, e o intervalo escolhido. */
@Composable
fun NotificationSettingsSection() {
    val context = LocalContext.current
    val container = context.container
    val session by container.sessions.session.collectAsStateWithLifecycle()
    val prefs by container.notificationSettings.value.collectAsStateWithLifecycle()
    var allowed by remember { mutableStateOf(container.notifications.canPost()) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { allowed = container.notifications.canPost() }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { allowed = it }

    SectionTitle("Notificações")
    if (session?.hasCatalogEvents != true) {
        Text(
            "Este servidor não avisa sobre livros novos (precisa do PDSL 0.2 com eventos de catálogo).",
            style = MaterialTheme.typography.bodySmall,
        )
        return
    }
    if (!allowed) {
        Column(Modifier.padding(bottom = 8.dp)) {
            Text("As notificações estão bloqueadas para o app.", color = MaterialTheme.colorScheme.error)
            TextButton(onClick = {
                if (Build.VERSION.SDK_INT >= 33 && !container.notificationSettings.askedPermission) {
                    container.notificationSettings.askedPermission = true
                    launcher.launch(Manifest.permission.POST_NOTIFICATIONS)
                } else {
                    context.startActivity(
                        Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName),
                    )
                }
            }) { Text("Permitir notificações") }
        }
    }
    ToggleRow("Capítulos novos", "Do que você já começou a ler", prefs.newParts) { v ->
        container.notificationSettings.update { it.copy(newParts = v) }
    }
    ToggleRow("Volumes novos", "De séries em que você leu algum volume", prefs.newVolumes) { v ->
        container.notificationSettings.update { it.copy(newVolumes = v) }
    }
    ToggleRow("Outros livros novos", "Qualquer inclusão no catálogo", prefs.otherAdditions) { v ->
        container.notificationSettings.update { it.copy(otherAdditions = v) }
    }
    Text("Verificar em segundo plano a cada", style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(top = 8.dp))
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        listOf(15 to "15 min", 30 to "30 min", 60 to "1 hora", 180 to "3 horas", 360 to "6 horas", 1440 to "1 dia").forEach { (minutes, label) ->
            FilterChip(
                selected = prefs.intervalMinutes == minutes,
                onClick = { container.notificationSettings.update { it.copy(intervalMinutes = minutes) } },
                label = { Text(label) },
                enabled = prefs.anyOn,
            )
        }
    }
    Text(
        "Com o app aberto, os avisos chegam na hora. Fechado, o Android pode atrasar a verificação para poupar bateria.",
        style = MaterialTheme.typography.bodySmall,
        modifier = Modifier.padding(top = 4.dp),
    )
}

@Composable
private fun ToggleRow(title: String, subtitle: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    ListItem(
        headlineContent = { Text(title) },
        supportingContent = { Text(subtitle) },
        trailingContent = { Switch(checked = checked, onCheckedChange = onChange) },
    )
}
