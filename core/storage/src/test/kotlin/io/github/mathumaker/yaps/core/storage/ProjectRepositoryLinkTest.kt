package io.github.mathumaker.yaps.core.storage

import android.content.Context
import android.net.Uri
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import io.github.mathumaker.yaps.core.link.CheckinResult
import io.github.mathumaker.yaps.core.link.DeviceFileTransfer
import io.github.mathumaker.yaps.core.link.LinkCodec
import io.github.mathumaker.yaps.core.link.LinkConnection
import io.github.mathumaker.yaps.core.link.LinkFileStore
import io.github.mathumaker.yaps.core.link.LinkSync
import io.github.mathumaker.yaps.core.link.ManifestTx
import io.github.mathumaker.yaps.core.link.PcLinkClient
import io.github.mathumaker.yaps.core.link.PhoneLinkBackend
import io.github.mathumaker.yaps.core.link.PhoneLinkSession
import io.github.mathumaker.yaps.core.link.PhoneProject
import io.github.mathumaker.yaps.core.model.FilterConfig
import io.github.mathumaker.yaps.core.model.PageEntry
import io.github.mathumaker.yaps.core.model.ProjectManifest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/** PC Link against the real ProjectRepository + MasterFolderLinkStore on a file:// master folder. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ProjectRepositoryLinkTest {
    @get:Rule val tempFolder = TemporaryFolder()

    private lateinit var context: Context
    private lateinit var masterDir: File
    private lateinit var dataStoreScope: CoroutineScope
    private lateinit var repository: ProjectRepository
    private lateinit var bridge: MasterFolderBridge

    private val json = Json { prettyPrint = true; encodeDefaults = true; ignoreUnknownKeys = true }

    /** Same mapping as the app's AndroidLinkBackend, minus editor/pipeline hooks. */
    private inner class RepoBackend : PhoneLinkBackend {
        override val deviceId = "phone"
        override val appVersion = "test"
        override val files: LinkFileStore get() = repository.linkFileStore
        override suspend fun listProjects() = repository.listLinkProjects().map { PhoneProject(it.projectId, it.folderName, it.manifest) }
        override suspend fun findProject(projectId: String) =
            repository.findLinkProject(projectId)?.let { PhoneProject(it.projectId, it.folderName, it.manifest) }
        override suspend fun quiesce(projectId: String) {}
        override suspend fun <T> transact(projectId: String, block: suspend (ProjectManifest) -> ManifestTx<T>): T =
            repository.transactManifest(projectId) { val tx = block(it); tx.write to tx.result }
        override suspend fun createProject(name: String): PhoneProject {
            val m = repository.createProject(name)
            return PhoneProject(m.projectId, repository.getProjectFolderName(m.projectId)!!, m)
        }
        override suspend fun afterCheckin(projectId: String) = repository.refreshAfterExternalChange(projectId)
        override fun nowIso() = java.time.Instant.now().toString()
    }

    private class Direct(private val session: PhoneLinkSession) : LinkConnection {
        private var pending: String? = null
        override fun writeLine(line: String) { pending = line }
        override fun readLine(): String? = pending?.let { p ->
            pending = null
            LinkCodec.encodeResponse(runBlocking { session.handleLine(p) })
        }
        override fun close() {}
    }

    private val copyTransfer = object : DeviceFileTransfer {
        override fun pull(remotePath: String, local: File) { File(remotePath).copyTo(local, overwrite = true) }
        override fun push(local: File, remotePath: String) { local.copyTo(File(remotePath), overwrite = true) }
    }

    @Before
    fun setUp() = runTest {
        context = ApplicationProvider.getApplicationContext()
        masterDir = tempFolder.newFolder("Master")
        dataStoreScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val dsFile = File(tempFolder.newFolder("ds"), "settings.preferences_pb")
        val settings = SettingsRepository(PreferenceDataStoreFactory.create(scope = dataStoreScope, produceFile = { dsFile }))
        bridge = MasterFolderBridge(context)
        repository = ProjectRepository(context, settings, bridge)
        assertThat(repository.selectMasterFolder(Uri.fromFile(masterDir))).isTrue()
    }

    @After
    fun tearDown() = dataStoreScope.cancel()

    private suspend fun seed(name: String): ProjectManifest {
        val m = repository.createProject(name)
        val folder = File(masterDir, repository.getProjectFolderName(m.projectId)!!)
        File(folder, "source").mkdirs()
        File(folder, "processed").mkdirs()
        val pages = (0 until 3).map { i ->
            File(folder, "source/img_$i.jpg").writeBytes(ByteArray(3000 + i) { i.toByte() })
            File(folder, "processed/page_pg$i.jpg").writeBytes(ByteArray(1000 + i) { 1 })
            PageEntry(pageId = "pg$i", order = i, sourceFile = "source/img_$i.jpg", sourceSizeBytes = 3000L + i)
        }
        return repository.updateManifest(m.projectId) { it.copy(pages = pages) }
    }

    private fun pcRig(hostId: String = "host-A"): Pair<PcLinkClient, LinkSync> {
        val client = PcLinkClient(Direct(PhoneLinkSession(RepoBackend())))
        return client to LinkSync(client, copyTransfer, File(tempFolder.root, "pc-$hostId").apply { mkdirs() }, hostId)
    }

    @Test
    fun checkoutCheckin_throughRealRepository() = runTest {
        val m = seed("Book")
        val (client, sync) = pcRig()
        client.hello("host-A", "Study PC")
        val listed = client.list().single()
        assertThat(listed.path).isEqualTo(File(masterDir, repository.getProjectFolderName(m.projectId)!!).absolutePath.replace('\\', '/'))

        val wc = sync.checkout(m.projectId)
        // Lease is visible to the UI: summary (Home card) and manifest flow (Project/Editor).
        assertThat(repository.listProjects().single().hostLease!!.hostName).isEqualTo("Study PC")
        assertThat(repository.observeManifest(m.projectId).value!!.hostLease).isNotNull()

        val pcManifest = wc.readManifest()!!
        val edited = pcManifest.copy(pages = pcManifest.pages.map { it.copy(filter = FilterConfig(deshadowEnabled = true)) })
        wc.file("project.json").writeText(json.encodeToString(ProjectManifest.serializer(), edited))
        wc.file("processed/page_pg1.jpg").apply { parentFile!!.mkdirs() }.writeBytes(ByteArray(55) { 5 })
        wc.file("output/Book.pdf").apply { parentFile!!.mkdirs() }.writeBytes(ByteArray(77) { 7 })

        assertThat(sync.checkin(wc)).isEqualTo(CheckinResult.Committed(m.projectId))

        val after = repository.loadManifest(m.projectId)!!
        assertThat(after.hostLease).isNull()
        assertThat(after.pages.all { it.filter.deshadowEnabled }).isTrue()
        assertThat(repository.observeManifest(m.projectId).value!!.pages.all { it.filter.deshadowEnabled }).isTrue()
        val folder = File(masterDir, repository.getProjectFolderName(m.projectId)!!)
        assertThat(File(folder, "processed/page_pg1.jpg").readBytes()).isEqualTo(ByteArray(55) { 5 })
        assertThat(File(folder, "output/Book.pdf").length()).isEqualTo(77)
        assertThat(File(folder, ".yaps_incoming").list().orEmpty()).isEmpty()
        assertThat(repository.listProjects().single().hostLease).isNull()
    }

    @Test
    fun takeBackThenEdit_conflict_createsPcScanInRepository() = runTest {
        val m = seed("Book")
        val (client, sync) = pcRig()
        client.hello("host-A", "Study PC")
        client.list()
        val wc = sync.checkout(m.projectId)

        repository.clearHostLease(m.projectId)
        repository.updatePage(m.projectId, "pg0") { it.copy(filter = FilterConfig(contrast = 0.3f)) }

        val result = sync.checkin(wc) as CheckinResult.Forked
        val projects = repository.listProjects()
        assertThat(projects.map { it.name }).containsExactly("Book", "Book (PC)")
        assertThat(repository.loadManifest(m.projectId)!!.pages.first { it.pageId == "pg0" }.filter.contrast).isEqualTo(0.3f)
        val fork = repository.loadManifest(result.newProjectId)!!
        assertThat(fork.name).isEqualTo("Book (PC)")
        assertThat(fork.pages).hasSize(3)
        val forkFolder = File(masterDir, repository.getProjectFolderName(result.newProjectId)!!)
        assertThat(File(forkFolder, "source/img_2.jpg").length()).isEqualTo(3002)
    }

    @Test
    fun moveFile_andAbsolutePath_onFileMaster() {
        val folder = File(masterDir, "Scan_A").apply { mkdirs() }
        File(folder, ".yaps_incoming/t/files/processed").mkdirs()
        File(folder, ".yaps_incoming/t/files/processed/x.jpg").writeBytes(byteArrayOf(1, 2, 3))
        File(folder, "processed").mkdirs()
        File(folder, "processed/x.jpg").writeBytes(byteArrayOf(9))
        val uri = Uri.fromFile(masterDir).toString()
        bridge.moveFile(uri, "Scan_A", ".yaps_incoming/t/files/processed/x.jpg", "Scan_A", "processed/x.jpg")
        assertThat(File(folder, "processed/x.jpg").readBytes()).isEqualTo(byteArrayOf(1, 2, 3))
        assertThat(File(folder, ".yaps_incoming/t/files/processed/x.jpg").exists()).isFalse()
        assertThat(bridge.resolveAbsolutePath(uri, "Scan_A", "processed")).isEqualTo(File(folder, "processed").absolutePath.replace('\\', '/'))
    }

    @Test
    fun absolutePath_forSafTrees_mapsExternalStorageVolumes() {
        val sd = "content://com.android.externalstorage.documents/tree/1234-ABCD%3AScans"
        assertThat(bridge.resolveAbsolutePath(sd, "Sample_Scan")).isEqualTo("/storage/1234-ABCD/Scans/Sample_Scan")
        assertThat(bridge.resolveAbsolutePath(sd, "Sample_Scan", ".yaps_incoming/ab/files"))
            .isEqualTo("/storage/1234-ABCD/Scans/Sample_Scan/.yaps_incoming/ab/files")
        val primary = "content://com.android.externalstorage.documents/tree/primary%3AYAPS"
        assertThat(bridge.resolveAbsolutePath(primary, "Book")).endsWith("/YAPS/Book")
        val downloads = "content://com.android.providers.downloads.documents/tree/raw%3A%2Fstorage%2Femulated%2F0%2FDownload"
        assertThat(bridge.resolveAbsolutePath(downloads, "Book")).isNull()
    }
}
