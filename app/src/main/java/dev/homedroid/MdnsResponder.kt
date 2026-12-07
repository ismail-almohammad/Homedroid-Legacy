package dev.homedroid

import android.content.Context
import android.net.wifi.WifiManager
import java.net.DatagramPacket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.NetworkInterface
import java.net.SocketTimeoutException

/**
 * Lightweight RFC 6762 mDNS responder advertising a fixed `.local` hostname (default
 * `smarthome.local`) for the phone's live Wi-Fi IPv4 address.
 *
 * Automatically survives reboots and DHCP IP changes: if Wi-Fi is still connecting at boot,
 * the loop waits for a LAN IPv4 address, joins `224.0.0.251:5353` on that interface, and
 * announces `smarthome.local` without requiring any router or client configuration.
 */
class MdnsResponder(private val ctx: Context) {
    @Volatile private var running = false
    @Volatile private var socket: MulticastSocket? = null
    private var thread: Thread? = null
    private var lock: WifiManager.MulticastLock? = null
    @Volatile private var lastFqdn: String? = null
    @Volatile private var lastIp: ByteArray? = null

    fun start() {
        val fqdn = MdnsCore.fqdn(Config(ctx).mdnsHostname) ?: return
        if (running) return
        running = true
        lastFqdn = fqdn
        runCatching {
            lock = ctx.applicationContext.getSystemService(WifiManager::class.java)
                ?.createMulticastLock("homedroid:mdns")
                ?.apply { setReferenceCounted(false); acquire() }
        }
        thread = Thread({ runLoop() }, "homedroid-mdns").apply {
            isDaemon = true
            start()
        }
    }

    fun stop() {
        running = false
        val fqdn = lastFqdn
        val ip = lastIp
        val s = socket
        if (fqdn != null && ip != null && s != null && !s.isClosed) {
            runCatching {
                val bye = MdnsCore.buildGoodbye(fqdn, ip)
                val dest = InetAddress.getByName(MdnsCore.MDNS_GROUP)
                s.send(DatagramPacket(bye, bye.size, dest, MdnsCore.MDNS_PORT))
            }
        }
        runCatching { s?.close() }
        socket = null
        thread?.interrupt()
        thread = null
        runCatching { if (lock?.isHeld == true) lock?.release() }
        lock = null
    }

    fun restart() {
        stop()
        start()
    }

