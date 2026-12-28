package com.ammarabdulaziz.hop

import android.content.Context
import android.os.Build
import android.provider.Settings
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import org.json.JSONArray
import org.json.JSONObject
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.Socket
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.X509ExtendedTrustManager

const val MAC_PORT = 47811
const val PHONE_PORT = 47812

/** The Mac can't be reached right now. The item stays queued. */
class Unreachable(message: String = "Your Mac isn't reachable right now") : Exception(message)
/** The other side said no, or the item itself is bad. Retrying won't help. */
class Refused(message: String) : Exception(message)

data class Peer(val name: String, val fingerprint: String, val hosts: List<String>, val port: Int, val secret: String)

fun JSONArray?.strings(): List<String> = this?.let { a -> List(a.length()) { a.getString(it) } } ?: emptyList()
fun ByteArray.hex() = joinToString("") { "%02x".format(it) }
fun isTailscale(ip: String) = ip.split(".").mapNotNull { it.toIntOrNull() }.let { it.size == 4 && it[0] == 100 && it[1] in 64..127 }

class Store(ctx: Context) {
    private val prefs = ctx.applicationContext.getSharedPreferences("hop", Context.MODE_PRIVATE)
    var peer: Peer?
        get() = prefs.getString("peer", null)?.let { JSONObject(it) }?.let {
            Peer(it.getString("name"), it.getString("fp"), it.getJSONArray("hosts").strings(), it.getInt("port"), it.getString("secret"))
        }
        set(p) = prefs.edit().putString("peer", p?.let {
            JSONObject().put("name", it.name).put("fp", it.fingerprint).put("hosts", JSONArray(it.hosts)).put("port", it.port).put("secret", it.secret).toString()
        }).apply()
}

fun deviceName(ctx: Context): String = Settings.Global.getString(ctx.contentResolver, Settings.Global.DEVICE_NAME) ?: Build.MODEL

/** Addresses the Mac could use: LAN first, then Tailscale. Mobile data addresses are skipped. */
fun localHosts(): List<String> = NetworkInterface.getNetworkInterfaces().toList()
    .filter { it.isUp && !it.isLoopback && !it.name.startsWith("rmnet") && !it.name.startsWith("p2p") }
    .flatMap { it.inetAddresses.toList() }
    .filterIsInstance<Inet4Address>()
    .filter { it.isSiteLocalAddress || isTailscale(it.hostAddress!!) }
    .map { it.hostAddress!! }
    .sortedBy { isTailscale(it) }

/** This phone's TLS identity. The private key lives in the Android Keystore and can't be exported. */
object Identity {
    private const val ALIAS = "hop"
    private val keyStore: KeyStore by lazy {
        KeyStore.getInstance("AndroidKeyStore").apply {
            load(null)
            if (!containsAlias(ALIAS)) {
                KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore").run {
                    initialize(
                        KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_SIGN)
                            .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
                            .setDigests(KeyProperties.DIGEST_NONE, KeyProperties.DIGEST_SHA256, KeyProperties.DIGEST_SHA384, KeyProperties.DIGEST_SHA512)
                            .build()
                    )
                    generateKeyPair()
                }
            }
        }
    }

    /** TLS context that only trusts a peer whose certificate has the pinned fingerprint. */
    fun ssl(pinned: () -> String?): SSLContext {
        val km = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(keyStore, null) }
        val tm = object : X509ExtendedTrustManager() {
            private fun check(chain: Array<X509Certificate>?) {
                val fp = MessageDigest.getInstance("SHA-256").digest(chain!![0].encoded).hex()
                if (fp != pinned()) throw CertificateException("Not the paired Mac")
            }
            override fun checkClientTrusted(c: Array<X509Certificate>?, a: String?) = check(c)
            override fun checkServerTrusted(c: Array<X509Certificate>?, a: String?) = check(c)
            override fun checkClientTrusted(c: Array<X509Certificate>?, a: String?, s: Socket?) = check(c)
            override fun checkServerTrusted(c: Array<X509Certificate>?, a: String?, s: Socket?) = check(c)
            override fun checkClientTrusted(c: Array<X509Certificate>?, a: String?, e: SSLEngine?) = check(c)
            override fun checkServerTrusted(c: Array<X509Certificate>?, a: String?, e: SSLEngine?) = check(c)
            override fun getAcceptedIssuers() = emptyArray<X509Certificate>()
        }
        return SSLContext.getInstance("TLSv1.3").apply { init(km.keyManagers, arrayOf(tm), null) }
    }
}
