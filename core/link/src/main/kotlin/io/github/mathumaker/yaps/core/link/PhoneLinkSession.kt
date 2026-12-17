package io.github.mathumaker.yaps.core.link

import io.github.mathumaker.yaps.core.model.HostLease
import io.github.mathumaker.yaps.core.model.ProjectManifest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.BufferedReader
import java.io.Writer
import java.security.SecureRandom

@Serializable
internal data class StagingMeta(
    val projectId: String,
    val baseManifestHash: String,
    val files: List<LinkFile>,
    val fork: ForkRequest? = null,
    val createdAtMs: Long,
)

/** Written before the first file is moved, so an interrupted commit is finished on restart. */
@Serializable
internal data class CommitJournal(
    val targetProjectId: String,
    val targetFolder: String,
    val fork: Boolean,
)

/**
 * Phone side of one PC Link connection: answers [LinkRequest]s against a [PhoneLinkBackend].
 *
 * Unplug safety rests on three rules:
 *  1. Nothing in the scan changes until CHECKIN_COMMIT, and the commit first verifies every
 *     staged file's SHA-256, then checks the manifest hash for a conflict.
 *  2. A commit journal is written before files move, and `project.json` is swapped LAST, so a
 *     crash mid-commit is completed by [recoverInterruptedCommits] instead of leaving a mix.
 *  3. Losing the connection never releases a lease; only CHECKIN_COMMIT, RELEASE or the user's
 *     "Take back on phone" do.
 */
