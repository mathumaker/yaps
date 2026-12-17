package io.github.mathumaker.yaps.desktop

import java.io.File
import java.net.InetAddress
import java.util.UUID

/**
 * Where the PC keeps its state: `%LOCALAPPDATA%\YAPS` on Windows (`-Dyaps.home` overrides it).
 * `work/<projectId>/` holds the working copies; `host_id` identifies this PC in phone leases.
 */
class DesktopEnvironment(val home: File, val hostName: String = defaultHostName()) {
    val workRoot: File get() = File(home, "work").apply { mkdirs() }

    val hostId: String by lazy {
        home.mkdirs()
        val f = File(home, "host_id")
        f.takeIf { it.isFile }?.readText()?.trim()?.takeIf { it.isNotEmpty() }
            ?: UUID.randomUUID().toString().also { f.writeText(it) }
    }

    companion object {
        fun default(): DesktopEnvironment {
            val explicit = System.getProperty("yaps.home")?.takeIf { it.isNotBlank() }
            val home = when {
                explicit != null -> File(explicit)
                System.getenv("LOCALAPPDATA") != null -> File(System.getenv("LOCALAPPDATA"), "YAPS")
                else -> File(System.getProperty("user.home"), ".yaps")
            }
            return DesktopEnvironment(home)
        }

        fun defaultHostName(): String =
            System.getenv("COMPUTERNAME")?.takeIf { it.isNotBlank() }
                ?: runCatching { InetAddress.getLocalHost().hostName }.getOrNull()?.takeIf { it.isNotBlank() }
                ?: "PC"
    }
}
