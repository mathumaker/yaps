/*
 * Copyright 2026 YAPS Contributors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package io.github.mathumaker.yaps.core.storage

import android.content.Context
import android.net.Uri
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.exifinterface.media.ExifInterface
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import io.github.mathumaker.yaps.core.model.AsyncStageStatus
import io.github.mathumaker.yaps.core.model.CameraIntrinsics
import io.github.mathumaker.yaps.core.model.CandidateColorToken
import io.github.mathumaker.yaps.core.model.CandidateSource
import io.github.mathumaker.yaps.core.model.CaptureOrigin
import io.github.mathumaker.yaps.core.model.CropCandidate
import io.github.mathumaker.yaps.core.model.CropData
import io.github.mathumaker.yaps.core.model.DocumentFilterId
import io.github.mathumaker.yaps.core.model.ExportCheckpoint
import io.github.mathumaker.yaps.core.model.ExportProfile
import io.github.mathumaker.yaps.core.model.ExportSettings
import io.github.mathumaker.yaps.core.model.FilterConfig
import io.github.mathumaker.yaps.core.model.FingerRefineData
import io.github.mathumaker.yaps.core.model.FingerRemovalMethod
import io.github.mathumaker.yaps.core.model.NormalizedQuad
import io.github.mathumaker.yaps.core.model.PageEntry
import io.github.mathumaker.yaps.core.model.ProcessedRecord
import io.github.mathumaker.yaps.core.model.ProjectManifest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.util.zip.CRC32
import java.util.zip.Deflater

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ProjectRepositoryTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var context: Context
    private lateinit var masterDir: File
    private lateinit var dataStoreScope: CoroutineScope
    private lateinit var settingsRepository: SettingsRepository
    private lateinit var bridge: MasterFolderBridge
    private lateinit var repository: ProjectRepository

    @Before
    fun setUp() = runTest {
        context = ApplicationProvider.getApplicationContext()
        masterDir = tempFolder.newFolder("MasterScans")
        dataStoreScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val dsFile = File(tempFolder.newFolder("datastore"), "settings.preferences_pb")
        val dataStore = PreferenceDataStoreFactory.create(
            scope = dataStoreScope,
            produceFile = { dsFile },
        )
        settingsRepository = SettingsRepository(dataStore)
        bridge = MasterFolderBridge(context)
        repository = ProjectRepository(context, settingsRepository, bridge)

        val selected = repository.selectMasterFolder(Uri.fromFile(masterDir))
        assertThat(selected).isTrue()
    }

    @After
    fun tearDown() {
        dataStoreScope.cancel()
    }

    @Test
    fun masterFolderAccessibility_handlesValidMissingAndInvalidSafUris() = runTest {
        assertThat(repository.isMasterFolderAccessible()).isTrue()

        // Invalid / revoked SAF URI must return false gracefully without crashing
        settingsRepository.setMasterFolder(
            uri = "content://com.android.externalstorage.documents/tree/DEAD-BEEF%3AScans",
            displayPath = "SD Card / Scans",
        )
        assertThat(repository.isMasterFolderAccessible()).isFalse()
        assertThat(repository.listProjects()).isEmpty()

        // Missing local directory returns false gracefully
        val vanishedDir = File(tempFolder.root, "DoesNotExist")
        settingsRepository.setMasterFolder(Uri.fromFile(vanishedDir).toString(), "Missing")
        assertThat(repository.isMasterFolderAccessible()).isFalse()

        // Default local master folder helper creates directory and makes it accessible
        val defaultUri = repository.selectDefaultLocalMasterFolder()
        assertThat(defaultUri).startsWith("file://")
        assertThat(repository.isMasterFolderAccessible()).isTrue()
    }

    @Test
    fun createProject_createsPortableFolderStructureAndValidManifest() = runTest {
        val manifest = repository.createProject("Contract Draft")

        assertThat(manifest.name).isEqualTo("Contract Draft")
        assertThat(manifest.schemaVersion).isEqualTo(1)
        assertThat(manifest.pages).isEmpty()

        val folderName = repository.getProjectFolderName(manifest.projectId)!!
        val projectDir = File(masterDir, folderName)
        assertThat(File(projectDir, "project.json").isFile).isTrue()
        assertThat(File(projectDir, "source").isDirectory).isTrue()
        assertThat(File(projectDir, "processed").isDirectory).isTrue()
        assertThat(File(projectDir, "processed/masks").isDirectory).isTrue()
        assertThat(File(projectDir, "output").isDirectory).isTrue()
        assertThat(File(projectDir, ".export_cache").isDirectory).isTrue()

        // Duplicate display name produces distinct folder and projectId
        val second = repository.createProject("Contract Draft")
        assertThat(second.projectId).isNotEqualTo(manifest.projectId)
        assertThat(repository.getProjectFolderName(second.projectId)).isNotEqualTo(folderName)

        // Observable StateFlow tracks project state
        assertThat(repository.observeManifest(manifest.projectId).value?.name)
            .isEqualTo("Contract Draft")
    }

    @Test
    fun importImageUris_physicallyCopiesFullResImagesAndReadsDimensionsAndExifRotation() = runTest {
        val project = repository.createProject("Imported Receipts")
        val externalDir = tempFolder.newFolder("gallery_external")

        // 1. Real valid PNG (640x480)
        val pngFile = File(externalDir, "receipt_1.png")
        pngFile.writeBytes(createMinimalValidPng(width = 640, height = 480))

        // 2. Real valid JPEG (1200x900) with EXIF orientation = ROTATE_90
        val jpgFile = File(externalDir, "receipt_2.jpg")
        jpgFile.writeBytes(createMinimalValidJpeg(width = 1200, height = 900))
        ExifInterface(jpgFile).apply {
            setAttribute(
                ExifInterface.TAG_ORIENTATION,
                ExifInterface.ORIENTATION_ROTATE_90.toString(),
            )
            saveAttributes()
        }

        val originalPngSize = pngFile.length()
        val originalJpgSize = jpgFile.length()

        val imported = repository.importImageUris(
            projectId = project.projectId,
            uris = listOf(Uri.fromFile(pngFile), Uri.fromFile(jpgFile)),
        )

        assertThat(imported).hasSize(2)
        assertThat(imported[0].capturedOrigin).isEqualTo(CaptureOrigin.IMPORT)
        assertThat(imported[0].sourceFile).endsWith(".png")
        assertThat(imported[0].sourceWidth).isEqualTo(640)
        assertThat(imported[0].sourceHeight).isEqualTo(480)
        assertThat(imported[0].sourceSizeBytes).isEqualTo(originalPngSize)
        assertThat(imported[0].rotationDegrees).isEqualTo(0)

        assertThat(imported[1].capturedOrigin).isEqualTo(CaptureOrigin.IMPORT)
        assertThat(imported[1].sourceFile).endsWith(".jpg")
        assertThat(imported[1].sourceWidth).isEqualTo(1200)
        assertThat(imported[1].sourceHeight).isEqualTo(900)
        assertThat(imported[1].sourceSizeBytes).isEqualTo(originalJpgSize)
        assertThat(imported[1].rotationDegrees).isEqualTo(90)

        // Delete original Gallery files — physical copies in project/source/ MUST remain intact!
        assertThat(pngFile.delete()).isTrue()
        assertThat(jpgFile.delete()).isTrue()

        val copiedPng = repository.resolveReadableFile(project.projectId, imported[0].sourceFile)
        val copiedJpg = repository.resolveReadableFile(project.projectId, imported[1].sourceFile)
        assertThat(copiedPng?.exists()).isTrue()
        assertThat(copiedPng?.length()).isEqualTo(originalPngSize)
        assertThat(copiedJpg?.exists()).isTrue()
        assertThat(copiedJpg?.length()).isEqualTo(originalJpgSize)
    }

    @Test
    fun addSourceFile_andConcurrentPageUpdates_areSerializedSafely() = runTest {
        val project = repository.createProject("Book Scan")
        val tmp1 = File(tempFolder.root, "shot1.jpg").apply {
            writeBytes(createMinimalValidJpeg(4032, 3024))
        }
        val tmp2 = File(tempFolder.root, "shot2.jpg").apply {
            writeBytes(createMinimalValidJpeg(4032, 3024))
        }
        val intrinsics = CameraIntrinsics(
            focalLengthMm = 4.71f,
            sensorWidthMm = 6.4f,
            sensorHeightMm = 4.8f,
            focusDistanceDiopters = 2.5f,
        )

        val p1 = repository.addSourceFile(
            projectId = project.projectId,
            tempFile = tmp1,
            extension = "jpg",
            origin = CaptureOrigin.CAMERA,
            width = 4032,
            height = 3024,
            intrinsics = intrinsics,
        )
        val p2 = repository.addSourceFile(
            projectId = project.projectId,
            tempFile = tmp2,
            extension = "jpg",
            origin = CaptureOrigin.CAMERA,
            width = 4032,
            height = 3024,
        )

        assertThat(p1.cameraIntrinsics).isEqualTo(intrinsics)
        assertThat(p2.order).isEqualTo(1)

        // Launch 20 concurrent updates across both pages; per-project Mutex prevents lost updates
        val jobs = (0 until 10).flatMap { idx ->
            listOf(
                async(Dispatchers.IO) {
                    repository.updatePage(project.projectId, p1.pageId) { page ->
                        page.copy(
                            filter = page.filter.copy(
                                filterId = DocumentFilterId.AUTO_CLEAN,
                                intensity = (idx + 1) / 10f,
                            ),
                        )
                    }
                },
                async(Dispatchers.IO) {
                    repository.updatePage(project.projectId, p2.pageId) { page ->
                        page.copy(
                            refine = page.refine.copy(
                                enabled = true,
                                maskVersion = page.refine.maskVersion + 1,
                            ),
                        )
                    }
                },
            )
        }
        jobs.awaitAll()

        val reloaded = repository.loadManifest(project.projectId)!!
        val updatedP1 = reloaded.pages.first { it.pageId == p1.pageId }
        val updatedP2 = reloaded.pages.first { it.pageId == p2.pageId }
        assertThat(updatedP1.filter.filterId).isEqualTo(DocumentFilterId.AUTO_CLEAN)
        assertThat(updatedP2.refine.enabled).isTrue()
        assertThat(updatedP2.refine.maskVersion).isEqualTo(10)
    }

    @Test
    fun addSourceFiles_withInsertAtIndex_insertsInOrderAndReindexesActivePages() = runTest {
        val project = repository.createProject("Insert Order Scan")
        fun jpeg(name: String) = File(tempFolder.root, name).apply {
            writeBytes(createMinimalValidJpeg(1600, 1200))
        }
        val p1 = repository.addSourceFile(project.projectId, jpeg("p1.jpg"), "jpg", CaptureOrigin.CAMERA, 1600, 1200)
        val p2 = repository.addSourceFile(project.projectId, jpeg("p2.jpg"), "jpg", CaptureOrigin.CAMERA, 1600, 1200)
        val p3 = repository.addSourceFile(project.projectId, jpeg("p3.jpg"), "jpg", CaptureOrigin.CAMERA, 1600, 1200)

        val inserted = repository.addSourceFiles(
            projectId = project.projectId,
            items = listOf(
                SourceCaptureInput(jpeg("insA.jpg"), "jpg", CaptureOrigin.CAMERA, 1600, 1200),
                SourceCaptureInput(jpeg("insB.jpg"), "jpg", CaptureOrigin.CAMERA, 1600, 1200),
            ),
            insertAtIndex = 1,
        )

        assertThat(inserted.map { it.order }).containsExactly(1, 2).inOrder()
        val active = repository.loadManifest(project.projectId)!!.activePages()
        assertThat(active.map { it.pageId }).containsExactly(
            p1.pageId,
            inserted[0].pageId,
            inserted[1].pageId,
            p2.pageId,
            p3.pageId,
        ).inOrder()
        assertThat(active.map { it.order }).containsExactly(0, 1, 2, 3, 4).inOrder()
    }

    @Test
    fun thousandPlusPageManifest_persistsAndReloadsAccurately() = runTest {
        val project = repository.createProject("Encyclopedia 1200 Pages")
        val pageCount = 1200

        val hugePages = List(pageCount) { idx ->
            val id = "pg_${(idx + 1).toString().padStart(4, '0')}"
            PageEntry(
                pageId = id,
                order = idx,
                isDeleted = idx % 50 == 49,
                sourceFile = "source/img_${(idx + 1).toString().padStart(4, '0')}.jpg",
                sourceWidth = 3000,
                sourceHeight = 4000,
                sourceSizeBytes = 2_400_000L,
                capturedOrigin = if (idx % 2 == 0) CaptureOrigin.CAMERA else CaptureOrigin.IMPORT,
                rotationDegrees = (idx % 4) * 90,
                crop = CropData(
                    status = AsyncStageStatus.READY,
                    activeCandidateId = "cand_0",
                    candidates = listOf(
                        CropCandidate(
                            id = "cand_0",
                            source = CandidateSource.MULTI_CHANNEL_PRIMARY,
                            colorToken = CandidateColorToken.CANDIDATE_CYAN,
                            confidence = 0.94f,
                            quad = NormalizedQuad.DEFAULT_INSET,
                        ),
                    ),
                ),
                filter = FilterConfig(filterId = DocumentFilterId.MAGIC_COLOR),
            )
        }

        repository.updateManifest(project.projectId) { manifest ->
            manifest.copy(pages = hugePages)
        }

        // Simulate cold restart with fresh ProjectRepository instance
        val coldRepo = ProjectRepository(context, settingsRepository, MasterFolderBridge(context))
        val reloaded = coldRepo.loadManifest(project.projectId)

        assertThat(reloaded).isNotNull()
        assertThat(reloaded!!.pages).hasSize(pageCount)
        assertThat(reloaded.activePages()).hasSize(pageCount - (pageCount / 50))
        assertThat(reloaded.deletedPages()).hasSize(pageCount / 50)
        assertThat(reloaded.pages.first().pageId).isEqualTo("pg_0001")
        assertThat(reloaded.pages.last().pageId).isEqualTo("pg_1200")
        assertThat(reloaded.pages[100].crop.candidates.first().confidence).isWithin(1e-4f).of(0.94f)
    }

    @Test
    fun softDeleteReorderAndRestore_neverDeletesSourceOriginals() = runTest {
        val project = repository.createProject("Lecture Notes")
        val tmp = File(tempFolder.root, "page.jpg").apply {
            writeBytes(createMinimalValidJpeg(800, 600))
        }

        val p1 = repository.addSourceFile(project.projectId, tmp, "jpg", CaptureOrigin.CAMERA, 800, 600)
        val p2 = repository.addSourceFile(project.projectId, tmp, "jpg", CaptureOrigin.CAMERA, 800, 600)
        val p3 = repository.addSourceFile(project.projectId, tmp, "jpg", CaptureOrigin.CAMERA, 800, 600)

        // Soft-delete p2
        val afterDelete = repository.softDeletePages(project.projectId, setOf(p2.pageId))
        assertThat(afterDelete.activePages().map { it.pageId }).containsExactly(p1.pageId, p3.pageId).inOrder()
        assertThat(afterDelete.deletedPages().map { it.pageId }).containsExactly(p2.pageId)

        // Source file for p2 MUST still exist on disk!
        val p2Source = repository.resolveReadableFile(project.projectId, p2.sourceFile)
        assertThat(p2Source?.exists()).isTrue()
        assertThat(p2Source?.length()).isEqualTo(tmp.length())

        // Reorder active pages: p3 before p1
        val afterReorder = repository.reorderActivePages(project.projectId, listOf(p3.pageId, p1.pageId))
        assertThat(afterReorder.activePages().map { it.pageId }).containsExactly(p3.pageId, p1.pageId).inOrder()
        assertThat(afterReorder.deletedPages().map { it.pageId }).containsExactly(p2.pageId)

        // Restore p2
        val afterRestore = repository.restorePages(project.projectId, setOf(p2.pageId))
        assertThat(afterRestore.activePages()).hasSize(3)
        assertThat(afterRestore.deletedPages()).isEmpty()
    }

    @Test
    fun granularStorageBreakdownAndAllFiveClearModes_workWithExactByteAccounting() = runTest {
        val project = repository.createProject("Tax Filing 2026")
        val srcActive1 = writeTempPayload("s1.jpg", 1000)
        val srcActive2 = writeTempPayload("s2.jpg", 1500)
        val srcDeleted = writeTempPayload("s3.jpg", 2000)

        val p1 = repository.addSourceFile(project.projectId, srcActive1, "jpg", CaptureOrigin.CAMERA, 100, 100)
        val p2 = repository.addSourceFile(project.projectId, srcActive2, "jpg", CaptureOrigin.CAMERA, 100, 100)
        val p3 = repository.addSourceFile(project.projectId, srcDeleted, "jpg", CaptureOrigin.CAMERA, 100, 100)

        // Write active processed renders, deleted page render, orphaned stale render, and finger mask
        val proc1File = writeTempPayload("proc1.jpg", 400)
        val proc2File = writeTempPayload("proc2.jpg", 500)
        val proc3File = writeTempPayload("proc3.jpg", 600)
        val orphanProcFile = writeTempPayload("orphan.jpg", 350)
        val mask1File = writeTempPayload("mask1.png", 120)

        val proc1Rel = "processed/page_${p1.pageId}_v1.jpg"
        val proc2Rel = "processed/page_${p2.pageId}_v1.jpg"
        val proc3Rel = "processed/page_${p3.pageId}_v1.jpg"
        val orphanRel = "processed/page_${p1.pageId}_oldhash.jpg"
        val mask1Rel = "processed/masks/mask_${p1.pageId}.png"

        assertThat(repository.writeProjectFile(project.projectId, proc1Rel, "image/jpeg", proc1File)).isEqualTo(400L)
        assertThat(repository.writeProjectFile(project.projectId, proc2Rel, "image/jpeg", proc2File)).isEqualTo(500L)
        assertThat(repository.writeProjectFile(project.projectId, proc3Rel, "image/jpeg", proc3File)).isEqualTo(600L)
        assertThat(repository.writeProjectFile(project.projectId, orphanRel, "image/jpeg", orphanProcFile)).isEqualTo(350L)
        assertThat(repository.writeProjectFile(project.projectId, mask1Rel, "image/png", mask1File)).isEqualTo(120L)

        repository.updatePage(project.projectId, p1.pageId) {
            it.copy(
                refine = FingerRefineData(
                    enabled = true,
                    method = FingerRemovalMethod.FAST_PAPER_FILL,
                    maskFile = mask1Rel,
                    maskVersion = 1,
                ),
                processed = ProcessedRecord(file = proc1Rel, pipelineHash = "v1", width = 100, height = 100, sizeBytes = 400L),
            )
        }
        repository.updatePage(project.projectId, p2.pageId) {
            it.copy(
                processed = ProcessedRecord(file = proc2Rel, pipelineHash = "v1", width = 100, height = 100, sizeBytes = 500L),
            )
        }
        repository.updatePage(project.projectId, p3.pageId) {
            it.copy(
                processed = ProcessedRecord(file = proc3Rel, pipelineHash = "v1", width = 100, height = 100, sizeBytes = 600L),
            )
        }

        // Soft-delete p3
        repository.softDeletePages(project.projectId, setOf(p3.pageId))

        // Commit 2 exported PDFs
        val pdf1Temp = writeTempPayload("pdf1.pdf", 3000)
        val pdf2Temp = writeTempPayload("pdf2.pdf", 5000)
        val rec1 = repository.commitExportedPdf(project.projectId, pdf1Temp, "Tax_Medium", ExportProfile.MEDIUM, 2)
        val rec2 = repository.commitExportedPdf(project.projectId, pdf2Temp, "Tax_Small.pdf", ExportProfile.SMALL, 2)
        assertThat(rec1.file).isEqualTo("output/Tax_Medium.pdf")
        assertThat(rec2.sizeBytes).isEqualTo(5000L)
        assertThat(repository.exportFileExists(project.projectId, "Tax_Medium.pdf")).isTrue()
        assertThat(repository.suggestUniquePdfFileName(project.projectId, "Tax_Medium"))
            .isEqualTo("Tax_Medium_2.pdf")

        // Verify exact initial breakdown
        val initial = repository.computeStorageBreakdown(project.projectId)
        assertThat(initial.sourceActiveCount).isEqualTo(2)
        assertThat(initial.sourceActiveBytes).isEqualTo(2500L)
        assertThat(initial.sourceDeletedCount).isEqualTo(1)
        assertThat(initial.sourceDeletedBytes).isEqualTo(2000L)
        assertThat(initial.processedActiveCount).isEqualTo(2)
        assertThat(initial.processedActiveBytes).isEqualTo(900L)
        assertThat(initial.processedDeletedCount).isEqualTo(2) // p3 render + orphaned stale render
        assertThat(initial.processedDeletedBytes).isEqualTo(950L)
        assertThat(initial.pdfs).hasSize(2)
        assertThat(initial.pdfTotalBytes).isEqualTo(8000L)

        // Clear Mode 1: Delete soft-deleted originals only (and purge deleted page entries)
        val freedDeletedSources = repository.clearDeletedSourceImages(project.projectId)
        assertThat(freedDeletedSources).isEqualTo(2000L)
        val afterClearMode1 = repository.loadManifest(project.projectId)!!
        assertThat(afterClearMode1.pages).hasSize(2)
        assertThat(afterClearMode1.deletedPages()).isEmpty()
        assertThat(repository.resolveReadableFile(project.projectId, p3.sourceFile)).isNull()
        assertThat(repository.resolveReadableFile(project.projectId, p1.sourceFile)).isNotNull()

        // Clear Mode 3: Delete deleted/orphaned processed images only (leaves active renders & masks)
        val freedDeletedProcessed = repository.clearDeletedProcessedImages(project.projectId)
        assertThat(freedDeletedProcessed).isEqualTo(950L) // 600 + 350
        assertThat(repository.resolveReadableFile(project.projectId, proc3Rel)).isNull()
        assertThat(repository.resolveReadableFile(project.projectId, orphanRel)).isNull()
        assertThat(repository.resolveReadableFile(project.projectId, proc1Rel)).isNotNull()
        assertThat(repository.resolveReadableFile(project.projectId, mask1Rel)).isNotNull()

        // Clear Mode 4: Delete ALL processed renders (MUST keep processed/masks/ intact!)
        val freedAllProcessed = repository.clearAllProcessedImages(project.projectId)
        assertThat(freedAllProcessed).isEqualTo(900L) // 400 + 500
        assertThat(repository.resolveReadableFile(project.projectId, proc1Rel)).isNull()
        assertThat(repository.resolveReadableFile(project.projectId, proc2Rel)).isNull()
        // Finger mask MUST remain untouched for non-destructive re-rendering!
        val survivingMask = repository.resolveReadableFile(project.projectId, mask1Rel)
        assertThat(survivingMask?.exists()).isTrue()
        assertThat(survivingMask?.length()).isEqualTo(120L)
        val manifestAfterClearProcessed = repository.loadManifest(project.projectId)!!
        assertThat(manifestAfterClearProcessed.pages.all { it.processed.file == null }).isTrue()
        assertThat(manifestAfterClearProcessed.pages.first { it.pageId == p1.pageId }.refine.maskFile)
            .isEqualTo(mask1Rel)

        // Clear Mode 5: Delete individual PDF
        val freedPdf = repository.deleteExportPdf(project.projectId, "Tax_Small.pdf")
        assertThat(freedPdf).isEqualTo(5000L)
        val breakdownAfterPdfDelete = repository.computeStorageBreakdown(project.projectId)
        assertThat(breakdownAfterPdfDelete.pdfs.map { it.fileName }).containsExactly("Tax_Medium.pdf")

        // Clear Mode 2: Delete ALL source images
        val freedAllSources = repository.clearAllSourceImages(project.projectId)
        assertThat(freedAllSources).isEqualTo(2500L)
        val finalBreakdown = repository.computeStorageBreakdown(project.projectId)
        assertThat(finalBreakdown.sourceActiveCount).isEqualTo(0)
        assertThat(finalBreakdown.sourceActiveBytes).isEqualTo(0L)
        assertThat(finalBreakdown.sourceDeletedCount).isEqualTo(0)
        assertThat(finalBreakdown.processedActiveCount).isEqualTo(0)
        assertThat(finalBreakdown.pdfs).hasSize(1)
        // Mask and remaining PDF still intact
        assertThat(repository.resolveReadableFile(project.projectId, mask1Rel)?.exists()).isTrue()
    }

    @Test
    fun renameDuplicateAndDeleteProject_workCleanlyWithoutDataCorruption() = runTest {
        val original = repository.createProject("Draft Proposal")
        val tmpImg = writeTempPayload("orig.png", 777)
        val page = repository.addSourceFile(original.projectId, tmpImg, "png", CaptureOrigin.CAMERA, 200, 300)
        val maskTmp = writeTempPayload("mask.png", 99)
        repository.writeProjectFile(original.projectId, "processed/masks/m1.png", "image/png", maskTmp)

        // Save an export checkpoint that should NOT be duplicated into copy
        val cacheDir = repository.getExportCacheDir(original.projectId, "cfg123")
        File(cacheDir, "pg_1.stream").writeBytes(ByteArray(50))

        // Rename
        val renamed = repository.renameProject(original.projectId, "Final Proposal")
        assertThat(renamed.name).isEqualTo("Final Proposal")
        val renamedFolder = repository.getProjectFolderName(original.projectId)!!
        assertThat(renamedFolder).contains("Final_Proposal")
        assertThat(repository.resolveReadableFile(original.projectId, page.sourceFile)?.length())
            .isEqualTo(777L)

        // Duplicate
        val copy = repository.duplicateProject(original.projectId)
        assertThat(copy.projectId).isNotEqualTo(original.projectId)
        assertThat(copy.name).isEqualTo("Final Proposal (Copy)")
        assertThat(copy.pages).hasSize(1)
        assertThat(repository.resolveReadableFile(copy.projectId, page.sourceFile)?.length())
            .isEqualTo(777L)
        assertThat(repository.resolveReadableFile(copy.projectId, "processed/masks/m1.png")?.length())
            .isEqualTo(99L)
        // Export cache is transient and excluded from project duplication
        assertThat(repository.loadExportCheckpoint(copy.projectId)).isNull()

        // Mutating copy does not mutate original
        repository.softDeletePages(copy.projectId, setOf(page.pageId))
        assertThat(repository.loadManifest(original.projectId)!!.activePages()).hasSize(1)
        assertThat(repository.loadManifest(copy.projectId)!!.activePages()).isEmpty()

        // Delete original
        repository.deleteProject(original.projectId)
        assertThat(repository.loadManifest(original.projectId)).isNull()
        assertThat(repository.observeManifest(original.projectId).value).isNull()
        val summaries = repository.listProjects()
        assertThat(summaries.map { it.projectId }).containsExactly(copy.projectId)
    }

    @Test
    fun listProjects_reconcilesExternallyAddedFoldersImagesAndPdfs() = runTest {
        // 1. User manually drops a folder with images (no project.json!) into Master Folder
        val externalFolder = File(masterDir, "Old_Paperwork_2025").apply { mkdirs() }
        val extSource = File(externalFolder, "source").apply { mkdirs() }
        File(extSource, "scan_a.png").writeBytes(createMinimalValidPng(320, 240))
        File(extSource, "scan_b.png").writeBytes(createMinimalValidPng(640, 480))

        val summaries = repository.listProjects()
        assertThat(summaries).hasSize(1)
        val discovered = summaries.first()
        assertThat(discovered.folderName).isEqualTo("Old_Paperwork_2025")
        assertThat(discovered.sourceCount).isEqualTo(2)
        assertThat(discovered.activeSourceCount).isEqualTo(2)
        assertThat(File(externalFolder, "project.json").exists()).isTrue()

        // 2. User manually drops an extra source image and an extra PDF into the existing project
        File(extSource, "scan_c.png").writeBytes(createMinimalValidPng(800, 600))
        File(externalFolder, "output").apply { mkdirs() }
            .let { File(it, "External_Merged.pdf").writeBytes("%PDF-1.4\n%%EOF".toByteArray()) }

        val updatedSummaries = repository.listProjects()
        assertThat(updatedSummaries.first().sourceCount).isEqualTo(3)
        assertThat(updatedSummaries.first().pdfCount).isEqualTo(1)

        val breakdown = repository.computeStorageBreakdown(discovered.projectId)
        assertThat(breakdown.sourceActiveCount).isEqualTo(3)
        assertThat(breakdown.pdfs.map { it.fileName }).containsExactly("External_Merged.pdf")
    }

    @Test
    fun exportCheckpoint_persistsAcrossRestartAndClearsCleanly() = runTest {
        val project = repository.createProject("Massive 1050 Page Book")
        val settings = ExportSettings.forProfile(ExportProfile.MEDIUM)
        val configHash = settings.configHash()

        val allIds = List(1050) { idx -> "pg_${(idx + 1).toString().padStart(4, '0')}" }
        val completedIds = allIds.take(600)

        // Write sample encoded page streams to .export_cache/<configHash>/
        val exportCacheDir = repository.getExportCacheDir(project.projectId, configHash)
        assertThat(exportCacheDir.exists()).isTrue()
        val stream0 = File(exportCacheDir, "${completedIds.first()}.stream").apply {
            writeBytes(ByteArray(256) { 0x42 })
        }
        val stream599 = File(exportCacheDir, "${completedIds.last()}.stream").apply {
            writeBytes(ByteArray(512) { 0x24 })
        }

        val checkpoint = ExportCheckpoint(
            exportId = "exp_001",
            outputFileName = "Massive_Book.pdf",
            settings = settings,
            configHash = configHash,
            orderedPageIds = allIds,
            completedPageIds = completedIds,
        )
        repository.saveExportCheckpoint(project.projectId, checkpoint)

        // Simulate app crash / process death with brand-new repository instance
        val resumedRepo = ProjectRepository(context, settingsRepository, MasterFolderBridge(context))
        val loaded = resumedRepo.loadExportCheckpoint(project.projectId)
        assertThat(loaded).isNotNull()
        assertThat(loaded!!.exportId).isEqualTo("exp_001")
        assertThat(loaded.configHash).isEqualTo(configHash)
        assertThat(loaded.orderedPageIds).hasSize(1050)
        assertThat(loaded.completedPageIds).hasSize(600)
        val remainingIds = loaded.orderedPageIds - loaded.completedPageIds.toSet()
        assertThat(remainingIds).hasSize(450)
        assertThat(remainingIds.first()).isEqualTo("pg_0601")

        val resumedCacheDir = resumedRepo.getExportCacheDir(project.projectId, configHash)
        assertThat(File(resumedCacheDir, stream0.name).length()).isEqualTo(256L)
        assertThat(File(resumedCacheDir, stream599.name).length()).isEqualTo(512L)

        // Also test openOutputPdfStream writes directly into output/
        resumedRepo.openOutputPdfStream(project.projectId, "Streamed_Book.pdf").use { out ->
            out.write("%PDF-1.7\n%%EOF\n".toByteArray())
            out.flush()
        }
        assertThat(resumedRepo.exportFileExists(project.projectId, "Streamed_Book.pdf")).isTrue()

        // Clear checkpoint & cache dir
        resumedRepo.clearExportCheckpoint(project.projectId, configHash)
        assertThat(resumedRepo.loadExportCheckpoint(project.projectId)).isNull()
        assertThat(File(resumedCacheDir, stream0.name).exists()).isFalse()
    }

    @Test
    fun exportFileExists_andLegacyProcessedCleanup_preventOverwriteAndStorageBloat() = runTest {
        val project = repository.createProject("Clean Storage Test")
        val tmp = writeTempPayload("p.jpg", 500)
        val p1 = repository.addSourceFile(project.projectId, tmp, "jpg", CaptureOrigin.CAMERA, 800, 1000)

        // Canonical file + multiple legacy hashed renders + mask
        val canonicalRel = "processed/page_${p1.pageId}.jpg"
        val legacy1 = "processed/page_${p1.pageId}_hashA.jpg"
        val legacy2 = "processed/page_${p1.pageId}_hashB.jpg"
        val maskRel = "processed/masks/mask_${p1.pageId}.png"
        repository.writeProjectFile(project.projectId, canonicalRel, "image/jpeg", writeTempPayload("c.jpg", 300))
        repository.writeProjectFile(project.projectId, legacy1, "image/jpeg", writeTempPayload("l1.jpg", 300))
        repository.writeProjectFile(project.projectId, legacy2, "image/jpeg", writeTempPayload("l2.jpg", 300))
        repository.writeProjectFile(project.projectId, maskRel, "image/png", writeTempPayload("m.png", 100))

        repository.cleanupLegacyProcessedFilesForPage(
            projectId = project.projectId,
            pageId = p1.pageId,
            keepRelativePath = canonicalRel,
        )
        assertThat(repository.resolveReadableFile(project.projectId, canonicalRel)).isNotNull()
        assertThat(repository.resolveReadableFile(project.projectId, maskRel)).isNotNull()
        assertThat(repository.resolveReadableFile(project.projectId, legacy1)).isNull()
        assertThat(repository.resolveReadableFile(project.projectId, legacy2)).isNull()

        // Export filename collision check
        assertThat(repository.exportFileExists(project.projectId, "Report.pdf")).isFalse()
        repository.commitExportedPdf(project.projectId, writeTempPayload("r.pdf", 1000), "Report.pdf", ExportProfile.MEDIUM, 1)
        assertThat(repository.exportFileExists(project.projectId, "Report.pdf")).isTrue()
        assertThat(repository.exportFileExists(project.projectId, "Report")).isTrue()
        assertThat(repository.suggestUniquePdfFileName(project.projectId, "Report.pdf")).isEqualTo("Report_2.pdf")
    }

    @Test
    fun replacePageWithSourceFile_preservesExactOrderAndFilterAndDoesNotDuplicateOnReconcile() = runTest {
        val project = repository.createProject("Rescan Order Test")
        val f1 = File(tempFolder.root, "r1.jpg").apply { writeBytes(createMinimalValidJpeg(800, 1000)) }
        val f2 = File(tempFolder.root, "r2.jpg").apply { writeBytes(createMinimalValidJpeg(800, 1000)) }
        val f3 = File(tempFolder.root, "r3.jpg").apply { writeBytes(createMinimalValidJpeg(800, 1000)) }
        val f2New = File(tempFolder.root, "r2_new.jpg").apply { writeBytes(createMinimalValidJpeg(1200, 1600)) }

        val p1 = repository.addSourceFile(project.projectId, f1, "jpg", CaptureOrigin.CAMERA, 800, 1000)
        val p2 = repository.addSourceFile(project.projectId, f2, "jpg", CaptureOrigin.CAMERA, 800, 1000)
        val p3 = repository.addSourceFile(project.projectId, f3, "jpg", CaptureOrigin.CAMERA, 800, 1000)

        // Apply custom filter + Deshadow onto Page 2 before re-scanning it
        repository.updatePage(project.projectId, p2.pageId) { page ->
            page.copy(filter = FilterConfig(filterId = DocumentFilterId.MAGIC_COLOR, deshadowEnabled = true))
        }

        val replaced = repository.replacePageWithSourceFile(
            projectId = project.projectId,
            replacePageId = p2.pageId,
            tempFile = f2New,
            extension = "jpg",
            origin = CaptureOrigin.CAMERA,
            width = 1200,
            height = 1600,
        )

        val manifestAfter = repository.loadManifest(project.projectId)!!
        val activeAfter = manifestAfter.activePages()
        assertThat(activeAfter.map { it.pageId }).containsExactly(p1.pageId, replaced.pageId, p3.pageId).inOrder()
        assertThat(activeAfter.map { it.order }).containsExactly(0, 1, 2).inOrder()
        assertThat(replaced.filter.filterId).isEqualTo(DocumentFilterId.MAGIC_COLOR)
        assertThat(replaced.filter.deshadowEnabled).isTrue()
        assertThat(replaced.sourceWidth).isEqualTo(1200)
        assertThat(manifestAfter.deletedPages().map { it.pageId }).contains(p2.pageId)

        // Second loadManifest must NOT re-add the soft-deleted old source as a phantom 4th page!
        val reconciled = repository.loadManifest(project.projectId)!!
        assertThat(reconciled.activePages()).hasSize(3)
    }

    @Test
    fun addSourceFiles_batchesMultipleCapturesAndUpdatesHomeIndexCleanly() = runTest {
        val project = repository.createProject("Batch Scan 100+")
        val intrinsics = CameraIntrinsics(4.7f, 6.4f, 4.8f, 2.5f)
        val inputs = (1..4).map { idx ->
            val file = File(tempFolder.root, "batch_$idx.jpg").apply {
                writeBytes(createMinimalValidJpeg(1000 + idx * 10, 1400))
            }
            SourceCaptureInput(
                tempFile = file,
                extension = "jpg",
                origin = CaptureOrigin.CAMERA,
                width = 0,
                height = 0,
                intrinsics = if (idx == 1) intrinsics else null,
            )
        }

        val added = repository.addSourceFiles(project.projectId, inputs)
        assertThat(added).hasSize(4)
        assertThat(added.map { it.order }).containsExactly(0, 1, 2, 3).inOrder()
        assertThat(added[0].sourceWidth).isEqualTo(1010)
        assertThat(added[0].cameraIntrinsics).isEqualTo(intrinsics)
        assertThat(added[3].sourceWidth).isEqualTo(1040)

        // Manifest in memory and on disk both contain all 4 pages in compact JSON
        val folderName = repository.getProjectFolderName(project.projectId)!!
        val manifestFile = File(File(masterDir, folderName), "project.json")
        val rawJson = manifestFile.readText()
        assertThat(rawJson).doesNotContain("\n  \"")

        val summaries = repository.listProjects()
        val summary = summaries.single { it.projectId == project.projectId }
        assertThat(summary.sourceCount).isEqualTo(4)
        assertThat(summary.activeSourceCount).isEqualTo(4)
        assertThat(summary.totalBytes).isGreaterThan(inputs.sumOf { it.tempFile.length() })
    }

    @Test
    fun writeBytesAtomic_andTmpRecovery_recoverInterruptedManifestWrite() = runTest {
        val project = repository.createProject("Atomic Recovery")
        val f1 = File(tempFolder.root, "atomic_p1.jpg").apply {
            writeBytes(createMinimalValidJpeg(800, 1000))
        }
        val p1 = repository.addSourceFile(project.projectId, f1, "jpg", CaptureOrigin.CAMERA, 800, 1000)

        val folderName = repository.getProjectFolderName(project.projectId)!!
        val projectDir = File(masterDir, folderName)
        val manifestFile = File(projectDir, "project.json")
        val tmpFile = File(projectDir, "project.json.tmp")

        // Simulate crash after writing project.json.tmp and deleting old project.json before rename
        val manifest = repository.loadManifest(project.projectId)!!
        val updatedManifest = manifest.copy(name = "Recovered Name")
        val encoded = repository.json.encodeToString(ProjectManifest.serializer(), updatedManifest)
        tmpFile.writeText(encoded)
        assertThat(manifestFile.delete()).isTrue()

        val coldRepo = ProjectRepository(context, settingsRepository, MasterFolderBridge(context))
        val recovered = coldRepo.loadManifest(project.projectId)
        assertThat(recovered).isNotNull()
        assertThat(recovered!!.name).isEqualTo("Recovered Name")
        assertThat(recovered.pages.map { it.pageId }).containsExactly(p1.pageId)
    }

    // ---- Test fixture helpers ----

    private fun writeTempPayload(name: String, sizeBytes: Int): File {
        val file = File(tempFolder.root, name)
        file.writeBytes(ByteArray(sizeBytes) { (it % 251).toByte() })
        return file
    }

    private fun createMinimalValidPng(width: Int, height: Int): ByteArray {
        val out = ByteArrayOutputStream()
        // PNG signature
        out.write(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A))

        // IHDR chunk
        val ihdr = ByteArrayOutputStream()
        DataOutputStream(ihdr).apply {
            writeInt(width)
            writeInt(height)
            writeByte(8) // bit depth
            writeByte(2) // RGB
            writeByte(0)
            writeByte(0)
            writeByte(0)
        }
        writePngChunk(out, "IHDR", ihdr.toByteArray())

        // Minimal compressed IDAT (single scanline stub sufficient for header/metadata validation)
        val raw = ByteArray(4)
        val deflater = Deflater()
        deflater.setInput(raw)
        deflater.finish()
        val comp = ByteArray(64)
        val compLen = deflater.deflate(comp)
        deflater.end()
        writePngChunk(out, "IDAT", comp.copyOf(compLen))

        // IEND
        writePngChunk(out, "IEND", ByteArray(0))
        return out.toByteArray()
    }

    private fun writePngChunk(out: ByteArrayOutputStream, type: String, data: ByteArray) {
        val typeBytes = type.toByteArray(Charsets.US_ASCII)
        val crc = CRC32().apply {
            update(typeBytes)
            update(data)
        }.value.toInt()
        DataOutputStream(out).apply {
            writeInt(data.size)
            write(typeBytes)
            write(data)
            writeInt(crc)
        }
    }

    private fun createMinimalValidJpeg(width: Int, height: Int): ByteArray {
        val out = ByteArrayOutputStream()
        DataOutputStream(out).apply {
            // SOI
            writeByte(0xFF)
            writeByte(0xD8)
            // APP0 JFIF
            writeByte(0xFF)
            writeByte(0xE0)
            writeShort(16)
            writeBytes("JFIF\u0000")
            writeByte(1)
            writeByte(1)
            writeByte(0)
            writeShort(72)
            writeShort(72)
            writeByte(0)
            writeByte(0)
            // SOF0 (Baseline DCT) with exact width & height
            writeByte(0xFF)
            writeByte(0xC0)
            writeShort(11) // length = 8 + 3*1
            writeByte(8) // 8-bit precision
            writeShort(height)
            writeShort(width)
            writeByte(1) // 1 component (grayscale)
            writeByte(1) // component id
            writeByte(0x11) // sampling
            writeByte(0) // quant table
            // SOS + EOI
            writeByte(0xFF)
            writeByte(0xDA)
            writeShort(8)
            writeByte(1)
            writeByte(1)
            writeByte(0)
            writeByte(0)
            writeByte(63)
            writeByte(0)
            writeByte(0xFF)
            writeByte(0xD9)
        }
        return out.toByteArray()
    }
}
