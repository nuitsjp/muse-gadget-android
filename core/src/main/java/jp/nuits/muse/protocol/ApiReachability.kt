package jp.nuits.muse.protocol

import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.Socket
import java.net.URI

/** A blocking reachability check for the API. It sends no user or device credentials. */
object ApiReachability {
    private val endpoint = URI(ServerHosts.DEFAULT_API_BASE)
    fun proxy(): Proxy = ProxySelector.getDefault()?.select(endpoint)?.firstOrNull() ?: Proxy.NO_PROXY

    fun isOnline(timeoutMs: Int = 5_000): Boolean {
        require(timeoutMs > 0)
        return try {
            check(proxy(), timeoutMs)
        } catch (_: Exception) {
            false
        }
    }

    internal fun check(proxy: Proxy, timeoutMs: Int): Boolean {
        if (proxy.type() == Proxy.Type.SOCKS) return false
        val host = endpoint.host
        val direct = proxy.type() == Proxy.Type.DIRECT
        val address = if (direct) InetSocketAddress(host, 443) else proxy.address() as InetSocketAddress
        Socket(Proxy.NO_PROXY).use { socket ->
            socket.connect(address, timeoutMs)
            if (direct) return true
            socket.soTimeout = timeoutMs
            socket.getOutputStream().write("CONNECT $host:443 HTTP/1.1\r\nHost: $host:443\r\n\r\n".encodeToByteArray())
            val input = socket.getInputStream().buffered()
            val line = StringBuilder()
            while (line.length < 1024) {
                val byte = input.read()
                if (byte < 0 || byte == 10) break
                line.append(byte.toChar())
            }
            val fields = line.toString().trim().split(Regex("\\s+"))
            return fields.size >= 2 && fields[0].startsWith("HTTP/") && fields[1].matches(Regex("2[0-9]{2}"))
        }
    }
}
