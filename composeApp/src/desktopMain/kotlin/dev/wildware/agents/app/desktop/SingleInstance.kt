package dev.wildware.agents.app.desktop

import dev.wildware.agents.app.session.privateTo
import dev.wildware.agents.app.session.writePrivately
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.io.RandomAccessFile
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.channels.FileLock
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

/** What a second copy tells the first: show yourself, and maybe open this invite link. */
@Serializable
internal data class Handoff(val token: String = "", val open: String? = null)

/**
 * Keeps the desktop app to one copy per user. The first copy takes a lock file in [dir] and
 * listens on a loopback port (written to a private file beside the lock, with a random token).
 * A second copy fails to take the lock, sends one line to that port, and exits.
 * The lock belongs to the process, so a crash never leaves one behind.
 */
class SingleInstance(private val dir: File) {
    private var lockFile: RandomAccessFile? = null
    private var lock: FileLock? = null
    private var server: ServerSocket? = null
    private val token = ByteArray(24).also { SecureRandom().nextBytes(it) }.let { Base64.getUrlEncoder().withoutPadding().encodeToString(it) }

    private val portFile get() = File(dir, PORT_FILE)

    /** True when this is the first copy: the lock is ours until [close] or the process ends. */
    @Synchronized
    fun acquire(): Boolean {
        if (lock != null) return true
        dir.mkdirs()
        val file = RandomAccessFile(File(dir, LOCK_FILE), "rw")
        val taken = runCatching { file.channel.tryLock() }.getOrNull()
        if (taken == null) {
            runCatching { file.close() }
            return false
        }
        lockFile = file
        lock = taken
        return true
    }

    /** First copy only: starts listening; [onShow] gets the invite link a second copy passed, if any. */
    @Synchronized
    fun listen(onShow: (String?) -> Unit) {
        check(lock != null) { "listen needs the lock" }
        if (server != null) return
        val socket = ServerSocket(0, 8, InetAddress.getLoopbackAddress())
        server = socket
        writePrivately(portFile, "${socket.localPort}\n$token\n")
        privateTo(portFile)
        Thread({
            while (!socket.isClosed) {
                val client = runCatching { socket.accept() }.getOrNull() ?: break
                // One at a time with a short timeout, so a stuck or hostile client can't hold it up.
                runCatching { serve(client, onShow) }
                runCatching { client.close() }
            }
        }, "single-instance").apply { isDaemon = true }.start()
    }

    private fun serve(client: Socket, onShow: (String?) -> Unit) {
        client.soTimeout = READ_TIMEOUT_MS
        val input = client.getInputStream()
        val line = java.io.ByteArrayOutputStream()
        while (true) {
            val b = input.read()
            if (b < 0 || b == '\n'.code) break
            if (line.size() >= MAX_LINE) return
            line.write(b)
        }
        val message = runCatching { json.decodeFromString(Handoff.serializer(), line.toString(Charsets.UTF_8)) }.getOrNull() ?: return
        if (!MessageDigest.isEqual(message.token.toByteArray(Charsets.UTF_8), token.toByteArray(Charsets.UTF_8))) return
        onShow(message.open)
    }

    /**
     * Second copy: asks the first to show itself. Tries a few times over about two seconds,
     * since the first may still be starting. False when nobody answered.
     */
    fun handOver(open: String?, attempts: Int = 3, pauseMs: Long = 700): Boolean {
        repeat(attempts) { n ->
            if (n > 0) Thread.sleep(pauseMs)
            if (sendOnce(open)) return true
        }
        return false
    }

    private fun sendOnce(open: String?): Boolean = runCatching {
        val (port, theirToken) = portFile.readLines().let { it[0].trim().toInt() to it[1].trim() }
        Socket().use { socket ->
            socket.connect(java.net.InetSocketAddress(InetAddress.getLoopbackAddress(), port), CONNECT_TIMEOUT_MS)
            socket.soTimeout = READ_TIMEOUT_MS
            val text = json.encodeToString(Handoff.serializer(), Handoff(theirToken, open)) + "\n"
            socket.getOutputStream().apply { write(text.toByteArray(Charsets.UTF_8)); flush() }
        }
        true
    }.getOrDefault(false)

    /** Gives up the lock and the port, so a new copy can take over. */
    @Synchronized
    fun close() {
        runCatching { server?.close() }
        server = null
        runCatching { lock?.release() }
        runCatching { lockFile?.close() }
        lock = null
        lockFile = null
    }

    companion object {
        const val LOCK_FILE = "app.lock"
        const val PORT_FILE = "app.port"
        const val MAX_LINE = 4096
        private const val READ_TIMEOUT_MS = 2000
        private const val CONNECT_TIMEOUT_MS = 1000
        private val json = Json { ignoreUnknownKeys = true; explicitNulls = true; encodeDefaults = true }
    }
}
