package org.kdx.shell.droid

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * The two bulk endpoints of a USB mass-storage device (and its control pipe for error recovery). Android's
 * UsbDeviceConnection on a phone; a fake drive in tests.
 */
interface BulkPipe {
    /** Sends [len] bytes; returns how many were sent, or < 0 on error. */
    fun bulkOut(buf: ByteArray, off: Int, len: Int, timeoutMs: Int): Int
    /** Receives up to [len] bytes; returns how many arrived, or < 0 on error (e.g. the endpoint stalled). */
    fun bulkIn(buf: ByteArray, off: Int, len: Int, timeoutMs: Int): Int
    /** Bulk-Only Mass Storage Reset and clearing both endpoints' halt (after a stall or a phase error). */
    fun resetRecovery()
    /** Clears a stalled bulk-in endpoint (the drive refused a data phase). */
    fun clearInHalt()
    /** Logical units the drive reports (Get Max LUN + 1); 1 for most USB sticks. */
    fun maxLun(): Int = 0
}

/**
 * A USB drive (USB stick, SD-card reader, external disk, a phone's "boot USB") as a [BlockDevice], talking SCSI over
 * USB Bulk-Only Transport itself – Android doesn't give apps block devices, only the raw USB device.
 * QEMU boots it through [NbdServer].
 */
class UsbScsiDisk(private val pipe: BulkPipe, private val lun: Int = 0, writable: Boolean = false) : BlockDevice {
    private var tag = 1
    var blockSize = 512; private set
    var blocks = 0L; private set
    /** Vendor + product from INQUIRY, e.g. "SanDisk Ultra". */
    var model = ""; private set
    private var writeProtected = false
    private val wantWrite = writable

    override val size get() = blocks * blockSize
    override val readOnly get() = !wantWrite || writeProtected

    /** Gets the drive ready (it may need a few tries after being plugged in) and reads its size. */
    fun open(): UsbScsiDisk {
        val inq = ByteArray(36)
        runCatching { command(cdb(0x12, 0, 0, 0, 36, 0), inq, 0, 36, input = true) }
        model = (String(inq, 8, 8, Charsets.US_ASCII).trim() + " " + String(inq, 16, 16, Charsets.US_ASCII).trim()).trim()
        // TEST UNIT READY until it is (the first answers are often "unit attention: medium changed")
        var ready = false
        for (i in 0 until 10) {
            if (runCatching { command(ByteArray(6), null, 0, 0, input = false) }.isSuccess) { ready = true; break }
            runCatching { requestSense() }
            Thread.sleep(if (i < 3) 50L else 300L)
        }
        if (!ready) throw IOException("the USB drive isn't ready (no medium, or it needs to spin up)")
        readCapacity()
        // MODE SENSE(6): bit 7 of the device-specific parameter = write protected (a locked SD card, a read-only stick)
        runCatching {
            val ms = ByteArray(4)
            command(cdb(0x1A, 0, 0x3F, 0, 4, 0), ms, 0, 4, input = true)
            writeProtected = ms[2].toInt() and 0x80 != 0
        }
        return this
    }

    private fun readCapacity() {
        val cap = ByteArray(8)
        retry { command(cdb(0x25, 0, 0, 0, 0, 0, 0, 0, 0, 0), cap, 0, 8, input = true) }
        val bb = ByteBuffer.wrap(cap)
        var last = bb.int.toLong() and 0xFFFFFFFFL
        blockSize = bb.int
        if (last == 0xFFFFFFFFL) { // bigger than 2 TiB: READ CAPACITY(16)
            val c16 = ByteArray(32)
            val cmd = ByteArray(16).also { it[0] = 0x9E.toByte(); it[1] = 0x10; it[13] = 32 }
            retry { command(cmd, c16, 0, 32, input = true) }
            val b = ByteBuffer.wrap(c16)
            last = b.long; blockSize = b.int
        }
        if (blockSize !in 256..65536) throw IOException("unusual block size $blockSize")
        blocks = last + 1
    }

    override fun read(offset: Long, buf: ByteArray, off: Int, len: Int) = transfer(offset, buf, off, len, write = false)

    override fun write(offset: Long, buf: ByteArray, off: Int, len: Int) {
        if (readOnly) throw IOException(if (writeProtected) "the USB drive is write-protected" else "read-only")
        transfer(offset, buf, off, len, write = true)
    }

    override fun flush() { if (!readOnly) runCatching { command(cdb(0x35, 0, 0, 0, 0, 0, 0, 0, 0, 0), null, 0, 0, input = false) } }

