package org.kdx.shell.apps

import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import org.kdx.shell.core.KApp
import org.kdx.shell.core.KWindow
import org.kdx.shell.core.KdxState
import org.kdx.shell.core.LocalBreeze
import org.kdx.shell.droid.AndroidUsbDrives
import org.kdx.shell.droid.BootBox
import org.kdx.shell.droid.BootBox.Machine

/** BootBox: the list of virtual PCs (no arg), or one running machine's screen (arg "vm:<id>"). */
@Composable
fun BootBoxApp(state: KdxState, w: KWindow) {
    val vm = w.arg?.takeIf { it.startsWith("vm:") }?.removePrefix("vm:")
    if (vm != null) MachineScreen(state, w, vm) else BootBoxManager(state)
}

private fun newId() = java.lang.Long.toString(System.currentTimeMillis(), 36)

/** A picked document's file name. */
private fun displayName(ctx: android.content.Context, uri: Uri): String = runCatching {
    ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
        if (c.moveToFirst()) c.getString(0) else null
    }
}.getOrNull() ?: uri.lastPathSegment?.substringAfterLast('/') ?: "image.iso"

/** File picker for ISO / IMG files; keeps access to the picked file across restarts. */
@Composable
private fun rememberImagePicker(onPicked: (uri: String, name: String) -> Unit): () -> Unit {
    val ctx = LocalContext.current
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            runCatching { ctx.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
            onPicked(uri.toString(), displayName(ctx, uri))
        }
    }
    return { launcher.launch(arrayOf("application/x-iso9660-image", "application/octet-stream", "application/x-raw-disk-image", "*/*")) }
}

@Composable
private fun BootBoxManager(state: KdxState) {
    val c = LocalBreeze.current
    val deb = state.debian
    var editing by remember { mutableStateOf<Machine?>(null) }
    var pickUsb by remember { mutableStateOf(false) }
    val defaultRam = remember { BootBox.defaultRam(state.totalRamMb()) }
    val cpus = remember { Runtime.getRuntime().availableProcessors().coerceIn(1, 4) / 2 * 2 }.coerceAtLeast(1)
    val pickIso = rememberImagePicker { uri, name ->
        editing = Machine(newId(), BootBox.nameFromFile(name), arch = BootBox.guessArch(name), ramMb = defaultRam, cpus = cpus,
            cdrom = uri, cdromLabel = name, boot = BootBox.BOOT_CD)
    }

    editing?.let { m -> MachineEditor(state, m, onDone = { editing = null }); return }

    Column(Modifier.fillMaxSize().background(c.window).verticalScroll(rememberScrollState()).padding(14.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(48.dp).clip(RoundedCornerShape(12.dp)).background(Color(0xFF2E7D32)), Alignment.Center) {
                Icon(Icons.Filled.Usb, null, tint = Color.White, modifier = Modifier.size(30.dp))
            }
            Column(Modifier.padding(start = 12.dp)) {
                Text("BootBox", color = c.text, fontSize = 22.sp, fontWeight = FontWeight.SemiBold)
                Text("Boot ISO images and USB drives in a virtual PC", color = c.inactiveText, fontSize = 13.sp)
            }
        }
        Spacer(Modifier.height(14.dp))
        if (deb == null) {
            Notice(c.neutral, "BootBox runs its virtual PC (QEMU) inside DroidSystem 2. Turn on the Linux system in System Settings first.")
            return@Column
        }
        if (!BootBox.isInstalled(deb)) {
            Notice(c.accent, "Install the virtual PC first: QEMU with BIOS and UEFI firmware, from ${deb.distro.label}'s packages (about 150 MB).")
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button({ state.open(KApp.KONSOLE, "bootbox-setup") }) { Text("Install BootBox") }
                OutlinedButton({ state.open(KApp.KONSOLE, "bootbox-setup arm") }) { Text("Install with ARM64 support") }
            }
            Spacer(Modifier.height(16.dp))
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            BigAction(Modifier.weight(1f), Icons.Filled.Album, "Boot an ISO", "Pick an .iso or .img file") { pickIso() }
            BigAction(Modifier.weight(1f), Icons.Filled.Usb, "Boot a USB drive", "Plugged in with USB-OTG") { pickUsb = true }
        }
        Spacer(Modifier.height(18.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Virtual PCs", color = c.text, fontSize = 16.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
            TextButton({ editing = Machine(newId(), "Virtual PC ${state.bootMachines.size + 1}", ramMb = defaultRam, cpus = cpus, diskGb = 16) }) {
                Icon(Icons.Filled.Add, null); Text("New")
            }
        }
        if (state.bootMachines.isEmpty()) Text("None yet. Boot an ISO or a USB drive to make one – it's kept here with its settings.",
            color = c.inactiveText, fontSize = 13.sp, modifier = Modifier.padding(vertical = 8.dp))
        state.bootMachines.forEach { m -> MachineRow(state, m, onEdit = { editing = m }) }
        Spacer(Modifier.height(18.dp))
        Text("Good to know", color = c.text, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
        Text(
            "• Android doesn't let apps use the CPU's virtualization, so the virtual PC's processor is emulated: installers, " +
                "live Linux, rescue disks and older systems work well; big modern desktops are slow.\n" +
                "• A USB drive is read by BootBox directly and shows up in the virtual PC as a USB stick. Unless you allow " +
                "changes, nothing is written to it – changes are kept until the machine is turned off.\n" +
                "• Touch works like a mouse: tap = click, hold = right-click, drag = drag. A real mouse and keyboard work too.\n" +
                "• Your phone's internet is shared with the virtual PC.",
            color = c.inactiveText, fontSize = 12.sp, lineHeight = 17.sp,
        )
    }

    if (pickUsb) UsbPicker(state, onDismiss = { pickUsb = false }) { d ->
        pickUsb = false
        editing = Machine(newId(), d.label.take(40), ramMb = defaultRam, cpus = cpus, usb = "usb:${d.key}", usbLabel = d.label, boot = BootBox.BOOT_USB)
    }
}

