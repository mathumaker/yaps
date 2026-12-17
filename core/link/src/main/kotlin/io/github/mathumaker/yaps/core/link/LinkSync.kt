package io.github.mathumaker.yaps.core.link

import io.github.mathumaker.yaps.core.model.ProjectManifest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/** Bulk file transfer between the PC and the phone (`adb pull` / `adb push`, or a fake in tests). */
interface DeviceFileTransfer {
    /** Copies one phone file to [local], overwriting it. Throws [IOException] when the device is gone. */
    fun pull(remotePath: String, local: File)

    /** Copies [local] to the phone path [remotePath] (parent dirs are created). */
    fun push(local: File, remotePath: String)

    /** Number of files under the phone dir [remoteDir] (0 when it is gone), or null when unknown. */
    fun countFiles(remoteDir: String): Int? = null
}

@Serializable
enum class WorkingCopyPhase { CHECKING_OUT, CHECKED_OUT, CHECKED_IN }

@Serializable
data class WorkingCopyState(
    val projectId: String,
    val name: String,
    val deviceId: String,
    val phonePath: String,
    val baseManifestHash: String,
    val hostId: String,
    val phase: WorkingCopyPhase,
    val checkinToken: String? = null,
    val forkToken: String? = null,
    val sourceKind: String = SOURCE_PHONE,
    val usbVolumeSerial: String? = null,
    val usbFolderName: String? = null,
    val usbLabel: String? = null,
) {
    companion object {
        const val SOURCE_PHONE = "PHONE"
        const val SOURCE_USB = "USB"
    }
}

/**
 * The PC copy of a scan: `<workRoot>/<projectId>/` holds the same layout as the phone folder
 * (`project.json`, `source/`, `processed/`, `output/`) plus `.yaps_link/state.json`.
 * Every PC edit is saved straight into it, so a crash or unplug loses nothing.
 */
class WorkingCopy(val dir: File) {
    private val stateFile get() = File(dir, "$META_DIR/state.json")

    val projectId: String get() = dir.name

    fun readState(): WorkingCopyState? =
        stateFile.takeIf { it.isFile }?.let {
            runCatching { json.decodeFromString(WorkingCopyState.serializer(), it.readText()) }.getOrNull()
        }

    fun writeState(state: WorkingCopyState) {
        stateFile.parentFile.mkdirs()
        val tmp = File(stateFile.parentFile, "state.json.tmp")
        tmp.writeText(json.encodeToString(WorkingCopyState.serializer(), state))
        Files.move(tmp.toPath(), stateFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
    }

    fun readManifest(): ProjectManifest? =
        File(dir, LinkProtocol.MANIFEST_FILE).takeIf { it.isFile }?.let {
            runCatching { json.decodeFromString(ProjectManifest.serializer(), it.readText()) }.getOrNull()
        }

    fun file(rel: String): File = File(dir, LinkPaths.normalize(rel))

    fun writeManifest(manifest: ProjectManifest) {
        val target = File(dir, LinkProtocol.MANIFEST_FILE)
        val tmp = File(dir, LinkProtocol.MANIFEST_FILE + ".tmp")
        tmp.writeText(json.encodeToString(ProjectManifest.serializer(), manifest))
        Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
    }

    /** Files that go back to the phone. With [includeSource] (a fork) the scan is complete. */
    fun checkinFiles(includeSource: Boolean): List<LinkFile> {
        val allowed: (String) -> Boolean =
            if (includeSource) LinkPaths::isAllowedForFork else LinkPaths::isAllowedForCheckin
        return dir.walkTopDown()
            .onEnter {
                !Files.isSymbolicLink(it.toPath()) &&
                    (it == dir || it.relativeTo(dir).invariantSeparatorsPath.substringBefore('/') != META_DIR)
            }
            .filter { it.isFile && !Files.isSymbolicLink(it.toPath()) }
            .map { it.relativeTo(dir).invariantSeparatorsPath to it }
            .filter { (rel, _) -> LinkPaths.isTransferable(rel) && !rel.endsWith(PART_SUFFIX) && allowed(rel) }
            .map { (rel, f) -> LinkFile(rel, f.length(), f.inputStream().use { Sha256.hex(it) }) }
            .sortedBy { it.rel }
            .toList()
    }

    /** Removes everything a fresh checkout replaces, keeping `source/` (immutable on the phone). */
    fun clearForFreshCheckout() {
        dir.listFiles()?.forEach { child ->
            if (child.name != LinkProtocol.SOURCE_DIR && child.name != META_DIR) child.deleteRecursively()
        }
    }

    companion object {
        const val META_DIR = ".yaps_link"
        const val PART_SUFFIX = ".part"
        internal val json = Json { ignoreUnknownKeys = true; encodeDefaults = true; prettyPrint = true }
    }
}

data class SyncProgress(
    val label: String,
    val filesDone: Int,
    val filesTotal: Int,
    val bytesDone: Long,
    val bytesTotal: Long,
)

sealed interface CheckinResult {
    /** The phone scan now holds the PC's edits and is unlocked. */
    data class Committed(val projectId: String) : CheckinResult

