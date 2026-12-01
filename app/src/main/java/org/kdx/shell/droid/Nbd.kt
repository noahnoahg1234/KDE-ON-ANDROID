package org.kdx.shell.droid

import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.channels.FileChannel

/** A disk that can be read (and maybe written) at any byte offset: an ISO file, a USB drive, a disk image. */
interface BlockDevice : Closeable {
    val size: Long
    val readOnly: Boolean
    fun read(offset: Long, buf: ByteArray, off: Int, len: Int)
    fun write(offset: Long, buf: ByteArray, off: Int, len: Int)
    fun flush() {}
    override fun close() {}
}

/**
 * A file as a [BlockDevice] – also an Android document opened through the file picker (its file descriptor's
 * channels), which QEMU inside DroidSystem couldn't open by itself. [writer] is null for read-only files.
 */
class FileChannelDevice(
    private val reader: FileChannel,
    private val writer: FileChannel? = null,
    size: Long = reader.size(),
    private val onClose: () -> Unit = {},
) : BlockDevice {
    override val size = size
    override val readOnly get() = writer == null

    override fun read(offset: Long, buf: ByteArray, off: Int, len: Int) {
        val bb = ByteBuffer.wrap(buf, off, len)
        var pos = offset
        while (bb.hasRemaining()) {
            val n = reader.read(bb, pos)
            if (n < 0) { // past the end (a file that shrank): zeros, like a disk's unwritten area
                while (bb.hasRemaining()) bb.put(0)
                break
            }
            pos += n
        }
    }

    override fun write(offset: Long, buf: ByteArray, off: Int, len: Int) {
        val w = writer ?: throw IOException("read-only")
        val bb = ByteBuffer.wrap(buf, off, len)
        var pos = offset
        while (bb.hasRemaining()) pos += w.write(bb, pos)
    }

    override fun flush() { writer?.force(false) }

    override fun close() {
        runCatching { reader.close() }
        runCatching { writer?.close() }
        onClose()
    }

    companion object {
        fun open(file: java.io.File, writable: Boolean = false): FileChannelDevice {
            val raf = java.io.RandomAccessFile(file, if (writable) "rw" else "r")
            val ch = raf.channel
            return FileChannelDevice(ch, if (writable) ch else null, ch.size()) { runCatching { raf.close() } }
        }
    }
}

/**
 * A small NBD (Network Block Device) server on 127.0.0.1 that serves one [BlockDevice].
 *
 * QEMU runs inside DroidSystem (proot), where Android's picked documents (content:// URIs) and USB drives (only
 * reachable through Android's USB API) don't exist as files. KDX opens them, and QEMU reads them over NBD:
 * `-drive file=nbd://127.0.0.1:PORT,format=raw`. Implements the fixed-newstyle handshake (EXPORT_NAME, INFO, GO,
 * LIST, ABORT) and the READ, WRITE, FLUSH, TRIM, WRITE_ZEROES and DISC commands with simple replies.
 */
class NbdServer(val device: BlockDevice, val name: String = "") : Closeable {
    private var server: ServerSocket? = null
    private val clients = java.util.concurrent.CopyOnWriteArrayList<Socket>()
    @Volatile private var running = false
    /** Bytes read and written so far (shown as disk activity). */
    @Volatile var bytesRead = 0L; private set
    @Volatile var bytesWritten = 0L; private set
    /** The last error a client got (a USB drive pulled out…), or null. */
    @Volatile var lastError: String? = null; private set

    val port get() = server?.localPort ?: 0
    /**
     * The size QEMU is told: rounded up to whole 512-byte sectors (QEMU's block layer rounds up anyway and then reads
     * the padding), which reads as zeros.
     */
    val exportSize get() = (device.size + 511) / 512 * 512
    val url get() = "nbd://127.0.0.1:$port" + if (name.isNotEmpty()) "/$name" else ""

