package com.ammarabdulaziz.hop

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.content.Context
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pGroup
import android.net.wifi.p2p.WifiP2pManager
import android.os.Looper
import android.os.ParcelUuid
import android.util.Log
import java.net.Inet4Address
import java.net.NetworkInterface
import java.nio.ByteBuffer
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.math.abs

/**
 * The phone's half of Nearby.swift. Advertises over Bluetooth LE so the paired Mac can find it,
 * and opens a Wi-Fi Direct network for the Mac to join when there's no shared network.
 */
@SuppressLint("MissingPermission") // LinkService only creates this once the permissions are granted
class Direct(private val ctx: Context, secret: String, private val onNear: () -> Unit) {
    private enum class Op { NONE, UP, READY, JOINED, DOWN, FAILED }

    private val key = SecretKeySpec(secret.toByteArray(), "HmacSHA256")
    private val serviceId = uuid(derive("service"))
    private val charId = uuid(derive("characteristic"))
    private val ssid = "DIRECT-hp-" + derive("ssid").copyOf(4).hex()
    private val password = derive("password").copyOf(12).hex()

    private val bt = ctx.getSystemService(BluetoothManager::class.java)
    private val p2p = ctx.getSystemService(WifiP2pManager::class.java)
    private val channel by lazy { p2p.initialize(ctx, Looper.getMainLooper(), null) }
    private val work = Executors.newSingleThreadExecutor()
    private val joined = ArrayBlockingQueue<String>(1) // the Mac's address, or "" if it failed
    private var server: BluetoothGattServer? = null
    private lateinit var pipe: BluetoothGattCharacteristic
    @Volatile private var mac: BluetoothDevice? = null
        set(d) { field = d; Hub.near.value = d != null }
    @Volatile private var lastSeen = 0L
    @Volatile private var groupUp = false
    private var lastSent = 0L

    val isNear get() = mac != null

    fun start() {
        if (bt.adapter?.isEnabled != true) return
        pipe = BluetoothGattCharacteristic(
            charId, BluetoothGattCharacteristic.PROPERTY_WRITE or BluetoothGattCharacteristic.PROPERTY_NOTIFY,
            BluetoothGattCharacteristic.PERMISSION_WRITE
        )
        pipe.addDescriptor(BluetoothGattDescriptor(CCCD, BluetoothGattDescriptor.PERMISSION_READ or BluetoothGattDescriptor.PERMISSION_WRITE))
        server = bt.openGattServer(ctx, gatt)
        server?.addService(BluetoothGattService(serviceId, BluetoothGattService.SERVICE_TYPE_PRIMARY).apply { addCharacteristic(pipe) })
    }

    fun stop() {
        runCatching { bt.adapter?.bluetoothLeAdvertiser?.stopAdvertising(advertising) }
        runCatching { mac?.let { server?.cancelConnection(it) }; server?.close() }
        server = null
        mac = null
        if (groupUp) removeGroup()
        work.shutdown()
    }

    /** Opens the direct network, waits for the Mac to join, and returns the Mac's address on it. */
    fun openLink(): String {
        val until = System.currentTimeMillis() + 12_000
        while (mac == null) {
            if (System.currentTimeMillis() > until) throw Unreachable()
            Thread.sleep(200)
        }
        joined.clear()
        val ip = createGroup() ?: throw Unreachable("Couldn't start a direct connection")
        notify(Op.READY, ip)
        val at = joined.poll(45, TimeUnit.SECONDS)
        if (at.isNullOrEmpty()) { closeLink(); throw Unreachable("Your Mac couldn't join the direct connection") }
        return at
    }

    fun closeLink() { notify(Op.DOWN); removeGroup() }

    // --- Wi-Fi Direct

    private fun createGroup(): String? {
        removeGroup()
        for (band in listOf(WifiP2pConfig.GROUP_OWNER_BAND_5GHZ, WifiP2pConfig.GROUP_OWNER_BAND_AUTO)) {
            val config = WifiP2pConfig.Builder().setNetworkName(ssid).setPassphrase(password).setGroupOperatingBand(band).build()
            if (!await { p2p.createGroup(channel, config, it) }) continue
            groupUp = true
            repeat(40) {
                group()?.`interface`?.let { NetworkInterface.getByName(it) }?.inetAddresses?.toList()
                    ?.filterIsInstance<Inet4Address>()?.firstOrNull()?.let { a -> return a.hostAddress }
                Thread.sleep(200)
            }
            removeGroup()
        }
        return null
    }

    private fun group(): WifiP2pGroup? {
        val q = ArrayBlockingQueue<Array<WifiP2pGroup?>>(1)
        p2p.requestGroupInfo(channel) { q.offer(arrayOf(it)) }
        return q.poll(2, TimeUnit.SECONDS)?.get(0)
    }

    private fun removeGroup() {
        // Only ever remove our own group: another app may be using Wi-Fi Direct.
        if (group()?.networkName == ssid) await { p2p.removeGroup(channel, it) }
        groupUp = false
    }