    /** The phone copy had changed: the PC copy was saved as a NEW scan; the original is untouched. */
    data class Forked(val newProjectId: String, val name: String) : CheckinResult
}

/**
 * Checkout / check-in orchestration on the PC. Every step can be cut (cable pulled, app killed)
 * and simply re-run: pulls skip files already complete (size check), pushes skip files the phone
 * already staged intact (size + SHA-256), and the commit is atomic on the phone side.
 */
class LinkSync(
    private val client: PcLinkClient,
    private val transfer: DeviceFileTransfer,
    private val workRoot: File,
    private val hostId: String,
) {
    fun workingCopy(projectId: String): WorkingCopy =
        WorkingCopy(LinkPaths.resolveSafeChild(workRoot, projectId, "projectId"))

    /**
     * Leases the scan and copies what [CheckoutPlan] says the PC needs (all but the page renders).
     * A cut anywhere leaves the copy CHECKING_OUT; running checkout again resumes: it re-reads the
     * phone's project.json and pulls only the files that are not complete yet.
     */
    suspend fun checkout(
        projectId: String,
        progress: (SyncProgress) -> Unit = {},
    ): WorkingCopy = withContext(Dispatchers.IO) {
        val deviceId = client.hello?.deviceId ?: throw IllegalStateException("HELLO first")
        val reply = client.checkout(projectId)
        val wc = workingCopy(projectId)
        wc.dir.mkdirs()
        val prior = wc.readState()
        val sameLease = prior != null && prior.deviceId == deviceId &&
            prior.baseManifestHash == reply.manifestHash && prior.hostId == hostId

        if (sameLease && prior!!.phase == WorkingCopyPhase.CHECKED_OUT) {
            // Already ours and complete: never clobber PC edits with the phone's older files.
            return@withContext wc
        }
        if (!sameLease || prior!!.phase != WorkingCopyPhase.CHECKING_OUT) {
            wc.clearForFreshCheckout()
        }
        val name = projectNameHint(projectId)
        wc.writeState(
            WorkingCopyState(
                projectId = projectId,
                name = name,
                deviceId = deviceId,
                phonePath = reply.path,
                baseManifestHash = reply.manifestHash,
                hostId = hostId,
                phase = WorkingCopyPhase.CHECKING_OUT,
            ),
        )

        val listed = reply.files.filter { LinkPaths.isTransferable(it.rel) }
        // project.json first (always fresh: a resumed copy may hold our prepared version), to
        // know which masks the pages use.
        val manifestEntry = listed.firstOrNull { LinkPaths.normalize(it.rel) == LinkProtocol.MANIFEST_FILE }
        manifestEntry?.let { f ->
            pullOne(reply.path, wc, LinkProtocol.MANIFEST_FILE, f.size)
        }
        val phoneManifest = wc.readManifest()
        val files = listed.filter { it !== manifestEntry && CheckoutPlan.shouldPull(it.rel, phoneManifest) }
        val bytesTotal = files.sumOf { it.size }
        var bytesDone = 0L
        files.forEachIndexed { i, f ->
            val rel = LinkPaths.normalize(f.rel)
            val local = wc.file(rel)
            if (!(local.isFile && local.length() == f.size)) {
                progress(SyncProgress("Copying $rel", i, files.size, bytesDone, bytesTotal))
                pullOne(reply.path, wc, rel, f.size)
            }
            bytesDone += f.size
        }
        progress(SyncProgress("Copied", files.size, files.size, bytesTotal, bytesTotal))
        // Renders from an earlier checkout of this scan are dropped: they may not match the phone's
        // current edits, and the manifest below no longer points at them.
        val pulled = files.map { LinkPaths.normalize(it.rel) }.toSet()
        wc.file(LinkProtocol.PROCESSED_DIR).walkBottomUp().forEach { f ->
            val rel = f.relativeTo(wc.dir).invariantSeparatorsPath
            if (f.isFile && rel !in pulled) f.delete()
        }
        if (phoneManifest != null) {
            wc.writeManifest(
                CheckoutPlan.prepareManifest(phoneManifest) { rel ->
                    runCatching { wc.file(LinkPaths.normalize(rel)).isFile }.getOrDefault(false)
                },
            )
        }
        val manifest = wc.readManifest()
        wc.writeState(wc.readState()!!.copy(phase = WorkingCopyPhase.CHECKED_OUT, name = manifest?.name ?: name))
        wc
    }

    private fun pullOne(phonePath: String, wc: WorkingCopy, rel: String, size: Long) {
        val local = wc.file(rel)
        local.parentFile.mkdirs()
        val part = File(local.parentFile, local.name + WorkingCopy.PART_SUFFIX)
        part.delete()
        transfer.pull("$phonePath/$rel", part)
        if (part.length() != size) {
            part.delete()
            throw IOException("Incomplete copy of $rel (${part.length()} of $size bytes)")
        }
        Files.move(part.toPath(), local.toPath(), StandardCopyOption.REPLACE_EXISTING)
    }

    suspend fun checkin(
        wc: WorkingCopy,
        progress: (SyncProgress) -> Unit = {},
    ): CheckinResult = withContext(Dispatchers.IO) {
        val state = wc.readState() ?: throw IllegalStateException("${wc.dir} is not a checked-out scan")
        check(state.phase == WorkingCopyPhase.CHECKED_OUT) { "Scan is not checked out (${state.phase})" }

        val inPlace = pushAndCommit(
            state = state,
            files = wc.checkinFiles(includeSource = false),
            wc = wc,
            token = state.checkinToken,
            fork = null,
            saveToken = { t -> wc.writeState(wc.readState()!!.copy(checkinToken = t)) },
            progress = progress,
        )
        if (inPlace.ok) {
            wc.writeState(wc.readState()!!.copy(phase = WorkingCopyPhase.CHECKED_IN, checkinToken = null, forkToken = null))
            return@withContext CheckinResult.Committed(state.projectId)
        }
        check(inPlace.conflict) { "Check-in failed: phone still misses ${inPlace.missing}" }

        // The phone copy was edited after checkout: keep both. Upload ours as a new scan.
        val forkName = "${wc.readManifest()?.name ?: state.name} (PC)"
        val forked = pushAndCommit(
            state = state,
            files = wc.checkinFiles(includeSource = true),
            wc = wc,
            token = wc.readState()!!.forkToken,
            fork = ForkRequest(forkName),
            saveToken = { t -> wc.writeState(wc.readState()!!.copy(forkToken = t)) },
            progress = progress,
        )
        check(forked.ok) { "Saving as a new scan failed: phone still misses ${forked.missing}" }
        // Drop our lease on the original if we still hold it (the user may already have taken it back).
        runCatching { client.release(state.projectId) }
        wc.writeState(wc.readState()!!.copy(phase = WorkingCopyPhase.CHECKED_IN, checkinToken = null, forkToken = null))
        CheckinResult.Forked(forked.projectId ?: "", forkName)
    }

    /** Abandons the PC copy's changes and unlocks the phone scan. */
    suspend fun release(wc: WorkingCopy) {
        val state = wc.readState()
        client.release(wc.projectId)
        if (state != null) wc.writeState(state.copy(phase = WorkingCopyPhase.CHECKED_IN, checkinToken = null, forkToken = null))
    }

    private suspend fun pushAndCommit(
        state: WorkingCopyState,
        files: List<LinkFile>,
        wc: WorkingCopy,
        token: String?,
        fork: ForkRequest?,
        saveToken: (String) -> Unit,
        progress: (SyncProgress) -> Unit,
    ): CheckinCommitResponse {
        val begin = client.checkinBegin(state.projectId, files, state.baseManifestHash, token, fork)
        saveToken(begin.token)
        val have = begin.have.toSet()
        pushFiles(wc, begin.stagingDir, files.filter { it.rel !in have }, progress)
        // The phone now checks and moves every file into the scan, which takes a while for a big
        // scan on an SD card: count what is still staged to show how far it got.
        var commit = commitWithProgress(state.projectId, begin.token, begin.stagingDir, files.size, progress)
        var retries = 0
        while (!commit.ok && !commit.conflict && commit.missing.isNotEmpty() && retries < 2) {
            val missing = commit.missing.toSet()
            pushFiles(wc, begin.stagingDir, files.filter { it.rel in missing }, progress)
            commit = commitWithProgress(state.projectId, begin.token, begin.stagingDir, files.size, progress)
            retries++
        }
        return commit
    }

    /**
     * Commits while polling the staging dir: [SyncProgress.filesDone] = files the phone has moved
     * into the scan so far ([PHONE_SAVING]; 0 while it is still checking them).
     */
    private suspend fun commitWithProgress(
        projectId: String,
        token: String,
        stagingDir: String,
        total: Int,
        progress: (SyncProgress) -> Unit,
    ): CheckinCommitResponse = coroutineScope {
        progress(SyncProgress(PHONE_SAVING, 0, total, 0, 0))
        val poller = launch(Dispatchers.IO) {
            while (isActive) {
                delay(COMMIT_POLL_MS)
                val left = runCatching { transfer.countFiles(stagingDir) }.getOrNull() ?: continue
                val moved = (total - left).coerceIn(0, total)
                progress(SyncProgress(PHONE_SAVING, moved, total, 0, 0))
            }
        }
        try {
            client.checkinCommit(projectId, token).also { r ->
                if (r.ok) progress(SyncProgress(PHONE_SAVING, total, total, 0, 0))
            }
        } finally {
            poller.cancel()
        }
    }

    private fun pushFiles(wc: WorkingCopy, stagingDir: String, files: List<LinkFile>, progress: (SyncProgress) -> Unit) {
        val total = files.sumOf { it.size }
        var done = 0L
        files.forEachIndexed { i, f ->
            progress(SyncProgress("Sending ${f.rel}", i, files.size, done, total))
            transfer.push(wc.file(f.rel), "$stagingDir/${f.rel}")
            done += f.size
        }
        progress(SyncProgress("Sent", files.size, files.size, total, total))
    }

    companion object {
        /** [SyncProgress.label] while the phone commits a check-in (no byte progress). */
        const val PHONE_SAVING = "the phone is saving the scan"
        private const val COMMIT_POLL_MS = 700L
    }

    private var nameHints: Map<String, String> = emptyMap()

    /** Optional: names from the last LIST, used before project.json has been copied. */
    fun rememberNames(projects: List<LinkProjectInfo>) {
        nameHints = projects.associate { it.projectId to it.name }
    }

    private fun projectNameHint(projectId: String) = nameHints[projectId] ?: projectId
}
