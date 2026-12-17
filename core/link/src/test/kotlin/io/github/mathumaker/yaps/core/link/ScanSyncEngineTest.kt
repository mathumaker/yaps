package io.github.mathumaker.yaps.core.link

import com.google.common.truth.Truth.assertThat
import io.github.mathumaker.yaps.core.model.ExportProfile
import io.github.mathumaker.yaps.core.model.ExportRecord
import io.github.mathumaker.yaps.core.model.FingerRefineData
import io.github.mathumaker.yaps.core.model.HostLease
import io.github.mathumaker.yaps.core.model.PageEntry
import io.github.mathumaker.yaps.core.model.ProcessedRecord
import io.github.mathumaker.yaps.core.model.ProjectManifest
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.io.InputStream

class ScanSyncEngineTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var sourceRoot: File
    private lateinit var destRoot: File
    private lateinit var sourceEndpoint: FileSystemScanEndpoint
    private lateinit var destEndpoint: FileSystemScanEndpoint
    private val engine = ScanSyncEngine()

    @Before
    fun setUp() {
        sourceRoot = tempFolder.newFolder("phone_root")
        destRoot = tempFolder.newFolder("usb_root")
        sourceEndpoint = FileSystemScanEndpoint(sourceRoot)
        destEndpoint = FileSystemScanEndpoint(destRoot)
    }

    @Test
    fun copy_copiesSyncableFiles_skipsTempAndCaches_clearsHostLease_andHandlesCollision() = runTest {
        val folder = "2026-12-16_Book_Scan"
        val manifest = seedProject(
            root = sourceRoot,
            folderName = folder,
            projectId = "proj_book_1",
            name = "Book Scan",
            hostLease = HostLease("host-1", "Office PC", "2026-12-16T10:00:00Z", "hash123"),
            files = mapOf(
                "source/img_0001.jpg" to "src-bytes-1".toByteArray(),
                "processed/page_pg1.jpg" to "proc-bytes-1".toByteArray(),
                "processed/masks/mask_pg1.png" to "mask-bytes-1".toByteArray(),
                "output/Book.pdf" to "pdf-bytes-1".toByteArray(),
                ".export_cache/cfg/pg1.stream" to "cache-ignore".toByteArray(),
                ".yaps_incoming/tok/files/x.jpg" to "incoming-ignore".toByteArray(),
                ".yaps_xfer/tok/y.jpg" to "xfer-ignore".toByteArray(),
                "source/stale.tmp" to "tmp-ignore".toByteArray(),
                "source/stale.tmp.1234" to "tmp2-ignore".toByteArray(),
                "output/Book.pdf.part" to "part-ignore".toByteArray(),
            ),
        )

        val progressUpdates = mutableListOf<TransferProgress>()
        val first = engine.execute(sourceEndpoint, folder, destEndpoint, TransferMode.COPY) {
            progressUpdates.add(it)
        }

        assertThat(first.effectiveMode).isEqualTo(TransferMode.COPY)
        assertThat(first.destinationFolderName).isEqualTo(folder)
        assertThat(first.destinationProjectId).isEqualTo(manifest.projectId)
        assertThat(first.filesCopied).isEqualTo(4)
        assertThat(first.sourceDeleted).isFalse()
        assertThat(progressUpdates).isNotEmpty()
        assertThat(progressUpdates.last().bytesDone).isEqualTo(progressUpdates.last().bytesTotal)

        val destManifest = destEndpoint.readManifest(first.destinationFolderName)!!
        assertThat(destManifest.hostLease).isNull()
        assertThat(destManifest.projectId).isEqualTo("proj_book_1")

        val destFiles = destEndpoint.listProjectFiles(first.destinationFolderName)
        assertThat(destFiles.keys).containsExactly(
            "project.json",
            "source/img_0001.jpg",
            "processed/page_pg1.jpg",
            "processed/masks/mask_pg1.png",
            "output/Book.pdf",
        )
        assertThat(File(destRoot, "${first.destinationFolderName}/.export_cache").exists()).isFalse()
        assertThat(File(destRoot, "${first.destinationFolderName}/source/stale.tmp").exists()).isFalse()

        // Second COPY collides on folderName and projectId -> unique folder & fresh projectId
        val second = engine.execute(sourceEndpoint, folder, destEndpoint, TransferMode.COPY)
        assertThat(second.destinationFolderName).isEqualTo("${folder}_2")
        assertThat(second.destinationProjectId).isNotEqualTo(manifest.projectId)
        assertThat(destEndpoint.readManifest(second.destinationFolderName)?.projectId)
            .isEqualTo(second.destinationProjectId)
        // Source remains completely intact
        assertThat(File(sourceRoot, "$folder/project.json").isFile).isTrue()
    }

    @Test
    fun transfer_verifiesAndDeletesSource_andRejectsLeasedProject() = runTest {
        val leasedFolder = "2026-12-16_Leased"
        seedProject(
            root = sourceRoot,
            folderName = leasedFolder,
            projectId = "proj_leased",
            name = "Leased Scan",
            hostLease = HostLease("host-pc", "My PC", "2026-12-16T10:00:00Z", "abc"),
            files = mapOf("source/img_0001.jpg" to ByteArray(512) { 7 }),
        )

        val err = assertThrows(IllegalStateException::class.java) {
            kotlinx.coroutines.runBlocking {
                engine.execute(sourceEndpoint, leasedFolder, destEndpoint, TransferMode.TRANSFER)
            }
        }
        assertThat(err.message).contains("take back first")
        assertThat(File(sourceRoot, leasedFolder).exists()).isTrue()
        assertThat(destEndpoint.listProjects()).isEmpty()

        // Unleased scan transfers cleanly and removes source
        val cleanFolder = "2026-12-16_Clean"
        seedProject(
            root = sourceRoot,
            folderName = cleanFolder,
            projectId = "proj_clean",
            name = "Clean Scan",
            hostLease = null,
            files = mapOf(
                "source/img_0001.jpg" to ByteArray(1024) { 3 },
                "processed/page_pg1.jpg" to ByteArray(256) { 5 },
            ),
        )

        val result = engine.execute(sourceEndpoint, cleanFolder, destEndpoint, TransferMode.TRANSFER)
        assertThat(result.effectiveMode).isEqualTo(TransferMode.TRANSFER)
        assertThat(result.sourceDeleted).isTrue()
        assertThat(File(sourceRoot, cleanFolder).exists()).isFalse()
        assertThat(destEndpoint.listProjects().map { it.projectId }).contains("proj_clean")
        assertThat(destEndpoint.listProjectFiles(result.destinationFolderName).keys).containsAtLeast(
            "project.json",
            "source/img_0001.jpg",
            "processed/page_pg1.jpg",
        )
    }

    @Test
    fun transfer_whenVerificationOrSpaceCheckFails_leavesSourceUntouched() = runTest {
        val folder = "2026-12-16_VerifyFail"
        seedProject(
            root = sourceRoot,
            folderName = folder,
            projectId = "proj_vf",
            name = "Verify Fail",
            hostLease = null,
            files = mapOf("source/img_0001.jpg" to ByteArray(2048) { 9 }),
        )

        // Case 1: verification sees corrupted file size on destination
        val corruptVerifyDest = object : ScanRootEndpoint by destEndpoint {
            override suspend fun listProjectFiles(folderName: String): Map<String, EndpointFileMeta> {
                val real = destEndpoint.listProjectFiles(folderName)
                return real.mapValues { (k, v) ->
                    if (k == "source/img_0001.jpg") v.copy(sizeBytes = 10L) else v
                }
            }
        }

        assertThrows(IOException::class.java) {
            kotlinx.coroutines.runBlocking {
                engine.execute(sourceEndpoint, folder, corruptVerifyDest, TransferMode.TRANSFER)
            }
        }
        assertThat(File(sourceRoot, "$folder/source/img_0001.jpg").length()).isEqualTo(2048L)

        // Case 2: insufficient free space
        val tinySpaceDest = object : ScanRootEndpoint by destEndpoint {
            override suspend fun availableSpaceBytes(): Long = 1024L
        }
        assertThrows(IOException::class.java) {
            kotlinx.coroutines.runBlocking {
                engine.execute(sourceEndpoint, folder, tinySpaceDest, TransferMode.TRANSFER)
            }
        }
        assertThat(File(sourceRoot, "$folder/source/img_0001.jpg").isFile).isTrue()
    }

    @Test
    fun update_matchesByProjectIdOrName_copiesOnlyDelta_skipsImmutableSource_andWritesManifestLast() = runTest {
        val srcFolder = "2026-12-16_Notes"
        val dstFolder = "2026-12-10_Notes_USB"

        val unchangedSrc = ByteArray(1000) { (it % 50).toByte() }
        val sameSizeSameHintOldBytes = "AAAAAAAA".toByteArray()
        val sameSizeSameHintNewBytes = "BBBBBBBB".toByteArray()
        val changedHintBytes = "CCCCCCCCCC".toByteArray()

        // Seed destination with a DIFFERENT projectId but matching name (case-insensitive)
        val dstManifest = ProjectManifest(
            projectId = "proj_usb_existing",
            name = "  notes ",
            createdAt = "2026-12-10T10:00:00Z",
            updatedAt = "2026-12-10T10:00:00Z",
            pages = listOf(
                PageEntry(
                    pageId = "pg1",
                    order = 0,
                    sourceFile = "source/img_0001.jpg",
                    sourceSizeBytes = unchangedSrc.size.toLong(),
                    refine = FingerRefineData(maskFile = "processed/masks/mask_pg1.png", maskVersion = 1),
                    processed = ProcessedRecord(file = "processed/page_pg1.jpg", pipelineHash = "h1", sizeBytes = 8L),
                ),
                PageEntry(
                    pageId = "pg2",
                    order = 1,
                    sourceFile = "source/img_0002.jpg",
                    sourceSizeBytes = unchangedSrc.size.toLong(),
                    processed = ProcessedRecord(file = "processed/page_pg2.jpg", pipelineHash = "h2_old", sizeBytes = 10L),
                ),
            ),
            exports = listOf(
                ExportRecord("output/Old.pdf", "2026-12-10T10:05:00Z", ExportProfile.MEDIUM, 2, 50L),
            ),
        )
        writeRawProject(
            root = destRoot,
            folderName = dstFolder,
            manifest = dstManifest,
            files = mapOf(
                "source/img_0001.jpg" to unchangedSrc,
                "source/img_0002.jpg" to unchangedSrc,
                "processed/page_pg1.jpg" to sameSizeSameHintOldBytes,
                "processed/page_pg2.jpg" to changedHintBytes,
                "processed/masks/mask_pg1.png" to "oldmask".toByteArray(),
                "output/Old.pdf" to ByteArray(50) { 1 },
            ),
        )

        val srcManifest = ProjectManifest(
            projectId = "proj_phone_src",
            name = "Notes",
            createdAt = "2026-12-10T10:00:00Z",
            updatedAt = "2026-12-16T12:00:00Z",
            hostLease = HostLease("pc", "PC", "2026-12-16T11:00:00Z", "base"),
            pages = listOf(
                PageEntry(
                    pageId = "pg1",
                    order = 0,
                    sourceFile = "source/img_0001.jpg",
                    sourceSizeBytes = unchangedSrc.size.toLong(),
                    refine = FingerRefineData(maskFile = "processed/masks/mask_pg1.png", maskVersion = 2),
                    processed = ProcessedRecord(file = "processed/page_pg1.jpg", pipelineHash = "h1", sizeBytes = 8L),
                ),
                PageEntry(
                    pageId = "pg2",
                    order = 1,
                    sourceFile = "source/img_0002.jpg",
                    sourceSizeBytes = unchangedSrc.size.toLong(),
                    processed = ProcessedRecord(file = "processed/page_pg2.jpg", pipelineHash = "h2_new", sizeBytes = 10L),
                ),
            ),
            exports = listOf(
                ExportRecord("output/New.pdf", "2026-12-16T12:00:00Z", ExportProfile.MEDIUM, 2, 75L),
            ),
        )
        writeRawProject(
            root = sourceRoot,
            folderName = srcFolder,
            manifest = srcManifest,
            files = mapOf(
                "source/img_0001.jpg" to unchangedSrc,
                "source/img_0002.jpg" to unchangedSrc,
                "processed/page_pg1.jpg" to sameSizeSameHintNewBytes, // same size, same hint -> SHA-256 catches!
                "processed/page_pg2.jpg" to changedHintBytes, // same size, different hint -> copied!
                "processed/masks/mask_pg1.png" to "newmask_longer".toByteArray(), // size changed -> copied!
                "output/New.pdf" to ByteArray(75) { 2 }, // new file -> copied!
            ),
        )

        val openedReads = mutableListOf<String>()
        val opsLog = mutableListOf<String>()
        val trackingSource = object : ScanRootEndpoint by sourceEndpoint {
            override suspend fun openRead(folderName: String, relativePath: String): InputStream {
                openedReads.add(relativePath)
                return sourceEndpoint.openRead(folderName, relativePath)
            }
        }
        val trackingDest = object : ScanRootEndpoint by destEndpoint {
            override suspend fun stageAndApplyUpdateFiles(
                destFolderName: String,
                files: List<Pair<String, () -> InputStream>>,
                onBytes: (Long) -> Unit,
            ) {
                opsLog.add("stage:${files.map { it.first }.sorted()}")
                destEndpoint.stageAndApplyUpdateFiles(destFolderName, files, onBytes)
            }

            override suspend fun deleteFiles(folderName: String, relativePaths: List<String>) {
                opsLog.add("delete:${relativePaths.sorted()}")
                destEndpoint.deleteFiles(folderName, relativePaths)
            }

            override suspend fun writeManifestAtomic(folderName: String, manifest: ProjectManifest) {
                opsLog.add("manifest")
                destEndpoint.writeManifestAtomic(folderName, manifest)
            }
        }

        val result = engine.execute(trackingSource, srcFolder, trackingDest, TransferMode.UPDATE)

        assertThat(result.effectiveMode).isEqualTo(TransferMode.UPDATE)
        assertThat(result.destinationFolderName).isEqualTo(dstFolder)
        assertThat(result.destinationProjectId).isEqualTo("proj_usb_existing")
        assertThat(result.filesCopied).isEqualTo(4) // page_pg1, page_pg2, mask_pg1, New.pdf
        assertThat(result.filesDeleted).isEqualTo(1) // Old.pdf
        assertThat(result.filesSkipped).isEqualTo(2) // img_0001, img_0002
        assertThat(result.sourceDeleted).isFalse()

        // Immutable source files were never opened or hashed!
        assertThat(openedReads).doesNotContain("source/img_0001.jpg")
        assertThat(openedReads).doesNotContain("source/img_0002.jpg")

        // project.json was written LAST after staging files & deleting removed files
        assertThat(opsLog).containsExactly(
            "stage:[output/New.pdf, processed/masks/mask_pg1.png, processed/page_pg1.jpg, processed/page_pg2.jpg]",
            "delete:[output/Old.pdf]",
            "manifest",
        ).inOrder()

        val finalDestManifest = destEndpoint.readManifest(dstFolder)!!
        assertThat(finalDestManifest.projectId).isEqualTo("proj_usb_existing")
        assertThat(finalDestManifest.hostLease).isNull()
        assertThat(File(destRoot, "$dstFolder/output/Old.pdf").exists()).isFalse()
        assertThat(File(destRoot, "$dstFolder/processed/page_pg1.jpg").readBytes()).isEqualTo(sameSizeSameHintNewBytes)
    }

    @Test
    fun update_whenNoMatchingDestinationExists_fallsBackToCopy() = runTest {
        val folder = "2026-12-16_BrandNew"
        seedProject(
            root = sourceRoot,
            folderName = folder,
            projectId = "proj_brand_new",
            name = "Brand New",
            hostLease = null,
            files = mapOf(
                "source/img_0001.jpg" to "img".toByteArray(),
                "processed/page_pg1.jpg" to "proc".toByteArray(),
            ),
        )

        val result = engine.execute(sourceEndpoint, folder, destEndpoint, TransferMode.UPDATE)

        assertThat(result.effectiveMode).isEqualTo(TransferMode.COPY)
        assertThat(result.destinationFolderName).isEqualTo(folder)
        assertThat(result.destinationProjectId).isEqualTo("proj_brand_new")
        assertThat(result.filesCopied).isEqualTo(2)
        assertThat(result.sourceDeleted).isFalse()
        assertThat(destEndpoint.listProjectFiles(folder).keys).containsExactly(
            "project.json",
            "source/img_0001.jpg",
            "processed/page_pg1.jpg",
        )
    }

    private suspend fun seedProject(
        root: File,
        folderName: String,
        projectId: String,
        name: String,
        hostLease: HostLease?,
        files: Map<String, ByteArray>,
    ): ProjectManifest {
        val manifest = ProjectManifest(
            projectId = projectId,
            name = name,
            createdAt = "2026-12-16T10:00:00Z",
            updatedAt = "2026-12-16T10:05:00Z",
            pages = listOf(
                PageEntry(
                    pageId = "pg1",
                    order = 0,
                    sourceFile = "source/img_0001.jpg",
                    sourceSizeBytes = files["source/img_0001.jpg"]?.size?.toLong() ?: 0L,
                ),
            ),
            hostLease = hostLease,
        )
        writeRawProject(root, folderName, manifest, files)
        return manifest
    }

    private suspend fun writeRawProject(
        root: File,
        folderName: String,
        manifest: ProjectManifest,
        files: Map<String, ByteArray>,
    ) {
        val dir = File(root, folderName).apply { mkdirs() }
        for ((rel, bytes) in files) {
            val f = File(dir, rel)
            f.parentFile?.mkdirs()
            f.writeBytes(bytes)
        }
        FileSystemScanEndpoint(root).writeManifestAtomic(folderName, manifest)
    }
}
