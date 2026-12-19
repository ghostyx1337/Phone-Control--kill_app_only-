package com.phonecontrol.app

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.wifi.WifiManager
import android.webkit.JavascriptInterface
import org.json.JSONArray
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.security.SecureRandom

/**
 * Finds the PC: sends a small UDP broadcast on EVERY network interface of the phone (Wi-Fi,
 * Ethernet and the USB-tethering link) and the PC (phone_control.py) answers with its name and port.
 * If nobody answers the broadcast, it also tries every address of the local subnet directly.
 * If this phone is paired, only an answer signed with the shared key is accepted.
 * Exposed to the page as "Net"; the result comes back through window.onFound(json).
 */
class Discovery(
    private val ctx: Context,
    private val auth: DeviceAuth,
    private val onResult: (String) -> Unit
) {
    @Volatile
    private var running = false

    private class Cand(val name: String, val local: Inet4Address, val bcast: InetAddress, val prefix: Int)

    @JavascriptInterface
    fun start() {
        if (running) return
        running = true
        Thread {
            val out = try {
                search()
            } catch (e: Exception) {
                JSONObject().put("list", JSONArray()).put("tried", "error: " + e.message).toString()
            }
            running = false
            onResult(out)
        }.start()
    }

    private fun candidates(): List<Cand> {
        val out = ArrayList<Cand>()
        val all = NetworkInterface.getNetworkInterfaces() ?: return out
        for (ni in all) {
            try {
                if (!ni.isUp || ni.isLoopback) continue
                val n = ni.name.lowercase()
                // mobile data and VPN tunnels never lead to the PC
                if (n.startsWith("rmnet") || n.startsWith("ccmni") || n.startsWith("tun") ||
                    n.startsWith("dummy") || n.startsWith("v4-") || n.startsWith("clat")
                ) continue
                for (ia in ni.interfaceAddresses) {
                    val a = ia.address
                    val b = ia.broadcast
                    if (a is Inet4Address && b != null) {
                        out.add(Cand(ni.name, a, b, ia.networkPrefixLength.toInt()))
                    }
                }
            } catch (_: Exception) {
            }
        }
        return out
    }

    private fun search(): String {
        val wifi = ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        val lock = wifi?.createMulticastLock("pc_control_discovery")
        lock?.setReferenceCounted(false)
        lock?.acquire()
        try {
            val cm = ctx.getSystemService(ConnectivityManager::class.java)
            val nonceBytes = ByteArray(8)
            SecureRandom().nextBytes(nonceBytes)
            val nonce = nonceBytes.joinToString("") { "%02x".format(it) }
            val req = JSONObject().put("t", "pcctl?").put("dev", auth.devId()).put("n", nonce)
                .toString().toByteArray(Charsets.UTF_8)
            val paired = auth.isPaired()
            val found = LinkedHashMap<String, JSONObject>()
            val cands = candidates()

            val threads = cands.map { c ->
                Thread {
                    try {
                        probe(cm, c, req, nonce, paired, found)
                    } catch (_: Exception) {
                    }
                }.also { it.start() }
            }
            threads.forEach { it.join() }

            val arr = JSONArray()
            synchronized(found) { for (v in found.values) arr.put(v) }
            val tried = cands.joinToString(", ") { it.name + " " + it.local.hostAddress + "/" + it.prefix }
            return JSONObject().put("list", arr).put("tried", if (tried.isEmpty()) "no network found" else tried).toString()
        } finally {
            lock?.release()
        }
    }

    private fun probe(
        cm: ConnectivityManager, c: Cand, req: ByteArray, nonce: String, paired: Boolean,
        found: LinkedHashMap<String, JSONObject>
    ) {
        // Wi-Fi networks are known to Android: bind to them. The USB-tether link is not, so bind to its address.
        val net: Network? = cm.allNetworks.firstOrNull { n ->
            cm.getLinkProperties(n)?.linkAddresses?.any { it.address == c.local } == true
        }
        val sock: DatagramSocket
        if (net != null) {
            sock = DatagramSocket()
            net.bindSocket(sock)
        } else {
            sock = DatagramSocket(InetSocketAddress(c.local, 0))
        }
        try {
            sock.broadcast = true
            sock.soTimeout = 250
            val begin = System.currentTimeMillis()
            val end = begin + 3500
            var nextBroadcast = 0L
            var swept = false
            var firstAt = 0L
            while (System.currentTimeMillis() < end) {
                val now = System.currentTimeMillis()
                if (firstAt != 0L && now - firstAt > 900) break
                if (now >= nextBroadcast) {
                    send(sock, req, c.bcast)
                    send(sock, req, InetAddress.getByName("255.255.255.255"))
                    nextBroadcast = now + 700
                }
                // nobody answered the broadcast: ask every address of the subnet directly
                val none = synchronized(found) { found.isEmpty() }
                if (!swept && none && now - begin > 1200) {
                    swept = true
                    sweep(sock, req, c)
                }
                try {
                    val buf = ByteArray(1024)
                    val pk = DatagramPacket(buf, buf.size)
                    sock.receive(pk)
                    val j = JSONObject(String(pk.data, 0, pk.length, Charsets.UTF_8))
                    if (j.optString("t") != "pcctl") continue
                    val name = j.optString("name")
                    val port = j.optInt("port", 8000)
                    val sig = j.optString("sig", "")
                    var verified = false
                    if (paired) {
                        if (sig.isEmpty() || !auth.verifyDisc(nonce, name, port, sig)) continue
                        verified = true
                    }
                    val ip = pk.address.hostAddress ?: continue
                    synchronized(found) {
                        found[ip] = JSONObject().put("ip", ip).put("port", port)
                            .put("name", name).put("verified", verified)
                    }
                    if (firstAt == 0L) firstAt = System.currentTimeMillis()   // keep listening briefly for other PCs
                } catch (_: SocketTimeoutException) {
                } catch (_: Exception) {
                }
            }
        } finally {
            sock.close()
        }
    }

    private fun send(sock: DatagramSocket, data: ByteArray, to: InetAddress) {
        try {
            sock.send(DatagramPacket(data, data.size, to, PORT))
        } catch (_: Exception) {
        }
    }

    private fun sweep(sock: DatagramSocket, data: ByteArray, c: Cand) {
        if (c.prefix < 22 || c.prefix > 30) return   // only small home-sized subnets
        val ip = ByteBuffer.wrap(c.local.address).int
        val mask = -1 shl (32 - c.prefix)
        val network = ip and mask
        val last = network or mask.inv()
        var h = network + 1
        while (h < last) {
            if (h != ip) {
                send(sock, data, InetAddress.getByAddress(ByteBuffer.allocate(4).putInt(h).array()))
            }
            h++
        }
    }

    companion object {
        const val PORT = 45454
    }
}
