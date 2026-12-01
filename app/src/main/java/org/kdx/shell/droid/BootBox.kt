package org.kdx.shell.droid

import org.json.JSONArray
import org.json.JSONObject

/**
 * BootBox: boots ISO images and USB drives on the phone, in a virtual PC (QEMU, running inside DroidSystem).
 *
 * - **ISO / disk image files** are picked with Android's file picker; KDX opens them and QEMU reads them over
 *   [NbdServer] (inside proot, content:// documents and other apps' storage aren't files).
 * - **USB drives** (USB-OTG) are read by KDX itself through Android's USB host API ([UsbScsiDisk]) and appear in the
 *   virtual PC as a USB stick it can boot from – like plugging it into a PC.
 * - **Virtual hard disk**: a qcow2 file inside DroidSystem, to install the booted system onto.
 *
 * There is no KVM for apps on Android, so QEMU translates the CPU (TCG): fine for installers, live Linux systems,
 * rescue tools and older operating systems; modern desktops run slowly.
 */
object BootBox {
    const val ARCH_X86_64 = "x86_64"
    const val ARCH_AARCH64 = "aarch64"
    const val BOOT_CD = "cd"
    const val BOOT_USB = "usb"
    const val BOOT_DISK = "disk"

    /** QEMU's executables inside DroidSystem. */
    fun qemuBinary(arch: String) = if (arch == ARCH_AARCH64) "/usr/bin/qemu-system-aarch64" else "/usr/bin/qemu-system-x86_64"

    fun isInstalled(sys: DebianSystem, arch: String = ARCH_X86_64) = sys.hasCommand(qemuBinary(arch).removePrefix("/")) &&
        sys.hasCommand("usr/bin/qemu-img")

    /** Where a virtual machine's own files (hard disk, UEFI settings) live inside DroidSystem. */
    const val VM_DIR = "/root/BootBox"

    /** Firmware files: [code] read-only, [vars] a template copied per machine (its UEFI settings). */
    data class Firmware(val code: String, val vars: String?)

    /** UEFI firmware locations in Debian/Ubuntu packages, newest layout first. */
    fun firmwareCandidates(arch: String): List<Firmware> = if (arch == ARCH_AARCH64) listOf(
        Firmware("/usr/share/AAVMF/AAVMF_CODE.fd", "/usr/share/AAVMF/AAVMF_VARS.fd"),
        Firmware("/usr/share/qemu-efi-aarch64/QEMU_EFI.fd", null),
    ) else listOf(
        Firmware("/usr/share/OVMF/OVMF_CODE_4M.fd", "/usr/share/OVMF/OVMF_VARS_4M.fd"),
        Firmware("/usr/share/OVMF/OVMF_CODE.fd", "/usr/share/OVMF/OVMF_VARS.fd"),
    )

    /**
     * One virtual PC. Media strings: `content://…` (a picked document), `file:/storage/…` (a file KDX can read),
     * `usb:<key>` (a USB drive, see [AndroidUsbDrives.keyOf]).
     */
    data class Machine(
        val id: String,
        val name: String,
        val arch: String = ARCH_X86_64,
        val ramMb: Int = 2048,
        val cpus: Int = 2,
        /** UEFI firmware instead of the classic BIOS (needed by some installers, e.g. Windows 11; always on for ARM). */
        val uefi: Boolean = false,
        /** An older PC (i440FX chipset, IDE, USB 1.1) for old systems such as DOS, Windows 98/XP. */
        val legacyPc: Boolean = false,
        val cdrom: String? = null,
        val cdromLabel: String? = null,
        val usb: String? = null,
        val usbLabel: String? = null,
        /** Write changes to the real USB drive; off = changes are kept in a temporary file and dropped at power-off. */
        val usbKeepChanges: Boolean = false,
        /** Size of the virtual hard disk in GB (0 = none). Created on first start. */
        val diskGb: Int = 0,
        val boot: String = BOOT_CD,
        val network: Boolean = true,
        /** "std" (works everywhere), "virtio" (modern Linux, resizable), "cirrus" (very old systems). */
        val graphics: String = "std",
        /**
         * Full phone mode: the machine fills the whole screen (landscape, no Android bars, a screen resolution with the
         * phone's shape) and gets half of the phone's memory and processors instead of [ramMb] and [cpus].
         */
        val fullPhone: Boolean = false,
    ) {
        val diskPath get() = "$VM_DIR/$id/disk.qcow2"
        val varsPath get() = "$VM_DIR/$id/uefi-vars.fd"
        val usesUefi get() = uefi || arch == ARCH_AARCH64

        fun toJson(): JSONObject = JSONObject().put("id", id).put("name", name).put("arch", arch).put("ram", ramMb).put("cpus", cpus)
            .put("uefi", uefi).put("legacy", legacyPc).put("cdrom", cdrom ?: "").put("cdromLabel", cdromLabel ?: "")
            .put("usb", usb ?: "").put("usbLabel", usbLabel ?: "").put("usbKeep", usbKeepChanges).put("diskGb", diskGb)
            .put("boot", boot).put("net", network).put("gfx", graphics).put("full", fullPhone)

        companion object {
            fun fromJson(o: JSONObject) = Machine(
                id = o.getString("id"), name = o.optString("name", "Virtual PC"), arch = o.optString("arch", ARCH_X86_64),
                ramMb = o.optInt("ram", 2048), cpus = o.optInt("cpus", 2), uefi = o.optBoolean("uefi"), legacyPc = o.optBoolean("legacy"),
                cdrom = o.optString("cdrom").ifEmpty { null }, cdromLabel = o.optString("cdromLabel").ifEmpty { null },
                usb = o.optString("usb").ifEmpty { null }, usbLabel = o.optString("usbLabel").ifEmpty { null },
                usbKeepChanges = o.optBoolean("usbKeep"), diskGb = o.optInt("diskGb"), boot = o.optString("boot", BOOT_CD),
                network = o.optBoolean("net", true), graphics = o.optString("gfx", "std"), fullPhone = o.optBoolean("full"),
            )
        }
    }

