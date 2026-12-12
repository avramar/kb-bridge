package app.kbbridge.portal

import java.io.IOException
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.InetAddress
import java.net.Proxy
import java.net.URL
import java.util.Locale

internal const val HOTSPOT_IP = "192.168.4.1"
internal const val DEFAULT_LAN = "kb-bridge.local"

internal fun portalHostFor(name: String?): String =
    name.orEmpty().lowercase(Locale.ROOT).replace(Regex("[^a-z0-9]+"), "-").trim('-')
        .takeIf { it.isNotEmpty() && it.length <= 63 }?.let { "$it.local" } ?: DEFAULT_LAN

internal fun normalizePortalHost(input: String): String {
    val host = input.trim().lowercase(Locale.ROOT).removePrefix("http://").trimEnd('/')
    if (Regex("[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\\.local").matches(host)) return host
    val parts = host.split('.').map { it.toIntOrNull() }
    if (parts.size == 4 && parts.all { it != null && it in 0..255 }) {
        val address = InetAddress.getByAddress(parts.map { it!!.toByte() }.toByteArray())
        if (isLocal(address)) return address.hostAddress!!
    }
    throw IllegalArgumentException("Enter the ESP’s .local name or private IPv4 address.")
}

private fun isLocal(address: InetAddress) = address is Inet4Address &&
    (address.isSiteLocalAddress || address.isLinkLocalAddress)

/** Call from an IO dispatcher. Probe the actual page without following redirects. */
internal fun resolveEspPortal(input: String): String {
    val host = normalizePortalHost(input)
    for (address in InetAddress.getAllByName(host).filter(::isLocal)) {
        val ip = address.hostAddress ?: continue
        val connection = URL("http://$ip/").openConnection(Proxy.NO_PROXY) as HttpURLConnection
        connection.connectTimeout = 2_500
        connection.readTimeout = 2_500
        connection.instanceFollowRedirects = false
        try {
            if (connection.responseCode == 200) {
                val prefix = ByteArray(4096)
                val count = connection.inputStream.buffered().use { stream ->
                    var size = 0
                    while (size < prefix.size) {
                        val read = stream.read(prefix, size, prefix.size - size)
                        if (read <= 0) break
                        size += read
                    }
                    size
                }
                if (String(prefix, 0, count, Charsets.UTF_8).contains("<title>KB Bridge setup</title>")) return ip
            }
        } catch (_: IOException) {
            // Try the next local IPv4 address.
        } finally {
            connection.disconnect()
        }
    }
    throw IOException("The ESP portal did not respond on this network.")
}
