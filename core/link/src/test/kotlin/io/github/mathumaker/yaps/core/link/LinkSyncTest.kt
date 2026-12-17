package io.github.mathumaker.yaps.core.link

import com.google.common.truth.Truth.assertThat
import io.github.mathumaker.yaps.core.model.AsyncStageStatus
import io.github.mathumaker.yaps.core.model.FilterConfig
import io.github.mathumaker.yaps.core.model.ProcessedRecord
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

/** End-to-end checkout / edit / check-in over the fake transport, including unplug at every step. */
class LinkSyncTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun File.tree(): Map<String, String> =
        walkTopDown().filter { it.isFile }.associate { it.relativeTo(this).invariantSeparatorsPath to it.inputStream().use { s -> Sha256.hex(s) } }

    @Test
    fun checkout_edit_checkin_happyPath() = runTest {
        val rig = LinkRig(tmp.root)
        rig.backend.seedProject("Book", "p1", "Book", pages = 3)
        val sourceBefore = File(rig.phoneDir, "Book/source").tree()
        rig.connect()

        val wc = rig.sync.checkout("p1")
        assertThat(rig.backend.quiesced).containsExactly("p1")
        val lease = rig.backend.manifest("Book").hostLease!!
        assertThat(lease.hostId).isEqualTo("host-A")
        assertThat(lease.hostName).isEqualTo("Study PC")
        // The working copy is a byte-exact copy of the scan except the page renders (processed/),
        // which the PC renders itself (see CheckoutPlan). PDFs are copied.
        val phoneTree = File(rig.phoneDir, "Book").tree().filterKeys { !it.startsWith("processed/") } - "project.json"
        val pcTree = wc.dir.tree().filterKeys { !it.startsWith(".yaps_link/") } - "project.json"
        assertThat(pcTree).isEqualTo(phoneTree)
        assertThat(pcTree).containsKey("output/old.pdf")
        assertThat(rig.transfer.pulls.none { it.contains("/processed/") }).isTrue()
        assertThat(wc.readState()!!.phase).isEqualTo(WorkingCopyPhase.CHECKED_OUT)
        assertThat(wc.readState()!!.name).isEqualTo("Book")

        rig.editOnPc(wc)
        val result = rig.sync.checkin(wc)

        assertThat(result).isEqualTo(CheckinResult.Committed("p1"))
        val phone = rig.backend.manifest("Book")
        assertThat(phone.hostLease).isNull()
        assertThat(phone.projectId).isEqualTo("p1")
        assertThat(phone.pages.first { it.pageId == "p0" }.filter).isEqualTo(FilterConfig(deshadowEnabled = true))
        assertThat(File(rig.phoneDir, "Book/processed/page_p0.jpg").readBytes()).isEqualTo(ByteArray(7777) { 7 })
        assertThat(File(rig.phoneDir, "Book/processed/masks/mask_p1.png").length()).isEqualTo(300)
        assertThat(File(rig.phoneDir, "Book/output/pc.pdf").length()).isEqualTo(4444)
        assertThat(File(rig.phoneDir, "Book/output/old.pdf").exists()).isTrue()
        assertThat(File(rig.phoneDir, "Book/source").tree()).isEqualTo(sourceBefore)
        assertThat(File(rig.phoneDir, "Book/.yaps_incoming").list().orEmpty()).isEmpty()
        assertThat(rig.backend.afterCheckins).containsExactly("p1")
        // source/ never travels back to the phone.
        assertThat(rig.transfer.pushes.none { it.contains("/source/") }).isTrue()
        assertThat(wc.readState()!!.phase).isEqualTo(WorkingCopyPhase.CHECKED_IN)
    }

    @Test
    fun unplugDuringCheckout_resumesWithOnlyMissingFiles() = runTest {
        val rig = LinkRig(tmp.root)
        rig.backend.seedProject("Book", "p1", "Book", pages = 5)
        rig.connect()
        rig.transfer.cutAfterFiles = 4
        assertThrows(IOException::class.java) { runBlocking { rig.sync.checkout("p1") } }
        // Lease stays (unplug is not a release); a half-written .part file is left behind.
        assertThat(rig.backend.manifest("Book").hostLease).isNotNull()
        assertThat(rig.sync.workingCopy("p1").readState()!!.phase).isEqualTo(WorkingCopyPhase.CHECKING_OUT)
        val pulledBefore = rig.transfer.pulls.size
        assertThat(pulledBefore).isEqualTo(4)

        rig.transfer.cutAfterFiles = null
        rig.connect()
        val wc = rig.sync.checkout("p1")
        val copyable = File(rig.phoneDir, "Book").tree().filterKeys { !it.startsWith("processed/") }
        // project.json is re-read on every resume; files already complete are not pulled again.
        assertThat(rig.transfer.pulls.size - pulledBefore).isEqualTo(copyable.size - 4 + 1)
        assertThat(wc.dir.walkTopDown().none { it.name.endsWith(".part") }).isTrue()
        val pcTree = wc.dir.tree().filterKeys { !it.startsWith(".yaps_link/") }
        assertThat(pcTree - "project.json").isEqualTo(copyable - "project.json")
    }

    @Test
    fun unplugDuringCheckin_leavesPhoneUntouched_thenResumes() = runTest {
        val rig = LinkRig(tmp.root)
        rig.backend.seedProject("Book", "p1", "Book", pages = 3)
        rig.connect()
        val wc = rig.sync.checkout("p1")
        rig.editOnPc(wc)
        val phoneBefore = File(rig.phoneDir, "Book").tree()

        rig.transfer.cutAfterFiles = 2
        assertThrows(IOException::class.java) { runBlocking { rig.sync.checkin(wc) } }
        // Only the staging dir changed; the scan itself is byte-identical and still locked.
        val phoneNow = File(rig.phoneDir, "Book").tree().filterKeys { !it.startsWith(".yaps_incoming/") }
        assertThat(phoneNow).isEqualTo(phoneBefore)
        assertThat(rig.backend.manifest("Book").hostLease).isNotNull()

        rig.transfer.cutAfterFiles = null
        rig.connect()
        val pushesBefore = rig.transfer.pushes.size
        val result = rig.sync.checkin(wc)
        assertThat(result).isEqualTo(CheckinResult.Committed("p1"))
        // The 2 files that landed intact were not sent again; the half-sent one was.
        val total = wc.checkinFiles(false).size
        assertThat(rig.transfer.pushes.size - pushesBefore).isEqualTo(total - 2)
        assertThat(File(rig.phoneDir, "Book/processed/page_p0.jpg").readBytes()).isEqualTo(ByteArray(7777) { 7 })
        assertThat(rig.backend.manifest("Book").hostLease).isNull()
    }

    @Test
    fun corruptedStagedFile_isReportedMissing_andResent() = runTest {
        val rig = LinkRig(tmp.root)
        rig.backend.seedProject("Book", "p1", "Book")
        rig.connect()
        val wc = rig.sync.checkout("p1")
        rig.editOnPc(wc)
        var corruptOnce = true
        rig.transfer.afterPush = { f ->
            if (corruptOnce && f.name == "pc.pdf") {
                corruptOnce = false
                f.writeBytes(ByteArray(4444) { 9 }) // same size, wrong bytes
            }
        }
        assertThat(rig.sync.checkin(wc)).isEqualTo(CheckinResult.Committed("p1"))
        assertThat(File(rig.phoneDir, "Book/output/pc.pdf").readBytes()).isEqualTo(ByteArray(4444) { 4 })
    }

    @Test
    fun conflict_phoneEditedAfterTakeBack_savesPcCopyAsNewScan() = runTest {
        val rig = LinkRig(tmp.root)
        rig.backend.seedProject("Book", "p1", "Book", pages = 2)
        rig.connect()
        val wc = rig.sync.checkout("p1")
        rig.editOnPc(wc)

        // On the phone: "Take back on phone" (clears the lease), then an edit.
        val phoneM = rig.backend.manifest("Book")
        val phoneEdited = phoneM.copy(
            hostLease = null,
            pages = phoneM.pages.map { it.copy(filter = FilterConfig(contrast = 0.5f)) },
        )
        rig.backend.writeManifest("Book", phoneEdited)
        val phoneTreeBefore = File(rig.phoneDir, "Book").tree()

        val result = rig.sync.checkin(wc)

        assertThat(result).isInstanceOf(CheckinResult.Forked::class.java)
        result as CheckinResult.Forked
        assertThat(result.name).isEqualTo("Book (PC)")
        // Original scan: exactly the phone's edited version, nothing overwritten.
        val after = File(rig.phoneDir, "Book").tree().filterKeys { !it.startsWith(".yaps_incoming/") }
        assertThat(after).isEqualTo(phoneTreeBefore)
        assertThat(rig.backend.manifest("Book").pages.all { it.filter.contrast == 0.5f }).isTrue()
        // New scan: the PC's edits plus its own copy of the sources.
        val fork = rig.backend.listProjects().single { it.projectId == result.newProjectId }
        assertThat(fork.manifest.name).isEqualTo("Book (PC)")
        assertThat(fork.manifest.hostLease).isNull()
        assertThat(fork.manifest.pages.first { it.pageId == "p0" }.filter.deshadowEnabled).isTrue()
        val forkDir = File(rig.phoneDir, fork.folderName)
        assertThat(forkDir.resolve("source").tree()).isEqualTo(File(rig.phoneDir, "Book/source").tree())
        assertThat(forkDir.resolve("output/pc.pdf").length()).isEqualTo(4444)
        assertThat(File(rig.phoneDir, "Book/.yaps_incoming").list().orEmpty()).isEmpty()
    }

    @Test
    fun takeBackWithoutEdits_isNotAConflict() = runTest {
        val rig = LinkRig(tmp.root)
        rig.backend.seedProject("Book", "p1", "Book")
        rig.connect()
        val wc = rig.sync.checkout("p1")
        rig.editOnPc(wc)
        rig.backend.writeManifest("Book", rig.backend.manifest("Book").copy(hostLease = null, updatedAt = "2026-12-11T11:00:00Z"))
        assertThat(rig.sync.checkin(wc)).isEqualTo(CheckinResult.Committed("p1"))
    }

    @Test
    fun checkin_reportsThePhonesSaveProgress_fileByFile() = runTest {
        val rig = LinkRig(tmp.root)
        rig.backend.seedProject("Book", "p1", "Book", pages = 3)
        rig.connect()
        val wc = rig.sync.checkout("p1")
        rig.editOnPc(wc)
        // A slow SD card: every move takes a while, so the PC's poll sees the count go down.
        val real = rig.backend.files0
        rig.backend.files0 = object : LinkFileStore by real {
            override fun sha256All(folder: String, rels: List<String>) = real.sha256All(folder, rels)

            override fun moveAll(fromFolder: String, moves: List<Pair<String, String>>, toFolder: String) {
                for ((from, to) in moves) {
                    Thread.sleep(900)
                    move(fromFolder, from, toFolder, to)
                }
            }
        }
        val saving = java.util.Collections.synchronizedList(mutableListOf<SyncProgress>())
        rig.sync.checkin(wc) { p -> if (p.label == LinkSync.PHONE_SAVING) saving += p }

        val total = saving.first().filesTotal
        assertThat(saving.first().filesDone).isEqualTo(0)
        assertThat(saving.any { it.filesDone in 1 until total }).isTrue()
        assertThat(saving.last().filesDone).isEqualTo(total)
        assertThat(saving.map { it.filesDone }).isInOrder()
    }

    @Test
    fun crashMidCommit_isCompletedOnRecovery() = runTest {
        val rig = LinkRig(tmp.root)
        rig.backend.seedProject("Book", "p1", "Book", pages = 3)
        rig.connect()
        val wc = rig.sync.checkout("p1")
        rig.editOnPc(wc)

        // The phone process dies after moving the first file.
        val real = rig.backend.files0
        var moves = 0
        rig.backend.files0 = object : LinkFileStore by real {
            override fun sha256All(folder: String, rels: List<String>) = real.sha256All(folder, rels)

            override fun move(fromFolder: String, fromRel: String, toFolder: String, toRel: String) {
                if (++moves == 2) throw IOException("process killed")
                real.move(fromFolder, fromRel, toFolder, toRel)
            }

            // Batch moves go file by file here, so the kill above lands mid-batch.
            override fun moveAll(fromFolder: String, moves: List<Pair<String, String>>, toFolder: String) {
                for ((from, to) in moves) if (size(fromFolder, from) >= 0) move(fromFolder, from, toFolder, to)
            }
        }
        assertThrows(LinkException::class.java) { runBlocking { rig.sync.checkin(wc) } }
        assertThat(rig.backend.manifest("Book").hostLease).isNotNull() // manifest not swapped yet

        // Restart: recovery (run on LIST) finishes the journaled commit.
        rig.backend.files0 = real
        rig.connect()
        val p = rig.client.list().single()
        assertThat(p.lease).isNull()
        assertThat(rig.backend.manifest("Book").pages.first { it.pageId == "p0" }.filter.deshadowEnabled).isTrue()
        assertThat(File(rig.phoneDir, "Book/output/pc.pdf").length()).isEqualTo(4444)
        assertThat(File(rig.phoneDir, "Book/processed/masks/mask_p1.png").length()).isEqualTo(300)
        assertThat(File(rig.phoneDir, "Book/.yaps_incoming").list().orEmpty()).isEmpty()
    }

    @Test
    fun recheckout_whileCheckedOut_neverClobbersPcEdits() = runTest {
        val rig = LinkRig(tmp.root)
        rig.backend.seedProject("Book", "p1", "Book")
        rig.connect()
        val wc = rig.sync.checkout("p1")
        rig.editOnPc(wc)
        val edited = wc.dir.tree()
        rig.connect()
        rig.sync.checkout("p1")
        assertThat(wc.dir.tree()).isEqualTo(edited)
    }

    @Test
    fun release_abandonsPcChanges_andUnlocks() = runTest {
        val rig = LinkRig(tmp.root)
        rig.backend.seedProject("Book", "p1", "Book")
        val before = File(rig.phoneDir, "Book").tree()
        rig.connect()
        val wc = rig.sync.checkout("p1")
        rig.editOnPc(wc)
        rig.sync.release(wc)
        assertThat(rig.backend.manifest("Book").hostLease).isNull()
        val after = File(rig.phoneDir, "Book").tree()
        assertThat(after - "project.json").isEqualTo(before - "project.json")
        assertThat(ManifestHash.of(rig.backend.manifest("Book")))
            .isEqualTo(ManifestHash.of(rig.backend.manifest("Book").copy(hostLease = null)))
    }

    @Test
    fun secondCheckoutAfterCheckin_refreshesNonSourceFiles() = runTest {
        val rig = LinkRig(tmp.root)
        rig.backend.seedProject("Book", "p1", "Book")
        rig.connect()
        val wc = rig.sync.checkout("p1")
        rig.editOnPc(wc)
        rig.sync.checkin(wc)
        // Phone re-renders a page after the check-in (same size, new bytes).
        File(rig.phoneDir, "Book/processed/page_p0.jpg").writeBytes(ByteArray(7777) { 1 })
        val pullsBefore = rig.transfer.pulls.size
        rig.sync.checkout("p1")
        // The PC's old render is dropped (it re-renders), and nothing derived is pulled.
        assertThat(wc.file("processed/page_p0.jpg").exists()).isFalse()
        // Sources (immutable) were kept, not pulled again.
        assertThat(rig.transfer.pulls.drop(pullsBefore).none { it.contains("/source/") || it.contains("/processed/") }).isTrue()
    }

    @Test
    fun checkout_copiesEverythingButPageRenders_includingEveryMaskAndPdf() = runTest {
        val rig = LinkRig(tmp.root)
        val seeded = rig.backend.seedProject("Book", "p1", "Book", pages = 3)
        val dir = File(rig.phoneDir, "Book")
        File(dir, "processed/masks").mkdirs()
        File(dir, "processed/masks/mask_p0.png").writeBytes(ByteArray(300) { 1 }) // painted by hand
        File(dir, "processed/masks/mask_p1.png").writeBytes(ByteArray(310) { 2 }) // auto-detected
        File(dir, "processed/masks/mask_old.png").writeBytes(ByteArray(320) { 3 }) // no page uses it
        rig.backend.writeManifest(
            "Book",
            seeded.copy(
                pages = seeded.pages.map { p ->
                    when (p.pageId) {
                        "p0" -> p.copy(
                            refine = p.refine.copy(enabled = true, maskFile = "processed/masks/mask_p0.png", maskManuallyEdited = true, detectionStatus = AsyncStageStatus.READY),
                            processed = ProcessedRecord("processed/page_p0.jpg", "h0", 10, 10, 9000),
                        )
                        "p1" -> p.copy(
                            refine = p.refine.copy(enabled = true, maskFile = "processed/masks/mask_p1.png", detectionStatus = AsyncStageStatus.READY, maskVersion = 3),
                            processed = ProcessedRecord("processed/page_p1.jpg", "h1", 10, 10, 9001),
                        )
                        else -> p
                    }
                },
            ),
        )
        rig.connect()
        val wc = rig.sync.checkout("p1")

        assertThat(wc.file("processed/masks/mask_p0.png").readBytes()).isEqualTo(ByteArray(300) { 1 })
        assertThat(wc.file("processed/masks/mask_p1.png").readBytes()).isEqualTo(ByteArray(310) { 2 })
        assertThat(wc.file("processed/masks/mask_old.png").exists()).isFalse()
        assertThat(wc.file("processed/page_p0.jpg").exists()).isFalse()
        assertThat(wc.file("output/old.pdf").length()).isEqualTo(5000)
        assertThat(wc.file("source/img_2.jpg").isFile).isTrue()
        val m = wc.readManifest()!!
        val phone = rig.backend.manifest("Book")
        // Renders that were not copied are cleared, so the PC engine renders them again...
        assertThat(m.pages.map { it.processed }).containsExactly(ProcessedRecord(), ProcessedRecord(), ProcessedRecord())
        // ...and everything else, masks included, is exactly the phone's: nothing is re-detected.
        assertThat(m.pages.map { it.refine }).isEqualTo(phone.pages.map { it.refine })
        assertThat(m.exports).isEqualTo(phone.exports)
        assertThat(wc.readState()!!.phase).isEqualTo(WorkingCopyPhase.CHECKED_OUT)
        // The lease base is still the phone's manifest, not the PC's prepared one.
        assertThat(wc.readState()!!.baseManifestHash).isEqualTo(phone.hostLease!!.baseManifestHash)
    }
}