    fun saveAll(list: List<Machine>): String = JSONArray().apply { list.forEach { put(it.toJson()) } }.toString()
    fun loadAll(json: String?): List<Machine> = runCatching {
        val a = JSONArray(json ?: return emptyList())
        (0 until a.length()).map { Machine.fromJson(a.getJSONObject(it)) }
    }.getOrDefault(emptyList())

    /** Guesses ARM64 from a file name ("…-arm64.iso", "aarch64"), else a PC. */
    fun guessArch(fileName: String): String {
        val n = fileName.lowercase()
        return if (Regex("(^|[^a-z0-9])(arm64|aarch64)([^a-z0-9]|$)").containsMatchIn(n)) ARCH_AARCH64 else ARCH_X86_64
    }

    /** A machine name from an image's file name: "ubuntu-24.04.1-desktop-amd64.iso" → "ubuntu 24.04.1 desktop amd64". */
    fun nameFromFile(fileName: String): String = fileName.substringAfterLast('/').substringBeforeLast('.')
        .replace(Regex("[-_]+"), " ").trim().ifEmpty { "Virtual PC" }.take(40)

    /** The drives as QEMU should open them (a path inside DroidSystem, or an nbd:// URL). */
    data class Drives(
        val cdrom: String? = null,
        val usb: String? = null,
        /** USB drive changes go to a temporary overlay (the drive is served read-only). */
        val usbSnapshot: Boolean = true,
        val disk: String? = null,
    )

    private fun esc(v: String) = v.replace(",", ",,") // QEMU's option syntax: a comma inside a value is doubled