    fun start(): NbdServer {
        if (server != null) return this
        val s = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))
        server = s
        running = true
        Thread({
            while (running) {
                val c = runCatching { s.accept() }.getOrNull() ?: break
                clients += c
                Thread({ runCatching { serve(c) }.onFailure { e -> if (running && e !is EOFException) lastError = e.message }
                    clients -= c; runCatching { c.close() } }, "nbd-client").apply { isDaemon = true; start() }
            }
        }, "nbd-accept").apply { isDaemon = true; start() }
        return this
    }

    override fun close() {
        running = false
        runCatching { server?.close() }
        clients.forEach { runCatching { it.close() } }
        runCatching { device.close() }
    }

    private fun transmissionFlags(): Int {
        var f = FLAG_HAS_FLAGS or FLAG_SEND_FLUSH or FLAG_SEND_FUA
        if (device.readOnly) f = f or FLAG_READ_ONLY else f = f or FLAG_SEND_TRIM or FLAG_SEND_WRITE_ZEROES
        return f
    }

    private fun serve(sock: Socket) {
        sock.tcpNoDelay = true
        val input = DataInputStream(sock.getInputStream().buffered(1 shl 17))
        val out = DataOutputStream(sock.getOutputStream().buffered(1 shl 17))
        // ---- handshake (fixed newstyle)
        out.writeLong(NBDMAGIC); out.writeLong(IHAVEOPT)
        out.writeShort(HS_FIXED_NEWSTYLE or HS_NO_ZEROES); out.flush()
        val clientFlags = input.readInt()
        val noZeroes = clientFlags and HS_NO_ZEROES != 0
        while (true) {
            if (input.readLong() != IHAVEOPT) throw IOException("bad option magic")
            val opt = input.readInt()
            val len = input.readInt()
            if (len < 0 || len > 1 shl 20) throw IOException("option too long")
            val data = ByteArray(len).also { input.readFully(it) }
            when (opt) {
                OPT_EXPORT_NAME -> {
                    out.writeLong(exportSize); out.writeShort(transmissionFlags())
                    if (!noZeroes) out.write(ByteArray(124))
                    out.flush()
                    break
                }
                OPT_ABORT -> { optReply(out, opt, REP_ACK); return }
                OPT_LIST -> {
                    val n = name.toByteArray()
                    optReply(out, opt, REP_SERVER, ByteBuffer.allocate(4 + n.size).putInt(n.size).put(n).array())
                    optReply(out, opt, REP_ACK)
                }
                OPT_INFO, OPT_GO -> {
                    optReply(out, opt, REP_INFO, ByteBuffer.allocate(12).putShort(INFO_EXPORT.toShort())
                        .putLong(exportSize).putShort(transmissionFlags().toShort()).array())
                    // minimum 1 (any offset works), preferred 4 KiB, maximum 32 MiB per request
                    optReply(out, opt, REP_INFO, ByteBuffer.allocate(14).putShort(INFO_BLOCK_SIZE.toShort())
                        .putInt(1).putInt(4096).putInt(MAX_REQUEST).array())
                    optReply(out, opt, REP_ACK)
                    if (opt == OPT_GO) break
                }
                else -> optReply(out, opt, REP_ERR_UNSUP)
            }
        }
        // ---- transmission
        var buf = ByteArray(1 shl 17)
        while (true) {
            if (input.readInt() != REQUEST_MAGIC) throw IOException("bad request magic")
            val flags = input.readUnsignedShort()
            val type = input.readUnsignedShort()
            val handle = input.readLong()
            val offset = input.readLong()
            val length = input.readInt().toLong() and 0xFFFFFFFFL
            if (type == CMD_WRITE && length > MAX_REQUEST) throw IOException("write too large")
            if ((type == CMD_READ || type == CMD_WRITE) && length > buf.size) buf = ByteArray(length.toInt())
            if (type == CMD_WRITE) input.readFully(buf, 0, length.toInt())
            val inRange = offset >= 0 && offset + length <= exportSize
            when (type) {
                CMD_DISC -> return
                CMD_READ -> {
                    val err = when {
                        length > MAX_REQUEST -> EINVAL
                        !inRange -> EINVAL
                        else -> io {
                            // the sector padding past the real end reads as zeros
                            val real = (device.size - offset).coerceIn(0, length).toInt()
                            if (real > 0) synchronized(device) { device.read(offset, buf, 0, real) }
                            java.util.Arrays.fill(buf, real, length.toInt(), 0)
                            bytesRead += length
                        }
                    }
                    reply(out, err, handle)
                    if (err == 0) out.write(buf, 0, length.toInt())
                    out.flush()
                }
                CMD_WRITE -> {
                    val err = when {
                        device.readOnly -> EPERM
                        !inRange || offset + length > device.size -> ENOSPC
                        else -> io {
                            synchronized(device) {
                                device.write(offset, buf, 0, length.toInt())
                                if (flags and CMD_FLAG_FUA != 0) device.flush()
                            }
                            bytesWritten += length
                        }
                    }
                    reply(out, err, handle); out.flush()
                }
                CMD_FLUSH -> { reply(out, io { synchronized(device) { device.flush() } }, handle); out.flush() }
                CMD_TRIM -> { reply(out, if (device.readOnly) EPERM else 0, handle); out.flush() } // a hint: nothing to do
                CMD_WRITE_ZEROES -> {
                    val err = when {
                        device.readOnly -> EPERM
                        !inRange || offset + length > device.size -> ENOSPC
                        else -> io {
                            val zero = ByteArray(minOf(length, 1L shl 20).toInt())
                            var pos = 0L
                            synchronized(device) {
                                while (pos < length) {
                                    val n = minOf(zero.size.toLong(), length - pos).toInt()
                                    device.write(offset + pos, zero, 0, n); pos += n
                                }
                                if (flags and CMD_FLAG_FUA != 0) device.flush()
                            }
                        }
                    }
                    reply(out, err, handle); out.flush()
                }
                else -> { reply(out, EINVAL, handle); out.flush() }
            }
        }
    }

    /** Runs a disk operation; returns 0, or EIO (and remembers why) if it failed. */
    private inline fun io(block: () -> Unit): Int = try { block(); 0 } catch (e: Exception) { lastError = e.message ?: e.toString(); EIO }

    private fun reply(out: DataOutputStream, err: Int, handle: Long) {
        out.writeInt(SIMPLE_REPLY_MAGIC); out.writeInt(err); out.writeLong(handle)
    }

    private fun optReply(out: DataOutputStream, opt: Int, type: Int, data: ByteArray = ByteArray(0)) {
        out.writeLong(OPT_REPLY_MAGIC); out.writeInt(opt); out.writeInt(type); out.writeInt(data.size); out.write(data); out.flush()
    }

    companion object {
        const val NBDMAGIC = 0x4e42444d41474943L
        const val IHAVEOPT = 0x49484156454F5054L
        const val OPT_REPLY_MAGIC = 0x3e889045565a9L
        const val REQUEST_MAGIC = 0x25609513
        const val SIMPLE_REPLY_MAGIC = 0x67446698
        const val HS_FIXED_NEWSTYLE = 1
        const val HS_NO_ZEROES = 2
        const val OPT_EXPORT_NAME = 1
        const val OPT_ABORT = 2
        const val OPT_LIST = 3
        const val OPT_INFO = 6
        const val OPT_GO = 7
        const val REP_ACK = 1
        const val REP_SERVER = 2
        const val REP_INFO = 3
        const val REP_ERR_UNSUP = (1 shl 31) or 1
        const val INFO_EXPORT = 0
        const val INFO_BLOCK_SIZE = 3
        const val FLAG_HAS_FLAGS = 1
        const val FLAG_READ_ONLY = 2
        const val FLAG_SEND_FLUSH = 4
        const val FLAG_SEND_FUA = 8
        const val FLAG_SEND_TRIM = 32
        const val FLAG_SEND_WRITE_ZEROES = 64
        const val CMD_READ = 0
        const val CMD_WRITE = 1
        const val CMD_DISC = 2
        const val CMD_FLUSH = 3
        const val CMD_TRIM = 4
        const val CMD_WRITE_ZEROES = 6
        const val CMD_FLAG_FUA = 1
        const val EPERM = 1
        const val EIO = 5
        const val EINVAL = 22
        const val ENOSPC = 28
        const val MAX_REQUEST = 32 shl 20
    }
}
