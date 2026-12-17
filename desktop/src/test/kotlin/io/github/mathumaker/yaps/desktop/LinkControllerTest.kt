package io.github.mathumaker.yaps.desktop

import com.google.common.truth.Truth.assertThat
import io.github.mathumaker.yaps.core.link.DeviceFileTransfer
import io.github.mathumaker.yaps.core.link.DirectLinkConnection
import io.github.mathumaker.yaps.core.link.FakePhoneBackend
import io.github.mathumaker.yaps.core.link.FakeTransfer
import io.github.mathumaker.yaps.core.link.PcLinkClient
import io.github.mathumaker.yaps.core.link.PhoneLinkSession
import io.github.mathumaker.yaps.core.link.WorkingCopy
import io.github.mathumaker.yaps.core.model.FilterConfig
import io.github.mathumaker.yaps.core.model.ProjectManifest
import io.github.mathumaker.yaps.desktop.adb.AdbDevice
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class LinkControllerTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val json = Json { prettyPrint = true; encodeDefaults = true; ignoreUnknownKeys = true }

    /** One fake phone, reachable over an in-process link; [plugged] toggles what `adb devices` shows. */
    private inner class FakeBridge(val backend: FakePhoneBackend) : PhoneBridge {
        val transfer = FakeTransfer()
        var plugged = true
        var connection: DirectLinkConnection? = null

        override fun devices() = if (plugged) listOf(AdbDevice("SER1", "device", "Sample_Phone")) else emptyList()

        override suspend fun connect(serial: String, hostId: String, hostName: String): PcLinkClient {
            check(plugged) { "no device" }
            val c = DirectLinkConnection(PhoneLinkSession(backend)).also { connection = it }
            return PcLinkClient(c).also { it.hello(hostId, hostName) }
        }

        override fun transfer(serial: String): DeviceFileTransfer = transfer
    }

    private fun rig(hostName: String = "Study PC", envDir: String = "pc", previews: Boolean = false): Triple<LinkController, FakeBridge, DesktopEnvironment> {
        val phoneDir = File(tmp.root, "phone").apply { mkdirs() }
        val backend = FakePhoneBackend(phoneDir)
        if (!File(phoneDir, "Book").exists()) backend.seedProject("Book", "proj-1", "Book", pages = 3)
        val bridge = FakeBridge(backend)
        val env = DesktopEnvironment(File(tmp.root, envDir), hostName)
        val controller = LinkController(
            bridge = bridge,
            env = env,
            adbPath = "adb",
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
            heartbeatIntervalMs = 60_000,
            fetchPreviews = previews,
            usbDriveDetector = EmptyUsbDriveDetector,
        )
        return Triple(controller, bridge, env)
    }

    private fun LinkController.row(id: String = "proj-1") = state.value.projects.single { it.projectId == id }

    @Test
    fun firstPoll_autoConnectsTheOnlyPhone_andListsScans() = runBlocking {
        val (c, _, _) = rig()
        c.pollDevices()
        waitUntil { c.state.value.connected != null && c.state.value.projects.isNotEmpty() }
        assertThat(c.row().status).isEqualTo(RowStatus.ON_PHONE)
        assertThat(c.row().pages).isEqualTo(3)
        c.close()
    }

    @Test
    fun cableCutDuringCopy_showsResume_thenResumesAndEditsGoBack() = runBlocking {
        val (c, bridge, env) = rig()
        c.connect("SER1")
        bridge.transfer.cutAfterFiles = 2
        c.checkout("proj-1").join()

        val st = c.state.value
        assertThat(st.connection).isInstanceOf(ConnectionState.Failed::class.java)
        assertThat(st.log.last().isError).isTrue()
        assertThat(st.log.last().text).contains("Nothing is lost")
        assertThat(st.busy).isNull()

        // Replug: the next poll reconnects by itself; the scan is locked for us, copy unfinished.
        bridge.transfer.cutAfterFiles = null
        c.pollDevices()
        assertThat(c.state.value.connected).isNotNull()
        assertThat(c.row().status).isEqualTo(RowStatus.COPYING)

        c.checkout("proj-1").join()
        assertThat(c.row().status).isEqualTo(RowStatus.ON_THIS_PC)

        // Edit on the PC, then send it back.
        val wc = WorkingCopy(File(env.workRoot, "proj-1"))
        val m = wc.readManifest()!!
        wc.file("project.json").writeText(
            json.encodeToString(ProjectManifest.serializer(), m.copy(pages = m.pages.map { it.copy(filter = FilterConfig(deshadowEnabled = true)) })),
        )
        c.checkin("proj-1").join()
        assertThat(c.row().status).isEqualTo(RowStatus.ON_PHONE)
        val phone = bridge.backend.manifest("Book")
        assertThat(phone.hostLease).isNull()
        assertThat(phone.pages.all { it.filter.deshadowEnabled }).isTrue()
        // Sent back: the PC copy is gone (the phone is the only lasting copy).
        assertThat(File(env.workRoot, "proj-1").exists()).isFalse()
        c.close()
    }

    @Test
    fun unplugWhileConnected_dropsToNoPhone_andReplugReconnects() = runBlocking {
        val (c, bridge, _) = rig()
        c.pollDevices()
        waitUntil { c.state.value.connected != null }
        bridge.plugged = false
        c.pollDevices()
        assertThat(c.state.value.connection).isEqualTo(ConnectionState.NoPhone)
        assertThat(c.state.value.log.last().text).contains("unplugged")
        bridge.plugged = true
        c.pollDevices()
        assertThat(c.state.value.connected).isNotNull()
        c.close()
    }

    @Test
    fun takenBackOnPhone_rowOffersNewScan_andCheckinForks() = runBlocking {
        val (c, bridge, _) = rig()
        c.connect("SER1")
        c.checkout("proj-1").join()
        assertThat(c.row().status).isEqualTo(RowStatus.ON_THIS_PC)

        // The phone user taps "Take back" and edits the scan.
        val phone = bridge.backend.manifest("Book")
        bridge.backend.writeManifest("Book", phone.copy(hostLease = null, name = "Book (phone edit)"))
        c.refresh()
        assertThat(c.row().status).isEqualTo(RowStatus.TAKEN_BACK)

        c.checkin("proj-1").join()
        val names = c.state.value.projects.map { it.name }
        assertThat(names).contains("Book (phone edit)")
        assertThat(names.any { it.endsWith("(PC)") }).isTrue()
        assertThat(bridge.backend.manifest("Book").name).isEqualTo("Book (phone edit)")
        assertThat(c.state.value.log.last().text).contains("new scan")
        c.close()
    }

    @Test
    fun scanLeasedByAnotherPc_isShownWithThatPcsName_andCannotBeTaken() = runBlocking {
        val (other, _, _) = rig(hostName = "Laptop", envDir = "pc-laptop")
        other.connect("SER1")
        other.checkout("proj-1").join()
        other.close()

        val (c, _, _) = rig(hostName = "Study PC", envDir = "pc-study")
        c.connect("SER1")
        assertThat(c.row().status).isEqualTo(RowStatus.LEASED_ELSEWHERE)
        assertThat(c.row().leaseHostName).isEqualTo("Laptop")
        c.checkout("proj-1").join()
        assertThat(c.state.value.log.last().text).contains("Another PC is editing")
        c.close()
    }

    @Test
    fun releaseUnlocksThePhoneWithoutSendingChanges() = runBlocking {
        val (c, bridge, env) = rig()
        c.connect("SER1")
        c.checkout("proj-1").join()
        File(env.workRoot, "proj-1/output/pc_only.pdf").apply { parentFile.mkdirs() }.writeBytes(ByteArray(10))
        c.release("proj-1").join()
        assertThat(c.row().status).isEqualTo(RowStatus.ON_PHONE)
        assertThat(bridge.backend.manifest("Book").hostLease).isNull()
        assertThat(File(tmp.root, "phone/Book/output/pc_only.pdf").exists()).isFalse()
        assertThat(File(env.workRoot, "proj-1").exists()).isFalse()
        c.close()
    }

    @Test
    fun closingYaps_sendsBackOrDiscards_thenLeavesNoScanFilesOnThePc() = runBlocking {
        // Send back and close.
        val (c, bridge, env) = rig(previews = true)
        c.connect("SER1")
        c.checkout("proj-1").join()
        val wc = WorkingCopy(File(env.workRoot, "proj-1"))
        val m = wc.readManifest()!!
        wc.file("project.json").writeText(
            json.encodeToString(ProjectManifest.serializer(), m.copy(pages = m.pages.map { it.copy(filter = FilterConfig(deshadowEnabled = true)) })),
        )
        assertThat(c.heldCopies().map { it.projectId }).containsExactly("proj-1")
        assertThat(c.closeOut(send = true)).isTrue()
        assertThat(bridge.backend.manifest("Book").hostLease).isNull()
        assertThat(bridge.backend.manifest("Book").pages.all { it.filter.deshadowEnabled }).isTrue()
        assertThat(env.workRoot.listFiles().orEmpty()).isEmpty()
        assertThat(File(env.home, "previews").exists()).isFalse()
        c.close()

        // Discard and close: the phone is unlocked, nothing sent, nothing left.
        val (d, bridge2, env2) = rig(envDir = "pc2")
        d.connect("SER1")
        d.checkout("proj-1").join()
        File(env2.workRoot, "proj-1/output/pc_only.pdf").apply { parentFile.mkdirs() }.writeBytes(ByteArray(10))
        assertThat(d.closeOut(send = false)).isTrue()
        assertThat(bridge2.backend.manifest("Book").hostLease).isNull()
        assertThat(File(tmp.root, "phone/Book/output/pc_only.pdf").exists()).isFalse()
        assertThat(env2.workRoot.listFiles().orEmpty()).isEmpty()
        d.close()
    }

    @Test
    fun sendFailure_keepsThePcCopy() = runBlocking {
        val (c, bridge, env) = rig()
        c.connect("SER1")
        c.checkout("proj-1").join()
        bridge.transfer.cutAfterFiles = 0
        assertThat(c.closeOut(send = true)).isFalse()
        assertThat(File(env.workRoot, "proj-1/project.json").isFile).isTrue()
        c.close()
    }

    @Test
    fun scanList_showsPhoneThumbnailsAndSizes_thenClickCopiesAndOpens() = runBlocking {
        val (c, bridge, env) = rig(previews = true)
        // Page 1 has a real render on the phone, and the scan has a PDF.
        val phoneBook = File(tmp.root, "phone/Book")
        val render = java.awt.image.BufferedImage(600, 800, java.awt.image.BufferedImage.TYPE_INT_RGB)
        javax.imageio.ImageIO.write(render, "jpg", File(phoneBook, "processed/page_p0.jpg"))
        val m0 = bridge.backend.manifest("Book")
        bridge.backend.writeManifest(
            "Book",
            m0.copy(
                pages = m0.pages.map {
                    if (it.pageId == "p0") it.copy(processed = it.processed.copy(file = "processed/page_p0.jpg", sizeBytes = 5000)) else it
                },
                exports = listOf(io.github.mathumaker.yaps.core.model.ExportRecord("output/old.pdf", "2026-12-01T00:00:00Z", io.github.mathumaker.yaps.core.model.ExportProfile.MEDIUM, 3, 5000)),
            ),
        )
        c.connect("SER1")
        waitUntil { c.state.value.summaries["proj-1"]?.thumbnailPath != null }
        val card = c.state.value.summaries.getValue("proj-1")
        assertThat(card.pdfCount).isEqualTo(1)
        assertThat(card.processedCount).isEqualTo(1)
        assertThat(javax.imageio.ImageIO.read(File(card.thumbnailPath!!)).height).isEqualTo(256)
        // Only project.json and page 1 crossed the cable for the list; the scan itself was not copied.
        assertThat(bridge.transfer.pulls.map { it.substringAfter("Book/") }).containsExactly("project.json", "processed/page_p0.jpg")
        assertThat(c.row().status).isEqualTo(RowStatus.ON_PHONE)

        // Clicking the card: copy (all but renders), then it is ready to open.
        assertThat(c.prepareForEditing("proj-1")).isTrue()
        assertThat(c.row().status).isEqualTo(RowStatus.ON_THIS_PC)
        assertThat(File(env.workRoot, "proj-1/output/old.pdf").isFile).isTrue()
        assertThat(File(env.workRoot, "proj-1/processed/page_p0.jpg").exists()).isFalse()
        // The card keeps the phone's thumbnail until the PC renders page 1 itself.
        assertThat(c.state.value.summaries["proj-1"]?.thumbnailPath).isNotNull()
        c.close()
    }

    private suspend fun waitUntil(timeoutMs: Long = 5_000, cond: () -> Boolean) {
        val end = System.currentTimeMillis() + timeoutMs
        while (!cond()) {
            check(System.currentTimeMillis() < end) { "timed out" }
            kotlinx.coroutines.delay(20)
        }
    }
}
