package com.phonecontrol.app

import android.content.Context
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.webkit.JavascriptInterface
import org.json.JSONObject
import java.security.KeyStore
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.Mac
import javax.crypto.SecretKey
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * Device pairing. The phone and the PC share a secret key that is NEVER sent over the network:
 * both sides derive it from a one-time code that is shown on the PC. After that every request
 * is signed by the phone and every answer is signed by the PC, so each side proves it is the
 * paired device. The key is stored encrypted with an Android Keystore key.
 * Exposed to the page as "Dev".
 */
class DeviceAuth(ctx: Context) {

    private val prefs = ctx.getSharedPreferences("dev", Context.MODE_PRIVATE)
    private val alias = "pc_control_device_key"

    private class Pending(val dev: String, val ns: String, val np: String, val kc: ByteArray)

    private var pending: Pending? = null

    @JavascriptInterface
    fun devId(): String {
        val old = prefs.getString("id", null)
        if (old != null) return old
        val id = randomHex(16)
        prefs.edit().putString("id", id).apply()
        return id
    }

    @JavascriptInterface
    fun name(): String = (Build.MANUFACTURER + " " + Build.MODEL).trim()

    @JavascriptInterface
    fun isPaired(): Boolean = prefs.contains("k_ct") && prefs.contains("k_iv")

    /** Step 1: prove to the PC that we know the code (without sending it). */
    @JavascriptInterface
    fun pairProof(dev: String, code: String, ns: String): String {
        val clean = code.uppercase().filter { it.isLetterOrDigit() }
        val kc = pbkdf2(clean, "pc-pair|$dev|$ns")
        val np = randomHex(16)
        pending = Pending(dev, ns, np, kc)
        return JSONObject().put("np", np).put("proof", hmacHex(kc, "phone|$dev|$ns|$np")).toString()
    }

    /** Step 2: check that the PC also knew the code, then keep the shared key. */
    @JavascriptInterface
    fun pairVerify(proofPc: String): Boolean {
        val p = pending ?: return false
        pending = null
        val expected = hmacHex(p.kc, "pc|${p.dev}|${p.ns}|${p.np}")
        if (!MessageDigest.isEqual(expected.toByteArray(), proofPc.toByteArray())) return false
        storeKey(hmac(p.kc, "key|${p.dev}|${p.ns}|${p.np}"))
        return true
    }

    @JavascriptInterface
    fun sign(ch: String, body: String): String {
        val k = loadKey() ?: return ""
        return hmacHex(k, "req|" + devId() + "|" + ch + "|" + body)
    }

    /** True only if the answer was signed with our shared key (i.e. it really is our PC). */
    @JavascriptInterface
    fun verify(ch: String, body: String, sig: String): Boolean {
        val k = loadKey() ?: return false
        val expected = hmacHex(k, "res|$ch|$body")
        return MessageDigest.isEqual(expected.toByteArray(), sig.toByteArray())
    }

    /** Used by Discovery (not exposed to the page): is this discovery answer signed by our paired PC? */
    fun verifyDisc(nonce: String, name: String, port: Int, sig: String): Boolean {
        val k = loadKey() ?: return false
        val expected = hmacHex(k, "disc|$nonce|$name|$port")
        return MessageDigest.isEqual(expected.toByteArray(), sig.toByteArray())
    }

    /** Used by Discovery (not exposed to the page): is this announcement signed by our paired PC? */
    fun verifyAnn(name: String, port: Int, sig: String): Boolean {
        val k = loadKey() ?: return false
        val expected = hmacHex(k, "ann|$name|$port")
        return MessageDigest.isEqual(expected.toByteArray(), sig.toByteArray())
    }

    @JavascriptInterface
    fun unpair() {
        prefs.edit().remove("k_iv").remove("k_ct").apply()
        try {
            KeyStore.getInstance("AndroidKeyStore").apply { load(null); deleteEntry(alias) }
        } catch (_: Exception) {
        }
    }

    // ------------------------------------------------------------ crypto helpers
    private fun randomHex(n: Int): String {
        val b = ByteArray(n)
        SecureRandom().nextBytes(b)
        return hex(b)
    }

    private fun hex(b: ByteArray): String = b.joinToString("") { "%02x".format(it) }

    private fun hmac(key: ByteArray, msg: String): ByteArray {
        val m = Mac.getInstance("HmacSHA256")
        m.init(SecretKeySpec(key, "HmacSHA256"))
        return m.doFinal(msg.toByteArray(Charsets.UTF_8))
    }

    private fun hmacHex(key: ByteArray, msg: String): String = hex(hmac(key, msg))

    private fun pbkdf2(code: String, salt: String): ByteArray {
        val f = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
        return f.generateSecret(PBEKeySpec(code.toCharArray(), salt.toByteArray(Charsets.UTF_8), 100000, 256)).encoded
    }

    private fun storeKey(k: ByteArray) {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        ks.deleteEntry(alias)
        val kg = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        kg.init(
            KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        val wrap = kg.generateKey()
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, wrap)
        prefs.edit()
            .putString("k_iv", Base64.encodeToString(c.iv, Base64.NO_WRAP))
            .putString("k_ct", Base64.encodeToString(c.doFinal(k), Base64.NO_WRAP))
            .apply()
    }

    private fun loadKey(): ByteArray? {
        val iv = prefs.getString("k_iv", null)
        val ct = prefs.getString("k_ct", null)
        if (iv == null || ct == null) return null
        return try {
            val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            val wrap = ks.getKey(alias, null) as? SecretKey
            if (wrap == null) {
                null
            } else {
                val c = Cipher.getInstance("AES/GCM/NoPadding")
                c.init(Cipher.DECRYPT_MODE, wrap, GCMParameterSpec(128, Base64.decode(iv, Base64.NO_WRAP)))
                c.doFinal(Base64.decode(ct, Base64.NO_WRAP))
            }
        } catch (e: Exception) {
            null
        }
    }
}
