package org.kdx.shell.droid

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.os.Build
import java.io.IOException

/** USB drives plugged into the phone (USB-OTG), opened with Android's USB host API for BootBox. */
object AndroidUsbDrives {
    data class Drive(val key: String, val label: String, val device: UsbDevice)

    private const val ACTION_PERMISSION = "org.kdx.shell.USB_PERMISSION"

    /**
     * Vendor and product ID: the same every time the drive is plugged in, and before and after Android's permission
     * (the serial number is only readable after it, so it can't be part of the key).
     */
    fun keyOf(d: UsbDevice) = "%04x:%04x".format(d.vendorId, d.productId)

    private fun massStorage(d: UsbDevice): UsbInterface? = (0 until d.interfaceCount).map { d.getInterface(it) }
        .firstOrNull { UsbScsiDisk.isMassStorage(it.interfaceClass, it.interfaceSubclass, it.interfaceProtocol) }

    fun list(ctx: Context): List<Drive> {
        val um = ctx.getSystemService(Context.USB_SERVICE) as? UsbManager ?: return emptyList()
        return um.deviceList.values.filter { massStorage(it) != null }.map { d ->
            val name = listOfNotNull(d.manufacturerName?.trim(), d.productName?.trim()).filter { it.isNotEmpty() }.joinToString(" ")
            Drive(keyOf(d), name.ifEmpty { "USB drive %04x:%04x".format(d.vendorId, d.productId) }, d)
        }
    }

    fun hasPermission(ctx: Context, d: UsbDevice) = (ctx.getSystemService(Context.USB_SERVICE) as UsbManager).hasPermission(d)

    /** Asks Android for access to the drive (a system dialog); [done] gets the answer on the main thread. */
    fun requestPermission(ctx: Context, d: UsbDevice, done: (Boolean) -> Unit) {
        val um = ctx.getSystemService(Context.USB_SERVICE) as UsbManager
        if (um.hasPermission(d)) { done(true); return }
        val app = ctx.applicationContext
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) {
                runCatching { app.unregisterReceiver(this) }
                done(i.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false) || um.hasPermission(d))
            }
        }
        val filter = IntentFilter(ACTION_PERMISSION)
        registerPrivate(app, receiver, filter)
        // Android fills in the answer, so the intent must stay mutable (and explicit, as Android 14 requires for that)
        val flags = if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
        val pi = PendingIntent.getBroadcast(app, 0, Intent(ACTION_PERMISSION).setPackage(app.packageName), flags)
        um.requestPermission(d, pi)
    }

    @Suppress("UnspecifiedRegisterReceiverFlag")
    private fun registerPrivate(app: Context, receiver: BroadcastReceiver, filter: IntentFilter) {
        if (Build.VERSION.SDK_INT >= 33) app.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        else app.registerReceiver(receiver, filter)
    }

    /** Opens the drive as a disk (claims it from Android, which unmounts it while BootBox uses it). */
    fun open(ctx: Context, d: UsbDevice, writable: Boolean): BlockDevice {
        val um = ctx.getSystemService(Context.USB_SERVICE) as UsbManager
        if (!um.hasPermission(d)) throw IOException("no permission for the USB drive")
        val iface = massStorage(d) ?: throw IOException("not a USB drive")
        val conn = um.openDevice(d) ?: throw IOException("couldn't open the USB drive")
        if (!conn.claimInterface(iface, true)) { conn.close(); throw IOException("couldn't take over the USB drive from Android") }
        val eps = (0 until iface.endpointCount).map { iface.getEndpoint(it) }.filter { it.type == UsbConstants.USB_ENDPOINT_XFER_BULK }
        val inEp = eps.firstOrNull { it.direction == UsbConstants.USB_DIR_IN }
        val outEp = eps.firstOrNull { it.direction == UsbConstants.USB_DIR_OUT }
        if (inEp == null || outEp == null) { conn.releaseInterface(iface); conn.close(); throw IOException("the USB drive has no bulk endpoints") }
        val pipe = Pipe(conn, iface, inEp, outEp)
        return try { UsbClosingDisk(pipe, writable).also { it.open() } } catch (e: Exception) { pipe.close(); throw e }
    }

    private class UsbClosingDisk(private val pipe: Pipe, writable: Boolean) : BlockDevice {
        val disk = UsbScsiDisk(pipe, 0, writable)
        fun open() = disk.open()
        override val size get() = disk.size
        override val readOnly get() = disk.readOnly
        override fun read(offset: Long, buf: ByteArray, off: Int, len: Int) = disk.read(offset, buf, off, len)
        override fun write(offset: Long, buf: ByteArray, off: Int, len: Int) = disk.write(offset, buf, off, len)
        override fun flush() = disk.flush()
        override fun close() { runCatching { disk.flush() }; pipe.close() }
    }

    private class Pipe(val conn: UsbDeviceConnection, val iface: UsbInterface, val inEp: UsbEndpoint, val outEp: UsbEndpoint) : BulkPipe {
        override fun bulkOut(buf: ByteArray, off: Int, len: Int, timeoutMs: Int) = conn.bulkTransfer(outEp, buf, off, len, timeoutMs)
        override fun bulkIn(buf: ByteArray, off: Int, len: Int, timeoutMs: Int) = conn.bulkTransfer(inEp, buf, off, len, timeoutMs)
        private fun clearHalt(ep: UsbEndpoint) {
            // CLEAR_FEATURE(ENDPOINT_HALT) to the endpoint
            conn.controlTransfer(0x02, 0x01, 0, ep.address, null, 0, 2000)
        }
        override fun clearInHalt() = clearHalt(inEp)
        override fun resetRecovery() {
            // Bulk-Only Mass Storage Reset (class request 0xFF), then clear both endpoints
            conn.controlTransfer(0x21, 0xFF, 0, iface.id, null, 0, 2000)
            clearHalt(inEp); clearHalt(outEp)
        }
        override fun maxLun(): Int {
            val b = ByteArray(1)
            return if (conn.controlTransfer(0xA1, 0xFE, 0, iface.id, b, 1, 2000) == 1) b[0].toInt() and 0x0F else 0
        }
        fun close() { runCatching { conn.releaseInterface(iface) }; runCatching { conn.close() } }
    }
}
