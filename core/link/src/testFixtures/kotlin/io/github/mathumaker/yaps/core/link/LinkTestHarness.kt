package io.github.mathumaker.yaps.core.link

import io.github.mathumaker.yaps.core.model.FilterConfig
import io.github.mathumaker.yaps.core.model.PageEntry
import io.github.mathumaker.yaps.core.model.ProjectManifest
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

val testJson = Json { prettyPrint = true; encodeDefaults = true; ignoreUnknownKeys = true }

/** A phone master folder on disk, with the same lock/write semantics as ProjectRepository. */
class FakePhoneBackend(
    val masterDir: File,
    var files0: LinkFileStore = FileSystemLinkFileStore(masterDir),
) : PhoneLinkBackend {
    override val deviceId = "phone-1"
    override val appVersion = "test"
    override val files: LinkFileStore get() = files0
    var clock = 1_700_000_000_000L
    val quiesced = mutableListOf<String>()
    val afterCheckins = mutableListOf<String>()
    private val mutexes = ConcurrentHashMap<String, Mutex>()

    override suspend fun listProjects(): List<PhoneProject> =
        masterDir.listFiles().orEmpty().filter { File(it, "project.json").isFile }.sortedBy { it.name }.map { dir ->
            val m = testJson.decodeFromString(ProjectManifest.serializer(), File(dir, "project.json").readText())
            PhoneProject(m.projectId, dir.name, m)
        }

    override suspend fun findProject(projectId: String) = listProjects().firstOrNull { it.projectId == projectId }

    override suspend fun quiesce(projectId: String) {
        quiesced += projectId
    }

    override suspend fun <T> transact(projectId: String, block: suspend (ProjectManifest) -> ManifestTx<T>): T =
        mutexes.getOrPut(projectId) { Mutex() }.withLock {
            val p = findProject(projectId) ?: throw LinkException(LinkErrorCodes.NOT_FOUND, projectId)
            val tx = block(p.manifest)
            tx.write?.let { writeManifest(p.folderName, it.copy(updatedAt = nowIso())) }
            tx.result
        }

    override suspend fun createProject(name: String): PhoneProject {
        var folder = name.replace(Regex("[^A-Za-z0-9 ()_-]"), "_")
        while (File(masterDir, folder).exists()) folder += "_"
        val m = ProjectManifest(projectId = "p_${folder.hashCode().toUInt()}", name = name, createdAt = nowIso(), updatedAt = nowIso())
        File(masterDir, folder).mkdirs()
        writeManifest(folder, m)
        return PhoneProject(m.projectId, folder, m)
    }

    override suspend fun afterCheckin(projectId: String) {
        afterCheckins += projectId
    }

    override fun nowIso() = "2026-12-11T10:00:00Z"
    override fun nowEpochMs() = clock

    fun writeManifest(folder: String, m: ProjectManifest) {
        File(masterDir, "$folder/project.json").writeText(testJson.encodeToString(ProjectManifest.serializer(), m))
    }

    fun manifest(folder: String): ProjectManifest =
        testJson.decodeFromString(ProjectManifest.serializer(), File(masterDir, "$folder/project.json").readText())

    /** Creates a scan with [pages] source images (random bytes) and processed renders. */
    fun seedProject(folder: String, projectId: String, name: String, pages: Int = 3): ProjectManifest {
        val dir = File(masterDir, folder)
        File(dir, "source").mkdirs()
        File(dir, "processed").mkdirs()
        File(dir, "output").mkdirs()
        val rnd = java.util.Random(folder.hashCode().toLong())
        val entries = (0 until pages).map { i ->
            val src = "source/img_$i.jpg"
            File(dir, src).writeBytes(ByteArray(20_000 + i * 1000).also { rnd.nextBytes(it) })
            File(dir, "processed/page_p$i.jpg").writeBytes(ByteArray(9_000 + i).also { rnd.nextBytes(it) })
            PageEntry(pageId = "p$i", order = i, sourceFile = src)
        }
        File(dir, "output/old.pdf").writeBytes(ByteArray(5000).also { rnd.nextBytes(it) })
        val m = ProjectManifest(projectId = projectId, name = name, createdAt = "2026-12-01T00:00:00Z", updatedAt = "2026-12-01T00:00:00Z", pages = entries)
        writeManifest(folder, m)
        return m
    }
}

