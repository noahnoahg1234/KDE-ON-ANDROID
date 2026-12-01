package org.kdx.shell

import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.kdx.shell.droid.BootBox
import org.kdx.shell.droid.BulkPipe
import org.kdx.shell.droid.FileChannelDevice
import org.kdx.shell.droid.NbdServer
import org.kdx.shell.droid.RfbClient
import org.kdx.shell.droid.UsbScsiDisk
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.util.Random

/** A USB stick speaking Bulk-Only Transport + SCSI, backed by a byte array. */
class FakeBotDrive(val data: ByteArray, private val blockSize: Int = 512, var unitAttention: Int = 2) : BulkPipe {
    private val pendingIn = ArrayDeque<ByteArray>()
    private var writeLba = 0L
    private var writeLeft = 0
    private var writeTag = 0
    val commands = mutableListOf<Int>()

    private fun csw(tag: Int, status: Int) =
        ByteBuffer.allocate(13).order(ByteOrder.LITTLE_ENDIAN).putInt(UsbScsiDisk.CSW_SIGNATURE).putInt(tag).putInt(0).put(status.toByte()).array()

    override fun bulkOut(buf: ByteArray, off: Int, len: Int, timeoutMs: Int): Int {
        if (writeLeft > 0) { // data phase of a WRITE(10)
            System.arraycopy(buf, off, data, (writeLba * blockSize).toInt(), len)
            writeLba += len / blockSize; writeLeft -= len
            if (writeLeft == 0) pendingIn.addLast(csw(writeTag, 0))
            return len
        }
        val b = ByteBuffer.wrap(buf, off, len).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(31, len)
        assertEquals(UsbScsiDisk.CBW_SIGNATURE, b.getInt(off))
        val tag = b.getInt(off + 4)
        val cb = ByteBuffer.wrap(buf.copyOfRange(off + 15, off + 31))
        val op = cb.get(0).toInt() and 0xFF
        commands += op
        fun reply(bytes: ByteArray) { bytes.toList().chunked(UsbScsiDisk.CHUNK).forEach { pendingIn.addLast(it.toByteArray()) }; pendingIn.addLast(csw(tag, 0)) }
        when (op) {
            0x00 -> pendingIn.addLast(csw(tag, if (unitAttention-- > 0) 1 else 0)) // TEST UNIT READY
            0x03 -> reply(ByteArray(18).also { it[0] = 0x70 })                     // REQUEST SENSE
            0x12 -> reply(ByteArray(36).also { "FakeCo  ".toByteArray().copyInto(it, 8); "Boot Stick      ".toByteArray().copyInto(it, 16) })
            0x1A -> reply(ByteArray(4))                                              // MODE SENSE: not write-protected
            0x25 -> reply(ByteBuffer.allocate(8).putInt(data.size / blockSize - 1).putInt(blockSize).array())
            0x28 -> {
                val lba = cb.getInt(2).toLong() and 0xFFFFFFFFL
                val n = cb.getShort(7).toInt() and 0xFFFF
                reply(data.copyOfRange((lba * blockSize).toInt(), ((lba + n) * blockSize).toInt()))
            }
            0x2A -> { writeLba = cb.getInt(2).toLong() and 0xFFFFFFFFL; writeLeft = (cb.getShort(7).toInt() and 0xFFFF) * blockSize; writeTag = tag }
            0x35 -> pendingIn.addLast(csw(tag, 0))
            else -> pendingIn.addLast(csw(tag, 1))
        }
        return 31
    }

    override fun bulkIn(buf: ByteArray, off: Int, len: Int, timeoutMs: Int): Int {
        val p = pendingIn.removeFirstOrNull() ?: return -1
        assertTrue("asked for $len bytes, drive sends ${p.size}", p.size <= len)
        System.arraycopy(p, 0, buf, off, p.size)
        return p.size
    }

    override fun resetRecovery() { pendingIn.clear() }
    override fun clearInHalt() {}
}

/** The client half of NBD (fixed newstyle, NBD_OPT_GO), as QEMU speaks it. */
private class NbdClient(port: Int) : AutoCloseable {
    private val sock = Socket("127.0.0.1", port)
    private val input = DataInputStream(sock.getInputStream())
    private val out = DataOutputStream(sock.getOutputStream())
    var size = 0L; var flags = 0
    private var handle = 1L

