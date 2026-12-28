package com.ammarabdulaziz.hop

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.BluetoothAdapter
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.Uri
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Environment
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.StatFs
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.util.Log
import android.webkit.MimeTypeMap
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.InetSocketAddress
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket

enum class State { ACTIVE, WAITING, DONE, FAILED }
data class Transfer(val id: String, val title: String, val incoming: Boolean, val state: State, val fraction: Float = 0f, val note: String? = null, val uri: Uri? = null, val mime: String? = null)

/** What the UI shows. Lives as long as the process. */
object Hub {
    val transfers = MutableStateFlow<List<Transfer>>(emptyList())
    val online = MutableStateFlow<Boolean?>(null)
    val near = MutableStateFlow(false)
    val problem = MutableStateFlow<String?>(null)
    private val active = AtomicInteger()
    fun busy() = active.get() > 0
    fun <T> working(f: () -> T): T { active.incrementAndGet(); try { return f() } finally { active.decrementAndGet() } }
    fun put(t: Transfer) = transfers.update { l -> if (l.any { it.id == t.id }) l.map { if (it.id == t.id) t else it } else (listOf(t) + l).take(20) }
    fun remove(id: String) = transfers.update { l -> l.filterNot { it.id == id } }
}

fun canGoDirect(ctx: Context) = listOf(Manifest.permission.BLUETOOTH_ADVERTISE, Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.NEARBY_WIFI_DEVICES)
    .all { ctx.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }

/** Keeps the phone reachable for the Mac and works through the outgoing queue. */
class LinkService : Service() {
    private class Item(val id: String, val title: String, val text: String?, var files: List<Uri>, var direct: Boolean, var saved: Boolean)

    private lateinit var store: Store
    private lateinit var link: Link
    private lateinit var nm: NotificationManager
    private val pool = Executors.newCachedThreadPool()
    private val sender = Executors.newSingleThreadScheduledExecutor()
    private val outbox = mutableListOf<Item>() // only touched on the sender thread
    private var listener: SSLServerSocket? = null
    @Volatile private var direct: Direct? = null
    private var directSecret: String? = null
    private var check: ScheduledFuture<*>? = null
    private val outboxFile by lazy { File(filesDir, "outbox.json") }