    private fun await(call: (WifiP2pManager.ActionListener) -> Unit): Boolean {
        val done = CountDownLatch(1)
        var ok = false
        call(object : WifiP2pManager.ActionListener {
            override fun onSuccess() { ok = true; done.countDown() }
            override fun onFailure(reason: Int) { Log.w(TAG, "wifi direct failed: $reason"); done.countDown() }
        })
        return done.await(8, TimeUnit.SECONDS) && ok
    }

    /** Don't leave the network open if the Mac walked away mid-transfer. */
    private fun closeWhenIdle() {
        Thread {
            Thread.sleep(45_000)
            while (groupUp && Hub.busy()) Thread.sleep(5_000)
            if (groupUp) removeGroup()
        }.start()
    }

    // --- messages: op(1) time(5) ip(4) tag(10)

    private fun derive(label: String): ByteArray = Mac.getInstance("HmacSHA256").run { init(key); doFinal(label.toByteArray()) }
    private fun uuid(b: ByteArray) = ByteBuffer.wrap(b).run { UUID(long, long) }
    private fun now() = System.currentTimeMillis() - EPOCH
    private fun tag(from: String, body: ByteArray) =
        Mac.getInstance("HmacSHA256").run { init(key); update(from.toByteArray()); doFinal(body) }.copyOf(10)

    @Synchronized private fun notify(op: Op, ip: String = "0.0.0.0") {
        val to = mac ?: return
        lastSent = maxOf(now(), lastSent + 1)
        val body = byteArrayOf(op.ordinal.toByte()) + ByteArray(5) { (lastSent shr (32 - 8 * it)).toByte() } +
            ip.split(".").map { it.toInt().toByte() }.toByteArray()
        server?.notifyCharacteristicChanged(to, pipe, false, body + tag("phone", body))
    }

    private fun received(d: ByteArray) {
        if (d.size != 20) return
        val body = d.copyOf(10)
        if (!java.security.MessageDigest.isEqual(tag("mac", body), d.copyOfRange(10, 20))) return
        val t = (1..5).fold(0L) { a, i -> a shl 8 or (d[i].toLong() and 0xff) }
        if (t <= lastSeen || abs(t - now()) > 120_000) return // replayed
        lastSeen = t
        when (Op.entries.getOrNull(d[0].toInt())) {
            Op.UP -> work.execute {
                val ip = createGroup()
                if (ip == null) notify(Op.FAILED) else { notify(Op.READY, ip); closeWhenIdle() }
            }
            Op.JOINED -> joined.offer((6..9).joinToString(".") { (d[it].toInt() and 0xff).toString() })
            Op.FAILED -> { joined.offer(""); work.execute { removeGroup() } }
            Op.DOWN -> work.execute { removeGroup() }
            else -> {}
        }
    }

    // --- Bluetooth

    private val advertising = object : AdvertiseCallback() {
        override fun onStartFailure(e: Int) { Log.w(TAG, "advertise failed: $e") }
    }

    private val gatt = object : BluetoothGattServerCallback() {
        override fun onServiceAdded(status: Int, s: BluetoothGattService) {
            bt.adapter.bluetoothLeAdvertiser?.startAdvertising(
                AdvertiseSettings.Builder().setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_BALANCED)
                    .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_MEDIUM).setConnectable(true).build(),
                AdvertiseData.Builder().addServiceUuid(ParcelUuid(serviceId)).build(), advertising
            )
        }
        override fun onConnectionStateChange(d: BluetoothDevice, status: Int, state: Int) {
            if (state == BluetoothProfile.STATE_DISCONNECTED && d == mac) mac = null
        }
        override fun onDescriptorWriteRequest(d: BluetoothDevice, id: Int, desc: BluetoothGattDescriptor, prep: Boolean, reply: Boolean, off: Int, v: ByteArray) {
            if (reply) server?.sendResponse(d, id, BluetoothGatt.GATT_SUCCESS, off, v)
            if (desc.uuid == CCCD && v.isNotEmpty() && v[0].toInt() != 0) { mac = d; onNear() }
        }
        override fun onDescriptorReadRequest(d: BluetoothDevice, id: Int, off: Int, desc: BluetoothGattDescriptor) {
            server?.sendResponse(d, id, BluetoothGatt.GATT_SUCCESS, off, if (d == mac) byteArrayOf(1, 0) else byteArrayOf(0, 0))
        }
        override fun onCharacteristicWriteRequest(d: BluetoothDevice, id: Int, c: BluetoothGattCharacteristic, prep: Boolean, reply: Boolean, off: Int, v: ByteArray) {
            if (reply) server?.sendResponse(d, id, BluetoothGatt.GATT_SUCCESS, off, null)
            received(v)
        }
    }

    companion object {
        private const val TAG = "Hop"
        private const val EPOCH = 1_767_225_600_000L // 2026-01-01
        private val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
    }
}
