package io.github.mathumaker.yaps.desktop

import com.google.common.truth.Truth.assertThat
import io.github.mathumaker.yaps.core.link.CheckinResult
import io.github.mathumaker.yaps.core.link.DeviceFileTransfer
import io.github.mathumaker.yaps.core.link.LinkDisconnectedException
import io.github.mathumaker.yaps.core.link.LinkSync
import io.github.mathumaker.yaps.core.link.PcLinkClient
import io.github.mathumaker.yaps.core.link.Sha256
import io.github.mathumaker.yaps.core.link.WorkingCopy
import io.github.mathumaker.yaps.core.link.WorkingCopyPhase
import io.github.mathumaker.yaps.core.model.FilterConfig
import io.github.mathumaker.yaps.core.model.ProjectManifest
import io.github.mathumaker.yaps.desktop.adb.Adb
import io.github.mathumaker.yaps.desktop.adb.AdbDeviceTransfer
import io.github.mathumaker.yaps.desktop.adb.AdbLinkConnector
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.Assert.assertThrows
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import kotlin.random.Random

/**
 * PC Link end to end over the REAL adb against an emulator (never the user's phone).
 *
 * Prerequisites: the feat/pc-link debug app installed and `PcLinkE2eSeedInstrumentedTest` run,
 * which leaves a fresh 3-page scan "PC Link E2E". Then:
 * `$env:YAPS_E2E_SERIAL="emulator-5554"; .\gradlew.bat :desktop:test --tests "*EmulatorEndToEndTest*"`
 *
 * "Unplugging" is simulated by killing the adb server mid-transfer: it drops both the file copy
 * and the control socket, exactly what a pulled cable does to the PC side.
 */
class EmulatorEndToEndTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var serial: String
    private lateinit var adb: Adb
    private lateinit var env: DesktopEnvironment
    private val json = Json { prettyPrint = true; encodeDefaults = true; ignoreUnknownKeys = true }

    @Before
    fun setUp() {
        serial = System.getenv("YAPS_E2E_SERIAL").orEmpty()
        assumeTrue("Set YAPS_E2E_SERIAL to run against an emulator", serial.isNotBlank())
        check(serial.startsWith("emulator-")) { "E2E runs on an emulator only, not on $serial" }
        adb = Adb(checkNotNull(Adb.locate()) { "adb not found" }.absolutePath)
        env = DesktopEnvironment(tmp.newFolder("yaps-home"), "E2E PC")
    }

    /** Kills the adb server after [cutAfter] more files, then fails the transfer like a pulled cable. */
    private inner class UnpluggingTransfer(private val inner: DeviceFileTransfer) : DeviceFileTransfer {
        var cutAfter: Int? = null
        var pulls = 0
        var pushes = 0

        private fun maybeUnplug() {
            val left = cutAfter ?: return
            if (left <= 0) {
                cutAfter = null
                adb.run("kill-server")
                throw IOException("simulated unplug: adb server killed")
            }
            cutAfter = left - 1
        }

        override fun pull(remotePath: String, local: File) {
            maybeUnplug()
            inner.pull(remotePath, local)
            pulls++
        }

        override fun push(local: File, remotePath: String) {
            maybeUnplug()
            inner.push(local, remotePath)
            pushes++
        }
    }

    private fun shell(cmd: String): String {
        val r = adb.onDevice(serial, "shell", cmd)
        check(r.ok) { "adb shell $cmd failed: ${r.message}" }
        return r.stdout
    }

    private fun phoneSha(path: String) = shell("sha256sum '$path'").trim().substringBefore(' ')

    private fun waitForDevice() {
        val r = adb.onDevice(serial, "wait-for-device", timeoutMs = 60_000)
        check(r.ok) { "emulator did not come back: ${r.message}" }
    }

    private suspend fun connect(): PcLinkClient = AdbLinkConnector(adb).connect(serial, env.hostId, env.hostName)

    @Test
    fun checkoutEditCheckin_survivesUnplugs_andConflictForksANewScan() = runBlocking {
        // App not running: the connector must start the phone's link service by itself.
        shell("am force-stop ${Adb.APP_PACKAGE}")
        var client = connect()
        assertThat(client.hello!!.appVersion).isNotEmpty()
        val seeded = client.list().single { it.name == "PC Link E2E" }
        assertThat(seeded.lease).isNull()
        assertThat(seeded.pages).isEqualTo(3)
        val phonePath = checkNotNull(seeded.path)
        println("E2E scan ${seeded.projectId} at $phonePath")

        val transfer = UnpluggingTransfer(AdbDeviceTransfer(adb, serial))
        var sync = LinkSync(client, transfer, env.workRoot, env.hostId)

        // ---- 1. Checkout, unplugged after 2 files ------------------------------------------------
        transfer.cutAfter = 2
        assertThrows(IOException::class.java) { runBlocking { sync.checkout(seeded.projectId) } }
        assertThrows(LinkDisconnectedException::class.java) { runBlocking { client.heartbeat() } }
        val wc = WorkingCopy(File(env.workRoot, seeded.projectId))
        assertThat(wc.readState()!!.phase).isEqualTo(WorkingCopyPhase.CHECKING_OUT)
        runCatching { client.close() }

        waitForDevice()
        client = connect()
        assertThat(client.list().single { it.projectId == seeded.projectId }.lease?.hostId).isEqualTo(env.hostId)
        sync = LinkSync(client, transfer, env.workRoot, env.hostId)
        val pullsBefore = transfer.pulls
        sync.checkout(seeded.projectId)
        val resumedPulls = transfer.pulls - pullsBefore
        assertThat(wc.readState()!!.phase).isEqualTo(WorkingCopyPhase.CHECKED_OUT)
        val sources = File(wc.dir, "source").listFiles()!!.filter { it.isFile }
        assertThat(sources).hasSize(3)
        val totalFiles = wc.dir.walkTopDown().filter { it.isFile && !it.path.contains(WorkingCopy.META_DIR) }.count()
        assertThat(resumedPulls).isLessThan(totalFiles) // the 2 completed files were not copied again
        for (f in sources) {
            assertThat(f.inputStream().use { Sha256.hex(it) }).isEqualTo(phoneSha("$phonePath/source/${f.name}"))
        }
        println("checkout ok: $totalFiles files, $resumedPulls pulled after replug")

        // ---- 2. Edit on the PC -----------------------------------------------------------------
        val m = wc.readManifest()!!
        wc.file("project.json").writeText(
            json.encodeToString(
                ProjectManifest.serializer(),
                m.copy(pages = m.pages.map { it.copy(filter = FilterConfig(deshadowEnabled = true)) }),
            ),
        )
        val render = wc.file("processed/pc_render_0.jpg").apply { parentFile.mkdirs(); writeBytes(Random(1).nextBytes(60_000)) }
        val pdf = wc.file("output/PC Link E2E.pdf").apply { parentFile.mkdirs(); writeBytes(Random(2).nextBytes(40_000)) }

        // ---- 3. Check-in, unplugged after 1 file, then resumed ----------------------------------
        transfer.cutAfter = 1
        assertThrows(IOException::class.java) { runBlocking { sync.checkin(wc) } }
        runCatching { client.close() }
        assertThat(phoneSha("$phonePath/project.json")).isNotEqualTo(wc.file("project.json").inputStream().use { Sha256.hex(it) })

        waitForDevice()
        client = connect()
        sync = LinkSync(client, transfer, env.workRoot, env.hostId)
        val pushesBefore = transfer.pushes
        val result = sync.checkin(wc)
        assertThat(result).isInstanceOf(CheckinResult.Committed::class.java)
        val resumedPushes = transfer.pushes - pushesBefore
        val sent = wc.checkinFiles(includeSource = false).size
        assertThat(resumedPushes).isLessThan(sent) // the staged file was kept on the phone
        println("checkin ok: $sent files, $resumedPushes pushed after replug")

        val after = client.list().single { it.projectId == seeded.projectId }
        assertThat(after.lease).isNull()
        val phoneManifest = json.decodeFromString(ProjectManifest.serializer(), shell("cat '$phonePath/project.json'"))
        assertThat(phoneManifest.pages.all { it.filter.deshadowEnabled }).isTrue()
        assertThat(phoneManifest.hostLease).isNull()
        assertThat(phoneSha("$phonePath/processed/pc_render_0.jpg")).isEqualTo(render.inputStream().use { Sha256.hex(it) })
        assertThat(phoneSha("$phonePath/output/PC Link E2E.pdf")).isEqualTo(pdf.inputStream().use { Sha256.hex(it) })
        assertThat(shell("ls -a '$phonePath/.yaps_incoming' 2>/dev/null || true").lines().filter { it.isNotBlank() && it != "." && it != ".." })
            .isEmpty()

        // ---- 4. Conflict: phone takes the scan back and edits it; the PC copy becomes a new scan --
        sync.checkout(seeded.projectId)
        val leased = json.decodeFromString(ProjectManifest.serializer(), shell("cat '$phonePath/project.json'"))
        assertThat(leased.hostLease?.hostId).isEqualTo(env.hostId)
        val phoneEdit = File(tmp.root, "phone_edit.json").apply {
            writeText(json.encodeToString(ProjectManifest.serializer(), leased.copy(hostLease = null, name = "PC Link E2E phone edit")))
        }
        check(adb.onDevice(serial, "push", phoneEdit.absolutePath, "$phonePath/project.json").ok)
        wc.file("output/second.pdf").writeBytes(Random(3).nextBytes(10_000))

        val forked = sync.checkin(wc)
        assertThat(forked).isInstanceOf(CheckinResult.Forked::class.java)
        val projects = client.list()
        val original = projects.single { it.projectId == seeded.projectId }
        assertThat(original.name).isEqualTo("PC Link E2E phone edit")
        assertThat(original.lease).isNull()
        val copy = projects.single { it.projectId == (forked as CheckinResult.Forked).newProjectId }
        assertThat(copy.name).isEqualTo("PC Link E2E (PC)")
        assertThat(copy.pages).isEqualTo(3)
        val copyPath = checkNotNull(copy.path)
        for (f in sources) {
            assertThat(phoneSha("$copyPath/source/${f.name}")).isEqualTo(f.inputStream().use { Sha256.hex(it) })
        }
        println("conflict ok: new scan '${copy.name}' at $copyPath")
        client.close()
    }
}
