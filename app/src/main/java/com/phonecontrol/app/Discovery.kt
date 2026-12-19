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
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.SocketTimeoutException
import java.net.URL
import java.nio.ByteBuffer
import java.security.SecureRandom
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Finds the PC. Three independent ways, all at once, so one blocked path does not matter:
 *  1. the phone broadcasts "where is the PC?" on EVERY network interface (Wi-Fi, Ethernet, USB tethering),
 *  2. the PC announces itself with outgoing broadcasts (works even if the PC's firewall blocks incoming UDP),
 *  3. if still nothing: ask every address of the local subnet over HTTP (/whoami).
 * If this phone is paired, only answers signed with the shared key are accepted.
 * Exposed to the page as "Net"; the result comes back through window.onFound(json).
 */
class Discovery(
    private val ctx: Context,
    private val auth: DeviceAuth,
    private val onResult: (String) -> Unit
) {
    @Volatile
    private var running = false

    private val prefs = ctx.getSharedPreferences("disc", Context.MODE_PRIVATE)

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
                    if (a is Inet4Address) {
                        val prefix = ia.networkPrefixLength.toInt()
                        out.add(Cand(ni.name, a, ia.broadcast ?: broadcast(a, prefix), prefix))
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

            val threads = ArrayList<Thread>()
            for (c in cands) {
                threads.add(Thread {
                    try {
                        probe(cm, c, req, nonce, paired, found)
                    } catch (_: Exception) {
                    }
                })
            }
            threads.add(Thread {
                try {
                    listenAnnouncements(paired, found, 4200)
                } catch (_: Exception) {
                }
            })
            threads.forEach { it.start() }
            threads.forEach { it.join() }

            if (synchronized(found) { found.isEmpty() }) {
                try {
                    tcpSweep(cands, nonce, paired, found)
                } catch (_: Exception) {
                }
            }

            val arr = JSONArray()
            synchronized(found) {
                for (v in found.values) arr.put(v)
                found.values.firstOrNull()?.let { prefs.edit().putInt("port", it.optInt("port", 8000)).apply() }
            }
            val tried = cands.joinToString(", ") { it.name + " " + it.local.hostAddress + "/" + it.prefix }
            return JSONObject().put("list", arr)
                .put("tried", if (tried.isEmpty()) "no network found" else tried).toString()
        } finally {
            lock?.release()
        }
    }

    // ------------------------------------------------------------ 1. phone asks (broadcast)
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
            val end = System.currentTimeMillis() + 3500
            var nextBroadcast = 0L
            var firstAt = 0L
            while (System.currentTimeMillis() < end) {
                val now = System.currentTimeMillis()
                if (firstAt != 0L && now - firstAt > 900) break
                if (now >= nextBroadcast) {
                    send(sock, req, c.bcast)
                    send(sock, req, InetAddress.getByName("255.255.255.255"))
                    nextBroadcast = now + 700
                }
                try {
                    val buf = ByteArray(1024)
                    val pk = DatagramPacket(buf, buf.size)
                    sock.receive(pk)
                    val j = JSONObject(String(pk.data, 0, pk.length, Charsets.UTF_8))
                    if (accept(j, pk.address.hostAddress, nonce, paired, found) && firstAt == 0L) {
                        firstAt = System.currentTimeMillis()
                    }
                } catch (_: SocketTimeoutException) {
                } catch (_: Exception) {
                }
            }
        } finally {
            sock.close()
        }
    }

    // ------------------------------------------------------------ 2. PC announces itself
    private fun listenAnnouncements(paired: Boolean, found: LinkedHashMap<String, JSONObject>, ms: Long) {
        val sock = DatagramSocket(null)
        try {
            sock.reuseAddress = true
            sock.bind(InetSocketAddress(ANN_PORT))
            sock.soTimeout = 300
            val end = System.currentTimeMillis() + ms
            while (System.currentTimeMillis() < end) {
                try {
                    val buf = ByteArray(2048)
                    val pk = DatagramPacket(buf, buf.size)
                    sock.receive(pk)
                    val j = JSONObject(String(pk.data, 0, pk.length, Charsets.UTF_8))
                    if (j.optString("t") != "pcctl-ann") continue
                    val name = j.optString("name")
                    val port = j.optInt("port", 8000)
                    var verified = false
                    if (paired) {
                        val sig = j.optJSONObject("sigs")?.optString(auth.devId(), "") ?: ""
                        if (sig.isEmpty() || !auth.verifyAnn(name, port, sig)) continue
                        verified = true
                    }
                    val ip = pk.address.hostAddress ?: continue
                    synchronized(found) {
                        found[ip] = JSONObject().put("ip", ip).put("port", port)
                            .put("name", name).put("verified", verified)
                    }
                } catch (_: SocketTimeoutException) {
                } catch (_: Exception) {
                }
            }
        } finally {
            sock.close()
        }
    }

    // ------------------------------------------------------------ 3. ask every address over HTTP
    private fun tcpSweep(
        cands: List<Cand>, nonce: String, paired: Boolean, found: LinkedHashMap<String, JSONObject>
    ) {
        val ports = linkedSetOf(8000, prefs.getInt("port", 8000))
        val tasks = ArrayList<Callable<Unit>>()
        for (c in cands) {
            if (c.prefix < 23 || c.prefix > 30) continue
            val ip = ByteBuffer.wrap(c.local.address).int
            val mask = -1 shl (32 - c.prefix)
            val network = ip and mask
            val last = network or mask.inv()
            var h = network + 1
            while (h < last) {
                if (h != ip) {
                    val host = InetAddress.getByAddress(ByteBuffer.allocate(4).putInt(h).array()).hostAddress ?: ""
                    for (p in ports) tasks.add(Callable { whoami(host, p, nonce, paired, found) })
                }
                h++
            }
        }
        if (tasks.isEmpty()) return
        val pool = Executors.newFixedThreadPool(48)
        try {
            pool.invokeAll(tasks, 7, TimeUnit.SECONDS)
        } finally {
            pool.shutdownNow()
        }
    }

    private fun whoami(host: String, port: Int, nonce: String, paired: Boolean, found: LinkedHashMap<String, JSONObject>) {
        try {
            val url = URL("http://$host:$port/whoami?dev=${auth.devId()}&n=$nonce")
            val con = url.openConnection() as HttpURLConnection
            con.connectTimeout = 250
            con.readTimeout = 800
            if (con.responseCode != 200) return
            val txt = con.inputStream.bufferedReader().readText()
            accept(JSONObject(txt), host, nonce, paired, found)
        } catch (_: Exception) {
        }
    }

    // ------------------------------------------------------------ shared
    /** A "pcctl" answer (broadcast reply or /whoami). Returns true if it was accepted. */
    private fun accept(
        j: JSONObject, ip: String?, nonce: String, paired: Boolean, found: LinkedHashMap<String, JSONObject>
    ): Boolean {
        if (ip == null || j.optString("t") != "pcctl") return false
        val name = j.optString("name")
        val port = j.optInt("port", 8000)
        val sig = j.optString("sig", "")
        var verified = false
        if (paired) {
            if (sig.isEmpty() || !auth.verifyDisc(nonce, name, port, sig)) return false
            verified = true
        }
        synchronized(found) {
            found[ip] = JSONObject().put("ip", ip).put("port", port).put("name", name).put("verified", verified)
        }
        return true
    }

    private fun send(sock: DatagramSocket, data: ByteArray, to: InetAddress) {
        try {
            sock.send(DatagramPacket(data, data.size, to, PORT))
        } catch (_: Exception) {
        }
    }

    private fun broadcast(a: Inet4Address, prefix: Int): InetAddress {
        val ip = ByteBuffer.wrap(a.address).int
        val mask = if (prefix <= 0) 0 else (-1 shl (32 - prefix))
        return InetAddress.getByAddress(ByteBuffer.allocate(4).putInt(ip or mask.inv()).array())
    }

    companion object {
        const val PORT = 45454
        const val ANN_PORT = 45455
    }
}
