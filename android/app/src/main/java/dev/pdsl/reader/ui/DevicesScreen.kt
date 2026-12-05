package dev.pdsl.reader.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Logout
import androidx.compose.material.icons.filled.PhoneAndroid
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.pdsl.reader.container
import dev.pdsl.reader.data.DeviceSession
import dev.pdsl.reader.data.Rfc3339
import kotlinx.coroutines.launch
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle

/** Conta, notificações e dispositivos conectados (SPEC 3.3): revogar um aparelho perdido ou sair. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DevicesScreen(onBack: () -> Unit) {
    val container = LocalContext.current.container
    val session by container.sessions.session.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    var state by remember { mutableStateOf<Load<List<DeviceSession>>>(Load.Loading) }
    var confirmLogout by remember { mutableStateOf(false) }

    suspend fun load() {
        state = try { Load.Ok(container.api.devices()) } catch (e: Exception) { Load.Error(e.message ?: "Erro") }
    }
    LaunchedEffect(Unit) { load() }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Conta e configurações") },
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Voltar") } },
            )
        },
    ) { padding ->
        Box(Modifier.padding(padding).fillMaxSize()) {
            LazyColumn(contentPadding = PaddingValues(16.dp)) {
                item {
                    Text(session?.username ?: "", style = MaterialTheme.typography.titleLarge)
                    Text(session?.serverName ?: session?.serverUrl ?: "", style = MaterialTheme.typography.bodyMedium)
                    Text(
                        listOfNotNull(session?.serverUrl, session?.pdslVersion?.let { "PDSL $it" }).joinToString(" · "),
                        style = MaterialTheme.typography.bodySmall,
                    )
                    NotificationSettingsSection()
                    SectionTitle("Dispositivos conectados")
                }
                when (val s = state) {
                    Load.Loading -> item { CenteredLoading(Modifier.padding(24.dp)) }
                    is Load.Error -> item { Text(s.message, color = MaterialTheme.colorScheme.error) }
                    is Load.Ok -> items(s.value, key = { it.deviceId }) { device ->
                        val isThis = device.current || device.deviceId == session?.deviceId
                        ListItem(
                            leadingContent = { Icon(Icons.Filled.PhoneAndroid, null) },
                            headlineContent = { Text((device.name ?: "Dispositivo") + if (isThis) " (este)" else "") },
                            supportingContent = {
                                Text(listOfNotNull(device.client, device.lastSeenAt?.let { "visto em ${formatDate(it)}" }).joinToString(" · "))
                            },
                            trailingContent = {
                                if (!isThis) TextButton(onClick = {
                                    scope.launch {
                                        runCatching { container.api.revokeDevice(device.deviceId) }
                                        load()
                                    }
                                }) { Text("Desconectar") }
                            },
                        )
                    }
                }
                item {
                    Button(
                        onClick = { confirmLogout = true },
                        colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                        modifier = Modifier.fillMaxWidth().padding(top = 24.dp),
                    ) {
                        Icon(Icons.AutoMirrored.Filled.Logout, null)
                        Text("  Sair deste dispositivo")
                    }
                }
            }
        }
    }

    if (confirmLogout) {
        AlertDialog(
            onDismissRequest = { confirmLogout = false },
            title = { Text("Sair?") },
            text = { Text("Os livros baixados neste aparelho serão apagados. Posições ainda não enviadas serão enviadas antes, se houver conexão.") },
            confirmButton = {
                TextButton(onClick = {
                    confirmLogout = false
                    scope.launch {
                        container.sync.pushAllDirty()
                        runCatching { container.api.logout() }
                        container.signOutLocally()
                    }
                }) { Text("Sair") }
            },
            dismissButton = { TextButton(onClick = { confirmLogout = false }) { Text("Cancelar") } },
        )
    }
}

private fun formatDate(value: String): String {
    val instant = Rfc3339.parse(value) ?: return value
    return DateTimeFormatter.ofLocalizedDateTime(FormatStyle.SHORT).withZone(ZoneId.systemDefault()).format(instant)
}