@Composable
private fun Notice(tint: Color, text: String) {
    val c = LocalBreeze.current
    Text(text, color = c.text, fontSize = 13.sp, modifier = Modifier.fillMaxWidth().padding(bottom = 10.dp).clip(RoundedCornerShape(10.dp))
        .background(tint.copy(alpha = 0.14f)).padding(12.dp))
}

@Composable
private fun BigAction(modifier: Modifier, icon: ImageVector, title: String, sub: String, onClick: () -> Unit) {
    val c = LocalBreeze.current
    Column(modifier.clip(RoundedCornerShape(12.dp)).background(c.header).clickable(onClick = onClick).padding(14.dp)) {
        Icon(icon, null, tint = c.accent, modifier = Modifier.size(30.dp))
        Spacer(Modifier.height(8.dp))
        Text(title, color = c.text, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
        Text(sub, color = c.inactiveText, fontSize = 12.sp)
    }
}

private fun ramText(mb: Int) = if (mb >= 1024 && mb % 1024 == 0) "${mb / 1024} GB" else if (mb >= 1024) "%.1f GB".format(mb / 1024f) else "$mb MB"

private fun summary(m: Machine): String = buildList {
    add(if (m.arch == BootBox.ARCH_AARCH64) "ARM64" else if (m.legacyPc) "Older PC" else "PC")
    if (m.fullPhone) add("Full phone mode") else {
        add(ramText(m.ramMb))
        add("${m.cpus} CPU" + if (m.cpus > 1) "s" else "")
    }
    if (m.usesUefi) add("UEFI")
    m.cdromLabel?.let { add("💿 $it") }
    m.usbLabel?.let { add("USB: $it") }
    if (m.diskGb > 0) add("${m.diskGb} GB disk")
}.joinToString(" · ")

@Composable
private fun MachineRow(state: KdxState, m: Machine, onEdit: () -> Unit) {
    val c = LocalBreeze.current
    val running = state.bootSessions.containsKey(m.id)
    val starting = state.bootStatus.containsKey(m.id)
    var confirmDelete by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().padding(vertical = 4.dp).clip(RoundedCornerShape(10.dp)).background(c.view)
        .clickable { state.startMachine(m) }.padding(10.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(if (m.boot == BootBox.BOOT_USB) Icons.Filled.Usb else if (m.boot == BootBox.BOOT_DISK) Icons.Filled.Storage else Icons.Filled.Album,
            null, tint = if (running) c.positive else c.accent, modifier = Modifier.size(32.dp))
        Column(Modifier.weight(1f).padding(horizontal = 10.dp)) {
            Text(m.name, color = c.text, fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(if (running) "Running" else if (starting) state.bootStatus[m.id] ?: "Starting…" else summary(m),
                color = if (running) c.positive else c.inactiveText, fontSize = 12.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        IconButton({ state.startMachine(m) }) { Icon(if (running || starting) Icons.Filled.Monitor else Icons.Filled.PlayArrow, if (running) "Show" else "Start", tint = c.positive) }
        if (running) IconButton({ state.stopMachine(m.id); state.windows.firstOrNull { it.arg == "vm:${m.id}" }?.let { state.close(it) } }) {
            Icon(Icons.Filled.PowerSettingsNew, "Turn off", tint = c.negative)
        } else {
            IconButton(onEdit) { Icon(Icons.Filled.Edit, "Edit", tint = c.text) }
            IconButton({ confirmDelete = true }) { Icon(Icons.Filled.Delete, "Delete", tint = c.text) }
        }
    }
    if (confirmDelete) AlertDialog(
        onDismissRequest = { confirmDelete = false },
        title = { Text("Delete ${m.name}?") },
        text = { Text(if (m.diskGb > 0) "Its virtual hard disk and everything installed on it is deleted too. Your ISO files and USB drives aren't touched."
            else "Your ISO files and USB drives aren't touched.") },
        confirmButton = { TextButton({ confirmDelete = false; state.deleteBootMachine(m) }) { Text("Delete") } },
        dismissButton = { TextButton({ confirmDelete = false }) { Text("Cancel") } },
    )
}

/** Plugged-in USB drives (refreshing while open), with Android's permission asked when one is chosen. */
@Composable
private fun UsbPicker(state: KdxState, onDismiss: () -> Unit, onPicked: (AndroidUsbDrives.Drive) -> Unit) {
    var drives by remember { mutableStateOf(state.usbDrives()) }
    LaunchedEffect(Unit) { while (true) { delay(1500); drives = state.usbDrives() } }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Boot a USB drive") },
        text = {
            Column {
                if (drives.isEmpty()) Text("No USB drive found. Plug one in with a USB-OTG adapter (or a USB-C stick). It appears here " +
                    "by itself.\n\nBootable USB sticks made with Rufus, Etcher, Ventoy or dd all work.")
                drives.forEach { d ->
                    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).clickable {
                        state.requestUsb(d) { ok -> if (ok) onPicked(d) else state.toast("BootBox needs access to the USB drive to boot it") }
                    }.padding(10.dp), verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Filled.Usb, null)
                        Column(Modifier.padding(start = 10.dp)) {
                            Text(d.label)
                            Text("ID ${d.key}", fontSize = 11.sp, fontFamily = FontFamily.Monospace)
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onDismiss) { Text("Cancel") } },
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun MachineEditor(state: KdxState, initial: Machine, onDone: () -> Unit) {
    val c = LocalBreeze.current
    var m by remember { mutableStateOf(initial) }
    var pickUsb by remember { mutableStateOf(false) }
    val pickIso = rememberImagePicker { uri, name ->
        m = m.copy(cdrom = uri, cdromLabel = name, boot = BootBox.BOOT_CD,
            arch = if (initial.cdrom == null && initial.usb == null) BootBox.guessArch(name) else m.arch)
    }
    val maxRam = remember { (state.totalRamMb() * 3 / 4).coerceIn(1024, 16384).toInt() }
    val maxCpus = remember { Runtime.getRuntime().availableProcessors().coerceIn(1, 8) }
    val halfRam = remember { BootBox.halfRam(state.totalRamMb()) }
    val halfCpus = remember { BootBox.halfCpus(Runtime.getRuntime().availableProcessors()) }

    Column(Modifier.fillMaxSize().background(c.window)) {
        Row(Modifier.fillMaxWidth().background(c.header).padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onDone) { Icon(Icons.Filled.ArrowBack, "Back", tint = c.text) }
            Text(if (state.bootMachines.any { it.id == m.id }) "Edit virtual PC" else "New virtual PC", color = c.text, fontSize = 16.sp,
                fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
            TextButton({ state.saveBootMachine(m); onDone() }) { Text("Save") }
            Button({ state.saveBootMachine(m); onDone(); state.startMachine(m) }, Modifier.padding(end = 6.dp)) {
                Icon(Icons.Filled.PlayArrow, null); Text("Boot")
            }
        }
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(14.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            OutlinedTextField(m.name, { m = m.copy(name = it.take(60)) }, label = { Text("Name") }, singleLine = true, modifier = Modifier.fillMaxWidth())

            Section("Boot media") {
                MediaRow(Icons.Filled.Album, "CD/DVD (ISO image)", m.cdromLabel ?: "Empty", m.cdrom != null,
                    onChoose = pickIso, onRemove = { m = m.copy(cdrom = null, cdromLabel = null) })
                MediaRow(Icons.Filled.Usb, "USB drive", m.usbLabel ?: "None", m.usb != null,
                    onChoose = { pickUsb = true }, onRemove = { m = m.copy(usb = null, usbLabel = null) })
                if (m.usb != null) Toggle("Allow changes to the USB drive",
                    "Off: the drive is only read; anything the system writes is dropped at power-off. On: needed to install onto the stick or keep a live system's saved files.",
                    m.usbKeepChanges) { m = m.copy(usbKeepChanges = it) }
                Text("Virtual hard disk", color = c.text, fontSize = 13.sp)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf(0, 8, 16, 32, 64, 128).forEach { gb ->
                        FilterChip(m.diskGb == gb, { m = m.copy(diskGb = gb) }, label = { Text(if (gb == 0) "None" else "$gb GB") })
                    }
                }
                Text("Grows as it fills (it starts at a few MB), stored in DroidSystem. Install the booted system onto it to keep it.",
                    color = c.inactiveText, fontSize = 12.sp)
            }

            Section("Boot from") {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf(BootBox.BOOT_CD to "CD/DVD", BootBox.BOOT_USB to "USB drive", BootBox.BOOT_DISK to "Hard disk").forEach { (k, label) ->
                        FilterChip(m.boot == k, { m = m.copy(boot = k) }, label = { Text(label) })
                    }
                }
                Text("The others are tried after it. In the BIOS start screen, Esc shows a boot menu.", color = c.inactiveText, fontSize = 12.sp)
            }

            Section("Hardware") {
                Toggle("Full phone mode",
                    "Fills the whole screen in landscape (no Android bars, a screen with the phone's shape) and gets half of this " +
                        "phone: ${ramText(halfRam)} of memory and $halfCpus processor" + (if (halfCpus > 1) "s" else "") + ".",
                    m.fullPhone) { m = m.copy(fullPhone = it) }
                if (!m.fullPhone) {
                    Text("Memory: ${ramText(m.ramMb)}", color = c.text, fontSize = 13.sp)
                    Slider(m.ramMb.toFloat(), { m = m.copy(ramMb = (it / 256).toInt() * 256) }, valueRange = 512f..maxRam.toFloat())
                    Text("Processors: ${m.cpus}", color = c.text, fontSize = 13.sp)
                    if (maxCpus > 1) Slider(m.cpus.toFloat(), { m = m.copy(cpus = it.toInt().coerceIn(1, maxCpus)) },
                        valueRange = 1f..maxCpus.toFloat(), steps = (maxCpus - 2).coerceAtLeast(0))
                }
                Text("Type", color = c.text, fontSize = 13.sp)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    FilterChip(m.arch == BootBox.ARCH_X86_64 && !m.legacyPc, { m = m.copy(arch = BootBox.ARCH_X86_64, legacyPc = false) }, label = { Text("PC (64-bit)") })
                    FilterChip(m.legacyPc, { m = m.copy(arch = BootBox.ARCH_X86_64, legacyPc = true, uefi = false) }, label = { Text("Older PC") })
                    FilterChip(m.arch == BootBox.ARCH_AARCH64, { m = m.copy(arch = BootBox.ARCH_AARCH64, legacyPc = false) }, label = { Text("ARM64") })
                }
                Text(when {
                    m.arch == BootBox.ARCH_AARCH64 -> "For ARM64 ISOs (\"arm64\"/\"aarch64\" in the name). Needs the ARM64 install (bootbox-setup arm). Always UEFI."
                    m.legacyPc -> "Chipset, disks and network that DOS, Windows 98/XP and other old systems know."
                    else -> "Most ISOs: Linux, BSD, Windows, rescue and installer disks."
                }, color = c.inactiveText, fontSize = 12.sp)
                if (m.arch == BootBox.ARCH_X86_64 && !m.legacyPc) Toggle("UEFI", "Start with UEFI firmware instead of the classic BIOS (some installers and USB sticks need it).",
                    m.uefi) { m = m.copy(uefi = it) }
                if (m.arch == BootBox.ARCH_X86_64) {
                    Text("Graphics", color = c.text, fontSize = 13.sp)
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        listOf("std" to "Standard", "virtio" to "VirtIO", "cirrus" to "Cirrus (old)").forEach { (k, label) ->
                            FilterChip(m.graphics == k, { m = m.copy(graphics = k) }, label = { Text(label) })
                        }
                    }
                }
                Toggle("Internet", "Share the phone's internet connection with the virtual PC.", m.network) { m = m.copy(network = it) }
            }
        }
    }
    if (pickUsb) UsbPicker(state, onDismiss = { pickUsb = false }) { d ->
        pickUsb = false
        m = m.copy(usb = "usb:${d.key}", usbLabel = d.label, boot = if (m.cdrom == null) BootBox.BOOT_USB else m.boot)
    }
}

@Composable
private fun Section(title: String, content: @Composable ColumnScope.() -> Unit) {
    val c = LocalBreeze.current
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(c.view).padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(title, color = c.accent, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
        content()
    }
}

@Composable
private fun MediaRow(icon: ImageVector, title: String, value: String, set: Boolean, onChoose: () -> Unit, onRemove: () -> Unit) {
    val c = LocalBreeze.current
    Row(verticalAlignment = Alignment.CenterVertically) {
        Icon(icon, null, tint = if (set) c.accent else c.inactiveText)
        Column(Modifier.weight(1f).padding(horizontal = 10.dp)) {
            Text(title, color = c.text, fontSize = 13.sp)
            Text(value, color = if (set) c.text else c.inactiveText, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        TextButton(onChoose) { Text(if (set) "Change" else "Choose") }
        if (set) IconButton(onRemove) { Icon(Icons.Filled.Close, "Remove", tint = c.text) }
    }
}

@Composable
private fun Toggle(title: String, sub: String, on: Boolean, onChange: (Boolean) -> Unit) {
    val c = LocalBreeze.current
    Row(Modifier.fillMaxWidth().clickable { onChange(!on) }, verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, color = c.text, fontSize = 13.sp)
            Text(sub, color = c.inactiveText, fontSize = 12.sp)
        }
        Switch(on, onChange)
    }
}

private fun bytes(n: Long) = when {
    n >= 1L shl 30 -> "%.1f GB".format(n / 1073741824.0)
    n >= 1L shl 20 -> "${n shr 20} MB"
    else -> "${n shr 10} KB"
}

/** A running (or starting, or failed) machine: its screen through KDX's VNC view, with power and disc controls. */
@Composable
private fun MachineScreen(state: KdxState, w: KWindow, id: String) {
    val c = LocalBreeze.current
    val m = state.bootMachines.firstOrNull { it.id == id }
    val session = state.bootSessions[id]
    val error = state.bootErrors[id]
    val status = state.bootStatus[id]
    var paused by remember { mutableStateOf(false) }
    val full = m?.fullPhone == true
    FullPhoneScreen(full && state.activeId == w.id && !w.minimized)
    // full phone mode: the controls stay out of the way until the small button shows them
    var controls by remember { mutableStateOf(!full) }
    val changeCd = rememberImagePicker { uri, name ->
        state.bootControl(id) { it.changeCd(uri) }
        m?.let { state.saveBootMachine(it.copy(cdrom = uri, cdromLabel = name)) }
        state.toast("Inserted $name")
    }

    if (error != null || (session == null && status == null)) {
        val log = remember(error) {
            runCatching { java.io.File(state.bootSharedDir(), "Logs/${(m?.name ?: "").replace(Regex("[^A-Za-z0-9._-]+"), "_")}.log").readLines().takeLast(25).joinToString("\n") }.getOrDefault("")
        }
        Column(Modifier.fillMaxSize().background(c.window).verticalScroll(rememberScrollState()).padding(20.dp)) {
            Icon(Icons.Filled.ErrorOutline, null, tint = c.negative, modifier = Modifier.size(48.dp))
            Text("${m?.name ?: "The virtual PC"} couldn't start", color = c.text, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
            Text(error ?: "It isn't running.", color = c.text, fontSize = 14.sp, modifier = Modifier.padding(vertical = 8.dp))
            val hint = error?.let {
                when {
                    it.contains("bootbox-setup") -> "Open Konsole and run the command above, then try again."
                    it.contains("USB", true) -> "Check the USB drive is plugged in (an OTG adapter or a USB-C stick), then try again."
                    it.contains("memory", true) || it.contains("allocate", true) -> "Give the machine less memory (Edit → Memory)."
                    else -> null
                }
            }
            hint?.let { Text(it, color = c.inactiveText, fontSize = 13.sp) }
            Row(Modifier.padding(vertical = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (m != null) Button({ state.close(w); state.startMachine(m) }) { Text("Try again") }
                if (error?.contains("bootbox-setup") == true) OutlinedButton({ state.open(KApp.KONSOLE, if ((error ?: "").endsWith(" arm")) "bootbox-setup arm" else "bootbox-setup") }) { Text("Install") }
                OutlinedButton({ state.close(w) }) { Text("Close") }
            }
            if (log.isNotBlank()) Text(log, color = c.inactiveText, fontSize = 11.sp, fontFamily = FontFamily.Monospace, lineHeight = 14.sp)
        }
        return
    }
    if (session == null) {
        Column(Modifier.fillMaxSize().background(Color.Black), Arrangement.Center, Alignment.CenterHorizontally) {
            CircularProgressIndicator()
            Text(status ?: "Starting…", color = Color.White, modifier = Modifier.padding(14.dp))
            TextButton({ state.close(w) }) { Text("Cancel") }
        }
        return
    }
    var usbInfo by remember { mutableStateOf("") }
    LaunchedEffect(session) {
        while (true) {
            usbInfo = if (m?.usb != null) "USB ↓${bytes(session.usbRead)}" + if (session.usbWritten > 0) " ↑${bytes(session.usbWritten)}" else "" else ""
            delay(1000)
        }
    }
    LinuxDisplayApp(state, w, followApp = false, mouseStyleTouch = true, vncPort = session.vncPort, logFile = session.logFile, showCursor = true,
        showToolbar = controls, startKeyboard = if (full) false else null,
        overlay = {
            if (full) Box(
                Modifier.align(Alignment.TopStart).padding(6.dp).size(34.dp)
                    .background(Color.Black.copy(alpha = 0.4f), androidx.compose.foundation.shape.CircleShape)
                    .clickable { controls = !controls },
                contentAlignment = Alignment.Center,
            ) { Icon(if (controls) Icons.Filled.FullscreenExit else Icons.Filled.Tune, if (controls) "Hide controls" else "Controls", tint = Color.White.copy(alpha = 0.85f)) }
        },
        bottomBar = {
            if (controls) Row(Modifier.fillMaxWidth().background(c.header).horizontalScroll(rememberScrollState()).padding(horizontal = 4.dp),
                verticalAlignment = Alignment.CenterVertically) {
                ControlButton(Icons.Filled.PowerSettingsNew, "Power button") { state.bootControl(id) { it.powerButton() } }
                ControlButton(Icons.Filled.Keyboard, "Ctrl+Alt+Del") { state.bootControl(id) { it.ctrlAltDel() } }
                ControlButton(Icons.Filled.RestartAlt, "Reset") { state.bootControl(id) { it.reset() } }
                ControlButton(if (paused) Icons.Filled.PlayArrow else Icons.Filled.Pause, if (paused) "Resume" else "Pause") {
                    paused = !paused; val p = paused; state.bootControl(id) { it.pause(p) }
                }
                ControlButton(Icons.Filled.Album, "Change CD") { changeCd() }
                ControlButton(Icons.Filled.Eject, "Eject CD") { state.bootControl(id) { it.changeCd(null) } }
                ControlButton(Icons.Filled.PowerOff, "Turn off") { state.close(w) }
                if (usbInfo.isNotEmpty()) Text(usbInfo, color = c.inactiveText, fontSize = 11.sp, modifier = Modifier.padding(horizontal = 8.dp))
            }
        })
}

private fun android.content.Context.activity(): android.app.Activity? = when (this) {
    is android.app.Activity -> this
    is android.content.ContextWrapper -> baseContext.activity()
    else -> null
}

/**
 * Full phone mode while the machine is in front: landscape, Android's status and navigation bars hidden (a swipe from
 * the edge shows them for a moment), and the screen kept on. Everything is put back when it isn't in front any more.
 */
@Composable
private fun FullPhoneScreen(on: Boolean) {
    val ctx = LocalContext.current
    val view = androidx.compose.ui.platform.LocalView.current
    DisposableEffect(on) {
        val act = ctx.activity()
        if (!on || act == null) return@DisposableEffect onDispose {}
        val bars = androidx.core.view.WindowCompat.getInsetsController(act.window, view)
        bars.systemBarsBehavior = androidx.core.view.WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        bars.hide(androidx.core.view.WindowInsetsCompat.Type.systemBars())
        val orientation = act.requestedOrientation
        act.requestedOrientation = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        view.keepScreenOn = true
        onDispose {
            bars.show(androidx.core.view.WindowInsetsCompat.Type.systemBars())
            act.requestedOrientation = orientation
            view.keepScreenOn = false
        }
    }
}

@Composable
private fun ControlButton(icon: ImageVector, label: String, onClick: () -> Unit) {
    val c = LocalBreeze.current
    TextButton(onClick, contentPadding = PaddingValues(horizontal = 8.dp)) {
        Icon(icon, null, tint = c.text, modifier = Modifier.size(18.dp))
        Text(label, color = c.text, fontSize = 12.sp, modifier = Modifier.padding(start = 4.dp))
    }
}
