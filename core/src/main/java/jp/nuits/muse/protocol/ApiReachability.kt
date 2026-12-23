package jp.nuits.muse.protocol

import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NoRouteToHostException
import java.net.Proxy
import java.net.ProxySelector
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URI
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/** A blocking reachability check for the API. It sends no user or device credentials. */
object ApiReachability {
    internal enum class Result(val detail: String) {
        ONLINE("API に接続できます"),
        DNS("API の名前解決に失敗しました"),
        DNS_TIMEOUT("API の名前解決がタイムアウトしました"),
        TCP("API への TCP 接続に失敗しました"),
        NO_ROUTE("API へのネットワーク経路がありません"),
        TIMEOUT("API への TCP 接続がタイムアウトしました"),
        PROXY("プロキシ経由で API に接続できません"),
    }

    private val endpoint = URI(ServerHosts.DEFAULT_API_BASE)
    fun proxy(): Proxy = ProxySelector.getDefault()?.select(endpoint)?.firstOrNull() ?: Proxy.NO_PROXY

    fun isOnline(timeoutMs: Int = 5_000): Boolean = probe(timeoutMs) == Result.ONLINE

    internal fun probe(timeoutMs: Int = 5_000): Result {
        require(timeoutMs > 0)
        val proxy = try { proxy() } catch (_: Exception) { return Result.PROXY }
        return if (proxy.type() == Proxy.Type.DIRECT) direct(timeoutMs)
        else if (runCatching { check(proxy, timeoutMs) }.getOrDefault(false)) Result.ONLINE
        else Result.PROXY
    }

    // A single unreachable address must not hide a working IPv4 or IPv6 route.
    internal fun direct(
        timeoutMs: Int,
        port: Int = 443,
        resolve: () -> List<InetAddress> = { InetAddress.getAllByName(endpoint.host).toList() },
    ): Result {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs.toLong())
        val addresses = try {
            CompletableFuture.supplyAsync { resolve() }.get(timeoutMs.toLong(), TimeUnit.MILLISECONDS)
        } catch (_: TimeoutException) {
            return Result.DNS_TIMEOUT
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            return Result.DNS
        } catch (_: Exception) {
            return Result.DNS
        }
        var failure = Result.DNS
        for ((index, address) in addresses.withIndex()) {
            val remaining = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())
            if (remaining <= 0) return Result.TIMEOUT
            // Reserve time for the other addresses even when packets are silently dropped.
            val budget = (remaining / (addresses.size - index)).coerceAtLeast(1).toInt()
            try {
                Socket(Proxy.NO_PROXY).use { it.connect(InetSocketAddress(address, port), budget) }
                return Result.ONLINE
            } catch (_: SocketTimeoutException) {
                failure = Result.TIMEOUT
            } catch (_: NoRouteToHostException) {
                failure = Result.NO_ROUTE
            } catch (_: IOException) {
                failure = Result.TCP
            } catch (_: SecurityException) {
                return Result.TCP
            }
        }
        return failure
    }

    internal fun check(proxy: Proxy, timeoutMs: Int): Boolean {
        if (proxy.type() == Proxy.Type.DIRECT) return direct(timeoutMs) == Result.ONLINE
        if (proxy.type() != Proxy.Type.HTTP) return false
        val host = endpoint.host
        val address = proxy.address() as InetSocketAddress
        Socket(Proxy.NO_PROXY).use { socket ->
            socket.connect(address, timeoutMs)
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
