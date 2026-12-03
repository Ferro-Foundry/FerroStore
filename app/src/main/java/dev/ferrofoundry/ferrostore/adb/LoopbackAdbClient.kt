package dev.ferrofoundry.ferrostore.adb

import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.DataInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicInteger

class LoopbackAdbClient(
    private val keyManager: AdbKeyManager,
    private val host: String = "127.0.0.1",
    private val port: Int = 5555
) : Closeable {

    private var socket: Socket? = null
    private var input: DataInputStream? = null
    private var output: OutputStream? = null
    private var maxData: Int = 64 * 1024
    private val localIdCounter = AtomicInteger(1)

    var deviceBanner: String = ""
        private set

    fun connect(connectTimeoutMs: Int = 5_000, onAwaitingUserApproval: () -> Unit = {}) {
        close()
        val s = Socket()
        s.connect(InetSocketAddress(host, port), connectTimeoutMs)
        s.soTimeout = 15_000
        socket = s
        input = DataInputStream(s.getInputStream())
        output = s.getOutputStream()

        writePacket(CMD_CNXN, A_VERSION, 256 * 1024, "host::\u0000".toByteArray(Charsets.UTF_8))

        var sentSignature = false
        var sentPubKey = false

        while (true) {
            val pkt = readPacket()
            when (pkt.command) {
                CMD_CNXN -> {
                    maxData = minOf(pkt.arg1, 256 * 1024).coerceAtLeast(4096)
                    deviceBanner = String(pkt.payload, Charsets.UTF_8).trimEnd('\u0000')
                    s.soTimeout = 30_000
                    return
                }
                CMD_AUTH -> {
                    if (pkt.arg0 != AUTH_TOKEN) {
                        throw IOException("Unexpected ADB AUTH type: ${pkt.arg0}")
                    }
                    when {
                        !sentSignature -> {
                            val sig = keyManager.signToken(pkt.payload)
                            writePacket(CMD_AUTH, AUTH_SIGNATURE, 0, sig)
                            sentSignature = true
                        }
                        !sentPubKey -> {
                            // Extend timeout so the user has time to approve the on-screen ADB dialog
                            s.soTimeout = 60_000
                            onAwaitingUserApproval()
                            writePacket(CMD_AUTH, AUTH_RSAPUBLICKEY, 0, keyManager.adbPublicKeyPayload())
                            sentPubKey = true
                        }
                        else -> throw IOException("ADB key authorization rejected")
                    }
                }
                else -> throw IOException("Unexpected ADB packet during handshake: 0x${pkt.command.toString(16)}")
            }
        }
    }

    fun shell(command: String): String {
        val localId = localIdCounter.getAndIncrement()
        writePacket(CMD_OPEN, localId, 0, "shell:$command\u0000".toByteArray(Charsets.UTF_8))

        val remoteId = awaitOpenOkay(localId)
        val buffer = ByteArrayOutputStream()

        while (true) {
            val pkt = readPacket()
            if (pkt.arg1 != localId) continue
            when (pkt.command) {
                CMD_WRTE -> {
                    buffer.write(pkt.payload)
                    writePacket(CMD_OKAY, localId, remoteId, EMPTY)
                }
                CMD_CLSE -> {
                    writePacket(CMD_CLSE, localId, remoteId, EMPTY)
                    break
                }
            }
        }
        return buffer.toString(Charsets.UTF_8.name()).trim()
    }

    /**
     * Streams an APK directly into PackageManager via `exec:pm install-write` without
     * copying the file to /data/local/tmp first.
     */
    fun installApkStream(
        apkStream: InputStream,
        sizeBytes: Long,
        onProgress: (writtenBytes: Long) -> Unit = {}
    ): String {
        val createOutput = shell("pm install-create -r")
        val sessionId = Regex("""\[(\d+)]""").find(createOutput)?.groupValues?.get(1)
            ?: throw IOException("pm install-create failed: $createOutput")

        try {
            val writeOutput = streamToExec(
                command = "pm install-write -S $sizeBytes $sessionId base.apk",
                source = apkStream,
                onProgress = onProgress
            )
            if (!writeOutput.contains("Success", ignoreCase = true)) {
                throw IOException("pm install-write failed: $writeOutput")
            }
            val commitOutput = shell("pm install-commit $sessionId")
            if (!commitOutput.contains("Success", ignoreCase = true)) {
                throw IOException("pm install-commit failed: $commitOutput")
            }
            return commitOutput
        } catch (e: Exception) {
            runCatching { shell("pm install-abandon $sessionId") }
            throw e
        }
    }

    private fun streamToExec(
        command: String,
        source: InputStream,
        onProgress: (Long) -> Unit
    ): String {
        val localId = localIdCounter.getAndIncrement()
        writePacket(CMD_OPEN, localId, 0, "exec:$command\u0000".toByteArray(Charsets.UTF_8))

        val remoteId = awaitOpenOkay(localId)
        val responseBuf = ByteArrayOutputStream()
        val chunkSize = minOf(maxData, 32 * 1024)
        val chunkBuf = ByteArray(chunkSize)
        var totalWritten = 0L

        while (true) {
            val read = source.read(chunkBuf)
            if (read <= 0) break
            val payload = if (read == chunkBuf.size) chunkBuf else chunkBuf.copyOf(read)
            writePacket(CMD_WRTE, localId, remoteId, payload)
            totalWritten += read
            onProgress(totalWritten)

            // Wait for OKAY flow-control ack before pushing the next chunk
            while (true) {
                val pkt = readPacket()
                if (pkt.arg1 != localId) continue
                when (pkt.command) {
                    CMD_OKAY -> break
                    CMD_WRTE -> {
                        responseBuf.write(pkt.payload)
                        writePacket(CMD_OKAY, localId, remoteId, EMPTY)
                    }
                    CMD_CLSE -> {
                        writePacket(CMD_CLSE, localId, remoteId, EMPTY)
                        throw IOException("exec stream closed early: ${responseBuf.toString(Charsets.UTF_8.name())}")
                    }
                }
            }
        }

        // Drain final output until remote closes the exec stream
        while (true) {
            val pkt = readPacket()
            if (pkt.arg1 != localId) continue
            when (pkt.command) {
                CMD_WRTE -> {
                    responseBuf.write(pkt.payload)
                    writePacket(CMD_OKAY, localId, remoteId, EMPTY)
                }
                CMD_CLSE -> {
                    writePacket(CMD_CLSE, localId, remoteId, EMPTY)
                    break
                }
            }
        }
        return responseBuf.toString(Charsets.UTF_8.name()).trim()
    }

    private fun awaitOpenOkay(localId: Int): Int {
        while (true) {
            val pkt = readPacket()
            if (pkt.arg1 != localId) continue
            when (pkt.command) {
                CMD_OKAY -> return pkt.arg0
                CMD_CLSE -> throw IOException("ADB stream open rejected by adbd")
            }
        }
    }

    private fun writePacket(command: Int, arg0: Int, arg1: Int, payload: ByteArray) {
        val out = output ?: throw IOException("ADB socket not connected")
        var checksum = 0
        for (b in payload) checksum += (b.toInt() and 0xFF)

        val header = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(command)
            .putInt(arg0)
            .putInt(arg1)
            .putInt(payload.size)
            .putInt(checksum)
            .putInt(command xor -1)
            .array()

        out.write(header)
        if (payload.isNotEmpty()) out.write(payload)
        out.flush()
    }

    private fun readPacket(): AdbPacket {
        val inp = input ?: throw IOException("ADB socket not connected")
        val headerBytes = ByteArray(24)
        inp.readFully(headerBytes)
        val header = ByteBuffer.wrap(headerBytes).order(ByteOrder.LITTLE_ENDIAN)
        val command = header.int
        val arg0 = header.int
        val arg1 = header.int
        val dataLen = header.int
        header.int // checksum
        val magic = header.int

        if (magic != (command xor -1)) {
            throw IOException("Invalid ADB packet magic")
        }
        val payload = if (dataLen > 0) ByteArray(dataLen).also { inp.readFully(it) } else EMPTY
        return AdbPacket(command, arg0, arg1, payload)
    }

    override fun close() {
        runCatching { socket?.close() }
        socket = null
        input = null
        output = null
    }

    private class AdbPacket(
        val command: Int,
        val arg0: Int,
        val arg1: Int,
        val payload: ByteArray
    )

    companion object {
        private val EMPTY = ByteArray(0)
        private const val A_VERSION = 0x01000000
        private const val AUTH_TOKEN = 1
        private const val AUTH_SIGNATURE = 2
        private const val AUTH_RSAPUBLICKEY = 3

        private const val CMD_CNXN = 0x4e584e43
        private const val CMD_AUTH = 0x48545541
        private const val CMD_OPEN = 0x4e45504f
        private const val CMD_OKAY = 0x59414b4f
        private const val CMD_CLSE = 0x45534c43
        private const val CMD_WRTE = 0x45545257
    }
}