    override fun onBind(i: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        store = Store(this)
        link = Link(this)
        nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(QUIET, "Connection", NotificationManager.IMPORTANCE_MIN).apply { setShowBadge(false) })
        nm.createNotificationChannel(NotificationChannel(PROGRESS, "Transfer progress", NotificationManager.IMPORTANCE_LOW).apply { setShowBadge(false) })
        nm.createNotificationChannel(NotificationChannel(RESULT, "Received and queued", NotificationManager.IMPORTANCE_DEFAULT))
        startForeground(1, Notification.Builder(this, QUIET).setSmallIcon(R.drawable.ic_stat)
            .setContentTitle("Ready for your Mac").setContentIntent(openApp()).setOngoing(true).build())
        sender.execute(::loadOutbox)
        pool.execute(::listen)
        runCatching {
            getSystemService(NsdManager::class.java).registerService(
                NsdServiceInfo().apply { serviceName = "Hop phone"; serviceType = "_hopphone._tcp"; port = PHONE_PORT },
                NsdManager.PROTOCOL_DNS_SD, registration)
        }
        getSystemService(ConnectivityManager::class.java).registerDefaultNetworkCallback(network)
        registerReceiver(bluetooth, IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED))
    }

    override fun onStartCommand(i: Intent?, flags: Int, startId: Int): Int {
        startDirect()
        when (i?.action) {
            SEND -> {
                val uris = i.clipData?.let { c -> (0 until c.itemCount).mapNotNull { c.getItemAt(it).uri } }.orEmpty()
                val text = i.getStringExtra(Intent.EXTRA_TEXT)
                if (uris.isNotEmpty() || !text.isNullOrEmpty()) sender.execute { enqueue(uris, text) }
            }
            RETRY -> sender.execute { outbox.find { it.id == i.getStringExtra("id") }?.direct = true; pump() }
            REMOVE -> sender.execute {
                outbox.filter { it.id == i.getStringExtra("id") }.forEach { File(filesDir, "outbox/${it.id}").deleteRecursively(); outbox.remove(it); Hub.remove(it.id) }
                saveOutbox()
            }
            else -> checkSoon()
        }
        return START_STICKY
    }

    override fun onDestroy() {
        listener?.close()
        direct?.stop()
        runCatching { getSystemService(NsdManager::class.java).unregisterService(registration) }
        getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(network)
        unregisterReceiver(bluetooth)
        sender.shutdown()
        pool.shutdown()
        super.onDestroy()
    }

    // --- staying reachable

    private val registration = object : NsdManager.RegistrationListener {
        override fun onServiceRegistered(i: NsdServiceInfo) {}
        override fun onRegistrationFailed(i: NsdServiceInfo, e: Int) {}
        override fun onServiceUnregistered(i: NsdServiceInfo) {}
        override fun onUnregistrationFailed(i: NsdServiceInfo, e: Int) {}
    }
    private val network = object : ConnectivityManager.NetworkCallback() {
        override fun onLinkPropertiesChanged(n: Network, p: LinkProperties) = checkSoon()
        override fun onLost(n: Network) { Hub.online.value = false }
    }
    private val bluetooth = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            when (i.getIntExtra(BluetoothAdapter.EXTRA_STATE, -1)) {
                BluetoothAdapter.STATE_ON -> startDirect()
                BluetoothAdapter.STATE_OFF -> { direct?.stop(); direct = null; directSecret = null }
            }
        }
    }

    @Synchronized private fun startDirect() {
        val secret = store.peer?.secret
        if (secret == directSecret && direct != null) return
        direct?.stop()
        direct = null
        directSecret = null
        if (secret == null || !canGoDirect(this) || getSystemService(android.bluetooth.BluetoothManager::class.java).adapter?.isEnabled != true) return
        direct = Direct(applicationContext, secret) { checkSoon() }.also { it.start() }
        directSecret = secret
    }

    /** Tell the Mac where we are, then send anything that was waiting. Retries a few times, then waits for the next change. */
    @Synchronized private fun checkSoon(delay: Long = 1, tries: Int = 3) {
        check?.cancel(false)
        if (store.peer == null || sender.isShutdown) return
        check = sender.schedule({
            val ok = runCatching { link.hello() }.isSuccess
            Hub.online.value = ok
            if (ok) pump() else if (tries > 1) checkSoon(if (tries == 3) 20 else 120, tries - 1)
        }, delay, TimeUnit.SECONDS)
    }

    // --- sending

    private fun enqueue(uris: List<Uri>, text: String?) {
        val title = when {
            uris.isEmpty() -> "“${text!!.take(40)}”"
            uris.size == 1 -> describe(uris[0]).first
            else -> "${uris.size} files"
        }
        val it = Item(UUID.randomUUID().toString(), title, text.takeIf { uris.isEmpty() }, uris, direct = true, saved = false)
        outbox.add(it)
        Hub.put(Transfer(it.id, title, false, State.WAITING))
        pump()
    }

    private fun pump() {
        while (true) {
            val it = outbox.firstOrNull { i -> i.direct } ?: outbox.firstOrNull() ?: return
            val asked = it.direct
            it.direct = false
            try {
                transfer(it.id, it.title, false) { progress -> deliver(it, if (asked) direct else null, progress) }
                outbox.remove(it)
                File(filesDir, "outbox/${it.id}").deleteRecursively()
                Hub.put(Transfer(it.id, it.title, false, State.DONE))
                Hub.online.value = true
                if (asked) result(it.id, "Sent to your Mac", it.title, null)
            } catch (e: Exception) {
                if (e is Refused || e is SecurityException || e is java.io.FileNotFoundException) {
                    outbox.remove(it)
                    File(filesDir, "outbox/${it.id}").deleteRecursively()
                    fail(it, e.message ?: "Couldn't read the file")
                } else {
                    Log.i("Hop", "queued: $e")
                    Hub.online.value = false
                    val kept = runCatching { keep(it) }
                    if (kept.isFailure) { outbox.remove(it); fail(it, kept.exceptionOrNull()?.message ?: "Couldn't queue the file") }
                    else {
                        Hub.put(Transfer(it.id, it.title, false, State.WAITING))
                        if (asked) result(it.id, "Queued for your Mac", "${it.title} will send when your Mac is reachable.", null)
                    }
                    if (outbox.none { i -> i.direct }) return
                }
            } finally { saveOutbox() }
        }
    }

    private fun fail(it: Item, why: String) {
        Hub.put(Transfer(it.id, it.title, false, State.FAILED, note = why))
        result(it.id, "Couldn't send ${it.title}", why, null)
    }

    private fun deliver(it: Item, via: Direct?, progress: (Long, Long) -> Unit) {
        if (it.text != null) return link.session(via) { w -> w.send(JSONObject().put("type", "text").put("text", it.text)); w.readOk() }
        val info = it.files.map(::describe)
        val total = info.sumOf { i -> maxOf(0, i.second) }
        link.session(via) { w ->
            w.send(JSONObject().put("type", "send").put("items", JSONArray(info.map { i -> JSONObject().put("name", i.first).put("size", i.second) })))
            w.readOk()
            var done = 0L
            for (u in it.files) (contentResolver.openInputStream(u) ?: throw Refused("Couldn't open the file")).use { s ->
                w.sendFile(s) { n -> done += n; progress(done, total) }
            }
            w.readOk()
        }
    }

    private fun describe(u: Uri): Pair<String, Long> {
        if (u.scheme == "file") return File(u.path!!).let { it.name.substringAfter('_') to it.length() } // our own queued copy
        var name: String? = null
        var size = -1L
        runCatching {
            contentResolver.query(u, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
                if (c.moveToFirst()) { name = c.getString(0); if (!c.isNull(1)) size = c.getLong(1) }
            }
        }
        val ext = contentResolver.getType(u)?.let { MimeTypeMap.getSingleton().getExtensionFromMimeType(it) }
        val n = name ?: u.lastPathSegment?.substringAfterLast('/') ?: "File"
        return (if ('.' in n || ext == null) n else "$n.$ext") to size
    }

    /** Access to shared files ends with the share, so anything that has to wait is copied first. */
    private fun keep(it: Item) {
        if (it.saved) return
        if (it.text == null) {
            val dir = File(filesDir, "outbox/${it.id}").apply { mkdirs() }
            val need = it.files.sumOf { u -> maxOf(0, describe(u).second) }
            if (need > StatFs(filesDir.path).availableBytes - 500_000_000) { dir.deleteRecursively(); throw Refused("Your Mac isn't reachable, and there isn't enough space to queue this") }
            it.files = it.files.mapIndexed { n, u ->
                val f = File(dir, "${n}_" + describe(u).first.replace('/', '_').take(180))
                contentResolver.openInputStream(u)!!.use { s -> f.outputStream().use { o -> s.copyTo(o, 1 shl 18) } }
                Uri.fromFile(f)
            }
        }
        it.saved = true
    }

    private fun saveOutbox() = outboxFile.writeText(JSONArray(outbox.filter { it.saved }.map {
        JSONObject().put("id", it.id).put("title", it.title).put("text", it.text).put("files", JSONArray(it.files.map(Uri::toString)))
    }).toString())

    private fun loadOutbox() {
        runCatching {
            val a = JSONArray(outboxFile.readText())
            for (n in 0 until a.length()) a.getJSONObject(n).let { o ->
                val text = if (o.has("text")) o.getString("text") else null
                outbox.add(Item(o.getString("id"), o.getString("title"), text, o.getJSONArray("files").strings().map(Uri::parse), direct = false, saved = true))
                Hub.put(Transfer(o.getString("id"), o.getString("title"), false, State.WAITING))
            }
        }
    }

    // --- receiving

    private fun listen() {
        try {
            val s = Identity.ssl { store.peer?.fingerprint }.serverSocketFactory.createServerSocket() as SSLServerSocket
            s.needClientAuth = true
            s.reuseAddress = true
            s.bind(InetSocketAddress(PHONE_PORT))
            listener = s
            while (true) {
                val c = s.accept() as SSLSocket
                pool.execute { runCatching { c.soTimeout = 10_000; c.startHandshake(); Wire(c).use(::serve) }.onFailure { Log.i("Hop", "connection ended: $it"); c.close() } }
            }
        } catch (e: Exception) {
            if (listener?.isClosed != true) { Log.w("Hop", "listen failed", e); Hub.problem.value = "Can't listen for your Mac: ${e.message}" }
        }
    }

    /** TLS has already proved this is the paired Mac. */
    private fun serve(w: Wire) {
        val m = w.read()
        Hub.online.value = true
        when (m.optString("type")) {
            "hello" -> {
                store.peer?.let { p -> m.optJSONArray("hosts").strings().takeIf { it.isNotEmpty() }?.let { store.peer = p.copy(hosts = it) } }
                w.send(JSONObject().put("ok", true).put("name", deviceName(this)).put("hosts", JSONArray(localHosts())))
                sender.execute(::pump)
            }
            "text" -> {
                val t = m.getString("text")
                Handler(Looper.getMainLooper()).post { getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("From your Mac", t)) }
                w.send(JSONObject().put("ok", true))
                val id = UUID.randomUUID().toString()
                Hub.put(Transfer(id, "“${t.take(40)}”", true, State.DONE))
                val url = t.trim().takeIf { it.startsWith("https://") || it.startsWith("http://") }?.let { Intent(Intent.ACTION_VIEW, Uri.parse(it)) }
                result(id, if (url != null) "Link from your Mac. Tap to open" else "Copied from your Mac", t.take(120), url)
            }
            "send" -> receive(m.getJSONArray("items"), w)
            else -> w.send(JSONObject().put("ok", false).put("error", "Update Hop on your phone"))
        }
        runCatching { w.read() } // wait for the Mac to hang up so our reply isn't cut off
    }

    private fun receive(items: JSONArray, w: Wire) {
        val id = UUID.randomUUID().toString()
        val names = List(items.length()) { clean(items.getJSONObject(it).optString("name")) }
        val total = (0 until items.length()).sumOf { maxOf(0, items.getJSONObject(it).optLong("size")) }
        val title = if (names.size == 1) names[0] else "${names.size} files"
        var open: Uri? = null
        val saved = mutableListOf<Uri>()
        try {
            if (total > StatFs(Environment.getExternalStorageDirectory().path).availableBytes) throw Refused("Not enough space on your phone")
            w.send(JSONObject().put("ok", true))
            transfer(id, title, true) { progress ->
                var done = 0L
                for (name in names) {
                    val values = ContentValues().apply {
                        put(MediaStore.Downloads.DISPLAY_NAME, name)
                        put(MediaStore.Downloads.MIME_TYPE, mimeOf(name))
                        put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/Hop")
                        put(MediaStore.Downloads.IS_PENDING, 1)
                    }
                    val u = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: throw Refused("Couldn't save $name")
                    open = u
                    contentResolver.openOutputStream(u)!!.use { o -> w.receiveFile(o) { n -> done += n; progress(done, total) } }
                    contentResolver.update(u, ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }, null, null)
                    open = null
                    saved.add(u)
                }
            }
            w.send(JSONObject().put("ok", true))
            val one = saved.singleOrNull()
            Hub.put(Transfer(id, title, true, State.DONE, uri = one, mime = mimeOf(names[0])))
            result(id, "Received $title", "Saved to Downloads/Hop",
                if (one != null) Intent(Intent.ACTION_VIEW).setDataAndType(one, mimeOf(names[0])).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                else Intent("android.intent.action.VIEW_DOWNLOADS"))
        } catch (e: Exception) {
            open?.let { contentResolver.delete(it, null, null) }
            val why = (e as? Refused)?.message ?: "The connection dropped"
            runCatching { w.send(JSONObject().put("ok", false).put("error", why)) }
            Hub.put(Transfer(id, title, true, State.FAILED, note = why))
            result(id, "Couldn't receive $title", why, null)
            throw e
        }
    }

    private fun mimeOf(name: String) =
        MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase()) ?: "application/octet-stream"

    private fun clean(n: String) = n.map { if (it == '/' || it == '\\' || it.isISOControl()) '_' else it }.joinToString("").trim().trimStart('.').ifEmpty { "File from Mac" }

    // --- notifications

    /** Shows progress and keeps the phone awake while [work] runs. */
    private fun transfer(id: String, title: String, incoming: Boolean, work: ((Long, Long) -> Unit) -> Unit) = Hub.working {
        val lock = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "hop:transfer")
        lock.acquire(3 * 60 * 60 * 1000L)
        Hub.put(Transfer(id, title, incoming, State.ACTIVE))
        var last = System.currentTimeMillis()
        try {
            work { done, total ->
                val t = System.currentTimeMillis()
                if (t - last > 400) {
                    last = t
                    val f = if (total > 0) (done.toFloat() / total).coerceIn(0f, 1f) else 0f
                    Hub.put(Transfer(id, title, incoming, State.ACTIVE, f))
                    nm.notify(id.hashCode(), Notification.Builder(this, PROGRESS).setSmallIcon(R.drawable.ic_stat)
                        .setContentTitle(if (incoming) "Receiving $title" else "Sending $title").setOngoing(true).setOnlyAlertOnce(true)
                        .setProgress(100, (f * 100).toInt(), total <= 0).setContentIntent(openApp()).build())
                }
            }
        } finally { nm.cancel(id.hashCode()); lock.release() }
    }

    private fun result(id: String, title: String, text: String, open: Intent?) {
        val tap = if (open == null) openApp() else PendingIntent.getActivity(this, id.hashCode(), open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_IMMUTABLE)
        nm.notify(id.hashCode(), Notification.Builder(this, RESULT).setSmallIcon(R.drawable.ic_stat).setContentTitle(title).setContentText(text)
            .setAutoCancel(true).setContentIntent(tap).build())
    }

    private fun openApp() = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)

    companion object {
        private const val QUIET = "quiet"
        private const val PROGRESS = "progress"
        private const val RESULT = "result"
        private const val SEND = "send"
        private const val RETRY = "retry"
        private const val REMOVE = "remove"

        fun start(ctx: Context) { if (Store(ctx).peer != null) ctx.startForegroundService(Intent(ctx, LinkService::class.java)) }
        fun send(ctx: Context, uris: List<Uri>, text: String?) {
            val i = Intent(ctx, LinkService::class.java).setAction(SEND).putExtra(Intent.EXTRA_TEXT, text)
            if (uris.isNotEmpty()) {
                i.clipData = ClipData.newRawUri(null, uris[0]).apply { uris.drop(1).forEach { addItem(ClipData.Item(it)) } }
                i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            ctx.startForegroundService(i)
        }
        fun retry(ctx: Context, id: String) { ctx.startForegroundService(Intent(ctx, LinkService::class.java).setAction(RETRY).putExtra("id", id)) }
        fun remove(ctx: Context, id: String) { ctx.startForegroundService(Intent(ctx, LinkService::class.java).setAction(REMOVE).putExtra("id", id)) }
    }
}

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) = LinkService.start(c)
}