    init {
        assertEquals(NbdServer.NBDMAGIC, input.readLong()); assertEquals(NbdServer.IHAVEOPT, input.readLong())
        assertTrue(input.readUnsignedShort() and NbdServer.HS_FIXED_NEWSTYLE != 0)
        out.writeInt(NbdServer.HS_FIXED_NEWSTYLE or NbdServer.HS_NO_ZEROES)
        // an option QEMU sends that this server doesn't do: must be refused politely
        option(8, ByteArray(0)); assertEquals(NbdServer.REP_ERR_UNSUP, readReply().first)
        option(NbdServer.OPT_GO, ByteBuffer.allocate(6).putInt(0).putShort(0).array())
        while (true) {
            val (type, data) = readReply()
            if (type == NbdServer.REP_ACK) break
            assertEquals(NbdServer.REP_INFO, type)
            val bb = ByteBuffer.wrap(data)
            if (bb.short.toInt() == NbdServer.INFO_EXPORT) { size = bb.long; flags = bb.short.toInt() and 0xFFFF }
        }
    }

    private fun option(opt: Int, data: ByteArray) { out.writeLong(NbdServer.IHAVEOPT); out.writeInt(opt); out.writeInt(data.size); out.write(data); out.flush() }
    private fun readReply(): Pair<Int, ByteArray> {
        assertEquals(NbdServer.OPT_REPLY_MAGIC, input.readLong()); input.readInt()
        val type = input.readInt(); val data = ByteArray(input.readInt()).also { input.readFully(it) }
        return type to data
    }

    private fun request(type: Int, offset: Long, len: Int, payload: ByteArray? = null): Int {
        val h = handle++
        out.writeInt(NbdServer.REQUEST_MAGIC); out.writeShort(0); out.writeShort(type); out.writeLong(h); out.writeLong(offset); out.writeInt(len)
        payload?.let { out.write(it) }; out.flush()
        assertEquals(NbdServer.SIMPLE_REPLY_MAGIC, input.readInt())
        val err = input.readInt(); assertEquals(h, input.readLong())
        return err
    }

    fun read(offset: Long, len: Int): ByteArray? {
        if (request(NbdServer.CMD_READ, offset, len) != 0) return null
        return ByteArray(len).also { input.readFully(it) }
    }
    fun write(offset: Long, data: ByteArray) = request(NbdServer.CMD_WRITE, offset, data.size, data)
    fun flush() = request(NbdServer.CMD_FLUSH, 0, 0)
    override fun close() { runCatching { request(NbdServer.CMD_DISC, 0, 0) }; sock.close() }
}

class BootBoxTest {
    private val tmp = Files.createTempDirectory("bootbox").toFile()

    @Test fun nbdServesAFileReadOnly() {
        val bytes = ByteArray(1_000_003).also { Random(1).nextBytes(it) }
        val f = File(tmp, "a.iso").apply { writeBytes(bytes) }
        NbdServer(FileChannelDevice.open(f)).start().use { s ->
            NbdClient(s.port).use { c ->
                assertEquals((bytes.size + 511L) / 512 * 512, c.size) // whole sectors, as QEMU expects
                assertTrue(c.flags and NbdServer.FLAG_READ_ONLY != 0)
                assertArrayEquals(bytes.copyOfRange(12345, 12345 + 70000), c.read(12345, 70000))
                // the sector padding past the end reads as zeros
                val tail = c.read(c.size - 1024, 1024)!!
                assertArrayEquals(bytes.copyOfRange(bytes.size - (1024 - (c.size - bytes.size).toInt()), bytes.size), tail.copyOf(1024 - (c.size - bytes.size).toInt()))
                assertTrue(tail.copyOfRange(1024 - (c.size - bytes.size).toInt(), 1024).all { it == 0.toByte() })
                assertNull(c.read(c.size, 512)) // past the end: an error, not a hang
                assertEquals(NbdServer.EPERM, c.write(0, ByteArray(512)))
            }
            // QEMU may reconnect: a second client works too
            NbdClient(s.port).use { c -> assertArrayEquals(bytes.copyOf(512), c.read(0, 512)) }
        }
        assertArrayEquals(bytes, f.readBytes())
    }

