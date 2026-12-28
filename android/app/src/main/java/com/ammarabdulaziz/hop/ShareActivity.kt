package com.ammarabdulaziz.hop

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.widget.Toast

/** The share sheet entry. Hands everything to LinkService and disappears. */
class ShareActivity : Activity() {
    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        val peer = Store(this).peer
        val uris = when (intent.action) {
            Intent.ACTION_SEND -> listOfNotNull(intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java))
            Intent.ACTION_SEND_MULTIPLE -> intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java).orEmpty()
            else -> emptyList()
        }.filter { it.scheme == "content" } // never file://, which could point at our own private files
        val text = intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString()
        if (peer == null) startActivity(Intent(this, MainActivity::class.java))
        else if (uris.isEmpty() && text.isNullOrEmpty()) Toast.makeText(this, "Nothing to send", Toast.LENGTH_SHORT).show()
        else {
            LinkService.send(this, uris, text)
            Toast.makeText(this, "Sending to ${peer.name}", Toast.LENGTH_SHORT).show()
        }
        finish()
    }
}
