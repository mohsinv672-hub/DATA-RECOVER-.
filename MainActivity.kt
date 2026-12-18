package com.recover.data_recover

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbManager
import android.os.Build
import android.provider.MediaStore
import io.flutter.embedding.android.FlutterActivity
import io.flutter.embedding.engine.FlutterEngine
import io.flutter.plugin.common.MethodChannel
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.concurrent.thread

class MainActivity : FlutterActivity() {
    private val PERM = "com.recover.USB_PERM"
    private lateinit var ch: MethodChannel
    private lateinit var um: UsbManager
    private var conn: UsbDeviceConnection? = null
    private var inEp: UsbEndpoint? = null
    private var outEp: UsbEndpoint? = null
    private var tag = 1
    private var ifId = 0
    private var bs = 512
    private var total = 0L
    private val found = ArrayList<LongArray>()
    @Volatile private var cancel = false
    @Volatile private var working = false
    private var pending: MethodChannel.Result? = null

    override fun configureFlutterEngine(fe: FlutterEngine) {
        super.configureFlutterEngine(fe)
        um = getSystemService(Context.USB_SERVICE) as UsbManager
        ch = MethodChannel(fe.dartExecutor.binaryMessenger, "recover")
        ch.setMethodCallHandler { call, res ->
            when (call.method) {
                "connect" -> connect(res)
                "scan" -> { scan(); res.success(null) }
                "save" -> { save(); res.success(null) }
                "stop" -> { hardStop(); res.success(null) }
                else -> res.notImplemented()
            }
        }
    }

    private fun hardStop() {
        cancel = true
        thread {
            var w = 0
            while (working && w < 40) { Thread.sleep(100); w++ }
            if (working) {
                try { conn?.close() } catch (e: Exception) {}
                conn = null
                ui("stopped", mapOf("reconnect" to true))
            } else {
                ui("stopped", mapOf("reconnect" to false))
            }
        }
    }

    private fun ui(m: String, a: Any?) = runOnUiThread { ch.invokeMethod(m, a) }
    private fun u(b: Byte): Int = b.toInt() and 0xFF

    // ---------- USB connect ----------
    private fun findDev(): UsbDevice? = um.deviceList.values.firstOrNull { d ->
        (0 until d.interfaceCount).any { d.getInterface(it).interfaceClass == 8 }
    }

