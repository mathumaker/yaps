package io.github.mathumaker.yaps.link

import android.net.LocalServerSocket
import android.net.LocalSocket
import android.util.Log
import io.github.mathumaker.yaps.core.link.LinkProtocol
import io.github.mathumaker.yaps.core.link.PhoneLinkSession
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.BufferedReader
import java.io.IOException
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.concurrent.thread

/**
 * Listens on the abstract UNIX socket `yaps-link` while the YAPS app process is running.
 *
 * The PC reaches it with `adb forward tcp:<port> localabstract:yaps-link`; no INTERNET
 * permission is involved. Any app on the phone could also connect to an abstract socket, so
 * every connection's peer uid is checked: only adbd (shell uid 2000, or root on emulators) is
 * served. Other peers are closed without a reply.
 */
@Singleton
class LinkServer @Inject constructor(
    private val backend: AndroidLinkBackend,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val started = AtomicBoolean(false)
    private val openSessions = AtomicInteger(0)

    private val _connectedHost = MutableStateFlow<String?>(null)

    /** Name of the PC currently connected (after HELLO), or null. */
    val connectedHost: StateFlow<String?> = _connectedHost.asStateFlow()

    @Volatile
    var lastActivityMs: Long = 0L
        private set

    fun start() {
        if (!started.compareAndSet(false, true)) return
        thread(name = "yaps-link-accept", isDaemon = true) { acceptLoop() }
        // Finish any check-in whose commit was cut by a crash or reboot.
        scope.launch {
            runCatching {
                val session = PhoneLinkSession(backend)
                for (p in backend.listProjects()) session.recoverInterruptedCommits(p.folderName)
            }.onFailure { Log.w(TAG, "PC Link recovery failed", it) }
        }
    }

    private fun acceptLoop() {
        val server = try {
            LocalServerSocket(LinkProtocol.SOCKET_NAME)
        } catch (e: IOException) {
            Log.w(TAG, "Cannot bind @${LinkProtocol.SOCKET_NAME}", e)
            started.set(false)
            return
        }
        while (true) {
            val socket = try {
                server.accept()
            } catch (e: IOException) {
                Log.w(TAG, "accept failed", e)
                runCatching { Thread.sleep(250L) }
                continue
            }
            val uid = runCatching { socket.peerCredentials.uid }.getOrDefault(-1)
            if (uid != ROOT_UID && uid != SHELL_UID) {
                Log.w(TAG, "Refused PC Link connection from uid $uid")
                runCatching { socket.close() }
                continue
            }
            if (openSessions.get() >= MAX_CONCURRENT_SESSIONS) {
                Log.w(TAG, "Refused PC Link connection: session cap reached")
                runCatching { socket.close() }
                continue
            }
            scope.launch { serve(socket) }
        }
    }

    private suspend fun serve(socket: LocalSocket) {
        openSessions.incrementAndGet()
        val session = PhoneLinkSession(backend) { host ->
            lastActivityMs = System.currentTimeMillis()
            if (host != null) _connectedHost.value = host
        }
        try {
            socket.use {
                session.serve(
                    BufferedReader(InputStreamReader(socket.inputStream, Charsets.UTF_8)),
                    OutputStreamWriter(socket.outputStream, Charsets.UTF_8),
                )
            }
        } catch (e: IOException) {
            Log.i(TAG, "PC Link connection ended: ${e.message}")
        } finally {
            if (openSessions.decrementAndGet() == 0) _connectedHost.value = null
        }
    }

    private companion object {
        const val TAG = "YapsLink"
        const val ROOT_UID = 0
        const val SHELL_UID = 2000
        const val MAX_CONCURRENT_SESSIONS = 4
    }
}
