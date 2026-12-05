package dev.pdsl.reader.data

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.URI

/**
 * Permissão de rede local do Android 17 (API 37). Apps com targetSdk 37 têm o acesso à
 * rede local bloqueado até o usuário conceder ACCESS_LOCAL_NETWORK (grupo "Dispositivos
 * próximos"). Sem ela, conexões TCP para um IP local simplesmente expiram.
 * https://developer.android.com/privacy-and-security/local-network-permission
 */
object LocalNetwork {
    const val PERMISSION = "android.permission.ACCESS_LOCAL_NETWORK"
    private const val API_ANDROID_17 = 37

    /** A permissão só existe a partir do Android 17; antes disso o INTERNET basta. */
    val applies: Boolean get() = Build.VERSION.SDK_INT >= API_ANDROID_17

    fun isGranted(context: Context): Boolean =
        !applies || ContextCompat.checkSelfPermission(context, PERMISSION) == PackageManager.PERMISSION_GRANTED

    /** `true` se a permissão é necessária para falar com [url] e ainda não foi concedida. */
    suspend fun needsPermission(context: Context, url: String): Boolean =
        applies && !isGranted(context) && isLocalUrl(url)

    suspend fun isLocalUrl(url: String): Boolean {
        val host = runCatching { URI(PdslApi.normalizeServerUrl(url)).host }.getOrNull() ?: return false
        if (host.endsWith(".local", ignoreCase = true)) return true
        // Resolver o nome usa o DNS (porta 53), que não exige a permissão.
        val addresses = withContext(Dispatchers.IO) {
            runCatching { InetAddress.getAllByName(host).toList() }.getOrDefault(emptyList())
        }
        return addresses.any(::isLocalAddress)
    }

    fun isLocalAddress(address: InetAddress): Boolean = when {
        address.isLoopbackAddress -> false
        address.isSiteLocalAddress || address.isLinkLocalAddress -> true // 10/8, 172.16/12, 192.168/16, 169.254/16, fe80::/10
        address is Inet6Address -> (address.address[0].toInt() and 0xFE) == 0xFC // fc00::/7 (ULA)
        address is Inet4Address -> {
            val b = address.address
            // 100.64.0.0/10 (CGNAT, usado por Tailscale e afins)
            (b[0].toInt() and 0xFF) == 100 && (b[1].toInt() and 0xC0) == 64
        }
        else -> false
    }
}
