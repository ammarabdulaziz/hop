package com.ammarabdulaziz.hop

import org.json.JSONObject
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import javax.net.ssl.SSLSocket

/** Framed messages over TLS. See Wire.swift: u32 length + JSON; files are u32-prefixed chunks ended by zero. */
class Wire(private val socket: SSLSocket) : Closeable {
    private val input = DataInputStream(socket.inputStream.buffered(64 * 1024))
    private val output = DataOutputStream(socket.outputStream)

    init {
        socket.soTimeout = 40_000
        socket.keepAlive = true
        socket.tcpNoDelay = true
    }

    private fun writeFrame(b: ByteArray, n: Int) {
        // One write per frame so the length doesn't become its own TLS record.
        val f = ByteArray(n + 4)
        for (i in 0..3) f[i] = (n ushr (24 - 8 * i)).toByte()
        System.arraycopy(b, 0, f, 4, n)
        output.write(f)
    }

    fun send(o: JSONObject) = o.toString().toByteArray().let { writeFrame(it, it.size) }

    private fun length(): Int = input.readInt().also { if (it < 0 || it > MAX) throw IOException("Malformed data") }

    fun read(): JSONObject = JSONObject(String(ByteArray(length()).also(input::readFully)))

    fun readOk(): JSONObject = read().also {
        if (!it.optBoolean("ok")) throw Refused(it.optString("error", "Your Mac refused"))
    }

    fun sendFile(s: InputStream, progress: (Int) -> Unit) {
        val buf = ByteArray(256 * 1024)
        while (true) {
            val n = try { s.read(buf) } catch (e: IOException) { throw Refused("Couldn't read the file") }
            if (n < 0) break
            if (n > 0) { writeFrame(buf, n); progress(n) }
        }
        output.writeInt(0)
    }

    fun receiveFile(out: OutputStream, progress: (Int) -> Unit) {
        var buf = ByteArray(0)
        while (true) {
            val n = length()
            if (n == 0) return
            if (buf.size < n) buf = ByteArray(n)
            input.readFully(buf, 0, n)
            out.write(buf, 0, n)
            progress(n)
        }
    }

    override fun close() { runCatching { socket.close() } }

    companion object { private const val MAX = 8 * 1024 * 1024 }
}
