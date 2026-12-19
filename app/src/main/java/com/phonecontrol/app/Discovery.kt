package com.phonecontrol.app

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.webkit.JavascriptInterface
import org.json.JSONArray
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.security.SecureRandom

/**
 * Finds the PC on the local network: sends a small UDP broadcast and the PC (phone_control.py)
 * answers with its name and port. If this phone is paired, only an answer signed with the shared
 * key is accepted, so a different PC can never be picked by mistake.
 * Exposed to the page as "Net"; the result comes back through window.onFound(json).
 */
class Discovery(
    private val ctx: Context,
    private val auth: DeviceAuth,
    private val onResult: (String) -> Unit
) {
    @Volatile
    private var running = false

    @JavascriptInterface
    fun start() {
        if (running) return
        running = true
        Thread {
            val out = try {
                search()
            } catch (e: Exception) {
                "[]"
            }
            running = false
            onResult(out)
        }.start()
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

            for (net in cm.allNetworks) {
                val caps = cm.getNetworkCapabilities(net) ?: continue
                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) ||
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
                ) continue
                val lp = cm.getLinkProperties(net) ?: continue
                val targets = ArrayList<InetAddress>()
                for (la in lp.linkAddresses) {
                    val a = la.address
                    if (a is Inet4Address) targets.add(broadcast(a, la.prefixLength))
                }
                if (targets.isEmpty()) continue
                targets.add(InetAddress.getByName("255.255.255.255"))

                val sock = DatagramSocket()
                try {
                    net.bindSocket(sock)
                    sock.broadcast = true
                    sock.soTimeout = 300
                    val end = System.currentTimeMillis() + 1500
                    var next = 0L
                    while (System.currentTimeMillis() < end) {
                        if (System.currentTimeMillis() >= next) {
                            for (t in targets) {
                                try {
                                    sock.send(DatagramPacket(req, req.size, t, PORT))
                                } catch (_: Exception) {
                                }
                            }
                            next = System.currentTimeMillis() + 600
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
                            found[ip] = JSONObject().put("ip", ip).put("port", port)
                                .put("name", name).put("verified", verified)
                        } catch (_: SocketTimeoutException) {
                        } catch (_: Exception) {
                        }
                    }
                } finally {
                    sock.close()
                }
            }
            val arr = JSONArray()
            for (v in found.values) arr.put(v)
            return arr.toString()
        } finally {
            lock?.release()
        }
    }

    private fun broadcast(a: Inet4Address, prefix: Int): InetAddress {
        val ip = ByteBuffer.wrap(a.address).int
        val mask = if (prefix <= 0) 0 else (-1 shl (32 - prefix))
        val b = ip or mask.inv()
        return InetAddress.getByAddress(ByteBuffer.allocate(4).putInt(b).array())
    }

    companion object {
        const val PORT = 45454
    }
}