    /** Any byte range: whole blocks go straight through; partial blocks at the edges are read, patched and written. */
    private fun transfer(offset: Long, buf: ByteArray, off: Int, len: Int, write: Boolean) {
        if (len == 0) return
        if (offset < 0 || offset + len > size) throw IOException("outside the drive")
        val bs = blockSize
        var pos = offset; var o = off; var left = len
        // leading partial block
        val head = (pos % bs).toInt()
        if (head != 0 || left < bs) {
            val n = minOf(bs - head, left)
            val tmp = ByteArray(bs)
            val lba = pos / bs
            blockIo(lba, 1, tmp, 0, write = false)
            if (write) { System.arraycopy(buf, o, tmp, head, n); blockIo(lba, 1, tmp, 0, write = true) }
            else System.arraycopy(tmp, head, buf, o, n)
            pos += n; o += n; left -= n
        }
        // whole blocks, in chunks
        val whole = left / bs
        if (whole > 0) {
            var lba = pos / bs; var done = 0
            while (done < whole) {
                val n = minOf(whole - done, MAX_BYTES / bs)
                blockIo(lba, n, buf, o, write)
                lba += n; done += n; o += n * bs
            }
            pos += whole.toLong() * bs; left -= whole * bs
        }
        // trailing partial block
        if (left > 0) {
            val tmp = ByteArray(bs)
            val lba = pos / bs
            blockIo(lba, 1, tmp, 0, write = false)
            if (write) { System.arraycopy(buf, o, tmp, 0, left); blockIo(lba, 1, tmp, 0, write = true) }
            else System.arraycopy(tmp, 0, buf, o, left)
        }
    }

    private fun blockIo(lba: Long, count: Int, buf: ByteArray, off: Int, write: Boolean) {
        val cmd = if (lba + count > 0xFFFFFFFFL) {
            ByteBuffer.allocate(16).put((if (write) 0x8A else 0x88).toByte()).put(0).putLong(lba).putInt(count).put(0).put(0).array()
        } else {
            ByteBuffer.allocate(10).put((if (write) 0x2A else 0x28).toByte()).put(0).putInt(lba.toInt())
                .put(0).putShort(count.toShort()).put(0).array()
        }
        retry { command(cmd, buf, off, count * blockSize, input = !write) }
    }

    /** Retries a command a few times (after reading the drive's sense data), as drives sometimes need. */
    private fun retry(block: () -> Unit) {
        var last: Exception? = null
        repeat(3) { i ->
            try { block(); return } catch (e: IOException) {
                last = e
                runCatching { requestSense() }
                if (i > 0) Thread.sleep(100)
            }
        }
        throw last!!
    }

    private fun requestSense(): ByteArray {
        val s = ByteArray(18)
        command(cdb(0x03, 0, 0, 0, 18, 0), s, 0, 18, input = true)
        return s
    }

    /** One SCSI command through Bulk-Only Transport: command block wrapper, data phase, status wrapper. */
    @Synchronized
    fun command(cb: ByteArray, data: ByteArray?, off: Int, len: Int, input: Boolean) {
        val t = tag++
        val cbw = ByteBuffer.allocate(31).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(CBW_SIGNATURE).putInt(t).putInt(len).put(if (input) 0x80.toByte() else 0).put(lun.toByte()).put(cb.size.toByte())
            .put(cb.copyOf(16)).array()
        if (pipe.bulkOut(cbw, 0, 31, TIMEOUT) != 31) { pipe.resetRecovery(); throw IOException("USB drive didn't take the command") }
        var stalled = false
        if (len > 0 && data != null) {
            var done = 0
            while (done < len) {
                val n = minOf(CHUNK, len - done)
                val r = if (input) pipe.bulkIn(data, off + done, n, TIMEOUT) else pipe.bulkOut(data, off + done, n, TIMEOUT)
                if (r < 0) { stalled = true; break }
                done += r
                if (input && r < n) break // short packet: the drive sent less than asked (the status says how much)
            }
            if (stalled) pipe.clearInHalt()
        }
        val csw = ByteArray(13)
        var got = pipe.bulkIn(csw, 0, 13, TIMEOUT)
        if (got < 0) { pipe.clearInHalt(); got = pipe.bulkIn(csw, 0, 13, TIMEOUT) } // stalled status: clear and read it again
        val b = ByteBuffer.wrap(csw).order(ByteOrder.LITTLE_ENDIAN)
        if (got != 13 || b.getInt(0) != CSW_SIGNATURE || b.getInt(4) != t) {
            pipe.resetRecovery(); throw IOException("USB drive answered out of step")
        }
        when (csw[12].toInt()) {
            0 -> if (stalled) throw IOException("USB transfer stalled")
            1 -> throw IOException("USB drive reported an error (command 0x%02x)".format(cb[0].toInt() and 0xFF))
            else -> { pipe.resetRecovery(); throw IOException("USB drive phase error") }
        }
    }

    companion object {
        const val CBW_SIGNATURE = 0x43425355
        const val CSW_SIGNATURE = 0x53425355
        /** Per bulk transfer: Android before 9 can't do more in one call. */
        const val CHUNK = 16384
        /** Per SCSI read/write command. */
        const val MAX_BYTES = 128 * 1024
        const val TIMEOUT = 15000

        private fun cdb(vararg b: Int) = ByteArray(b.size) { b[it].toByte() }

        /** USB interface class 8 (mass storage), SCSI command set (6), bulk-only transport (0x50). */
        fun isMassStorage(cls: Int, subclass: Int, protocol: Int) = cls == 8 && protocol == 0x50 && subclass in setOf(6, 5, 2)
    }
}