    private fun connect(res: MethodChannel.Result) {
        val d = findDev()
        if (d == null) {
            res.error("NODEV", "USB drive nahi mili. OTG check karo.", null)
            return
        }
        if (um.hasPermission(d)) { openDev(d, res); return }
        pending = res
        val rc = object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) {
                unregisterReceiver(this)
                val r = pending ?: return
                pending = null
                if (um.hasPermission(d)) openDev(d, r) else r.error("PERM", "Permission deny hui", null)
            }
        }
        val f = IntentFilter(PERM)
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(rc, f, Context.RECEIVER_NOT_EXPORTED)
        else registerReceiver(rc, f)
        val pi = PendingIntent.getBroadcast(this, 0, Intent(PERM).setPackage(packageName), PendingIntent.FLAG_MUTABLE)
        um.requestPermission(d, pi)
    }

    private fun openDev(d: UsbDevice, res: MethodChannel.Result) {
        var itf = d.getInterface(0)
        for (i in 0 until d.interfaceCount) {
            if (d.getInterface(i).interfaceClass == 8) itf = d.getInterface(i)
        }
        val c = um.openDevice(d)
        if (c == null) {
            res.error("OPEN", "Device open nahi hui", null)
            return
        }
        c.claimInterface(itf, true)
        ifId = itf.id
        for (i in 0 until itf.endpointCount) {
            val e = itf.getEndpoint(i)
            if (e.type == UsbConstants.USB_ENDPOINT_XFER_BULK) {
                if (e.direction == UsbConstants.USB_DIR_IN) inEp = e else outEp = e
            }
        }
        conn = c
        val cap = ByteArray(8)
        val cb = ByteArray(10)
        cb[0] = 0x25
        if (!cmd(cb, cap)) {
            res.error("CAP", "Drive ki capacity read nahi hui", null)
            return
        }
        val bb = ByteBuffer.wrap(cap)
        total = (bb.int.toLong() and 0xFFFFFFFFL) + 1
        bs = bb.int
        res.success(mapOf("blocks" to total, "bs" to bs))
    }

    // ---------- SCSI over USB (Bulk-Only Transport) ----------
    private fun cmd(cb: ByteArray, data: ByteArray): Boolean {
        val ok = cmd0(cb, data)
        if (!ok) fix()
        return ok
    }

    private fun cmd0(cb: ByteArray, data: ByteArray): Boolean {
        val c = conn ?: return false
        val i = inEp ?: return false
        val o = outEp ?: return false
        val w = ByteBuffer.allocate(31).order(ByteOrder.LITTLE_ENDIAN)
        w.putInt(0x43425355)
        w.putInt(tag++)
        w.putInt(data.size)
        w.put(0x80.toByte())
        w.put(0.toByte())
        w.put(cb.size.toByte())
        w.put(cb)
        if (c.bulkTransfer(o, w.array(), 31, 3000) != 31) return false
        var off = 0
        while (off < data.size) {
            val n = minOf(16384, data.size - off)
            val r = c.bulkTransfer(i, data, off, n, 5000)
            if (r <= 0) return false
            off += r
        }
        val s = ByteArray(13)
        if (c.bulkTransfer(i, s, 13, 3000) != 13) return false
        return s[12].toInt() == 0
    }

    private fun fix() {
        val c = conn ?: return
        c.controlTransfer(0x21, 0xFF, 0, ifId, null, 0, 1000)
        inEp?.let { c.controlTransfer(0x02, 0x01, 0, it.address, null, 0, 1000) }
        outEp?.let { c.controlTransfer(0x02, 0x01, 0, it.address, null, 0, 1000) }
    }

    private fun read(lba: Long, cnt: Int, buf: ByteArray): Boolean {
        val b = ByteBuffer.allocate(10)
        b.put(0x28.toByte())
        b.put(0.toByte())
        b.putInt(lba.toInt())
        b.put(0.toByte())
        b.putShort(cnt.toShort())
        b.put(0.toByte())
        return cmd(b.array(), buf)
    }

    // ---------- Scan (file carving) ----------
    private fun sig(b: ByteArray, o: Int): Int {
        if (o + 8 > b.size) return 0
        if (u(b[o]) == 0xFF && u(b[o + 1]) == 0xD8 && u(b[o + 2]) == 0xFF && u(b[o + 3]) >= 0xC0) return 1
        if (u(b[o]) == 0x89 && u(b[o + 1]) == 0x50 && u(b[o + 2]) == 0x4E && u(b[o + 3]) == 0x47 &&
            u(b[o + 4]) == 0x0D && u(b[o + 5]) == 0x0A) return 2
        return 0
    }

    private fun scan() {
        cancel = false
        found.clear()
        working = true
        thread {
            val spc = 262144 / bs
            val piece = maxOf(1, 32768 / bs)
            val skip = (32L * 1024 * 1024) / bs
            var lba = 0L
            var jpg = 0
            var png = 0
            var errors = 0
            var consec = 0
            var last = 0L
            while (lba < total && !cancel) {
                val cnt = minOf(spc.toLong(), total - lba).toInt()
                val b = ByteArray(cnt * bs)
                var allBad = false
                if (!read(lba, cnt, b)) {
                    errors++
                    var good = 0
                    var s = 0
                    while (s < cnt && !cancel) {
                        val c = minOf(piece, cnt - s)
                        val t = ByteArray(c * bs)
                        if (read(lba + s, c, t)) {
                            System.arraycopy(t, 0, b, s * bs, c * bs)
                            good++
                        }
                        s += c
                    }
                    allBad = good == 0
                }
                if (allBad) consec++ else consec = 0
                for (i in 0 until cnt) {
                    val t = sig(b, i * bs)
                    if (t > 0) {
                        found.add(longArrayOf(lba + i, t.toLong()))
                        if (t == 1) jpg++ else png++
                    }
                }
                lba += cnt
                if (consec >= 3) {
                    lba += skip
                    consec = 0
                    errors++
                }
                val now = System.currentTimeMillis()
                if (now - last > 700) {
                    last = now
                    ui("progress", mapOf("p" to (lba * 100 / total).toInt(), "mb" to (lba * bs / 1048576).toInt(),
                        "err" to errors, "jpg" to jpg, "png" to png))
                }
            }
            working = false
            ui("scanDone", mapOf("jpg" to jpg, "png" to png))
        }
    }

    // ---------- Save ----------
    private fun readRange(lba: Long, sec: Int): ByteArray {
        val out = ByteArray(sec * bs)
        val spc = 262144 / bs
        var d = 0
        while (d < sec) {
            val c = minOf(spc, sec - d)
            val t = ByteArray(c * bs)
            if (read(lba + d, c, t)) System.arraycopy(t, 0, out, d * bs, c * bs)
            d += c
        }
        return out
    }

    private fun jpgEnd(d: ByteArray): Int {
        var i = 2
        while (i + 3 < d.size) {
            if (u(d[i]) != 0xFF) return d.size
            val m = u(d[i + 1])
            if (m == 0xD9) return i + 2
            if (m == 0xFF) { i++; continue }
            if (m in 0xD0..0xD8 || m == 0x01) { i += 2; continue }
            var j = i + 2 + ((u(d[i + 2]) shl 8) or u(d[i + 3]))
            if (m == 0xDA) {
                while (j + 1 < d.size) {
                    if (u(d[j]) == 0xFF) {
                        val n = u(d[j + 1])
                        if (n != 0 && n !in 0xD0..0xD7 && n != 0xFF) break
                    }
                    j++
                }
            }
            i = j
        }
        return d.size
    }

    private fun pngEnd(d: ByteArray): Int {
        var i = 8
        while (i + 12 <= d.size) {
            val len = ByteBuffer.wrap(d, i, 4).int
            if (len < 0) return d.size
            if (u(d[i + 4]) == 0x49 && u(d[i + 5]) == 0x45 && u(d[i + 6]) == 0x4E && u(d[i + 7]) == 0x44) return i + 12
            i += 12 + len
        }
        return d.size
    }

    private fun write(name: String, mime: String, d: ByteArray, len: Int) {
        if (Build.VERSION.SDK_INT < 29) return
        val v = ContentValues()
        v.put(MediaStore.MediaColumns.DISPLAY_NAME, name)
        v.put(MediaStore.MediaColumns.MIME_TYPE, mime)
        v.put(MediaStore.MediaColumns.RELATIVE_PATH, "Download/Recovered")
        val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v) ?: return
        contentResolver.openOutputStream(uri)?.use { it.write(d, 0, len) }
    }

    private fun save() {
        cancel = false
        working = true
        thread {
            var ok = 0
            val maxSec = ((20L * 1024 * 1024) / bs).toInt()
            for (k in found.indices) {
                if (cancel) break
                val lba = found[k][0]
                val type = found[k][1].toInt()
                val next = if (k + 1 < found.size) found[k + 1][0] else lba + maxSec
                val sec = minOf(next - lba, maxSec.toLong()).toInt()
                val data = readRange(lba, sec)
                if (type == 1) write("rec_${k + 1}.jpg", "image/jpeg", data, jpgEnd(data))
                else write("rec_${k + 1}.png", "image/png", data, pngEnd(data))
                ok++
                if (k % 3 == 0) ui("saved", mapOf("n" to ok, "t" to found.size))
            }
            working = false
            ui("done", ok)
        }
    }
}