    private fun runLoop() {
        val group = InetAddress.getByName(MdnsCore.MDNS_GROUP)
        val groupAddr = InetSocketAddress(group, MdnsCore.MDNS_PORT)
        val buf = ByteArray(1500)
        var currentIfName: String? = null
        var currentIfIndex = -1
        var lastAnnounceMs = 0L

        while (running) {
            val fqdn = MdnsCore.fqdn(Config(ctx).mdnsHostname)
            if (fqdn == null) {
                sleepQuietly(5000)
                continue
            }
            lastFqdn = fqdn
            val lan = findLanInterface()
            if (lan == null) {
                closeSocket()
                currentIfName = null
                currentIfIndex = -1
                lastIp = null
                sleepQuietly(3000)
                continue
            }
            val (nif, ipv4) = lan
            val ipChanged = lastIp == null || !lastIp!!.contentEquals(ipv4)
            val ifChanged = currentIfName != nif.name || currentIfIndex != nif.index || socket == null || socket?.isClosed == true

            if (ifChanged) {
                closeSocket()
                val s = try {
                    MulticastSocket(null).apply {
                        reuseAddress = true
                        bind(InetSocketAddress(MdnsCore.MDNS_PORT))
                        timeToLive = 255
                        soTimeout = 4000
                        networkInterface = nif
                        joinGroup(groupAddr, nif)
                        // Also join IPv6 mDNS multicast (ff02::fb) so dual-stack LAN clients querying
                        // over IPv6 receive our IPv4 A record immediately.
                        runCatching {
                            val group6 = InetSocketAddress(InetAddress.getByName("ff02::fb"), MdnsCore.MDNS_PORT)
                            joinGroup(group6, nif)
                        }
                    }
                } catch (_: Exception) {
                    sleepQuietly(5000)
                    continue
                }
                socket = s
                currentIfName = nif.name
                currentIfIndex = nif.index
            }

            if (ipChanged || ifChanged) {
                lastIp = ipv4
                val s = socket ?: continue
                // RFC 6762 §8.3: unsolicited startup announcements so LAN caches update immediately.
                announce(s, group, fqdn, ipv4)
                lastAnnounceMs = System.currentTimeMillis()
                sleepQuietly(1000)
                if (running) announce(s, group, fqdn, ipv4)
            } else if (System.currentTimeMillis() - lastAnnounceMs >= 25_000L) {
                // Periodic refresh every 25s keeps Windows/macOS/iOS mDNS caches warm without traffic overhead.
                socket?.let { announce(it, group, fqdn, ipv4) }
                lastAnnounceMs = System.currentTimeMillis()
            }

            val s = socket ?: continue
            val pkt = DatagramPacket(buf, buf.size)
            try {
                s.receive(pkt)
            } catch (_: SocketTimeoutException) {
                continue
            } catch (_: Exception) {
                if (!running) break
                closeSocket()
                currentIfName = null
                currentIfIndex = -1
                sleepQuietly(2000)
                continue
            }

            val match = MdnsCore.matchQuery(pkt.data, pkt.length, fqdn) ?: continue
            val liveIp = findLanInterface()?.second ?: ipv4
            lastIp = liveIp
            if (match.qtype == MdnsCore.TYPE_AAAA) {
                // Answer AAAA queries immediately (NODATA + IPv4 A) so dual-stack browsers never wait 5s.
                if (match.unicast || pkt.port != MdnsCore.MDNS_PORT) {
                    runCatching {
                        val noData = MdnsCore.buildNoDataResponse(match.txId)
                        s.send(DatagramPacket(noData, noData.size, pkt.address, pkt.port))
                    }
                }
                announce(s, group, fqdn, liveIp)
                continue
            }
            // Always send standard multicast reply on 224.0.0.251:5353.
            announce(s, group, fqdn, liveIp)
            // Also reply unicast when QU bit is set or query came from a non-5353 port (Windows/legacy resolvers).
            if (match.unicast || pkt.port != MdnsCore.MDNS_PORT) {
                runCatching {
                    val uni = MdnsCore.buildAResponse(
                        fqdn = fqdn,
                        ipv4 = liveIp,
                        ttlSeconds = MdnsCore.DEFAULT_TTL_SECONDS,
                        txId = match.txId,
                        cacheFlush = false,
                    )
                    s.send(DatagramPacket(uni, uni.size, pkt.address, pkt.port))
                }
            }
        }
        closeSocket()
    }

    private fun announce(s: MulticastSocket, group: InetAddress, fqdn: String, ipv4: ByteArray) {
        runCatching {
            val resp = MdnsCore.buildAResponse(fqdn, ipv4, MdnsCore.DEFAULT_TTL_SECONDS, txId = 0, cacheFlush = true)
            s.send(DatagramPacket(resp, resp.size, group, MdnsCore.MDNS_PORT))
        }
    }

    private fun closeSocket() {
        runCatching { socket?.close() }
        socket = null
    }

    private fun sleepQuietly(ms: Long) {
        try { Thread.sleep(ms) } catch (_: InterruptedException) {}
    }

    /** Picks the primary Wi-Fi / LAN IPv4 interface (preferring wlan* over mobile/VPN interfaces). */
    private fun findLanInterface(): Pair<NetworkInterface, ByteArray>? {
        val candidates = mutableListOf<Triple<Int, NetworkInterface, ByteArray>>()
        val ifaces = runCatching { NetworkInterface.getNetworkInterfaces() }.getOrNull() ?: return null
        while (ifaces.hasMoreElements()) {
            val nif = ifaces.nextElement()
            val up = runCatching { nif.isUp && !nif.isLoopback && nif.supportsMulticast() }.getOrDefault(false)
            if (!up) continue
            val name = nif.name.orEmpty()
            // Skip cellular data and tunnel interfaces.
            if (name.startsWith("rmnet") || name.startsWith("ccmni") || name.startsWith("tun") || name.startsWith("p2p")) continue
            val addrs = nif.inetAddresses
            while (addrs.hasMoreElements()) {
                val addr = addrs.nextElement()
                if (addr is Inet4Address && !addr.isLoopbackAddress && !addr.isLinkLocalAddress) {
                    val priority = when {
                        name.startsWith("wlan") -> 0
                        name.startsWith("eth") || name.startsWith("en") -> 1
                        else -> 2
                    }
                    candidates += Triple(priority, nif, addr.address)
                }
            }
        }
        return candidates.minByOrNull { it.first }?.let { it.second to it.third }
    }
}
