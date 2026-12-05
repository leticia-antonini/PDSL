package dev.pdsl.reader.ui

import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import dev.pdsl.reader.data.LocalNetwork

/**
 * Pede a permissão de rede local com uma explicação antes do pedido do sistema.
 * Chame [LocalNetworkRequester.request] e o [onResult] recebe se foi concedida.
 */
class LocalNetworkRequester internal constructor(private val start: (onResult: (Boolean) -> Unit) -> Unit) {
    fun request(onResult: (Boolean) -> Unit) = start(onResult)
}

@Composable
fun rememberLocalNetworkRequester(): LocalNetworkRequester {
    val context = LocalContext.current
    var showRationale by remember { mutableStateOf(false) }
    var showDenied by remember { mutableStateOf(false) }
    var pending by remember { mutableStateOf<((Boolean) -> Unit)?>(null) }

    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (!granted) showDenied = true
        pending?.invoke(granted)
        pending = null
    }

    if (showRationale) {
        AlertDialog(
            onDismissRequest = { showRationale = false; pending?.invoke(false); pending = null },
            title = { Text("Acesso à rede local") },
            text = {
                Text(
                    "Seu servidor PDSL está na rede local (por exemplo, no computador de casa). " +
                        "O Android pede sua autorização para o app se conectar a aparelhos da rede local. " +
                        "Ela é usada só para falar com o seu servidor: catálogo, downloads e sincronização da leitura.",
                )
            },
            confirmButton = {
                TextButton(onClick = { showRationale = false; launcher.launch(LocalNetwork.PERMISSION) }) { Text("Continuar") }
            },
            dismissButton = {
                TextButton(onClick = { showRationale = false; pending?.invoke(false); pending = null }) { Text("Agora não") }
            },
        )
    }
    if (showDenied) {
        AlertDialog(
            onDismissRequest = { showDenied = false },
            title = { Text("Sem acesso à rede local") },
            text = {
                Text(
                    "Sem essa permissão o app não alcança servidores na rede local. Você pode ativá-la em " +
                        "Configurações > Apps > PDSL Leitor > Permissões > Dispositivos próximos.",
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    showDenied = false
                    context.startActivity(
                        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null))
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                    )
                }) { Text("Abrir configurações") }
            },
            dismissButton = { TextButton(onClick = { showDenied = false }) { Text("Fechar") } },
        )
    }

    return remember {
        LocalNetworkRequester { onResult ->
            if (LocalNetwork.isGranted(context)) {
                onResult(true)
            } else {
                pending = onResult
                showRationale = true
            }
        }
    }
}