    @Test fun nbdWrites() {
        val f = File(tmp, "rw.img").apply { writeBytes(ByteArray(1 shl 20)) }
        NbdServer(FileChannelDevice.open(f, writable = true)).start().use { s ->
            NbdClient(s.port).use { c ->
                assertEquals(0, c.flags and NbdServer.FLAG_READ_ONLY)
                assertEquals(0, c.write(1000, ByteArray(5000) { 0xab.toByte() }))
                assertEquals(0, c.flush())
                assertEquals(0xab.toByte(), c.read(5999, 1)!![0])
            }
        }
        val b = f.readBytes()
        assertEquals(0, b[999].toInt()); assertEquals(0xab.toByte(), b[1000]); assertEquals(0xab.toByte(), b[5999]); assertEquals(0, b[6000].toInt())
    }

    @Test fun usbDriveReadsAndWritesAnyRange() {
        val data = ByteArray(4 * 1024 * 1024).also { Random(2).nextBytes(it) }
        val drive = FakeBotDrive(data.copyOf())
        val disk = UsbScsiDisk(drive, writable = true).open()
        assertEquals("FakeCo Boot Stick", disk.model)
        assertEquals(data.size.toLong(), disk.size)
        assertFalse(disk.readOnly)
        val buf = ByteArray(300_001)
        disk.read(777, buf, 0, buf.size)
        assertArrayEquals(data.copyOfRange(777, 777 + buf.size), buf)
        disk.write(510, ByteArray(1500) { 7 }, 0, 1500)
        assertEquals(data[509], drive.data[509]); assertEquals(7.toByte(), drive.data[510])
        assertEquals(7.toByte(), drive.data[2009]); assertEquals(data[2010], drive.data[2010])
        // large reads are split into SCSI commands of at most MAX_BYTES
        val reads = drive.commands.count { it == 0x28 }
        disk.read(0, ByteArray(1 shl 20), 0, 1 shl 20)
        assertEquals((1 shl 20) / UsbScsiDisk.MAX_BYTES, drive.commands.count { it == 0x28 } - reads)
    }

    @Test fun usbDriveIsReadOnlyUnlessAllowed() {
        val disk = UsbScsiDisk(FakeBotDrive(ByteArray(1 shl 20)), writable = false).open()
        assertTrue(disk.readOnly)
        assertThrows(java.io.IOException::class.java) { disk.write(0, ByteArray(512), 0, 512) }
    }

    @Test fun usbDriveOverNbd() {
        val data = ByteArray(1 shl 20).also { Random(3).nextBytes(it) }
        NbdServer(UsbScsiDisk(FakeBotDrive(data), writable = false).open()).start().use { s ->
            NbdClient(s.port).use { c -> assertArrayEquals(data.copyOfRange(4096, 4096 + 65536), c.read(4096, 65536)) }
        }
    }

    @Test fun commandLineForAPc() {
        val m = BootBox.Machine("vm1", "Ubuntu, 24.04", cdrom = "content://x", usb = "usb:1", diskGb = 20, boot = BootBox.BOOT_USB)
        val c = BootBox.command(m, BootBox.Drives(cdrom = "nbd://127.0.0.1:1", usb = "nbd://127.0.0.1:2", disk = m.diskPath), 91, 6100, null)
        assertEquals("/usr/bin/qemu-system-x86_64", c[0])
        assertEquals("Ubuntu,, 24.04", c[c.indexOf("-name") + 1]) // QEMU doubles commas in values
        assertTrue(c.contains("127.0.0.1:91"))
        assertTrue(c.contains("tcp:127.0.0.1:6100,server=on,wait=off"))
        assertTrue(c.contains("usb-storage,drive=usbstick,removable=on,bootindex=0,bus=xhci.0"))
        assertTrue(c.contains("if=none,id=usbstick,format=raw,file=nbd://127.0.0.1:2,snapshot=on"))
        assertTrue(c.contains("ide-cd,drive=cd0,bootindex=1"))
        assertTrue(c.contains("ide-hd,drive=hd0,bootindex=2"))
        assertTrue(c.contains("usb-tablet,bus=xhci.0")) // touch = absolute pointer
        // no ISO: an empty CD drive is still there (discs can be inserted later)
        val empty = BootBox.command(m.copy(cdrom = null), BootBox.Drives(), 91, 6100, null)
        assertTrue(empty.contains("if=none,id=cd0,media=cdrom,readonly=on"))
    }

