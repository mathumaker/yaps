package io.github.mathumaker.yaps.desktop.adb

import io.github.mathumaker.yaps.core.link.DeviceFileTransfer
import io.github.mathumaker.yaps.core.link.LinkDisconnectedException
import io.github.mathumaker.yaps.core.link.PcLinkClient
import io.github.mathumaker.yaps.core.link.StreamLinkConnection
import kotlinx.coroutines.delay
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket

/** `adb pull` / `adb push`, one file per call (each call is resumable on its own). */
class AdbDeviceTransfer(
    private val adb: Adb,
    private val serial: String,
    private val timeoutMs: Long = 15 * 60_000L,
) : DeviceFileTransfer {
    override fun pull(remotePath: String, local: File) {
        local.parentFile?.mkdirs()
        val r = adb.onDevice(serial, "pull", remotePath, local.absolutePath, timeoutMs = timeoutMs)
        if (!r.ok) throw IOException("Copy from phone failed ($remotePath): ${r.message}")
    }

    override fun push(local: File, remotePath: String) {
        val r = adb.onDevice(serial, "push", local.absolutePath, remotePath, timeoutMs = timeoutMs)
        if (!r.ok) throw IOException("Copy to phone failed ($remotePath): ${r.message}")
    }

    override fun countFiles(remoteDir: String): Int? {
        // The device shell parses this line: single-quote the path (scan names may hold spaces, "(PC)", ').
        val quoted = "'" + remoteDir.replace("'", """'\''""") + "'"
        val r = adb.onDevice(serial, "shell", "find $quoted -type f 2>/dev/null | wc -l", timeoutMs = 10_000)
        return if (r.ok) r.stdout.trim().toIntOrNull() else null
    }
}

/** Opens the control channel: `adb forward` + a loopback TCP socket, then HELLO. */
class AdbLinkConnector(
    private val adb: Adb,
    private val readTimeoutMs: Int = 5 * 60_000,
) {
    /** Connects without HELLO. Throws [IOException] if the forward or socket fails. */
    fun open(serial: String): PcLinkClient {
        val port = adb.forwardLink(serial)
        val socket = Socket()
        try {
            socket.connect(InetSocketAddress(InetAddress.getLoopbackAddress(), port), 5_000)
            socket.soTimeout = readTimeoutMs
            socket.tcpNoDelay = true
        } catch (e: IOException) {
            runCatching { socket.close() }
            adb.removeForward(serial, port)
            throw e
        }
        val connection = StreamLinkConnection(socket.getInputStream(), socket.getOutputStream()) {
            runCatching { socket.close() }
            adb.removeForward(serial, port)
        }
        return PcLinkClient(connection)
    }

    /**
     * Connects and says HELLO. When the YAPS app is not running, adb accepts the TCP connection
     * but closes it at once; then the phone's link service is started and the call retried.
     */
    suspend fun connect(serial: String, hostId: String, hostName: String, attempts: Int = 4): PcLinkClient {
        var last: Exception? = null
        repeat(attempts) { attempt ->
            val client = try {
                open(serial)
            } catch (e: IOException) {
                last = e
                null
            }
            if (client != null) {
                try {
                    client.hello(hostId, hostName)
                    return client
                } catch (e: LinkDisconnectedException) {
                    last = e
                    runCatching { client.close() }
                } catch (e: Exception) {
                    runCatching { client.close() }
                    throw e
                }
            }
            if (attempt < attempts - 1) {
                runCatching { adb.launchApp(serial) }
                delay(1_000L + attempt * 1_000L)
            }
        }
        throw IOException(
            "YAPS on the phone did not answer. Open YAPS on your unlocked phone and keep it open " +
                "while linked. (${last?.message})",
            last,
        )
    }
}
