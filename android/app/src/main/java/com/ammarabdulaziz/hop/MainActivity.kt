package com.ammarabdulaziz.hop

import android.Manifest
import android.annotation.SuppressLint
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ShortcutInfo
import android.content.pm.ShortcutManager
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.codescanner.GmsBarcodeScannerOptions
import com.google.mlkit.vision.codescanner.GmsBarcodeScanning
import kotlin.concurrent.thread

class MainActivity : ComponentActivity() {
    private var peer by mutableStateOf<Peer?>(null)
    private var confirm by mutableStateOf<Uri?>(null)
    private var pairing by mutableStateOf(false)
    private var error by mutableStateOf<String?>(null)
    private var resumes by mutableIntStateOf(0) // re-reads permission state after coming back

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        enableEdgeToEdge()
        peer = Store(this).peer
        if (b == null) link(intent)
        setContent {
            val scheme = if (isSystemInDarkTheme()) dynamicDarkColorScheme(this) else dynamicLightColorScheme(this)
            MaterialTheme(scheme) {
                Surface(Modifier.fillMaxSize()) {
                    Column(Modifier.safeDrawingPadding().padding(horizontal = 24.dp)) {
                        val p = peer
                        if (p == null) Welcome() else Home(p)
                    }
                    confirm?.let { Confirm(it) }
                }
            }
        }
    }

    override fun onNewIntent(i: Intent) { super.onNewIntent(i); link(i) }

    override fun onResume() {
        super.onResume()
        resumes++
        LinkService.start(this)
    }

    /** Links can come from any web page or app, so pairing from one always asks first. */
    private fun link(i: Intent?) { i?.data?.takeIf { it.scheme == "hop" }?.let { confirm = it } }

    private fun scan() {
        error = null
        val o = GmsBarcodeScannerOptions.Builder().setBarcodeFormats(Barcode.FORMAT_QR_CODE).build()
        GmsBarcodeScanning.getClient(this, o).startScan()
            .addOnSuccessListener { c -> pair(Uri.parse(c.rawValue ?: "")) }
            .addOnFailureListener { error = "The scanner couldn't open. Try your camera app instead." }
    }

    private fun pair(code: Uri) {
        if (code.scheme != "hop") { error = "That isn't a Hop code"; return }
        pairing = true
        error = null
        stopService(Intent(this, LinkService::class.java))
        thread {
            val r = runCatching { Link(applicationContext).pair(code) }
            runOnUiThread {
                pairing = false
                r.onSuccess { peer = it; publishShareTarget(it) }.onFailure { error = it.message ?: "Pairing failed" }
                LinkService.start(this)
            }
        }
    }

    /** Puts the Mac by name in the top row of the share sheet. */
    private fun publishShareTarget(p: Peer) {
        getSystemService(ShortcutManager::class.java).dynamicShortcuts = listOf(
            ShortcutInfo.Builder(this, "mac").setShortLabel(p.name).setLongLived(true)
                .setIcon(Icon.createWithResource(this, R.mipmap.ic_launcher))
                .setCategories(setOf("com.ammarabdulaziz.hop.MAC"))
                .setIntent(Intent(Intent.ACTION_MAIN, null, this, MainActivity::class.java)).build()
        )
    }

    private fun sendClipboard() {
        val t = getSystemService(ClipboardManager::class.java).primaryClip?.getItemAt(0)?.coerceToText(this)?.toString()
        if (t.isNullOrEmpty()) Toast.makeText(this, "Your clipboard is empty", Toast.LENGTH_SHORT).show() else LinkService.send(this, emptyList(), t)
    }

    @Composable private fun Welcome() {
        val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { scan() }
        Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.Center) {
            Text("Pair with your Mac", style = MaterialTheme.typography.headlineMedium)
            Spacer(Modifier.height(12.dp))
            Text("Open Hop on your Mac to show its code, then scan it here. You only do this once.", color = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.height(24.dp))
            Button({ ask.launch(PERMISSIONS) }, enabled = !pairing) { Text(if (pairing) "Pairing…" else "Scan code") }
            error?.let { Text(it, Modifier.padding(top = 16.dp), color = MaterialTheme.colorScheme.error) }
        }
    }

    @Composable private fun Home(p: Peer) {
        val list by Hub.transfers.collectAsState()
        val online by Hub.online.collectAsState()
        val near by Hub.near.collectAsState()
        val problem by Hub.problem.collectAsState()
        val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { if (it.isNotEmpty()) LinkService.send(this, it, null) }
        LazyColumn(Modifier.fillMaxSize()) {
            item {
                Spacer(Modifier.height(48.dp))
                Text(p.name, style = MaterialTheme.typography.headlineMedium)
                Text(
                    if (pairing) "Pairing…" else if (online == true) "Connected" else if (near) "Nearby" else if (online == null) "Checking…" else "Not reachable. Anything you send will wait.",
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                (error ?: problem)?.let { Text(it, Modifier.padding(top = 8.dp), color = MaterialTheme.colorScheme.error) }
                Row(Modifier.padding(vertical = 24.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Button({ pick.launch(arrayOf("*/*")) }) { Text("Send files") }
                    OutlinedButton(::sendClipboard) { Text("Send clipboard") }
                }
                Setup()
            }
            items(list, key = { it.id }) { Row(it) }
            item { TextButton(::scan, Modifier.padding(vertical = 16.dp), enabled = !pairing) { Text("Pair with a different Mac") } }
        }
    }

    @SuppressLint("BatteryLife") @Composable private fun Setup() {
        resumes // re-evaluate after returning from a system screen
        val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { resumes++; LinkService.start(this) }
        if (PERMISSIONS.any { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED })
            Fix("Allow nearby devices and notifications", "Needed to send without a shared Wi-Fi network, and to show what arrives.") { ask.launch(PERMISSIONS) }
        if (!getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(packageName))
            Fix("Keep Hop running", "Lets your Mac reach this phone while the screen is off.") {
                startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
            }
    }

    @Composable private fun Fix(title: String, why: String, onClick: () -> Unit) {
        Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(title)
                Text(why, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            TextButton(onClick) { Text("Allow") }
        }
    }

    @Composable private fun Row(t: Transfer) {
        val open = t.uri?.let { u -> { runCatching { startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(u, t.mime).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)) }
            .onFailure { Toast.makeText(this, "Nothing on this phone can open that file", Toast.LENGTH_SHORT).show() }; Unit } }
        Column(Modifier.fillMaxWidth().then(if (open != null) Modifier.clickable(onClick = open) else Modifier)) {
            HorizontalDivider()
            Row(Modifier.padding(vertical = 14.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(t.title, maxLines = 1, overflow = TextOverflow.MiddleEllipsis)
                    Text(
                        when (t.state) {
                            State.ACTIVE -> if (t.incoming) "Receiving" else "Sending"
                            State.WAITING -> "Waiting for your Mac"
                            State.DONE -> if (t.incoming) "Received" else "Sent"
                            State.FAILED -> t.note ?: "Failed"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = if (t.state == State.FAILED) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    if (t.state == State.ACTIVE) LinearProgressIndicator({ t.fraction }, Modifier.fillMaxWidth().padding(top = 8.dp))
                }
                if (t.state == State.WAITING) {
                    TextButton({ LinkService.retry(this@MainActivity, t.id) }) { Text("Send now") }
                    TextButton({ LinkService.remove(this@MainActivity, t.id) }) { Text("Remove") }
                }
            }
        }
    }

    @Composable private fun Confirm(code: Uri) = AlertDialog(
        onDismissRequest = { confirm = null },
        title = { Text("Pair with ${code.getQueryParameter("n") ?: "this Mac"}?") },
        text = { Text("It will be able to send files to this phone. Only continue if you're looking at the code on your own Mac.") },
        confirmButton = { TextButton({ confirm = null; pair(code) }) { Text("Pair") } },
        dismissButton = { TextButton({ confirm = null }) { Text("Cancel") } }
    )

    companion object {
        private val PERMISSIONS = arrayOf(Manifest.permission.POST_NOTIFICATIONS, Manifest.permission.NEARBY_WIFI_DEVICES, Manifest.permission.BLUETOOTH_ADVERTISE, Manifest.permission.BLUETOOTH_CONNECT)
    }
}