    @Test fun commandLineForArmAndUefi() {
        val m = BootBox.Machine("a", "Debian ARM", arch = BootBox.ARCH_AARCH64, diskGb = 8, boot = BootBox.BOOT_CD)
        val fw = BootBox.firmwareCandidates(BootBox.ARCH_AARCH64).first()
        val c = BootBox.command(m, BootBox.Drives(cdrom = "nbd://127.0.0.1:1", disk = m.diskPath), 92, 6101, fw)
        assertEquals("/usr/bin/qemu-system-aarch64", c[0])
        assertTrue(c.contains("virt"))
        assertTrue(c.contains("if=pflash,format=raw,unit=0,readonly=on,file=${fw.code}"))
        assertTrue(c.contains("if=pflash,format=raw,unit=1,file=${m.varsPath}"))
        assertTrue(c.contains("scsi-cd,bus=scsi0.0,drive=cd0,bootindex=0"))
        assertTrue(c.contains("nvme,serial=bootbox0,drive=hd0,bootindex=2"))
        assertTrue(c.contains("usb-kbd,bus=xhci.0")) // ARM machines have no PS/2 keyboard
        assertFalse(c.contains("-boot"))
        val old = BootBox.command(BootBox.Machine("o", "DOS", legacyPc = true), BootBox.Drives(), 93, 6102, null)
        assertTrue(old.contains("pc")); assertTrue(old.contains("-usb")); assertTrue(old.contains("user,model=rtl8139"))
    }

    @Test fun machinesAndHelpers() {
        val list = listOf(BootBox.Machine("1", "A", cdrom = "content://a", cdromLabel = "a.iso"),
            BootBox.Machine("2", "B", arch = BootBox.ARCH_AARCH64, usb = "usb:x", usbKeepChanges = true, diskGb = 32, uefi = true))
        assertEquals(list, BootBox.loadAll(BootBox.saveAll(list)))
        assertEquals(emptyList<BootBox.Machine>(), BootBox.loadAll("not json"))
        assertEquals(BootBox.ARCH_AARCH64, BootBox.guessArch("debian-12.5.0-arm64-netinst.iso"))
        assertEquals(BootBox.ARCH_AARCH64, BootBox.guessArch("Fedora-Server-dvd-aarch64-40.iso"))
        assertEquals(BootBox.ARCH_X86_64, BootBox.guessArch("ubuntu-24.04-desktop-amd64.iso"))
        assertEquals(BootBox.ARCH_X86_64, BootBox.guessArch("charmander.iso"))
        assertEquals("ubuntu 24.04.1 desktop amd64", BootBox.nameFromFile("ubuntu-24.04.1-desktop-amd64.iso"))
        assertEquals(1280, BootBox.defaultRam(4000))
        assertEquals(512, BootBox.defaultRam(1000))
        assertEquals(4096, BootBox.defaultRam(16000))
        assertEquals("Could not open 'x': No such file", BootBox.errorFrom(listOf("hi", "qemu-system-x86_64: Could not open 'x': No such file")))
        assertTrue(UsbScsiDisk.isMassStorage(8, 6, 0x50))
        assertFalse(UsbScsiDisk.isMassStorage(8, 6, 0x62)) // UAS-only
        assertFalse(UsbScsiDisk.isMassStorage(3, 0, 0))
        assertTrue(BootBox.setupScript().contains("apt_install qemu-system-x86"))
    }

