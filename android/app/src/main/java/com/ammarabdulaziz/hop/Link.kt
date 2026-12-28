package com.ammarabdulaziz.hop

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import org.json.JSONArray
import org.json.JSONObject
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutorCompletionService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.SSLSocket

/** Phone → Mac. Everything here blocks; call it off the main thread. */
class Link(private val ctx: Context) {
    private val store = Store(ctx)
    private val pool = Executors.newCachedThreadPool()

    fun hello() = session(null) { w ->
        w.send(JSONObject().put("type", "hello").put("name", deviceName(ctx)).put("hosts", JSONArray(localHosts())))
        remember(w.readOk())
    }

    /** Runs [body] with a connection to the Mac: any shared network first, then [direct] if given. */
    fun <T> session(direct: Direct?, body: (Wire) -> T): T {
        val peer = store.peer ?: throw Refused("Pair with your Mac first")
        reach(peer, search = direct?.isNear != true)?.use { return body(it) }
        if (direct?.isNear != true) throw Unreachable()
        val ip = direct.openLink()
        try {
            return (race(listOf(ip), peer.port, peer.fingerprint) ?: throw Unreachable()).use(body)
        } finally { direct.closeLink() }
    }

    /** Pairs using the QR code. Falls back to Bluetooth + Wi-Fi Direct if there's no shared network. */
    fun pair(code: Uri): Peer {
        val fp = code.getQueryParameter("f") ?: throw Refused("That isn't a Hop code")
        val secret = code.getQueryParameter("t") ?: throw Refused("That isn't a Hop code")
        val port = code.getQueryParameter("p")?.toIntOrNull() ?: MAC_PORT
        val hosts = code.getQueryParameter("h").orEmpty().split(",").filter { it.isNotEmpty() }
        fun talk(w: Wire): Peer {
            w.send(JSONObject().put("type", "pair").put("token", secret).put("name", deviceName(ctx)).put("hosts", JSONArray(localHosts())))
            val r = w.readOk()
            return Peer(r.getString("name"), fp, r.getJSONArray("hosts").strings(), port, secret).also { store.peer = it }
        }
        race(hosts, port, fp)?.use { return talk(it) }
        if (!canGoDirect(ctx)) throw Unreachable("Can't reach your Mac. Allow Nearby devices, or join the same Wi-Fi.")
        val direct = Direct(ctx, secret) {}
        direct.start()
        try {
            val ip = direct.openLink()
            try { return (race(listOf(ip), port, fp) ?: throw Unreachable()).use(::talk) } finally { direct.closeLink() }
        } finally { direct.stop() }
    }

    private fun remember(r: JSONObject) {
        val p = store.peer ?: return
        val hosts = r.optJSONArray("hosts").strings()
        if (hosts.isNotEmpty()) store.peer = p.copy(hosts = hosts, name = r.optString("name", p.name))
    }

    private fun reach(p: Peer, search: Boolean): Wire? = race(p.hosts, p.port, p.fingerprint, if (search) 6000 else 2500) ?: (if (search) discover() else null)?.let { race(listOf(it), p.port, p.fingerprint) }

    /** Tries every address at once and keeps the first that proves it's the paired Mac. */
    private fun race(hosts: List<String>, port: Int, fp: String, timeout: Long = 6000): Wire? {
        val won = AtomicBoolean()
        val ecs = ExecutorCompletionService<Wire?>(pool)
        for (h in hosts) ecs.submit {
            if (isTailscale(h)) Thread.sleep(1200) // prefer the LAN when both work
            if (won.get()) return@submit null
            val w = runCatching { connect(h, port, fp) }.getOrNull()
            if (w != null && !won.compareAndSet(false, true)) { w.close(); null } else w
        }
        val until = System.currentTimeMillis() + timeout
        repeat(hosts.size) { ecs.poll(maxOf(0, until - System.currentTimeMillis()), TimeUnit.MILLISECONDS)?.get()?.let { return it } }
        if (!won.compareAndSet(false, true)) return ecs.poll(1, TimeUnit.SECONDS)?.get()
        return null
    }

    private fun connect(host: String, port: Int, fp: String): Wire {
        val raw = Socket()
        try {
            onWifi(raw, host)
            raw.connect(InetSocketAddress(host, port), 4000)
            raw.soTimeout = 6000
            val s = Identity.ssl { fp }.socketFactory.createSocket(raw, host, port, true) as SSLSocket
            s.startHandshake()
            return Wire(s)
        } catch (e: Exception) { raw.close(); throw e }
    }

    /** If the address is on our Wi-Fi, go straight there rather than through a VPN, where allowed. */
    private fun onWifi(s: Socket, host: String) {
        val cm = ctx.getSystemService(ConnectivityManager::class.java)
        val addr = InetAddress.getByName(host)
        @Suppress("DEPRECATION")
        val wifi = cm.allNetworks.firstOrNull { n ->
            cm.getNetworkCapabilities(n)?.let { it.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) && !it.hasTransport(NetworkCapabilities.TRANSPORT_VPN) } == true &&
                cm.getLinkProperties(n)?.routes?.any { !it.isDefaultRoute && it.matches(addr) } == true
        } ?: return
        runCatching { wifi.bindSocket(s) }
    }

    /** Looks for the Mac with Bonjour, in case its address changed while we weren't in touch. */
    @Suppress("DEPRECATION")
    private fun discover(): String? {
        val nsd = ctx.getSystemService(NsdManager::class.java)
        val found = CompletableFuture<String?>()
        val want = "Hop " + (store.peer?.fingerprint?.take(8) ?: return null)
        val l = object : NsdManager.DiscoveryListener {
            override fun onServiceFound(i: NsdServiceInfo) {
                if (i.serviceName != want) return
                nsd.resolveService(i, object : NsdManager.ResolveListener {
                    override fun onServiceResolved(r: NsdServiceInfo) { found.complete(r.host?.hostAddress) }
                    override fun onResolveFailed(r: NsdServiceInfo, e: Int) { found.complete(null) }
                })
            }
            override fun onServiceLost(i: NsdServiceInfo) {}
            override fun onDiscoveryStarted(t: String) {}
            override fun onDiscoveryStopped(t: String) {}
            override fun onStartDiscoveryFailed(t: String, e: Int) { found.complete(null) }
            override fun onStopDiscoveryFailed(t: String, e: Int) {}
        }
        nsd.discoverServices("_hopmac._tcp", NsdManager.PROTOCOL_DNS_SD, l)
        return try { found.get(3, TimeUnit.SECONDS) } catch (e: Exception) { null } finally { runCatching { nsd.stopServiceDiscovery(l) } }
    }
}