class PhoneLinkSession(
    private val backend: PhoneLinkBackend,
    /** Activity callback (heartbeats, transfers) so the app can keep its link service alive. */
    private val onActivity: (hostName: String?) -> Unit = {},
) {
    private var hostId: String? = null
    private var hostName: String? = null

    val connectedHostName: String? get() = hostName

    /** Runs the JSON-lines loop until the PC disconnects. */
    suspend fun serve(input: BufferedReader, output: Writer) = withContext(Dispatchers.IO) {
        while (true) {
            val line = input.readLine() ?: break
            if (line.length > MAX_LINE_CHARS) {
                output.write(LinkCodec.encodeResponse(ErrorResponse(-1, LinkErrorCodes.BAD_REQUEST, "Request too large")))
                output.write("\n")
                output.flush()
                continue
            }
            if (line.isBlank()) continue
            val response = handleLine(line)
            output.write(LinkCodec.encodeResponse(response))
            output.write("\n")
            output.flush()
        }
    }

    suspend fun handleLine(line: String): LinkResponse {
        val request = try {
            LinkCodec.decodeRequest(line)
        } catch (t: Throwable) {
            return ErrorResponse(-1, LinkErrorCodes.BAD_REQUEST, "Unparseable request: ${t.message}")
        }
        return handle(request)
    }

    suspend fun handle(request: LinkRequest): LinkResponse = try {
        onActivity(hostName)
        dispatch(request)
    } catch (e: LinkException) {
        ErrorResponse(request.id, e.code, e.message ?: e.code)
    } catch (e: IllegalArgumentException) {
        ErrorResponse(request.id, LinkErrorCodes.BAD_REQUEST, e.message ?: "bad request")
    } catch (_: Throwable) {
        ErrorResponse(request.id, LinkErrorCodes.INTERNAL, "Internal server error")
    }

    private suspend fun dispatch(request: LinkRequest): LinkResponse {
        if (request !is HelloRequest && hostId == null) {
            throw LinkException(LinkErrorCodes.HELLO_REQUIRED, "Send HELLO first")
        }
        return when (request) {
            is HelloRequest -> hello(request)
            is ListRequest -> list(request)
            is CheckoutRequest -> checkout(request)
            is HeartbeatRequest -> HeartbeatResponse(request.id)
            is CheckinBeginRequest -> checkinBegin(request)
            is CheckinCommitRequest -> checkinCommit(request)
            is ReleaseRequest -> release(request)
        }
    }

    private fun hello(req: HelloRequest): LinkResponse {
        if (req.v != LinkProtocol.VERSION_MAJOR) {
            throw LinkException(
                LinkErrorCodes.VERSION_MISMATCH,
                "Phone speaks PC Link v${LinkProtocol.VERSION_MAJOR}, PC sent v${req.v}. Update the older app.",
            )
        }
        require(req.hostId.isNotBlank() && req.hostId.length <= 128) { "hostId is required" }
        hostId = req.hostId
        hostName = req.hostName.trim().take(64).ifBlank { "PC" }
        return HelloResponse(
            id = req.id,
            v = LinkProtocol.VERSION_MAJOR,
            minor = LinkProtocol.VERSION_MINOR,
            deviceId = backend.deviceId,
            appVersion = backend.appVersion,
        )
    }

    private suspend fun list(req: ListRequest): LinkResponse {
        val projects = backend.listProjects()
        for (p in projects) {
            runCatching { recoverInterruptedCommits(p.folderName) }
            runCatching { pruneStaleStaging(p.folderName) }
        }
        // Re-read after a possible recovery so leases and page counts are current.
        val fresh = if (projects.isEmpty()) projects else backend.listProjects()
        return ListResponse(
            id = req.id,
            projects = fresh.map { p ->
                LinkProjectInfo(
                    projectId = p.projectId,
                    name = p.manifest.name,
                    pages = p.manifest.activePages().size,
                    path = backend.files.absolutePath(p.folderName),
                    lease = p.manifest.hostLease,
                    updatedAt = p.manifest.updatedAt,
                )
            },
        )
    }

    private suspend fun checkout(req: CheckoutRequest): LinkResponse {
        val project = requireProject(req.projectId)
        val path = backend.files.absolutePath(project.folderName)
            ?: throw LinkException(LinkErrorCodes.NO_PATH, "Scan folder has no filesystem path adb can reach")
        backend.quiesce(req.projectId)
        val myHostId = hostId!!
        val myHostName = hostName!!
        val lease = backend.transact(req.projectId) { current ->
            val existing = current.hostLease
            when {
                existing == null -> {
                    val newLease = HostLease(
                        hostId = myHostId,
                        hostName = myHostName,
                        leasedAt = backend.nowIso(),
                        baseManifestHash = ManifestHash.of(current),
                    )
                    ManifestTx(current.copy(hostLease = newLease), newLease)
                }
                existing.hostId == myHostId -> ManifestTx(null, existing)
                else -> throw LinkException(
                    LinkErrorCodes.LEASED_BY_OTHER,
                    "\"${current.name}\" is being edited on ${existing.hostName}",
                )
            }
        }
        val files = backend.files.listFiles(project.folderName)
            .filter { LinkPaths.isTransferable(it.rel) }
        return CheckoutResponse(
            id = req.id,
            path = path,
            manifestHash = lease.baseManifestHash,
            lease = lease,
            files = files,
        )
    }

    private suspend fun checkinBegin(req: CheckinBeginRequest): LinkResponse {
        val project = requireProject(req.projectId)
        val folder = project.folderName
        val files = req.files.map { it.copy(rel = LinkPaths.normalize(it.rel)) }
        require(files.isNotEmpty()) { "files must not be empty" }
        require(files.any { it.rel == LinkProtocol.MANIFEST_FILE }) { "check-in must include project.json" }
        require(files.all { it.sha256.length == 64 }) { "every file needs a SHA-256" }
        require(files.map { it.rel }.toSet().size == files.size) { "duplicate paths" }
        val allowed: (String) -> Boolean =
            if (req.fork != null) LinkPaths::isAllowedForFork else LinkPaths::isAllowedForCheckin
        files.firstOrNull { !allowed(it.rel) }?.let {
            throw IllegalArgumentException("PC may not write ${it.rel}")
        }
        if (req.fork != null) require(req.fork.name.isNotBlank()) { "fork name must not be blank" }

        runCatching { pruneStaleStaging(folder) }

        val resumable = req.token
            ?.takeIf { TOKEN_REGEX.matches(it) }
            ?.takeIf { readMeta(folder, it)?.projectId == req.projectId }
        val token = resumable ?: newToken()
        val meta = StagingMeta(
            projectId = req.projectId,
            baseManifestHash = req.baseManifestHash,
            files = files,
            fork = req.fork,
            createdAtMs = backend.nowEpochMs(),
        )
        backend.files.writeBytes(folder, "${stagingRel(token)}/${LinkProtocol.STAGING_META_FILE}", encodeMeta(meta))

        val filesRel = "${stagingRel(token)}/${LinkProtocol.STAGING_FILES_DIR}"
        val have = stagedIntact(folder, filesRel, files).map { it.rel }
        val stagingDir = backend.files.absolutePath(folder, filesRel)
            ?: throw LinkException(LinkErrorCodes.NO_PATH, "Staging dir has no filesystem path")
        return CheckinBeginResponse(id = req.id, token = token, stagingDir = stagingDir, have = have)
    }

    private suspend fun checkinCommit(req: CheckinCommitRequest): LinkResponse {
        require(TOKEN_REGEX.matches(req.token)) { "bad token" }
        val project = requireProject(req.projectId)
        val folder = project.folderName
        val meta = readMeta(folder, req.token)
            ?: throw LinkException(LinkErrorCodes.NOT_FOUND, "No staged check-in ${req.token}")
        require(meta.projectId == req.projectId) { "token belongs to another scan" }

        val filesRel = "${stagingRel(req.token)}/${LinkProtocol.STAGING_FILES_DIR}"
        val intact = stagedIntact(folder, filesRel, meta.files).map { it.rel }.toSet()
        val missing = meta.files.map { it.rel }.filter { it !in intact }
        if (missing.isNotEmpty()) {
            return CheckinCommitResponse(id = req.id, ok = false, missing = missing)
        }
        val stagedManifestBytes = backend.files.readBytes(folder, "$filesRel/${LinkProtocol.MANIFEST_FILE}")
            ?: throw LinkException(LinkErrorCodes.NOT_FOUND, "Staged project.json vanished")
        val stagedManifest = decodeManifest(stagedManifestBytes)

        return if (meta.fork != null) {
            val newId = commitFork(folder, req.token, meta, stagedManifest)
            CheckinCommitResponse(id = req.id, ok = true, projectId = newId)
        } else {
            val committed = commitInPlace(project, req.token, meta, stagedManifest)
            if (committed) {
                CheckinCommitResponse(id = req.id, ok = true, projectId = project.projectId)
            } else {
                CheckinCommitResponse(id = req.id, ok = false, conflict = true)
            }
        }
    }

    private suspend fun release(req: ReleaseRequest): LinkResponse {
        requireProject(req.projectId)
        val myHostId = hostId!!
        val released = backend.transact(req.projectId) { current ->
            val lease = current.hostLease
            when {
                lease == null -> ManifestTx(null, true)
                lease.hostId == myHostId -> ManifestTx(current.copy(hostLease = null), true)
                else -> ManifestTx(null, false)
            }
        }
        if (!released) throw LinkException(LinkErrorCodes.LEASED_BY_OTHER, "Lease belongs to another PC")
        return ReleaseResponse(req.id)
    }

    // ---- commit paths ----------------------------------------------------------------------

    /** Returns false (and changes nothing) when the phone's manifest moved on since checkout. */
    private suspend fun commitInPlace(
        project: PhoneProject,
        token: String,
        meta: StagingMeta,
        stagedManifest: ProjectManifest,
    ): Boolean {
        val folder = project.folderName
        val committed = backend.transact(project.projectId) { current ->
            if (ManifestHash.of(current) != meta.baseManifestHash) {
                return@transact ManifestTx(null, false)
            }
            writeJournal(folder, token, CommitJournal(project.projectId, folder, fork = false))
            moveStagedFiles(folder, token, meta, targetFolder = folder)
            ManifestTx(finalManifest(stagedManifest, current), true)
        }
        // Either way this staging dir is finished: committed, or superseded by a fork upload.
        backend.files.deleteTree(folder, stagingRel(token))
        if (committed) backend.afterCheckin(project.projectId)
        return committed
    }

    private suspend fun commitFork(
        folder: String,
        token: String,
        meta: StagingMeta,
        stagedManifest: ProjectManifest,
    ): String {
        val forkName = meta.fork!!.name
        val created = backend.createProject(forkName)
        writeJournal(folder, token, CommitJournal(created.projectId, created.folderName, fork = true))
        backend.transact(created.projectId) { current ->
            moveStagedFiles(folder, token, meta, targetFolder = created.folderName)
            ManifestTx(finalManifest(stagedManifest, current).copy(name = forkName), Unit)
        }
        backend.files.deleteTree(folder, stagingRel(token))
        backend.afterCheckin(created.projectId)
        return created.projectId
    }

    private fun moveStagedFiles(folder: String, token: String, meta: StagingMeta, targetFolder: String) {
        val filesRel = "${stagingRel(token)}/${LinkProtocol.STAGING_FILES_DIR}"
        // project.json is swapped last, by transact(); files already moved before a crash are skipped.
        val moves = meta.files.filter { it.rel != LinkProtocol.MANIFEST_FILE }.map { "$filesRel/${it.rel}" to it.rel }
        backend.files.moveAll(folder, moves, targetFolder)
    }

    /** The PC's manifest, re-keyed to the target scan, with the lease cleared. */
    private fun finalManifest(staged: ProjectManifest, target: ProjectManifest): ProjectManifest =
        staged.copy(
            projectId = target.projectId,
            createdAt = target.createdAt,
            hostLease = null,
        )

    /**
     * Completes commits that were cut between "journal written" and "staging deleted" (app killed,
     * phone rebooted). Safe to run repeatedly.
     */
    suspend fun recoverInterruptedCommits(folder: String) {
        for (token in backend.files.listDirs(folder, LinkProtocol.INCOMING_DIR)) {
            if (!TOKEN_REGEX.matches(token)) continue
            val journalBytes = backend.files.readBytes(folder, "${stagingRel(token)}/${LinkProtocol.STAGING_COMMIT_FILE}")
                ?: continue
            val journal = runCatching { json.decodeFromString(CommitJournal.serializer(), journalBytes.decodeToString()) }
                .getOrNull() ?: continue
            val meta = readMeta(folder, token) ?: continue
            // Reject tampered shared-storage journals/metadata pointing outside the expected scope.
            if (!LinkPaths.isSafeId(journal.targetProjectId) || !LinkPaths.isSafeId(journal.targetFolder)) {
                backend.files.deleteTree(folder, stagingRel(token))
                continue
            }
            if (!journal.fork && journal.targetFolder != folder) {
                backend.files.deleteTree(folder, stagingRel(token))
                continue
            }
            val allowed: (String) -> Boolean =
                if (journal.fork) LinkPaths::isAllowedForFork else LinkPaths::isAllowedForCheckin
            val metaValid = meta.files.all { f ->
                val norm = runCatching { LinkPaths.normalize(f.rel) }.getOrNull()
                norm != null && norm == f.rel && allowed(norm)
            }
            if (!metaValid) {
                backend.files.deleteTree(folder, stagingRel(token))
                continue
            }
            val manifestRel = "${stagingRel(token)}/${LinkProtocol.STAGING_FILES_DIR}/${LinkProtocol.MANIFEST_FILE}"
            val stagedBytes = backend.files.readBytes(folder, manifestRel)
            if (stagedBytes != null) {
                val staged = decodeManifest(stagedBytes)
                backend.transact(journal.targetProjectId) { current ->
                    moveStagedFiles(folder, token, meta, journal.targetFolder)
                    val m = finalManifest(staged, current)
                    ManifestTx(if (journal.fork) m.copy(name = meta.fork?.name ?: m.name) else m, Unit)
                }
            }
            backend.files.deleteTree(folder, stagingRel(token))
            backend.afterCheckin(journal.targetProjectId)
        }
    }

    /** Deletes abandoned (never committed) staging dirs older than 7 days. */
    fun pruneStaleStaging(folder: String) {
        val now = backend.nowEpochMs()
        for (token in backend.files.listDirs(folder, LinkProtocol.INCOMING_DIR)) {
            if (!TOKEN_REGEX.matches(token)) continue
            val hasJournal = backend.files.size(folder, "${stagingRel(token)}/${LinkProtocol.STAGING_COMMIT_FILE}") >= 0
            if (hasJournal) continue
            val meta = readMeta(folder, token)
            val created = meta?.createdAtMs ?: 0L
            if (now - created > LinkProtocol.STAGING_MAX_AGE_MS) {
                backend.files.deleteTree(folder, stagingRel(token))
            }
        }
    }

    // ---- helpers ---------------------------------------------------------------------------

    private suspend fun requireProject(projectId: String): PhoneProject =
        backend.findProject(projectId)
            ?: throw LinkException(LinkErrorCodes.NOT_FOUND, "No scan with id $projectId")

    /**
     * The [files] already staged intact: right size (one listing) and right SHA-256 (hashed in one
     * batch, only for files whose size matches).
     */
    private fun stagedIntact(folder: String, filesRel: String, files: List<LinkFile>): List<LinkFile> {
        val sizes = backend.files.sizes(folder, filesRel)
        val sized = files.filter { sizes["$filesRel/${it.rel}"] == it.size }
        val hashes = backend.files.sha256All(folder, sized.map { "$filesRel/${it.rel}" })
        return sized.filter { hashes["$filesRel/${it.rel}"] == it.sha256 }
    }

    private fun readMeta(folder: String, token: String): StagingMeta? {
        val bytes = backend.files.readBytes(folder, "${stagingRel(token)}/${LinkProtocol.STAGING_META_FILE}")
            ?: return null
        return runCatching { json.decodeFromString(StagingMeta.serializer(), bytes.decodeToString()) }.getOrNull()
    }

    private fun writeJournal(folder: String, token: String, journal: CommitJournal) {
        backend.files.writeBytes(
            folder,
            "${stagingRel(token)}/${LinkProtocol.STAGING_COMMIT_FILE}",
            json.encodeToString(CommitJournal.serializer(), journal).toByteArray(),
        )
    }

    private fun encodeMeta(meta: StagingMeta): ByteArray =
        json.encodeToString(StagingMeta.serializer(), meta).toByteArray()

    private fun decodeManifest(bytes: ByteArray): ProjectManifest =
        json.decodeFromString(ProjectManifest.serializer(), bytes.decodeToString())

    companion object {
        private const val MAX_LINE_CHARS = 4 * 1024 * 1024
        private val TOKEN_REGEX = Regex("^[0-9a-f]{16,64}$")
        private val random = SecureRandom()
        private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

        fun stagingRel(token: String) = "${LinkProtocol.INCOMING_DIR}/$token"

        fun newToken(): String {
            val bytes = ByteArray(12)
            random.nextBytes(bytes)
            return bytes.joinToString("") { "%02x".format(it) }
        }
    }
}
