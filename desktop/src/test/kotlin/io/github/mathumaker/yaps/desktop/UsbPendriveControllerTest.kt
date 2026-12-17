package io.github.mathumaker.yaps.desktop

import com.google.common.truth.Truth.assertThat
import io.github.mathumaker.yaps.core.link.DeviceFileTransfer
import io.github.mathumaker.yaps.core.link.DirectLinkConnection
import io.github.mathumaker.yaps.core.link.FakePhoneBackend
import io.github.mathumaker.yaps.core.link.FakeTransfer
import io.github.mathumaker.yaps.core.link.PcLinkClient
import io.github.mathumaker.yaps.core.link.PhoneLinkSession
import io.github.mathumaker.yaps.core.link.TransferMode
import io.github.mathumaker.yaps.core.link.WorkingCopy
import io.github.mathumaker.yaps.core.link.WorkingCopyPhase
import io.github.mathumaker.yaps.core.link.WorkingCopyState
import io.github.mathumaker.yaps.core.model.ExportProfile
import io.github.mathumaker.yaps.core.model.ExportRecord
import io.github.mathumaker.yaps.core.model.FilterConfig
import io.github.mathumaker.yaps.core.model.FingerRefineData
import io.github.mathumaker.yaps.core.model.PageEntry
import io.github.mathumaker.yaps.core.model.ProcessedRecord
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
import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO

class UsbPendriveControllerTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val json = Json { prettyPrint = true; encodeDefaults = true; ignoreUnknownKeys = true }

    private inner class FakeUsbDetector : UsbDriveDetector {
        var drives: List<UsbDriveInfo> = emptyList()
        override fun listDrives(): List<UsbDriveInfo> = drives
    }

    private inner class FakeBridge(val backend: FakePhoneBackend) : PhoneBridge {
        val transfer = FakeTransfer()
        var plugged = true

        override fun devices(): List<AdbDevice> =
            if (plugged) listOf(AdbDevice("SER1", "device", "Sample_Phone")) else emptyList()

        override suspend fun connect(serial: String, hostId: String, hostName: String): PcLinkClient {
            check(plugged) { "no device" }
            val c = DirectLinkConnection(PhoneLinkSession(backend))
            return PcLinkClient(c).also { it.hello(hostId, hostName) }
        }

        override fun transfer(serial: String): DeviceFileTransfer = transfer

        override suspend fun deleteProjectFolder(serial: String, remotePath: String): Boolean =
            File(remotePath).deleteRecursively()
    }

    private fun seedScan(
        scansRoot: File,
        folderName: String,
        projectId: String,
        name: String,
        pages: Int = 2,
        withRenderImage: Boolean = false,
    ): ProjectManifest {
        val dir = File(scansRoot, folderName).apply { mkdirs() }
        File(dir, "source").mkdirs()
        File(dir, "processed/masks").mkdirs()
        File(dir, "output").mkdirs()
        val entries = (0 until pages).map { i ->
            val srcRel = "source/img_$i.jpg"
            val srcFile = File(dir, srcRel)
            if (withRenderImage && i == 0) {
                val img = BufferedImage(400, 600, BufferedImage.TYPE_INT_RGB)
                ImageIO.write(img, "jpg", srcFile)
            } else {
                srcFile.writeBytes(ByteArray(1024 + i * 100) { (i + 1).toByte() })
            }
            val procRel = "processed/page_p$i.jpg"
            val procFile = File(dir, procRel)
            if (withRenderImage && i == 0) {
                val img = BufferedImage(400, 600, BufferedImage.TYPE_INT_RGB)
                ImageIO.write(img, "jpg", procFile)
            } else {
                procFile.writeBytes(ByteArray(512 + i * 50) { (i + 10).toByte() })
            }
            val maskRel = if (i == 0) "processed/masks/mask_p0.png" else null
            if (maskRel != null) {
                File(dir, maskRel).writeBytes(ByteArray(128) { 5 })
            }
            PageEntry(
                pageId = "p$i",
                order = i,
                sourceFile = srcRel,
                sourceSizeBytes = srcFile.length(),
                refine = if (maskRel != null) FingerRefineData(enabled = true, maskFile = maskRel, maskVersion = 1) else FingerRefineData(),
                processed = ProcessedRecord(file = procRel, sizeBytes = procFile.length(), pipelineHash = "h$i"),
            )
        }
        val pdfFile = File(dir, "output/$name.pdf").apply { writeBytes(ByteArray(2048) { 9 }) }
        val manifest = ProjectManifest(
            projectId = projectId,
            name = name,
            createdAt = "2026-12-01T00:00:00Z",
            updatedAt = "2026-12-01T00:00:00Z",
            pages = entries,
            exports = listOf(
                ExportRecord("output/$name.pdf", "2026-12-01T00:00:00Z", ExportProfile.MEDIUM, pages, pdfFile.length()),
            ),
        )
        File(dir, "project.json").writeText(json.encodeToString(ProjectManifest.serializer(), manifest))
        return manifest
    }

    private fun readManifest(folder: File): ProjectManifest =
        json.decodeFromString(ProjectManifest.serializer(), File(folder, "project.json").readText())

    private suspend fun waitUntil(timeoutMs: Long = 5_000, cond: () -> Boolean) {
        val end = System.currentTimeMillis() + timeoutMs
        while (!cond()) {
            check(System.currentTimeMillis() < end) { "timed out" }
            kotlinx.coroutines.delay(20)
        }
    }

    @Test
    fun usbDiscovery_sourceSwitching_andThumbnailPreviews() = runBlocking {
        val phoneDir = tmp.newFolder("phone")
        val backend = FakePhoneBackend(phoneDir)
        backend.seedProject("PhoneBook", "proj-phone", "Phone Book", pages = 2)
        val bridge = FakeBridge(backend)

        val usbDriveDir = tmp.newFolder("usb_e")
        val usbYapsDir = File(usbDriveDir, "YAPS").apply { mkdirs() }
        seedScan(usbYapsDir, "UsbScan", "proj-usb-1", "USB Lecture", pages = 2, withRenderImage = true)

        val detector = FakeUsbDetector()
        detector.drives = listOf(
            UsbDriveInfo(
                rootPath = usbDriveDir.absolutePath,
                label = "SanDisk",
                volumeSerial = "1A2B-3C4D",
                fileSystem = "exFAT",
                freeBytes = 10_000_000_000L,
                totalBytes = 32_000_000_000L,
            ),
        )
        val env = DesktopEnvironment(tmp.newFolder("pc"), "Study PC")
        val controller = LinkController(
            bridge = bridge,
            env = env,
            adbPath = "adb",
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
            heartbeatIntervalMs = 60_000,
            fetchPreviews = true,
            usbDriveDetector = detector,
        )

        // Phone is connected initially: polling stays on PHONE, but detects USB drive.
        controller.pollDevices()
        waitUntil { controller.state.value.connected != null && controller.state.value.projects.isNotEmpty() }
        assertThat(controller.state.value.activeSource).isEqualTo(ActiveDesktopSource.PHONE)
        assertThat(controller.state.value.usbDrives).hasSize(1)
        assertThat(controller.state.value.isUsbReady).isTrue()
        assertThat(controller.state.value.projects.map { it.projectId }).containsExactly("proj-phone")

        // Switch PHONE -> USB
        controller.selectSource(ActiveDesktopSource.USB).join()
        waitUntil { controller.state.value.summaries["proj-usb-1"]?.thumbnailPath != null }
        assertThat(controller.state.value.activeSource).isEqualTo(ActiveDesktopSource.USB)
        assertThat(controller.state.value.projects.map { it.projectId }).containsExactly("proj-usb-1")
        val summary = controller.state.value.summaries.getValue("proj-usb-1")
        assertThat(summary.pdfCount).isEqualTo(1)
        assertThat(summary.processedCount).isEqualTo(2)
        val thumbFile = File(summary.thumbnailPath!!)
        assertThat(thumbFile.isFile).isTrue()
        assertThat(thumbFile.parentFile.name).isEqualTo("usb_1A2B-3C4D_proj-usb-1")
        assertThat(ImageIO.read(thumbFile).height).isEqualTo(256)
        // Full scan was NOT copied to workRoot just from browsing USB!
        assertThat(File(env.workRoot, "proj-usb-1").exists()).isFalse()

        // Switch back USB -> PHONE
        controller.selectSource(ActiveDesktopSource.PHONE).join()
        assertThat(controller.state.value.activeSource).isEqualTo(ActiveDesktopSource.PHONE)
        assertThat(controller.state.value.projects.map { it.projectId }).containsExactly("proj-phone")

        controller.close()
    }

    @Test
    fun blankUsbDrive_needsSetup_thenCreatesYapsFolder() = runBlocking {
        val usbDriveDir = tmp.newFolder("blank_usb")
        val detector = FakeUsbDetector().apply {
            drives = listOf(UsbDriveInfo(usbDriveDir.absolutePath, "BlankUSB", "AAAA-BBBB", "FAT32", 1_000_000_000L, 4_000_000_000L))
        }
        val env = DesktopEnvironment(tmp.newFolder("pc"), "Study PC")
        val controller = LinkController(
            bridge = null,
            env = env,
            adbPath = null,
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
            fetchPreviews = false,
            usbDriveDetector = detector,
        )

        controller.pollDevices()
        controller.selectSource(ActiveDesktopSource.USB).join()
        assertThat(controller.state.value.usbNeedsFolderSetup).isTrue()
        assertThat(controller.state.value.usbScansRootPath).isNull()

        controller.createDefaultYapsFolderOnUsb().join()
        assertThat(controller.state.value.usbNeedsFolderSetup).isFalse()
        assertThat(File(usbDriveDir, "YAPS").isDirectory).isTrue()
        assertThat(controller.state.value.usbScansRootPath).isEqualTo(File(usbDriveDir, "YAPS").absolutePath)
        controller.close()
    }

    @Test
    fun usbCheckout_edit_sendBack_syncsInPlace_clearsLease_andDeletesLocalCopy() = runBlocking {
        val usbDriveDir = tmp.newFolder("usb_e")
        val usbYapsDir = File(usbDriveDir, "YAPS").apply { mkdirs() }
        val scanDir = File(usbYapsDir, "BookScan")
        seedScan(usbYapsDir, "BookScan", "proj-u1", "Book Scan", pages = 2)
        val source0File = File(scanDir, "source/img_0.jpg")
        val origSourceLastMod = source0File.lastModified()
        // Wait briefly so any rewrite would produce a newer timestamp
        Thread.sleep(30)

        val detector = FakeUsbDetector().apply {
            drives = listOf(UsbDriveInfo(usbDriveDir.absolutePath, "SanDisk", "1122-3344", "exFAT", 5_000_000_000L, 16_000_000_000L))
        }
        val env = DesktopEnvironment(tmp.newFolder("pc"), "Study PC")
        val controller = LinkController(
            bridge = null,
            env = env,
            adbPath = null,
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
            fetchPreviews = false,
            usbDriveDetector = detector,
        )

        // No phone connected: poll auto-selects USB!
        controller.pollDevices()
        assertThat(controller.state.value.activeSource).isEqualTo(ActiveDesktopSource.USB)
        assertThat(controller.state.value.projects.single().status).isEqualTo(RowStatus.ON_PHONE)

        // Checkout from pendrive
        assertThat(controller.prepareForEditing("proj-u1")).isTrue()
        assertThat(controller.state.value.projects.single().status).isEqualTo(RowStatus.ON_THIS_PC)

        // HostLease stamped on pendrive
        val leasedOnUsb = readManifest(scanDir)
        assertThat(leasedOnUsb.hostLease).isNotNull()
        assertThat(leasedOnUsb.hostLease?.hostId).isEqualTo(env.hostId)

        // Working copy skips processed/*.jpg renders, keeps source/, masks, output/
        val wc = WorkingCopy(File(env.workRoot, "proj-u1"))
        val wcState = wc.readState()!!
        assertThat(wcState.phase).isEqualTo(WorkingCopyPhase.CHECKED_OUT)
        assertThat(wcState.sourceKind).isEqualTo(WorkingCopyState.SOURCE_USB)
        assertThat(wcState.usbVolumeSerial).isEqualTo("1122-3344")
        assertThat(wcState.usbFolderName).isEqualTo("BookScan")
        assertThat(wc.file("source/img_0.jpg").isFile).isTrue()
        assertThat(wc.file("processed/masks/mask_p0.png").isFile).isTrue()
        assertThat(wc.file("output/Book Scan.pdf").isFile).isTrue()
        assertThat(wc.file("processed/page_p0.jpg").exists()).isFalse()

        // Edit manifest + add render + add new PDF on PC
        val pcManifest = wc.readManifest()!!
        val edited = pcManifest.copy(
            pages = pcManifest.pages.map {
                if (it.pageId == "p0") {
                    it.copy(
                        filter = FilterConfig(deshadowEnabled = true),
                        processed = ProcessedRecord(file = "processed/page_p0.jpg", sizeBytes = 777, pipelineHash = "newHash"),
                    )
                } else {
                    it
                }
            },
        )
        wc.writeManifest(edited)
        wc.file("processed/page_p0.jpg").apply { parentFile.mkdirs() }.writeBytes(ByteArray(777) { 42 })
        wc.file("output/NewExport.pdf").apply { parentFile.mkdirs() }.writeBytes(ByteArray(333) { 21 })

        // Send back to pendrive
        controller.sendBack("proj-u1").join()

        val afterUsb = readManifest(scanDir)
        assertThat(afterUsb.hostLease).isNull()
        assertThat(afterUsb.pages.first { it.pageId == "p0" }.filter.deshadowEnabled).isTrue()
        assertThat(File(scanDir, "processed/page_p0.jpg").readBytes()).hasLength(777)
        assertThat(File(scanDir, "output/NewExport.pdf").readBytes()).hasLength(333)
        // Immutable source file was never rewritten
        assertThat(source0File.lastModified()).isEqualTo(origSourceLastMod)
        // Temporary PC working copy completely deleted!
        assertThat(File(env.workRoot, "proj-u1").exists()).isFalse()
        assertThat(controller.state.value.projects.single().status).isEqualTo(RowStatus.ON_PHONE)

        controller.close()
    }

    @Test
    fun usbConflict_modifiedExternallyWhileCheckedOut_createsPcForkWithoutOverwriting() = runBlocking {
        val usbDriveDir = tmp.newFolder("usb_e")
        val usbYapsDir = File(usbDriveDir, "YAPS").apply { mkdirs() }
        val scanDir = File(usbYapsDir, "Notes")
        seedScan(usbYapsDir, "Notes", "proj-notes", "Lecture Notes", pages = 2)

        val detector = FakeUsbDetector().apply {
            drives = listOf(UsbDriveInfo(usbDriveDir.absolutePath, "USB", "9988-7766", "exFAT", 5_000_000_000L, 16_000_000_000L))
        }
        val env = DesktopEnvironment(tmp.newFolder("pc"), "Study PC")
        val controller = LinkController(
            bridge = null,
            env = env,
            adbPath = null,
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
            fetchPreviews = false,
            usbDriveDetector = detector,
        )

        controller.pollDevices()
        assertThat(controller.prepareForEditing("proj-notes")).isTrue()

        // External edit on phone/USB (e.g., user took back and renamed on phone)
        val external = readManifest(scanDir).copy(hostLease = null, name = "Lecture Notes (phone edit)")
        File(scanDir, "project.json").writeText(json.encodeToString(ProjectManifest.serializer(), external))

        // PC also edits and sends back
        val wc = WorkingCopy(File(env.workRoot, "proj-notes"))
        wc.writeManifest(wc.readManifest()!!.copy(pages = wc.readManifest()!!.pages.map { it.copy(filter = FilterConfig(deshadowEnabled = true)) }))

        controller.sendBack("proj-notes").join()

        // Original is untouched
        assertThat(readManifest(scanDir).name).isEqualTo("Lecture Notes (phone edit)")
        // Forked "(PC)" scan exists alongside original
        val folders = usbYapsDir.listFiles()!!.filter { it.isDirectory && !it.name.startsWith(".") }
        assertThat(folders).hasSize(2)
        val forkDir = folders.first { it.name != "Notes" }
        val forkManifest = readManifest(forkDir)
        assertThat(forkManifest.name).isEqualTo("Lecture Notes (PC)")
        assertThat(forkManifest.hostLease).isNull()
        assertThat(forkManifest.projectId).isNotEqualTo("proj-notes")
        assertThat(File(forkDir, "source/img_0.jpg").isFile).isTrue()
        // PC working copy deleted after verified fork
        assertThat(File(env.workRoot, "proj-notes").exists()).isFalse()

        controller.close()
    }

    @Test
    fun closeOut_sendsUsbCopyAndWipesAllLocalDirs_refusesDeleteWhenUnplugged() = runBlocking {
        val usbDriveDir = tmp.newFolder("usb_e")
        val usbYapsDir = File(usbDriveDir, "YAPS").apply { mkdirs() }
        val scanDir = File(usbYapsDir, "Receipt")
        seedScan(usbYapsDir, "Receipt", "proj-rcpt", "Receipt", pages = 1)

        val detector = FakeUsbDetector().apply {
            drives = listOf(UsbDriveInfo(usbDriveDir.absolutePath, "Lexar", "CAFE-BABE", "exFAT", 5_000_000_000L, 16_000_000_000L))
        }
        val env = DesktopEnvironment(tmp.newFolder("pc"), "Study PC")
        val controller = LinkController(
            bridge = null,
            env = env,
            adbPath = null,
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
            fetchPreviews = true,
            usbDriveDetector = detector,
        )

        controller.pollDevices()
        controller.prepareForEditing("proj-rcpt")
        val held = controller.heldCopies()
        assertThat(held).hasSize(1)
        assertThat(held.single().sourceKind).isEqualTo(WorkingCopyState.SOURCE_USB)
        assertThat(held.single().sourceLabel).isEqualTo("USB (Lexar)")

        // Edit PC copy
        val wc = WorkingCopy(File(env.workRoot, "proj-rcpt"))
        wc.writeManifest(wc.readManifest()!!.copy(pages = wc.readManifest()!!.pages.map { it.copy(filter = FilterConfig(deshadowEnabled = true)) }))

        // Unplug USB: closeOut(send = true) MUST fail and keep local work intact!
        detector.drives = emptyList()
        controller.pollDevices()
        assertThat(controller.closeOut(send = true)).isFalse()
        assertThat(File(env.workRoot, "proj-rcpt/project.json").isFile).isTrue()
        assertThat(controller.state.value.log.last().text).contains("Plug in Lexar")

        // Replug USB: closeOut(send = true) succeeds and wipes work/, previews/, engine/
        detector.drives = listOf(UsbDriveInfo(usbDriveDir.absolutePath, "Lexar", "CAFE-BABE", "exFAT", 5_000_000_000L, 16_000_000_000L))
        controller.pollDevices()
        File(env.home, "engine/dummy").apply { parentFile.mkdirs() }.writeText("x")
        assertThat(controller.closeOut(send = true)).isTrue()
        assertThat(readManifest(scanDir).hostLease).isNull()
        assertThat(readManifest(scanDir).pages.single().filter.deshadowEnabled).isTrue()
        assertThat(env.workRoot.listFiles().orEmpty()).isEmpty()
        assertThat(File(env.home, "previews").exists()).isFalse()
        assertThat(File(env.home, "engine").exists()).isFalse()

        controller.close()
    }

    @Test
    fun replugOnDifferentDriveLetter_sameVolumeSerial_resolvesAndSendsBack() = runBlocking {
        val driveE = tmp.newFolder("drive_E")
        val scansE = File(driveE, "CustomScans").apply { mkdirs() }
        seedScan(scansE, "Contract", "proj-contract", "Contract", pages = 1)

        val detector = FakeUsbDetector().apply {
            drives = listOf(UsbDriveInfo(driveE.absolutePath, "WorkUSB", "DEAD-BEEF", "NTFS", 5_000_000_000L, 16_000_000_000L))
        }
        val env = DesktopEnvironment(tmp.newFolder("pc"), "Study PC")
        val controller = LinkController(
            bridge = null,
            env = env,
            adbPath = null,
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
            fetchPreviews = false,
            usbDriveDetector = detector,
        )

        controller.pollDevices()
        // Explicitly save CustomScans in usb_roots.json
        controller.setUsbScansFolder(scansE).join()
        controller.prepareForEditing("proj-contract")

        // Unplug E:\ and move contents to F:\ (same volumeSerial DEAD-BEEF!)
        val driveF = tmp.newFolder("drive_F")
        val scansF = File(driveF, "CustomScans")
        scansE.copyRecursively(scansF, overwrite = true)
        scansE.deleteRecursively()

        detector.drives = emptyList()
        controller.pollDevices()
        detector.drives = listOf(UsbDriveInfo(driveF.absolutePath, "WorkUSB", "DEAD-BEEF", "NTFS", 5_000_000_000L, 16_000_000_000L))
        controller.pollDevices()

        val wc = WorkingCopy(File(env.workRoot, "proj-contract"))
        wc.writeManifest(wc.readManifest()!!.copy(pages = wc.readManifest()!!.pages.map { it.copy(filter = FilterConfig(deshadowEnabled = true)) }))

        controller.sendBack("proj-contract").join()
        val finalOnF = readManifest(File(scansF, "Contract"))
        assertThat(finalOnF.hostLease).isNull()
        assertThat(finalOnF.pages.single().filter.deshadowEnabled).isTrue()
        assertThat(File(env.workRoot, "proj-contract").exists()).isFalse()

        controller.close()
    }

    @Test
    fun crossSourceSync_phoneToUsbAndUsbToPhone_copyAndTransfer() = runBlocking {
        val phoneDir = tmp.newFolder("phone")
        val backend = FakePhoneBackend(phoneDir)
        backend.seedProject("PhoneDoc", "proj-p1", "Phone Doc", pages = 2)
        val bridge = FakeBridge(backend)

        val usbDriveDir = tmp.newFolder("usb_e")
        val usbYapsDir = File(usbDriveDir, "YAPS").apply { mkdirs() }
        seedScan(usbYapsDir, "UsbDoc", "proj-u1", "USB Doc", pages = 2)

        val detector = FakeUsbDetector().apply {
            drives = listOf(UsbDriveInfo(usbDriveDir.absolutePath, "SanDisk", "1234-5678", "exFAT", 10_000_000_000L, 32_000_000_000L))
        }
        val env = DesktopEnvironment(tmp.newFolder("pc"), "Study PC")
        val controller = LinkController(
            bridge = bridge,
            env = env,
            adbPath = "adb",
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
            heartbeatIntervalMs = 60_000,
            fetchPreviews = false,
            usbDriveDetector = detector,
        )

        controller.pollDevices()
        waitUntil { controller.state.value.connected != null && controller.state.value.isUsbReady }

        // Phone -> USB (COPY)
        controller.sendBetweenPhoneAndUsb("proj-p1", toUsb = true, mode = TransferMode.COPY).join()
        assertThat(File(usbYapsDir, "PhoneDoc/project.json").isFile).isTrue()
        assertThat(File(phoneDir, "PhoneDoc/project.json").isFile).isTrue()
        assertThat(File(env.home, "xfer_tmp").listFiles().orEmpty()).isEmpty()

        // USB -> Phone (TRANSFER: verifies on phone, then deletes from USB)
        controller.sendBetweenPhoneAndUsb("proj-u1", toUsb = false, mode = TransferMode.TRANSFER).join()
        assertThat(File(usbYapsDir, "UsbDoc").exists()).isFalse()
        assertThat(backend.listProjects().any { it.manifest.name == "USB Doc" }).isTrue()
        assertThat(File(env.home, "xfer_tmp").listFiles().orEmpty()).isEmpty()

        controller.close()
    }

    @Test
    fun workingCopyState_backwardCompatibleJson_andNativeLineParsing() {
        val oldJson = """
            {
              "projectId": "p1",
              "name": "Scan",
              "deviceId": "phone-1",
              "phonePath": "/sdcard/YAPS/Scan",
              "baseManifestHash": "abc",
              "hostId": "h1",
              "phase": "CHECKED_OUT"
            }
        """.trimIndent()
        val decoded = json.decodeFromString(WorkingCopyState.serializer(), oldJson)
        assertThat(decoded.sourceKind).isEqualTo(WorkingCopyState.SOURCE_PHONE)
        assertThat(decoded.usbVolumeSerial).isNull()
        assertThat(decoded.usbFolderName).isNull()
        assertThat(decoded.usbLabel).isNull()

        val parsed = WindowsUsbDriveDetector.parseNativeLines(
            arrayOf(
                "E:\\\tSanDisk\t1a2b3c4d\texFAT\t1000\t2000",
                "F:\\\t\tAABB-CCDD\tFAT32\t500\t1000",
                "bad-line",
            ),
        )
        assertThat(parsed).hasSize(2)
        assertThat(parsed[0].volumeSerial).isEqualTo("1A2B-3C4D")
        assertThat(parsed[0].deviceId).isEqualTo("usb:1A2B-3C4D")
        assertThat(parsed[0].displayName).isEqualTo("SanDisk (E:)")
        assertThat(parsed[1].displayName).isEqualTo("USB (F:)")
    }
}
