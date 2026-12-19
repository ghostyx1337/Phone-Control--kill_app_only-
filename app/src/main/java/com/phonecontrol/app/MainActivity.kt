package com.phonecontrol.app

import android.annotation.SuppressLint
import android.app.Activity
import android.hardware.biometrics.BiometricManager
import android.hardware.biometrics.BiometricPrompt
import android.os.Build
import android.os.Bundle
import android.os.CancellationSignal
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import android.util.Base64
import android.webkit.JavascriptInterface
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import org.json.JSONObject
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

class MainActivity : Activity() {

    private lateinit var web: WebView
    private val prefs by lazy { getSharedPreferences("bio", MODE_PRIVATE) }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val bg = 0xFF07080D.toInt()
        window.statusBarColor = bg
        window.navigationBarColor = bg

        web = WebView(this)
        web.setBackgroundColor(bg)
        setContentView(web)

        web.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true          // remembers the PC address
            allowFileAccess = true
            mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
            mediaPlaybackRequiresUserGesture = false
        }
        web.webViewClient = WebViewClient()
        web.addJavascriptInterface(BioBridge(), "Bio")
        val auth = DeviceAuth(this)
        web.addJavascriptInterface(auth, "Dev")
        web.addJavascriptInterface(Discovery(this, auth) { json ->
            web.post { web.evaluateJavascript("window.onFound && window.onFound(" + JSONObject.quote(json) + ")", null) }
        }, "Net")

        if (savedInstanceState == null) {
            web.loadUrl("file:///android_asset/index.html")
        } else {
            web.restoreState(savedInstanceState)
        }
    }

    // ---------------------------------------------------------------- fingerprint
    // The PIN is encrypted with an Android Keystore key that can only be used
    // after a fingerprint check. Nothing is stored in plain text.
    inner class BioBridge {
        @JavascriptInterface
        fun available(): Boolean = canBio()

        @JavascriptInterface
        fun hasSaved(): Boolean = prefs.contains("ct") && prefs.contains("iv")

        @JavascriptInterface
        fun save(pin: String) {
            runOnUiThread { startSave(pin) }
        }

        @JavascriptInterface
        fun unlock() {
            runOnUiThread { startUnlock() }
        }

        @JavascriptInterface
        fun forget() {
            wipe()
        }
    }

    private val keyAlias = "pc_control_pin_key"

    private fun js(code: String) {
        web.post { web.evaluateJavascript(code, null) }
    }

    private fun canBio(): Boolean {
        val bm = getSystemService(BiometricManager::class.java) ?: return false
        val r = if (Build.VERSION.SDK_INT >= 30)
            bm.canAuthenticate(BiometricManager.Authenticators.BIOMETRIC_STRONG)
        else
            bm.canAuthenticate()
        return r == BiometricManager.BIOMETRIC_SUCCESS
    }

    private fun makeKey(): SecretKey {
        val kg = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        kg.init(
            KeyGenParameterSpec.Builder(
                keyAlias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .setUserAuthenticationRequired(true)
                .build()
        )
        return kg.generateKey()
    }

    private fun getKey(): SecretKey? {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        return ks.getKey(keyAlias, null) as? SecretKey
    }

    private fun wipe() {
        try {
            KeyStore.getInstance("AndroidKeyStore").apply { load(null); deleteEntry(keyAlias) }
        } catch (_: Exception) {
        }
        prefs.edit().clear().apply()
    }

    private fun prompt(cipher: Cipher, subtitle: String, onOk: (Cipher) -> Unit) {
        val exec = mainExecutor
        val p = BiometricPrompt.Builder(this)
            .setTitle("PC Control")
            .setSubtitle(subtitle)
            .setNegativeButton("Cancel", exec) { _, _ -> }
            .build()
        p.authenticate(
            BiometricPrompt.CryptoObject(cipher),
            CancellationSignal(),
            exec,
            object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                    try {
                        onOk(result.cryptoObject!!.cipher)
                    } catch (e: Exception) {
                        js("window.onBioFail('Fingerprint error')")
                    }
                }

                override fun onAuthenticationError(errorCode: Int, errString: CharSequence?) {
                    js("window.onBioFail('')")   // cancelled or locked out
                }
            }
        )
    }

    private fun startSave(pin: String) {
        if (!canBio()) {
            js("window.onBioSaved(false)")
            return
        }
        try {
            wipe()
            val key = makeKey()
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.ENCRYPT_MODE, key)
            prompt(c, "Confirm to turn on fingerprint unlock") { cipher ->
                val ct = cipher.doFinal(pin.toByteArray(Charsets.UTF_8))
                prefs.edit()
                    .putString("iv", Base64.encodeToString(cipher.iv, Base64.NO_WRAP))
                    .putString("ct", Base64.encodeToString(ct, Base64.NO_WRAP))
                    .apply()
                js("window.onBioSaved(true)")
            }
        } catch (e: Exception) {
            wipe()
            js("window.onBioSaved(false)")
        }
    }

    private fun startUnlock() {
        val ivS = prefs.getString("iv", null)
        val ctS = prefs.getString("ct", null)
        if (ivS == null || ctS == null) {
            js("window.onBioFail('')")
            return
        }
        try {
            val key = getKey()
            if (key == null) {
                wipe()
                js("window.onBioFail('Fingerprints changed - enter your PIN')")
                return
            }
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, Base64.decode(ivS, Base64.NO_WRAP)))
            prompt(c, "Unlock PC Control") { cipher ->
                val pin = String(cipher.doFinal(Base64.decode(ctS, Base64.NO_WRAP)), Charsets.UTF_8)
                js("window.onBioPin(" + JSONObject.quote(pin) + ")")
            }
        } catch (e: KeyPermanentlyInvalidatedException) {
            wipe()
            js("window.onBioFail('Fingerprints changed - enter your PIN')")
        } catch (e: Exception) {
            js("window.onBioFail('Fingerprint error')")
        }
    }

    // ---------------------------------------------------------------- lifecycle
    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        web.saveState(outState)
    }

    override fun onPause() {
        super.onPause()
        web.onPause()
    }

    override fun onResume() {
        super.onResume()
        web.onResume()
    }

    override fun onDestroy() {
        web.destroy()
        super.onDestroy()
    }
}
