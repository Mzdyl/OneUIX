package io.github.soclear.oneuix.hook.cmc

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import io.github.soclear.oneuix.common.PeerAddressValidator
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

internal object CmcSipRelay {
    private val startedPorts = ConcurrentHashMap.newKeySet<Int>()
    private val executor = Executors.newCachedThreadPool { r ->
        Thread(r, "OneUIX-CmcSipRelay").apply { isDaemon = true }
    }

    private data class ProbeResult(val reachable: Boolean, val timestampMs: Long)
    private val probeCache = ConcurrentHashMap<String, ProbeResult>()
    private val probingKeys = ConcurrentHashMap.newKeySet<String>()

    private val ALLOWED_UPSTREAM_SUFFIXES = listOf(
        ".mdc-prd.cn",
        ".samsungims.com",
        ".samsungosp.com",
        ".samsungosp.com.cn",
        ".3gppnetwork.org",
    )

    fun relayPortFor(sipPort: Int): Int =
        if (sipPort in 1..9999) sipPort + 10_000 else sipPort

    fun startOnPrimaryDevice(
        portMap: Map<Int, Int> = mapOf(18000 to 8000, 15061 to 5061),
        allowedManualPeerIp: String,
        localVlanIpProvider: () -> String?,
        contextProvider: () -> Context?,
        fallbackHostProvider: (Int) -> String,
        onPeerConnected: (String) -> Unit,
        log: (String) -> Unit,
    ) {
        val manualAllowed = PeerAddressValidator.validIpv4(allowedManualPeerIp)
        for ((listenPort, upstreamPort) in portMap) {
            if (!startedPorts.add(listenPort)) continue
            executor.execute {
                runCatching {
                    val server = ServerSocket().apply {
                        reuseAddress = true
                        bind(InetSocketAddress("0.0.0.0", listenPort))
                    }
                    log("OneUIX: CmcSipRelay listening on 0.0.0.0:$listenPort -> upstream:$upstreamPort")
                    while (!server.isClosed) {
                        val client = try {
                            server.accept()
                        } catch (_: Throwable) {
                            break
                        }
                        executor.execute {
                            handleClient(
                                client = client,
                                upstreamPort = upstreamPort,
                                manualAllowedPeerIp = manualAllowed,
                                localVlanIp = localVlanIpProvider(),
                                context = contextProvider(),
                                fallbackHost = fallbackHostProvider(upstreamPort),
                                onPeerConnected = onPeerConnected,
                                log = log,
                            )
                        }
                    }
                }.onFailure { err ->
                    startedPorts.remove(listenPort)
                    log("OneUIX: CmcSipRelay failed on port $listenPort: ${err.message}")
                }
            }
        }
    }

    private fun handleClient(
        client: Socket,
        upstreamPort: Int,
        manualAllowedPeerIp: String?,
        localVlanIp: String?,
        context: Context?,
        fallbackHost: String,
        onPeerConnected: (String) -> Unit,
        log: (String) -> Unit,
    ) {
        val clientIp = PeerAddressValidator.validIpv4(client.inetAddress?.hostAddress)
        if (clientIp == null || !isAllowedClientIp(clientIp, manualAllowedPeerIp, localVlanIp)) {
            runCatching { client.close() }
            return
        }
        onPeerConnected(clientIp)

        var upstream: Socket? = null
        try {
            configureKeepAlive(client)
            client.soTimeout = 5_000
            val initialBytes = readInitialTlsRecord(client.getInputStream())
            val sniHost = extractTlsSni(initialBytes)?.takeIf { isAllowedUpstreamHost(it) }
            val targetHost = sniHost ?: fallbackHost
            if (!isAllowedUpstreamHost(targetHost)) {
                log("OneUIX: CmcSipRelay rejected upstream host=$targetHost")
                return
            }

            upstream = createUpstreamSocket(context, targetHost, upstreamPort)
            configureKeepAlive(upstream)
            if (initialBytes.isNotEmpty()) {
                upstream.getOutputStream().write(initialBytes)
                upstream.getOutputStream().flush()
            }
            client.soTimeout = 0
            upstream.soTimeout = 0

            val up = upstream
            val t1 = executor.submit { pump(client, up) }
            val t2 = executor.submit { pump(up, client) }
            runCatching { t1.get() }
            runCatching { t2.get() }
        } catch (t: Throwable) {
            log("OneUIX: CmcSipRelay session error ($clientIp->$upstreamPort): ${t.message}")
        } finally {
            runCatching { client.close() }
            runCatching { upstream?.close() }
        }
    }