/** In-process transport: each request line is answered by the phone session synchronously. */
class DirectLinkConnection(private val session: PhoneLinkSession) : LinkConnection {
    private var pending: String? = null
    var unplugged = false

    override fun writeLine(line: String) {
        if (unplugged) throw IOException("device offline")
        pending = line
    }

    override fun readLine(): String? {
        if (unplugged) return null
        val line = pending ?: return null
        pending = null
        return LinkCodec.encodeResponse(runBlocking { session.handleLine(line) })
    }

    override fun close() {}
}

/** "adb" between the fake phone's absolute paths and the PC; can be cut mid-transfer. */
class FakeTransfer : DeviceFileTransfer {
    val pulls = mutableListOf<String>()
    val pushes = mutableListOf<String>()

    /** Cut the cable once this many more files have been fully transferred (null = never). */
    var cutAfterFiles: Int? = null
    var afterPush: (File) -> Unit = {}

    private fun maybeCut(source: File, target: File) {
        val left = cutAfterFiles ?: return
        if (left <= 0) {
            // Half of the file lands, then the device vanishes (what a pulled cable does to adb).
            target.parentFile.mkdirs()
            target.writeBytes(source.readBytes().copyOf((source.length() / 2).toInt()))
            throw IOException("error: device 'phone-1' not found")
        }
        cutAfterFiles = left - 1
    }

    override fun countFiles(remoteDir: String): Int = File(remoteDir).walkTopDown().count { it.isFile }

    override fun pull(remotePath: String, local: File) {
        val src = File(remotePath)
        maybeCut(src, local)
        local.parentFile.mkdirs()
        src.copyTo(local, overwrite = true)
        pulls += remotePath
    }

    override fun push(local: File, remotePath: String) {
        val dst = File(remotePath)
        maybeCut(local, dst)
        dst.parentFile.mkdirs()
        local.copyTo(dst, overwrite = true)
        pushes += remotePath
        afterPush(dst)
    }
}

/** A complete phone + PC rig in two temp dirs. */
class LinkRig(root: File) {
    val phoneDir = File(root, "phone").apply { mkdirs() }
    val workDir = File(root, "pc-work").apply { mkdirs() }
    val backend = FakePhoneBackend(phoneDir)
    val transfer = FakeTransfer()
    var session = PhoneLinkSession(backend)
    var connection = DirectLinkConnection(session)
    var client = PcLinkClient(connection)
    var sync = LinkSync(client, transfer, workDir, hostId = "host-A")

    suspend fun connect(hostId: String = "host-A", hostName: String = "Study PC") {
        session = PhoneLinkSession(backend)
        connection = DirectLinkConnection(session)
        client = PcLinkClient(connection)
        sync = LinkSync(client, transfer, workDir, hostId = hostId)
        client.hello(hostId, hostName)
        sync.rememberNames(client.list())
    }

    /** Simulates an edit made on the PC: new filter on page 0, a new render, a new PDF. */
    fun editOnPc(wc: WorkingCopy) {
        val m = wc.readManifest()!!
        val edited = m.copy(pages = m.pages.map { if (it.pageId == "p0") it.copy(filter = FilterConfig(deshadowEnabled = true)) else it })
        wc.file("project.json").writeText(testJson.encodeToString(ProjectManifest.serializer(), edited))
        wc.file("processed/page_p0.jpg").apply { parentFile.mkdirs() }.writeBytes(ByteArray(7777) { 7 })
        wc.file("processed/masks/mask_p1.png").apply { parentFile.mkdirs() }.writeBytes(ByteArray(300) { 3 })
        wc.file("output/pc.pdf").apply { parentFile.mkdirs() }.writeBytes(ByteArray(4444) { 4 })
    }
}
