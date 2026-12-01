package org.kdx.shell.droid

import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket

/**
 * One running BootBox machine: QEMU inside DroidSystem, the NBD servers that hand it the picked ISO and the USB
 * drive, its VNC screen (shown by KDX's own VNC view) and its monitor (power button, reset, changing discs).
 */
class BootSession(
    val sys: DebianSystem,
    val machine: BootBox.Machine,
    /** Opens a media string (content://…, file:…, usb:…) as a disk; KDX does this with Android's APIs. */
    private val openMedia: (media: String, writable: Boolean) -> BlockDevice,
    val logFile: File,
    /** Full phone mode: the phone-shaped screen resolution (see BootBox.screenFor). */
    private val screen: Pair<Int, Int>? = null,
    private val status: (String?) -> Unit = {},
) {
    @Volatile var process: Process? = null; private set
    private val servers = java.util.concurrent.CopyOnWriteArrayList<NbdServer>()
    @Volatile private var cdServer: NbdServer? = null
    @Volatile private var usbServer: NbdServer? = null
    val lines = java.util.concurrent.ConcurrentLinkedDeque<String>()
    @Volatile var vncPort = 0; private set
    @Volatile var monitorPort = 0; private set
    @Volatile var stopping = false; private set
    val startedAt = System.currentTimeMillis()

    val alive get() = process?.isAlive == true
    /** Bytes the machine read from / wrote to the USB drive. */
    val usbRead get() = usbServer?.bytesRead ?: 0L
    val usbWritten get() = usbServer?.bytesWritten ?: 0L
    /** A USB/ISO read error (the drive was pulled out…), or null. */
    val mediaError get() = servers.firstNotNullOfOrNull { it.lastError }

    private fun log(l: String) {
        lines.addLast(l); while (lines.size > 400) lines.pollFirst()
        LinuxDisplay.appendCapped(logFile, l)
    }

    private fun host(path: String) = File(sys.root, path.removePrefix("/"))

    private fun serve(media: String, writable: Boolean): NbdServer {
        val dev = openMedia(media, writable)
        return NbdServer(dev).start().also { servers += it }
    }

    /** Prepares everything and starts QEMU; returns once its screen is up. Throws with a readable reason. */
    fun start() {
        logFile.parentFile?.mkdirs()
        logFile.writeText("BootBox – ${machine.name} – ${java.util.Date()}\n")
        val m = machine
        if (!BootBox.isInstalled(sys, m.arch)) throw IOException(
            if (m.arch == BootBox.ARCH_AARCH64) "ARM64 machines aren't installed – run: bootbox-setup arm" else "QEMU isn't installed – run: bootbox-setup")
        host("${BootBox.VM_DIR}/${m.id}").mkdirs()
        // virtual hard disk (created empty the first time)
        var disk: String? = null
        if (m.diskGb > 0) {
            if (!host(m.diskPath).isFile) {
                status("Creating the ${m.diskGb} GB virtual hard disk…")
                val rc = sys.run("qemu-img create -f qcow2 '${m.diskPath}' ${m.diskGb}G 2>&1", ::log)
                if (rc != 0) throw IOException("couldn't create the virtual hard disk (code $rc)")
            }
            disk = m.diskPath
        }
        // UEFI firmware and this machine's own copy of its settings
        var firmware: BootBox.Firmware? = null
        if (m.usesUefi) {
            firmware = BootBox.firmwareCandidates(m.arch).firstOrNull { host(it.code).isFile && (it.vars == null || host(it.vars).isFile) }
                ?: throw IOException("UEFI firmware is missing – run: bootbox-setup" + if (m.arch == BootBox.ARCH_AARCH64) " arm" else "")
            firmware.vars?.let { tpl -> if (!host(m.varsPath).isFile) host(tpl).copyTo(host(m.varsPath)) }
        }
        // the ISO and the USB drive, through NBD
        status("Opening the boot media…")
        val cd = m.cdrom?.let { runCatching { serve(it, false) }.getOrElse { e -> throw IOException("couldn't open ${m.cdromLabel ?: "the ISO"}: ${e.message}") } }
        cdServer = cd
        val usb = m.usb?.let { runCatching { serve(it, m.usbKeepChanges) }.getOrElse { e -> throw IOException("couldn't open ${m.usbLabel ?: "the USB drive"}: ${e.message}") } }
        usbServer = usb
        val drives = BootBox.Drives(cdrom = cd?.url, usb = usb?.url, usbSnapshot = usb == null || usb.device.readOnly, disk = disk)
        vncPort = freePort(5990..6089) ?: throw IOException("no free display port")
        monitorPort = freePort(6090..6189) ?: throw IOException("no free monitor port")
        val cmd = BootBox.command(m, drives, vncPort - 5900, monitorPort, firmware, screen = screen)
        log("$ " + cmd.joinToString(" "))
        status("Starting the virtual PC…")
        val p = sys.command(cmd, "/root").start()
        p.outputStream.close()
        process = p
        Thread({ runCatching { p.inputStream.bufferedReader().forEachLine { log(it) } } }, "bootbox-log").apply { isDaemon = true; start() }
        // wait for its screen (proot makes QEMU's start slower on a phone)
        val until = System.currentTimeMillis() + 90_000
        while (System.currentTimeMillis() < until) {
            if (stopping) { shutdown(); throw IOException("cancelled") }
            if (!p.isAlive) {
                Thread.sleep(300)
                shutdown()
                throw IOException(BootBox.errorFrom(lines.toList()) ?: "QEMU stopped (code ${runCatching { p.exitValue() }.getOrDefault(-1)})")
            }
            if (portOpen(vncPort)) { status(null); return }
            Thread.sleep(250)
        }
        shutdown()
        throw IOException("the virtual PC didn't start in time")
    }

    /** Sends one command to QEMU's monitor (`system_powerdown`, `system_reset`, `sendkey ctrl-alt-delete`…). */
    fun monitor(command: String): String {
        Socket().use { s ->
            s.connect(InetSocketAddress("127.0.0.1", monitorPort), 3000)
            s.soTimeout = 1500
            val out = s.getOutputStream()
            val input = s.getInputStream()
            val buf = ByteArray(8192)
            fun readSome(): String = runCatching { val n = input.read(buf); if (n > 0) String(buf, 0, n) else "" }.getOrDefault("")
            readSome() // banner + prompt
            out.write((command + "\n").toByteArray()); out.flush()
            Thread.sleep(200)
            return readSome().replace(Regex("\u001b\\[[0-9;]*[A-Za-z]"), "").replace("(qemu)", "").trim()
        }
    }

    /** The power button: the system inside shuts down by itself. */
    fun powerButton() = runCatching { monitor("system_powerdown") }
    fun reset() = runCatching { monitor("system_reset") }
    fun ctrlAltDel() = runCatching { monitor("sendkey ctrl-alt-delete") }
    fun pause(paused: Boolean) = runCatching { monitor(if (paused) "stop" else "cont") }

    /** Puts another ISO in the CD drive (null = eject). */
    fun changeCd(media: String?) {
        val old = cdServer
        if (media == null) { monitor("eject -f cd0") }
        else {
            val s = serve(media, false)
            monitor("change cd0 ${s.url} raw read-only")
            cdServer = s
        }
        old?.let { servers -= it; it.close() }
    }

    /** Pulls the plug: ends QEMU and closes the media (the USB drive goes back to Android). */
    fun close() {
        stopping = true
        shutdown()
    }

    private fun shutdown() {
        process?.let { p ->
            if (p.isAlive) {
                runCatching { monitor("quit") }
                runCatching { p.waitFor(3, java.util.concurrent.TimeUnit.SECONDS) }
                if (p.isAlive) p.destroy()
            }
        }
        servers.forEach { it.close() }
        servers.clear()
    }

    companion object {
        fun portOpen(port: Int) = runCatching { Socket().use { it.connect(InetSocketAddress("127.0.0.1", port), 300) }; true }.getOrDefault(false)

        fun freePort(range: IntRange): Int? = range.firstOrNull { p ->
            !portOpen(p) && runCatching { ServerSocket(p, 1, InetAddress.getByName("127.0.0.1")).close(); true }.getOrDefault(false)
        }
    }
}
