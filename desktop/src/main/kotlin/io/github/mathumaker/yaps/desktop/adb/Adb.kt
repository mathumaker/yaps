package io.github.mathumaker.yaps.desktop.adb

import io.github.mathumaker.yaps.core.link.LinkProtocol
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

data class ProcessResult(val exitCode: Int, val stdout: String, val stderr: String) {
    val ok: Boolean get() = exitCode == 0

    /** The most useful one-line explanation of a failure. */
    val message: String
        get() = (stderr.ifBlank { stdout }).lineSequence().map { it.trim() }.lastOrNull { it.isNotEmpty() }
            ?: "exit code $exitCode"
}

/** Runs an external command. Swapped for a fake in tests. */
fun interface ProcessRunner {
    /** Throws [IOException] when the command cannot start or exceeds [timeoutMs]. */
    fun run(command: List<String>, timeoutMs: Long): ProcessResult
}

object SystemProcessRunner : ProcessRunner {
    override fun run(command: List<String>, timeoutMs: Long): ProcessResult {
        val process = ProcessBuilder(command).start()
        process.outputStream.close()
        var out = ""
        var err = ""
        val outReader = thread(isDaemon = true) { out = process.inputStream.bufferedReader(Charsets.UTF_8).readText() }
        val errReader = thread(isDaemon = true) { err = process.errorStream.bufferedReader(Charsets.UTF_8).readText() }
        if (!process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)) {
            process.destroyForcibly()
            throw IOException("Timed out after ${timeoutMs / 1000} s: ${command.drop(1).joinToString(" ")}")
        }
        outReader.join(2_000)
        errReader.join(2_000)
        return ProcessResult(process.exitValue(), out, err)
    }
}

data class AdbDevice(
    val serial: String,
    /** `device`, `unauthorized`, `offline`, `recovery`, ... */
    val state: String,
    val model: String? = null,
    val product: String? = null,
) {
    val isReady: Boolean get() = state == "device"
    val isEmulator: Boolean get() = serial.startsWith("emulator-")
    val label: String get() = model?.replace('_', ' ') ?: serial

    /** What the user should do when the device is not usable yet; null when it is ready. */
    val hint: String?
        get() = when (state) {
            "device" -> null
            "unauthorized" -> "Unlock the phone and tap Allow on the USB debugging prompt"
            "offline" -> "Phone is offline: unplug it and plug it in again"
            else -> "Phone is in '$state' mode"
        }
}

/** Thin wrapper over `adb.exe`. Every call is a separate process, so a dead device is just an error. */
class Adb(
    val executable: String,
    private val runner: ProcessRunner = SystemProcessRunner,
) {
    fun run(vararg args: String, timeoutMs: Long = DEFAULT_TIMEOUT_MS): ProcessResult =
        runner.run(listOf(executable) + args, timeoutMs)

    fun onDevice(serial: String, vararg args: String, timeoutMs: Long = DEFAULT_TIMEOUT_MS): ProcessResult =
        run("-s", serial, *args, timeoutMs = timeoutMs)

    fun devices(): List<AdbDevice> {
        val r = run("devices", "-l", timeoutMs = 20_000)
        if (!r.ok) throw IOException("adb devices failed: ${r.message}")
        return parseDevices(r.stdout)
    }

    /** `adb forward tcp:0 localabstract:yaps-link`; returns the PC port adb picked. */
    fun forwardLink(serial: String): Int {
        val r = onDevice(serial, "forward", "tcp:0", "localabstract:${LinkProtocol.SOCKET_NAME}")
        if (!r.ok) throw IOException("adb forward failed: ${r.message}")
        return parseForwardPort(r.stdout) ?: throw IOException("adb forward printed no port: '${r.stdout.trim()}'")
    }

    fun removeForward(serial: String, port: Int) {
        runCatching { onDevice(serial, "forward", "--remove", "tcp:$port", timeoutMs = 10_000) }
    }

    /**
     * Brings the phone app to the foreground so its [LinkServer] is listening (YAPS does not run a
     * background foreground service).
     */
    fun launchApp(serial: String): ProcessResult =
        onDevice(serial, "shell", "am", "start", "-n", "$APP_PACKAGE/$MAIN_ACTIVITY", "--activity-single-top")

    companion object {
        const val APP_PACKAGE = "io.github.mathumaker.yaps"
        const val MAIN_ACTIVITY = ".MainActivity"
        const val DEFAULT_TIMEOUT_MS = 30_000L

        fun parseDevices(output: String): List<AdbDevice> =
            output.lineSequence()
                .map { it.trim() }
                .filter { it.isNotEmpty() && !it.startsWith("*") && !it.startsWith("List of devices") }
                .mapNotNull { line ->
                    val parts = line.split(Regex("\\s+"))
                    if (parts.size < 2) return@mapNotNull null
                    val props = parts.drop(2).mapNotNull { p ->
                        val i = p.indexOf(':')
                        if (i > 0) p.substring(0, i) to p.substring(i + 1) else null
                    }.toMap()
                    AdbDevice(parts[0], parts[1], props["model"], props["product"])
                }
                .toList()

        fun parseForwardPort(output: String): Int? =
            output.lineSequence().map { it.trim() }.lastOrNull { it.isNotEmpty() }?.toIntOrNull()?.takeIf { it in 1..65535 }

        /**
         * Finds adb.exe: `YAPS_ADB`, then `platform-tools` next to the app (bundled), then the
         * Android SDK (`ANDROID_HOME`, `ANDROID_SDK_ROOT`, `%LOCALAPPDATA%\Android\Sdk`), then PATH.
         */
        fun locate(
            env: Map<String, String> = System.getenv(),
            appDir: File? = System.getProperty("compose.application.resources.dir")?.let(::File),
            isFile: (File) -> Boolean = File::isFile,
        ): File? {
            val exe = if (File.separatorChar == '\\') "adb.exe" else "adb"
            val candidates = buildList {
                env["YAPS_ADB"]?.let { add(File(it)) }
                appDir?.let { add(File(it, "platform-tools/$exe")) }
                env["ANDROID_HOME"]?.let { add(File(it, "platform-tools/$exe")) }
                env["ANDROID_SDK_ROOT"]?.let { add(File(it, "platform-tools/$exe")) }
                env["LOCALAPPDATA"]?.let { add(File(it, "Android/Sdk/platform-tools/$exe")) }
                env["HOME"]?.let { add(File(it, "Library/Android/sdk/platform-tools/$exe")) }
                (env["PATH"] ?: env["Path"])?.split(File.pathSeparatorChar)?.forEach { add(File(it, exe)) }
            }
            return candidates.firstOrNull(isFile)
        }
    }
}
