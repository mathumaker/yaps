package io.github.mathumaker.yaps.desktop

import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.renderComposeScene
import com.google.common.truth.Truth.assertThat
import io.github.mathumaker.yaps.core.link.DeviceFileTransfer
import io.github.mathumaker.yaps.core.link.DirectLinkConnection
import io.github.mathumaker.yaps.core.link.FakePhoneBackend
import io.github.mathumaker.yaps.core.link.FakeTransfer
import io.github.mathumaker.yaps.core.link.PcLinkClient
import io.github.mathumaker.yaps.core.link.PhoneLinkSession
import io.github.mathumaker.yaps.core.model.HostLease
import io.github.mathumaker.yaps.desktop.adb.AdbDevice
import io.github.mathumaker.yaps.core.designsystem.theme.YapsTheme
import io.github.mathumaker.yaps.desktop.ui.ScansHome
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import org.jetbrains.skia.EncodedImageFormat
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** Renders the Scans screen offscreen to build/snapshots/ for visual QA (light + dark, and a copy in progress). */
class DesktopAppSnapshotTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @OptIn(ExperimentalComposeUiApi::class)
    @Test
    fun renderWindowWithEveryRowState() = runBlocking {
        val backend = FakePhoneBackend(File(tmp.root, "phone").apply { mkdirs() })
        val book = backend.seedProject("Book", "p-book", "Field Notes", pages = 143)
        // Real page-1 renders so the cards get thumbnails.
        for ((folder, m) in listOf("Book" to book)) {
            val img = java.awt.image.BufferedImage(600, 840, java.awt.image.BufferedImage.TYPE_INT_RGB)
            val g = img.createGraphics()
            g.color = java.awt.Color(250, 248, 240); g.fillRect(0, 0, 600, 840)
            g.color = java.awt.Color(60, 60, 60)
            for (y in 80 until 780 step 28) g.fillRect(60, y, 480 - (y * 7) % 120, 10)
            g.dispose()
            javax.imageio.ImageIO.write(img, "jpg", File(backend.masterDir, "$folder/processed/page_p0.jpg"))
            backend.writeManifest(folder, m.copy(pages = m.pages.map {
                if (it.pageId == "p0") it.copy(processed = it.processed.copy(file = "processed/page_p0.jpg", sizeBytes = 900_000), sourceSizeBytes = 4_000_000) else it.copy(sourceSizeBytes = 4_000_000)
            }))
        }
        backend.seedProject("Notes", "p-notes", "Lecture notes", pages = 12)
        val other = backend.seedProject("Thesis", "p-thesis", "Thesis draft", pages = 40)
        backend.writeManifest("Thesis", other.copy(hostLease = HostLease("h2", "LAPTOP-1", "2026-12-11T09:00:00Z", "x")))
        val bridge = object : PhoneBridge {
            val transfer = FakeTransfer()
            override fun devices() = listOf(
                AdbDevice("TESTSERIAL01", "device", "Sample_Phone"),
                AdbDevice("R58M12345", "unauthorized"),
            )
            override suspend fun connect(serial: String, hostId: String, hostName: String) =
                PcLinkClient(DirectLinkConnection(PhoneLinkSession(backend))).also { it.hello(hostId, hostName) }
            override fun transfer(serial: String): DeviceFileTransfer = transfer
        }
        val c = LinkController(
            bridge, DesktopEnvironment(File(tmp.root, "pc"), "WORKSTATION"), "adb",
            CoroutineScope(SupervisorJob() + Dispatchers.Default), heartbeatIntervalMs = 60_000,
            usbDriveDetector = EmptyUsbDriveDetector,
        )
        c.connect("TESTSERIAL01")
        c.checkout("p-notes").join()
        c.pollDevices()
        val deadline = System.currentTimeMillis() + 10_000
        while (c.state.value.summaries["p-book"]?.thumbnailPath == null && System.currentTimeMillis() < deadline) Thread.sleep(50)
        assertThat(c.state.value.projects.map { it.status }).containsAtLeast(RowStatus.ON_THIS_PC, RowStatus.ON_PHONE, RowStatus.LEASED_ELSEWHERE)

        val out = File("build/snapshots").apply { mkdirs() }
        fun snap(name: String, dark: Boolean) {
            val image = renderComposeScene(1280, 760) {
                YapsTheme(darkTheme = dark) { ScansHome(c, onOpenEditor = {}, onToggleTheme = {}) }
            }
            File(out, "$name.png").writeBytes(image.encodeToData(EncodedImageFormat.PNG)!!.bytes)
        }
        snap("scans_home_light", dark = false)
        snap("scans_home_dark", dark = true)
        // A scan being copied: its card shows the progress ring and what is happening.
        val inside = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val op = launch(Dispatchers.Default) {
            c.runOp("p-book", "Copying from the phone · 37 of 201 MB") { inside.complete(Unit); release.await() }
        }
        inside.await()
        snap("scans_home_copying", dark = true)
        release.complete(Unit)
        op.join()
        c.close()
    }
}
