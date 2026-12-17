package io.github.mathumaker.yaps.desktop

import io.github.mathumaker.yaps.core.link.CheckinResult
import io.github.mathumaker.yaps.core.link.LinkProjectInfo
import io.github.mathumaker.yaps.core.link.LinkSync
import io.github.mathumaker.yaps.core.link.PcLinkClient
import io.github.mathumaker.yaps.desktop.adb.Adb
import io.github.mathumaker.yaps.desktop.adb.AdbDeviceTransfer
import io.github.mathumaker.yaps.desktop.adb.AdbLinkConnector
import io.github.mathumaker.yaps.desktop.engine.DesktopPipeline
import io.github.mathumaker.yaps.desktop.engine.ProcessOptions
import io.github.mathumaker.yaps.core.link.WorkingCopy
import kotlinx.coroutines.runBlocking

/**
 * Headless PC Link for scripts:
 * `yaps-desktop cli devices | list | checkout <scan> | checkin <scan> | release <scan> [-s <serial>]`.
 * `<scan>` is a project id or an exact scan name.
 */
object Cli {
    fun run(args: List<String>): Int = runBlocking {
        // Stage labels carry the phone's emoji; Windows consoles default to a legacy code page.
        System.setOut(java.io.PrintStream(java.io.FileOutputStream(java.io.FileDescriptor.out), true, Charsets.UTF_8))
        val serialIdx = args.indexOf("-s")
        val serialArg = if (serialIdx >= 0) args.getOrNull(serialIdx + 1) else null
        val rest = if (serialIdx >= 0) args.filterIndexed { i, _ -> i != serialIdx && i != serialIdx + 1 } else args
        val command = rest.firstOrNull() ?: return@runBlocking usage()

        if (command == "process") return@runBlocking process(rest.drop(1))

        val adbFile = Adb.locate() ?: run {
            System.err.println("adb.exe not found (set YAPS_ADB)")
            return@runBlocking 2
        }
        val adb = Adb(adbFile.absolutePath)
        val env = DesktopEnvironment.default()
        if (command == "devices") {
            adb.devices().forEach { println("${it.serial}\t${it.state}\t${it.label}") }
            return@runBlocking 0
        }
        val serial = serialArg ?: adb.devices().filter { it.isReady }.singleOrNull()?.serial ?: run {
            System.err.println("Pass -s <serial>: zero or several phones are connected")
            return@runBlocking 2
        }
        var client: PcLinkClient? = null
        try {
            client = AdbLinkConnector(adb).connect(serial, env.hostId, env.hostName)
            val sync = LinkSync(client, AdbDeviceTransfer(adb, serial), env.workRoot, env.hostId)
            val projects = client.list()
            sync.rememberNames(projects)
            fun find(key: String?): LinkProjectInfo =
                projects.firstOrNull { it.projectId == key } ?: projects.singleOrNull { it.name == key }
                    ?: throw IllegalArgumentException("No single scan named or with id '$key'")
            val progress: (io.github.mathumaker.yaps.core.link.SyncProgress) -> Unit = {
                println("  ${it.filesDone}/${it.filesTotal}  ${it.label}")
            }
            when (command) {
                "list" -> projects.forEach { p ->
                    val lease = p.lease?.let { "  [editing on ${it.hostName}]" } ?: ""
                    println("${p.projectId}\t${p.pages} pages\t${p.name}$lease")
                }
                "checkout" -> {
                    val wc = sync.checkout(find(rest.getOrNull(1)).projectId, progress)
                    println("Checked out to ${wc.dir}")
                }
                "checkin" -> when (val r = sync.checkin(sync.workingCopy(find(rest.getOrNull(1)).projectId), progress)) {
                    is CheckinResult.Committed -> println("Committed ${r.projectId}")
                    is CheckinResult.Forked -> println("Phone copy had changed; saved as new scan '${r.name}' (${r.newProjectId})")
                }
                "release" -> {
                    sync.release(sync.workingCopy(find(rest.getOrNull(1)).projectId))
                    println("Released")
                }
                else -> return@runBlocking usage()
            }
            0
        } catch (e: Exception) {
            System.err.println(LinkController.friendly(e))
            1
        } finally {
            runCatching { client?.close() }
        }
    }

    /** `process <scan> [--straighten] [--fingers] [--no-pdf]` on a checked-out PC copy (no phone needed). */
    private suspend fun process(args: List<String>): Int {
        val key = args.firstOrNull { !it.startsWith("--") } ?: return usage()
        val env = DesktopEnvironment.default()
        val dir = env.workRoot.listFiles().orEmpty().firstOrNull { d ->
            val wc = WorkingCopy(d)
            d.name == key || wc.readManifest()?.name == key
        } ?: run {
            System.err.println("No PC copy named or with id '$key' under ${env.workRoot} (check it out first)")
            return 2
        }
        val options = ProcessOptions(
            straightenAll = "--straighten" in args,
            detectFingersAll = "--fingers" in args,
            exportPdf = "--no-pdf" !in args,
        )
        val t0 = System.currentTimeMillis()
        DesktopPipeline(java.io.File(env.home, "engine"), { id ->
            runCatching { io.github.mathumaker.yaps.core.link.LinkPaths.resolveSafeChild(env.workRoot, id, "projectId") }
                .getOrNull()?.takeIf { it.isDirectory }
        }).use { p ->
            var last = ""
            val r = p.processAll(dir.name, options) { pr ->
                val line = "${pr.label} ${pr.done}/${pr.total}"
                if (line != last) {
                    println("  $line")
                    last = line
                }
            }
            r.stageMillis.forEach { (k, v) -> println("$k: ${"%.1f".format(v / 1000.0)} s") }
            val cpuSeconds = (java.lang.management.ManagementFactory.getOperatingSystemMXBean() as com.sun.management.OperatingSystemMXBean)
                .processCpuTime / 1e9
            println(
                "Processed in ${"%.1f".format((System.currentTimeMillis() - t0) / 1000.0)} s " +
                    "(process CPU ${"%.1f".format(cpuSeconds)} s on ${Runtime.getRuntime().availableProcessors()} cores)" +
                    (r.pdf?.let { "; PDF: $it" } ?: ""),
            )
        }
        return 0
    }

    private fun usage(): Int {
        System.err.println(
            "usage: yaps-desktop cli devices | list | checkout <scan> | checkin <scan> | release <scan> [-s <serial>]\n" +
                "       yaps-desktop cli process <scan> [--straighten] [--fingers] [--no-pdf]",
        )
        return 2
    }
}