    @Test fun fullPhoneMode() {
        // half of the phone: memory in 256 MB steps, processors (one QEMU thread each)
        assertEquals(4096, BootBox.halfRam(8192))
        assertEquals(2816, BootBox.halfRam(5800))
        assertEquals(512, BootBox.halfRam(700))
        assertEquals(4, BootBox.halfCpus(8))
        assertEquals(1, BootBox.halfCpus(1))
        assertEquals(8, BootBox.halfCpus(24))
        // the phone's shape in landscape (held either way), at most 1920 wide
        assertEquals(1920 to 864, BootBox.screenFor(1080, 2400))
        assertEquals(1920 to 864, BootBox.screenFor(2400, 1080))
        assertEquals(1600 to 720, BootBox.screenFor(720, 1600))
        assertEquals(1920 to 886, BootBox.screenFor(1440, 3120))
        // saved with the machine
        val m = BootBox.Machine("f", "Full", fullPhone = true)
        assertEquals(m, BootBox.loadAll(BootBox.saveAll(listOf(m))).single())
        assertFalse(BootBox.Machine.fromJson(org.json.JSONObject("{\"id\":\"o\"}")).fullPhone) // older saved machines
        // the graphics card offers the phone-shaped resolution
        val pc = BootBox.command(m, BootBox.Drives(), 91, 6100, null, screen = 1920 to 864)
        assertTrue(pc.contains("VGA,vgamem_mb=64,edid=on,xres=1920,yres=864"))
        assertEquals("none", pc[pc.indexOf("-vga") + 1])
        val virtio = BootBox.command(m.copy(graphics = "virtio"), BootBox.Drives(), 91, 6100, null, screen = 1920 to 864)
        assertTrue(virtio.contains("virtio-vga,xres=1920,yres=864"))
        val arm = BootBox.command(m.copy(arch = BootBox.ARCH_AARCH64), BootBox.Drives(), 91, 6100, null, screen = 1600 to 720)
        assertTrue(arm.contains("virtio-gpu-pci,xres=1600,yres=720"))
        // without it: unchanged
        assertEquals("std", BootBox.command(m, BootBox.Drives(), 91, 6100, null)[BootBox.command(m, BootBox.Drives(), 91, 6100, null).indexOf("-vga") + 1])
    }

    private fun has(cmd: String) = System.getenv("PATH").orEmpty().split(':').any { File(it, cmd).canExecute() }

    /**
     * End to end (where QEMU is installed): a USB stick whose boot sector fills the screen with green "B"s is read
     * through UsbScsiDisk, served over NBD, booted by QEMU's BIOS, and shows on its VNC screen through RfbClient.
     */
    @Test fun bootsAUsbDriveInQemu() {
        assumeTrue("QEMU not installed", has("qemu-system-x86_64"))
        val img = ByteArray(1024 * 1024)
        intArrayOf(0xB8, 0x00, 0xB8, 0x8E, 0xC0, 0x31, 0xFF, 0xB9, 0xD0, 0x07, 0xB8, 0x42, 0x2F, 0xF3, 0xAB, 0xF4, 0xEB, 0xFD)
            .forEachIndexed { i, b -> img[i] = b.toByte() }
        img[510] = 0x55; img[511] = 0xAA.toByte()
        val usb = NbdServer(UsbScsiDisk(FakeBotDrive(img), writable = false).open()).start()
        val m = BootBox.Machine("t", "Test", ramMb = 256, cpus = 1, usb = "usb:x", boot = BootBox.BOOT_USB)
        val free = { r: IntRange -> r.first { p -> runCatching { java.net.ServerSocket(p).close(); true }.getOrDefault(false) } }
        val vnc = free(5990..6089); val mon = free(6090..6189)
        // with full phone mode's graphics card (a phone-shaped resolution): QEMU must accept it and still boot
        val p = ProcessBuilder(BootBox.command(m, BootBox.Drives(usb = usb.url), vnc - 5900, mon, null, screen = 1920 to 864)).redirectErrorStream(true).start()
        val log = StringBuffer()
        Thread { runCatching { p.inputStream.bufferedReader().forEachLine { log.appendLine(it) } } }.apply { isDaemon = true; start() }
        try {
            var rfb: RfbClient? = null
            val until = System.currentTimeMillis() + 30_000
            while (rfb == null && System.currentTimeMillis() < until) {
                assertTrue("QEMU stopped: $log", p.isAlive)
                rfb = runCatching { RfbClient(port = vnc, keepCursor = true).also { it.connect() } }.getOrNull()
                if (rfb == null) Thread.sleep(300)
            }
            assertNotNull("no VNC screen: $log", rfb)
            Thread { runCatching { rfb!!.loop() } }.apply { isDaemon = true; start() }
            var green = 0.0
            val until2 = System.currentTimeMillis() + 40_000
            while (green < 0.3 && System.currentTimeMillis() < until2) {
                Thread.sleep(1000)
                val px = rfb!!.pixels
                if (px.isNotEmpty()) green = px.count { (it shr 8 and 0xFF) > 0x90 && (it shr 16 and 0xFF) < 0x40 }.toDouble() / px.size
            }
            assertTrue("the USB drive didn't boot (green $green)\n$log", green > 0.3)
            assertTrue(usb.bytesRead >= 512)
            rfb!!.close()
        } finally { p.destroy(); usb.close() }
    }
}