    /** QEMU's command line for [m]: display on VNC display [vncDisplay] (port 5900 + n), monitor on [monitorPort]. */
    fun command(
        m: Machine, d: Drives, vncDisplay: Int, monitorPort: Int, firmware: Firmware?, tbSizeMb: Int = 256,
        /** Full phone mode: the screen resolution the guest should use (its graphics card offers it first). */
        screen: Pair<Int, Int>? = null,
    ): List<String> {
        val arm = m.arch == ARCH_AARCH64
        val a = mutableListOf(qemuBinary(m.arch), "-name", esc(m.name))
        if (arm) a += listOf("-machine", "virt", "-cpu", "max")
        else a += listOf("-machine", if (m.legacyPc) "pc" else "q35", "-cpu", "max")
        a += listOf("-accel", "tcg,thread=multi,tb-size=$tbSizeMb")
        a += listOf("-m", "${m.ramMb}", "-smp", "${m.cpus.coerceIn(1, 8)}")
        if (m.usesUefi && firmware != null) {
            a += listOf("-drive", "if=pflash,format=raw,unit=0,readonly=on,file=${esc(firmware.code)}")
            if (firmware.vars != null) a += listOf("-drive", "if=pflash,format=raw,unit=1,file=${esc(m.varsPath)}")
        }
        a += listOf("-display", "none", "-vnc", "127.0.0.1:$vncDisplay")
        a += listOf("-monitor", "tcp:127.0.0.1:$monitorPort,server=on,wait=off")
        if (!arm) a += listOf("-rtc", "base=localtime")
        // graphics (in full phone mode the card offers the phone-shaped resolution first, through its EDID)
        val res = screen?.let { (w, h) -> ",xres=$w,yres=$h" } ?: ""
        if (arm) a += listOf("-device", "virtio-gpu-pci$res")
        else if (screen != null && m.graphics != "cirrus") {
            a += listOf("-vga", "none", "-device", if (m.graphics == "virtio") "virtio-vga$res" else "VGA,vgamem_mb=64,edid=on$res")
        }
        else a += listOf("-vga", when (m.graphics) { "virtio" -> "virtio"; "cirrus" -> "cirrus"; else -> "std" })
        // touch = absolute pointer (USB tablet): the guest's pointer goes exactly where the finger is
        if (m.legacyPc) a += listOf("-usb", "-device", "usb-tablet")
        else {
            a += listOf("-device", "qemu-xhci,id=xhci", "-device", "usb-tablet,bus=xhci.0")
            if (arm) a += listOf("-device", "usb-kbd,bus=xhci.0")
        }
        // boot order: the chosen device first
        val order = listOf(m.boot) + listOf(BOOT_CD, BOOT_USB, BOOT_DISK).filter { it != m.boot }
        fun bootIndex(kind: String) = order.indexOf(kind)
        if (arm) a += listOf("-device", "virtio-scsi-pci,id=scsi0")
        // the CD drive is always there (empty without a disc), so discs can be changed while the machine runs
        a += listOf("-drive", "if=none,id=cd0,media=cdrom,readonly=on" + (d.cdrom?.let { ",format=raw,file=${esc(it)}" } ?: ""))
        a += listOf("-device", (if (arm) "scsi-cd,bus=scsi0.0" else "ide-cd") + ",drive=cd0,bootindex=${bootIndex(BOOT_CD)}")
        d.usb?.let { f ->
            a += listOf("-drive", "if=none,id=usbstick,format=raw,file=${esc(f)}" + if (d.usbSnapshot) ",snapshot=on" else "")
            a += listOf("-device", "usb-storage,drive=usbstick,removable=on,bootindex=${bootIndex(BOOT_USB)}" + if (m.legacyPc) "" else ",bus=xhci.0")
        }
        d.disk?.let { f ->
            a += listOf("-drive", "if=none,id=hd0,format=qcow2,discard=unmap,file=${esc(f)}")
            // NVMe on ARM: Linux and Windows both have drivers for it (ARM machines have no IDE)
            a += listOf("-device", (if (arm) "nvme,serial=bootbox0" else "ide-hd") + ",drive=hd0,bootindex=${bootIndex(BOOT_DISK)}")
        }
        if (m.network) a += listOf("-nic", "user,model=" + if (arm) "virtio-net-pci" else if (m.legacyPc) "rtl8139" else "e1000")
        else a += listOf("-nic", "none")
        if (!arm && !m.usesUefi) a += listOf("-boot", "menu=on,splash-time=2500")
        return a
    }

    /** `bootbox-setup [arm]`: installs QEMU (PC, plus ARM64 with "arm") and the firmware it boots with. */
    fun setupScript(): String = """#!/bin/bash
# Installs BootBox's virtual PC: QEMU with BIOS and UEFI firmware. "bootbox-setup arm" adds ARM64 machines.
set -e
${DebianSystem.APT_INSTALL_FN}
echo "Installing BootBox (QEMU)…"
apt-get -q update
apt_install qemu-system-x86 qemu-utils seabios ipxe-qemu ovmf
if [ "${'$'}1" = arm ]; then apt_install qemu-system-arm qemu-efi-aarch64; fi
mkdir -p $VM_DIR
echo
echo "BootBox is ready. Open BootBox from the app menu to boot an ISO or a USB drive."
"""

    /**
     * Parses QEMU's error output into one line for the user (the last "qemu-system-…: …" message), e.g. a drive that
     * couldn't be opened or not enough memory.
     */
    fun errorFrom(log: List<String>): String? = log.lastOrNull { it.contains("qemu-system-") && it.contains(": ") }
        ?.substringAfter(": ")?.trim()?.takeIf { it.isNotEmpty() }

    /** Full phone mode's memory: half of the phone's RAM, in 256 MB steps (at least 512 MB). */
    fun halfRam(totalMb: Long): Int = ((totalMb / 2).coerceIn(512, 32768) / 256 * 256).toInt()

    /** Full phone mode's processors: half of the phone's cores (QEMU runs one thread per virtual processor). */
    fun halfCpus(cores: Int): Int = (cores / 2).coerceIn(1, 8)

    /**
     * Full phone mode's screen: the phone's shape in landscape, at most 1920 pixels wide (every pixel is drawn by the
     * emulated graphics card and sent to the screen, so the phone's full resolution would only make it slower).
     */
    fun screenFor(wPx: Int, hPx: Int): Pair<Int, Int> {
        val long = maxOf(wPx, hPx).coerceAtLeast(1); val short = minOf(wPx, hPx).coerceAtLeast(1)
        val f = minOf(1f, 1920f / long)
        val w = ((long * f).toInt() / 8 * 8).coerceAtLeast(640)
        val h = ((short * f).toInt() / 2 * 2).coerceAtLeast(400)
        return w to h
    }

    /** Default memory for a phone with [totalMb] of RAM: about a third, between 512 MB and 4 GB, in 256 MB steps. */
    fun defaultRam(totalMb: Long): Int = ((totalMb / 3).coerceIn(512, 4096) / 256 * 256).toInt()
}
