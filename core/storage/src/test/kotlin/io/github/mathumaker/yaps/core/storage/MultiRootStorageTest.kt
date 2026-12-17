package io.github.mathumaker.yaps.core.storage

import android.content.Context
import android.content.pm.ProviderInfo
import android.net.Uri
import android.provider.DocumentsContract
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import io.github.mathumaker.yaps.core.link.ScanSyncEngine
import io.github.mathumaker.yaps.core.link.TransferMode
import io.github.mathumaker.yaps.core.model.PageEntry
import io.github.mathumaker.yaps.core.model.ProjectManifest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MultiRootStorageTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var context: Context
    private lateinit var primaryDir: File
    private lateinit var usbDir: File
    private lateinit var dataStoreScope: CoroutineScope
    private lateinit var settingsRepository: SettingsRepository
    private lateinit var bridge: MasterFolderBridge
    private lateinit var repository: ProjectRepository

    private val json = Json { encodeDefaults = true; ignoreUnknownKeys = true }

    @Before
    fun setUp() = runTest {
        context = ApplicationProvider.getApplicationContext()
        primaryDir = tempFolder.newFolder("PrimaryRoot")
        usbDir = tempFolder.newFolder("UsbRoot")
        dataStoreScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val dsFile = File(tempFolder.newFolder("ds"), "settings.preferences_pb")
        val dataStore = PreferenceDataStoreFactory.create(
            scope = dataStoreScope,
            produceFile = { dsFile },
        )
        settingsRepository = SettingsRepository(dataStore)
        bridge = MasterFolderBridge(context)
        repository = ProjectRepository(context, settingsRepository, bridge)
        assertThat(repository.selectMasterFolder(Uri.fromFile(primaryDir))).isTrue()
    }

    @After
    fun tearDown() {
        dataStoreScope.cancel()
    }

    @Test
    fun switchingActiveRootOverride_clearsManifestFlows_andPreservesPrimaryMasterUri() = runTest {
        val sharedProjectId = "proj_shared_id"
        seedLocalProject(primaryDir, "Scan_Primary", sharedProjectId, "Phone Copy")
        seedLocalProject(usbDir, "Scan_Usb", sharedProjectId, "USB Copy")

        assertThat(repository.listProjects().map { it.name }).containsExactly("Phone Copy")
        val primaryFlow = repository.observeManifest(sharedProjectId)
        assertThat(repository.loadManifest(sharedProjectId)?.name).isEqualTo("Phone Copy")
        assertThat(primaryFlow.value?.name).isEqualTo("Phone Copy")

        val usbUri = Uri.fromFile(usbDir).toString()
        repository.setActiveStorageRootOverride(usbUri)

        // Switching roots clears cached manifestFlows immediately
        assertThat(primaryFlow.value).isNull()
        assertThat(repository.listProjects().map { it.name }).containsExactly("USB Copy")
        assertThat(repository.loadManifest(sharedProjectId)?.name).isEqualTo("USB Copy")

        // Primary Master Folder setting was never overwritten
        assertThat(settingsRepository.getCurrentSettings().masterFolderUri)
            .isEqualTo(Uri.fromFile(primaryDir).toString())

        // Switch back to Primary
        repository.setActiveStorageRootOverride(null)
        assertThat(primaryFlow.value).isNull()
        assertThat(repository.listProjects().map { it.name }).containsExactly("Phone Copy")
    }

    @Test
    fun workCache_isNamespacedPerRoot_evenWhenTwoSafRootsShareSameProjectId() = runTest {
        val safRootA = tempFolder.newFolder("SafRootA")
        val safRootB = tempFolder.newFolder("SafRootB")

        val authA = "io.github.mathumaker.yaps.test.saf.rootA"
        val authB = "io.github.mathumaker.yaps.test.saf.rootB"
        val providerA = registerSafProvider(authA, safRootA)
        val providerB = registerSafProvider(authB, safRootB)

        val uriA = DocumentsContract.buildTreeDocumentUri(authA, "primary:YAPS").toString()
        val uriB = DocumentsContract.buildTreeDocumentUri(authB, "primary:YAPS").toString()

        val bytesA = "FROM_ROOT_A_BYTES".toByteArray()
        val bytesB = "FROM_ROOT_B_DIFFERENT".toByteArray()
        seedLocalProject(safRootA, "SharedScan", "proj_same", "Root A Scan", mapOf("source/img_1.jpg" to bytesA))
        seedLocalProject(safRootB, "SharedScan", "proj_same", "Root B Scan", mapOf("source/img_1.jpg" to bytesB))

        val fileA = bridge.resolveReadableFile(uriA, "proj_same", "SharedScan", "source/img_1.jpg")
        val fileB = bridge.resolveReadableFile(uriB, "proj_same", "SharedScan", "source/img_1.jpg")

        assertThat(fileA).isNotNull()
        assertThat(fileB).isNotNull()
        assertThat(fileA!!.absolutePath).isNotEqualTo(fileB!!.absolutePath)
        assertThat(fileA.readBytes()).isEqualTo(bytesA)
        assertThat(fileB.readBytes()).isEqualTo(bytesB)
        assertThat(providerA.openReadCount).isEqualTo(1)
        assertThat(providerB.openReadCount).isEqualTo(1)
    }

    @Test
    fun repositoryAndEndpoint_skipDotFoldersAndCopyInProgressMarkers() = runTest {
        seedLocalProject(primaryDir, "Valid_Scan", "proj_valid", "Valid Scan")
        seedLocalProject(primaryDir, ".yaps_xfer_abc", "proj_xfer", "Hidden Xfer")
        seedLocalProject(primaryDir, ".yaps_incoming", "proj_inc", "Hidden Incoming")
        val halfCopyDir = seedLocalProject(primaryDir, "Half_Copied_Scan", "proj_half", "Half Copied")
        File(halfCopyDir, MasterFolderBridge.COPY_IN_PROGRESS_MARKER).writeBytes(byteArrayOf(1))

        assertThat(repository.listProjects().map { it.projectId }).containsExactly("proj_valid")
        assertThat(repository.loadManifest("proj_half")).isNull()

        val endpoint = MasterFolderScanEndpoint(Uri.fromFile(primaryDir).toString(), bridge, repository)
        assertThat(endpoint.listProjects().map { it.projectId }).containsExactly("proj_valid")

        // Also verify SAF provider skips folders with .yaps_copy_in_progress
        val safDir = tempFolder.newFolder("SafMarkerRoot")
        val auth = "io.github.mathumaker.yaps.test.saf.marker"
        registerSafProvider(auth, safDir)
        val safUri = DocumentsContract.buildTreeDocumentUri(auth, "primary:YAPS").toString()
        seedLocalProject(safDir, "SafValid", "proj_saf_ok", "SAF Valid")
        val safHalf = seedLocalProject(safDir, "SafHalf", "proj_saf_half", "SAF Half")
        File(safHalf, MasterFolderBridge.COPY_IN_PROGRESS_MARKER).writeBytes(byteArrayOf(1))

        repository.setActiveStorageRootOverride(safUri)
        assertThat(repository.listProjects().map { it.projectId }).containsExactly("proj_saf_ok")
    }

    @Test
    fun masterFolderScanEndpoint_syncsBetweenLocalPrimaryAndSafUsb_viaScanSyncEngine() = runTest {
        val safUsbDir = tempFolder.newFolder("SafUsbDrive")
        val auth = "io.github.mathumaker.yaps.test.saf.usb"
        registerSafProvider(auth, safUsbDir)
        val safUsbUri = DocumentsContract.buildTreeDocumentUri(auth, "primary:YAPS").toString()

        seedLocalProject(
            root = primaryDir,
            folderName = "2026-12-16_Receipt",
            projectId = "proj_receipt",
            name = "Receipt",
            extraFiles = mapOf(
                "source/img_0001.jpg" to ByteArray(2048) { (it % 100).toByte() },
                "processed/page_pg1.jpg" to ByteArray(512) { 42 },
            ),
        )

        val sourceEp = MasterFolderScanEndpoint(Uri.fromFile(primaryDir).toString(), bridge, repository)
        val usbEp = MasterFolderScanEndpoint(safUsbUri, bridge, repository)
        val engine = ScanSyncEngine()

        // 1. COPY to SAF USB
        val copyRes = engine.execute(sourceEp, "2026-12-16_Receipt", usbEp, TransferMode.COPY)
        assertThat(copyRes.effectiveMode).isEqualTo(TransferMode.COPY)
        assertThat(copyRes.filesCopied).isEqualTo(2)
        assertThat(usbEp.listProjects().map { it.projectId }).containsExactly("proj_receipt")

        // 2. Modify processed render on Primary & UPDATE SAF USB
        File(primaryDir, "2026-12-16_Receipt/processed/page_pg1.jpg").writeBytes(ByteArray(512) { 99 })
        val updateRes = engine.execute(sourceEp, "2026-12-16_Receipt", usbEp, TransferMode.UPDATE)
        assertThat(updateRes.effectiveMode).isEqualTo(TransferMode.UPDATE)
        assertThat(updateRes.filesCopied).isEqualTo(1)
        assertThat(updateRes.filesSkipped).isEqualTo(1)
        assertThat(File(safUsbDir, "${updateRes.destinationFolderName}/processed/page_pg1.jpg").readBytes())
            .isEqualTo(ByteArray(512) { 99 })

        // 3. TRANSFER back to a fresh local destination deletes source only after verification
        val targetLocal = tempFolder.newFolder("TransferTarget")
        val targetEp = MasterFolderScanEndpoint(Uri.fromFile(targetLocal).toString(), bridge, repository)
        val xferRes = engine.execute(usbEp, updateRes.destinationFolderName, targetEp, TransferMode.TRANSFER)
        assertThat(xferRes.sourceDeleted).isTrue()
        assertThat(usbEp.listProjects()).isEmpty()
        assertThat(targetEp.listProjects().map { it.projectId }).containsExactly("proj_receipt")
    }

    private fun registerSafProvider(
        authority: String,
        baseDir: File,
    ): MasterFolderBridgeSafTest.FakeSafContentProvider {
        val info = ProviderInfo().apply {
            this.authority = authority
            exported = true
            grantUriPermissions = true
        }
        val provider = Robolectric.buildContentProvider(MasterFolderBridgeSafTest.FakeSafContentProvider::class.java)
            .create(info)
            .get()
        provider.baseDir = baseDir
        ShadowContentResolver.registerProviderInternal(authority, provider)
        return provider
    }

    private fun seedLocalProject(
        root: File,
        folderName: String,
        projectId: String,
        name: String,
        extraFiles: Map<String, ByteArray> = emptyMap(),
    ): File {
        val dir = File(root, folderName).apply { mkdirs() }
        val srcFile = File(dir, "source/img_0001.jpg").apply {
            parentFile?.mkdirs()
            if (!exists()) writeBytes("default-img".toByteArray())
        }
        for ((rel, bytes) in extraFiles) {
            val f = File(dir, rel)
            f.parentFile?.mkdirs()
            f.writeBytes(bytes)
        }
        val manifest = ProjectManifest(
            projectId = projectId,
            name = name,
            createdAt = "2026-12-16T10:00:00Z",
            updatedAt = "2026-12-16T10:00:00Z",
            pages = listOf(
                PageEntry(
                    pageId = "pg1",
                    order = 0,
                    sourceFile = "source/img_0001.jpg",
                    sourceSizeBytes = srcFile.length(),
                ),
            ),
        )
        File(dir, "project.json").writeText(
            json.encodeToString(ProjectManifest.serializer(), manifest),
            Charsets.UTF_8,
        )
        return dir
    }
}
