package dev.pdsl.reader.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.MenuBook
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import dev.pdsl.reader.container
import dev.pdsl.reader.data.ApiException
import dev.pdsl.reader.data.Discovery
import dev.pdsl.reader.data.LocalNetwork
import dev.pdsl.reader.data.Session
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

/**
 * Conexão em dois passos: o usuário digita só o endereço do servidor (SPEC 2) e depois
 * entra com usuário e senha, ou cria uma conta se o servidor permitir (SPEC 3).
 */
@Composable
fun ConnectScreen() {
    val context = LocalContext.current
    val container = context.container
    val scope = rememberCoroutineScope()
    val localNetwork = rememberLocalNetworkRequester()
    var address by remember { mutableStateOf(container.sessions.lastServerUrl ?: "") }
    var discovered by remember { mutableStateOf<Pair<String, Discovery>?>(null) }
    var username by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var invite by remember { mutableStateOf("") }
    var creating by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }

    fun discover() {
        busy = true
        error = null
        scope.launch {
            // Android 17: servidor na rede local exige a permissão ACCESS_LOCAL_NETWORK.
            if (LocalNetwork.needsPermission(context, address)) {
                val granted = suspendCancellableCoroutine { cont -> localNetwork.request { cont.resume(it) } }
                if (!granted) {
                    error = "Sem a permissão de rede local não é possível conectar a este servidor."
                    busy = false
                    return@launch
                }
            }
            try {
                val result = container.api.discover(address)
                if (!result.second.auth.methods.contains("password")) {
                    error = "Este servidor não aceita login por senha."
                } else {
                    discovered = result
                    container.sessions.lastServerUrl = result.first
                }
            } catch (e: Exception) {
                error = "Não encontrei um servidor PDSL nesse endereço. (${e.message})"
            } finally {
                busy = false
            }
        }
    }

    fun submit() {
        val (serverUrl, discovery) = discovered ?: return
        busy = true
        error = null
        scope.launch {
            try {
                if (creating) container.api.createAccount(discovery.api, username, password, invite)
                val response = container.api.login(discovery.api, username, password, container.deviceInfo)
                container.sessions.save(
                    Session(
                        serverUrl = serverUrl,
                        api = discovery.api,
                        serverName = discovery.name,
                        features = discovery.features.toSet(),
                        username = username,
                        token = response.token,
                        deviceId = response.deviceId,
                    ).withDiscovery(discovery),
                )
                container.onForeground()
            } catch (e: ApiException) {
                error = e.message
            } catch (e: Exception) {
                error = "Falha de conexão: ${e.message}"
            } finally {
                busy = false
            }
        }
    }

    Column(
        Modifier
            .fillMaxSize()
            .safeDrawingPadding()
            .imePadding()
            .verticalScroll(rememberScrollState())
            .padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Spacer(Modifier.height(32.dp))
        Icon(
            Icons.AutoMirrored.Filled.MenuBook, null,
            Modifier.size(56.dp).align(Alignment.CenterHorizontally),
            tint = MaterialTheme.colorScheme.primary,
        )
        Text("PDSL Leitor", style = MaterialTheme.typography.headlineMedium, modifier = Modifier.align(Alignment.CenterHorizontally))

        val d = discovered
        if (d == null) {
            Text("Conecte-se à sua biblioteca self-hosted.", style = MaterialTheme.typography.bodyLarge)
            OutlinedTextField(
                value = address,
                onValueChange = { address = it },
                label = { Text("Endereço do servidor") },
                placeholder = { Text("http://192.168.0.10:8080") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                modifier = Modifier.fillMaxWidth(),
            )
            Button(onClick = ::discover, enabled = !busy && address.isNotBlank(), modifier = Modifier.fillMaxWidth()) {
                if (busy) CircularProgressIndicator(Modifier.size(20.dp)) else Text("Continuar")
            }
        } else {
            val discovery = d.second
            Text(discovery.name ?: d.first, style = MaterialTheme.typography.titleLarge)
            Text("${d.first} · PDSL ${discovery.pdsl}", style = MaterialTheme.typography.bodySmall)

            val canRegister = discovery.auth.registration == "open" || discovery.auth.registration == "invite"
            if (canRegister) {
                SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                    SegmentedButton(
                        selected = !creating, onClick = { creating = false },
                        shape = SegmentedButtonDefaults.itemShape(0, 2),
                    ) { Text("Entrar") }
                    SegmentedButton(
                        selected = creating, onClick = { creating = true },
                        shape = SegmentedButtonDefaults.itemShape(1, 2),
                    ) { Text("Criar conta") }
                }
            }
            OutlinedTextField(
                value = username, onValueChange = { username = it.trim() },
                label = { Text("Usuário") }, singleLine = true, modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
                value = password, onValueChange = { password = it },
                label = { Text("Senha") }, singleLine = true,
                visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                modifier = Modifier.fillMaxWidth(),
            )
            if (creating && discovery.auth.registration == "invite") {
                OutlinedTextField(
                    value = invite, onValueChange = { invite = it.trim() },
                    label = { Text("Código de convite") }, singleLine = true, modifier = Modifier.fillMaxWidth(),
                )
            }
            Button(
                onClick = ::submit,
                enabled = !busy && username.isNotBlank() && password.isNotBlank(),
                modifier = Modifier.fillMaxWidth(),
            ) {
                if (busy) CircularProgressIndicator(Modifier.size(20.dp)) else Text(if (creating) "Criar conta e entrar" else "Entrar")
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center) {
                TextButton(onClick = { discovered = null; error = null }) { Text("Trocar de servidor") }
            }
        }
        error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
    }
}