    private fun createUpstreamSocket(context: Context?, host: String, port: Int): Socket {
        val activeNet = findInternetNetwork(context)
        val socket = if (activeNet != null) {
            runCatching { activeNet.socketFactory.createSocket() }.getOrElse { Socket() }
        } else {
            Socket()
        }
        socket.connect(InetSocketAddress(host, port), 6_000)
        return socket
    }

    private fun findInternetNetwork(context: Context?): Network? = try {
        val cm = context?.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return null
        val candidates = buildList {
            cm.activeNetwork?.let { add(it) }
            addAll(cm.allNetworks)
        }.distinct()
        candidates.firstOrNull { net ->
            val caps = cm.getNetworkCapabilities(net)
            val iface = cm.getLinkProperties(net)?.interfaceName ?: ""
            caps != null &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) &&
                !iface.startsWith("zt") && !iface.startsWith("tun") && !iface.startsWith("wg")
        }
    } catch (_: Throwable) {
        null
    }

    private fun configureKeepAlive(socket: Socket) {
        runCatching {
            socket.tcpNoDelay = true
            socket.keepAlive = true
            val pfd = ParcelFileDescriptor.fromSocket(socket)
            try {
                // Linux <netinet/tcp.h>: TCP_KEEPIDLE=4, TCP_KEEPINTVL=5, TCP_KEEPCNT=6
                Os.setsockoptInt(pfd.fileDescriptor, OsConstants.IPPROTO_TCP, 4, 55)
                Os.setsockoptInt(pfd.fileDescriptor, OsConstants.IPPROTO_TCP, 5, 15)
                Os.setsockoptInt(pfd.fileDescriptor, OsConstants.IPPROTO_TCP, 6, 4)
            } finally {
                pfd.detachFd()
            }
        }
    }

    private fun pump(src: Socket, dst: Socket) {
        try {
            val input: InputStream = src.getInputStream()
            val output: OutputStream = dst.getOutputStream()
            val buf = ByteArray(8192)
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                output.write(buf, 0, n)
                output.flush()
            }
        } catch (_: Throwable) {
        } finally {
            runCatching { dst.shutdownOutput() }
        }
    }

    private fun readInitialTlsRecord(input: InputStream): ByteArray {
        val out = ByteArrayOutputStream()
        val header = ByteArray(5)
        var read = 0
        while (read < 5) {
            val n = input.read(header, read, 5 - read)
            if (n <= 0) {
                if (read > 0) out.write(header, 0, read)
                return out.toByteArray()
            }
            read += n
        }
        out.write(header, 0, 5)
        if ((header[0].toInt() and 0xFF) != 0x16) {
            return out.toByteArray()
        }
        val recordLen = ((header[3].toInt() and 0xFF) shl 8) or (header[4].toInt() and 0xFF)
        if (recordLen <= 0 || recordLen > 16_384) {
            return out.toByteArray()
        }
        val body = ByteArray(recordLen)
        var bodyRead = 0
        while (bodyRead < recordLen) {
            val n = input.read(body, bodyRead, recordLen - bodyRead)
            if (n <= 0) break
            bodyRead += n
        }
        if (bodyRead > 0) out.write(body, 0, bodyRead)
        return out.toByteArray()
    }

    internal fun extractTlsSni(record: ByteArray): String? {
        if (record.size < 48) return null
        if ((record[0].toInt() and 0xFF) != 0x16) return null // Handshake
        if ((record[5].toInt() and 0xFF) != 0x01) return null // ClientHello
        var pos = 5 + 4 + 2 + 32 // record hdr + handshake hdr + version + random
        if (pos >= record.size) return null
        val sessionIdLen = record[pos].toInt() and 0xFF
        pos += 1 + sessionIdLen
        if (pos + 2 > record.size) return null
        val cipherSuitesLen = ((record[pos].toInt() and 0xFF) shl 8) or (record[pos + 1].toInt() and 0xFF)
        pos += 2 + cipherSuitesLen
        if (pos >= record.size) return null
        val compMethodsLen = record[pos].toInt() and 0xFF
        pos += 1 + compMethodsLen
        if (pos + 2 > record.size) return null
        val extensionsLen = ((record[pos].toInt() and 0xFF) shl 8) or (record[pos + 1].toInt() and 0xFF)
        pos += 2
        val end = minOf(record.size, pos + extensionsLen)
        while (pos + 4 <= end) {
            val extType = ((record[pos].toInt() and 0xFF) shl 8) or (record[pos + 1].toInt() and 0xFF)
            val extLen = ((record[pos + 2].toInt() and 0xFF) shl 8) or (record[pos + 3].toInt() and 0xFF)
            pos += 4
            if (pos + extLen > end) break
            if (extType == 0x0000 && extLen >= 5) {
                var sniPos = pos + 2 // skip server_name_list length
                val sniEnd = pos + extLen
                while (sniPos + 3 <= sniEnd) {
                    val nameType = record[sniPos].toInt() and 0xFF
                    val nameLen = ((record[sniPos + 1].toInt() and 0xFF) shl 8) or (record[sniPos + 2].toInt() and 0xFF)
                    sniPos += 3
                    if (sniPos + nameLen > sniEnd) break
                    if (nameType == 0 && nameLen > 0) {
                        return String(record, sniPos, nameLen, Charsets.US_ASCII).trim()
                    }
                    sniPos += nameLen
                }
            }
            pos += extLen
        }
        return null
    }

    internal fun isAllowedUpstreamHost(host: String?): Boolean {
        val h = host?.trim()?.lowercase() ?: return false
        if (h.isEmpty()) return false
        return ALLOWED_UPSTREAM_SUFFIXES.any { h.endsWith(it) } ||
            PeerAddressValidator.validIpv4(h) != null
    }

    internal fun isAllowedClientIp(clientIp: String, manualPeerIp: String?, localVlanIp: String?): Boolean {
        if (localVlanIp != null && clientIp == localVlanIp) return false
        if (manualPeerIp != null && clientIp == manualPeerIp) return true
        val parts = clientIp.split('.').mapNotNull { it.toIntOrNull() }
        if (parts.size != 4) return false
        val isPrivateVlan = parts[0] == 10 ||
            (parts[0] == 100 && parts[1] in 64..127) ||
            (parts[0] == 172 && parts[1] in 16..31)
        if (!isPrivateVlan) return false
        if (localVlanIp != null) {
            return clientIp.substringBeforeLast('.') == localVlanIp.substringBeforeLast('.')
        }
        return true
    }

    fun probeAsync(peerIp: String, port: Int, onResult: ((Boolean) -> Unit)? = null) {
        val key = "$peerIp:$port"
        val now = System.currentTimeMillis()
        val cached = probeCache[key]
        if (cached != null && now - cached.timestampMs < 3_000L) {
            runCatching { onResult?.invoke(cached.reachable) }
            return
        }
        if (!probingKeys.add(key)) return
        executor.execute {
            val ok = try {
                probeSync(peerIp, port).also {
                    probeCache[key] = ProbeResult(it, System.currentTimeMillis())
                }
            } finally {
                probingKeys.remove(key)
            }
            runCatching { onResult?.invoke(ok) }
        }
    }

    fun isPeerRelayReachable(peerIp: String, port: Int): Boolean {
        val key = "$peerIp:$port"
        val now = System.currentTimeMillis()
        val cached = probeCache[key]
        if (cached != null) {
            val ttl = if (cached.reachable) 10_000L else 3_000L
            if (now - cached.timestampMs < ttl) {
                return cached.reachable
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            probeAsync(peerIp, port)
            return cached?.reachable ?: false
        }
        val ok = probeSync(peerIp, port)
        probeCache[key] = ProbeResult(ok, now)
        return ok
    }

    private fun probeSync(peerIp: String, port: Int): Boolean = try {
        Socket().use { s ->
            s.connect(InetSocketAddress(peerIp, port), 1_000)
            true
        }
    } catch (_: Throwable) {
        false
    }
}
