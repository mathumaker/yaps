package io.github.mathumaker.yaps.desktop

import io.github.mathumaker.yaps.core.link.CheckinResult
import io.github.mathumaker.yaps.core.link.CheckoutPlan
import io.github.mathumaker.yaps.core.link.DeviceFileTransfer
import io.github.mathumaker.yaps.core.link.FileSystemScanEndpoint
import io.github.mathumaker.yaps.core.link.ForkRequest
import io.github.mathumaker.yaps.core.link.LinkDisconnectedException
import io.github.mathumaker.yaps.core.link.LinkErrorCodes
import io.github.mathumaker.yaps.core.link.LinkException
import io.github.mathumaker.yaps.core.link.LinkFile
import io.github.mathumaker.yaps.core.link.LinkPaths
import io.github.mathumaker.yaps.core.link.LinkProjectInfo
import io.github.mathumaker.yaps.core.link.LinkProtocol
import io.github.mathumaker.yaps.core.link.LinkSync
import io.github.mathumaker.yaps.core.link.ManifestHash
import io.github.mathumaker.yaps.core.link.PcLinkClient
import io.github.mathumaker.yaps.core.link.ScanSyncEngine
import io.github.mathumaker.yaps.core.link.ScanSyncPaths
import io.github.mathumaker.yaps.core.link.Sha256
import io.github.mathumaker.yaps.core.link.SyncProgress
import io.github.mathumaker.yaps.core.link.TransferMode
import io.github.mathumaker.yaps.core.link.TransferProgress
import io.github.mathumaker.yaps.core.link.WorkingCopy
import io.github.mathumaker.yaps.core.link.WorkingCopyPhase
import io.github.mathumaker.yaps.core.link.WorkingCopyState
import io.github.mathumaker.yaps.core.model.HostLease
import io.github.mathumaker.yaps.core.model.ProjectManifest
import io.github.mathumaker.yaps.core.model.ProjectSummary
import io.github.mathumaker.yaps.core.model.maskFiles
import io.github.mathumaker.yaps.desktop.adb.Adb
import io.github.mathumaker.yaps.desktop.adb.AdbDevice
import io.github.mathumaker.yaps.desktop.adb.AdbDeviceTransfer
import io.github.mathumaker.yaps.desktop.adb.AdbLinkConnector
import io.github.mathumaker.yaps.desktop.engine.DesktopPipeline
import io.github.mathumaker.yaps.desktop.engine.ProcessOptions
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.time.Instant
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.UUID

/** How the PC reaches phones. [AdbPhoneBridge] in the app; a fake in tests. */
interface PhoneBridge {
    fun devices(): List<AdbDevice>
    suspend fun connect(serial: String, hostId: String, hostName: String): PcLinkClient
    fun transfer(serial: String): DeviceFileTransfer
    suspend fun deleteProjectFolder(serial: String, remotePath: String): Boolean = false
}

class AdbPhoneBridge(val adb: Adb) : PhoneBridge {
    private val connector = AdbLinkConnector(adb)
    override fun devices() = adb.devices()
    override suspend fun connect(serial: String, hostId: String, hostName: String) =
        connector.connect(serial, hostId, hostName)

    override fun transfer(serial: String): DeviceFileTransfer = AdbDeviceTransfer(adb, serial)

    override suspend fun deleteProjectFolder(serial: String, remotePath: String): Boolean {
        val clean = remotePath.trim()
        val segments = clean.split('/').filter { it.isNotEmpty() }
        val allowedRoot = clean.startsWith("/sdcard/") || clean.startsWith("/storage/")
        val minDepth = if (clean.startsWith("/storage/")) 4 else 3
        if (!allowedRoot || segments.size < minDepth || clean.contains('\u0000') ||
            segments.any { it == "." || it == ".." } || segments.last().startsWith("-")
        ) {
            return false
        }
        val quoted = "'" + clean.replace("'", """'\''""") + "'"
        val r = adb.onDevice(serial, "shell", "rm -rf -- $quoted && [ ! -e $quoted ]")
        return r.ok
    }
}

sealed interface ConnectionState {
    data object NoPhone : ConnectionState
    data class Connecting(val serial: String) : ConnectionState
    data class Connected(val serial: String, val deviceId: String, val appVersion: String) : ConnectionState
    data class Failed(val serial: String, val message: String) : ConnectionState
}

enum class ActiveDesktopSource {
    PHONE,
    USB,
}

enum class RowStatus {
    /** On the phone (or USB pendrive), nobody editing it. */
    ON_PHONE,

    /** Leased by this PC; copy not complete yet (copy was cut or never started). */
    COPYING,

    /** Leased by this PC and fully copied: edit it here, then send it back. */
    ON_THIS_PC,

    /** This PC still has edits, but the phone/USB user took the scan back. Sending creates a new scan. */
    TAKEN_BACK,

    /** Another PC holds the lease. */
    LEASED_ELSEWHERE,
}

data class ProjectRow(
    val projectId: String,
    val name: String,
    val pages: Int,
    val status: RowStatus,
    val leaseHostName: String? = null,
    val localDir: File? = null,
    val sourceKind: String = WorkingCopyState.SOURCE_PHONE,
    val folderName: String? = null,
)

data class BusyOp(val projectId: String, val label: String, val fraction: Float?)

/** A scan copy on this PC that closing YAPS must send back or discard. */
data class HeldCopy(
    val projectId: String,
    val name: String,
    val sendable: Boolean,
    val takenBack: Boolean,
    val sourceKind: String = WorkingCopyState.SOURCE_PHONE,
    val sourceLabel: String = "Phone",
    val usbVolumeSerial: String? = null,
)

data class LogLine(val time: String, val text: String, val isError: Boolean)

data class DesktopState(
    val adbPath: String?,
    val hostName: String,
    val devices: List<AdbDevice> = emptyList(),
    val selectedSerial: String? = null,
    val connection: ConnectionState = ConnectionState.NoPhone,
    val activeSource: ActiveDesktopSource = ActiveDesktopSource.PHONE,
    val usbDrives: List<UsbDriveInfo> = emptyList(),
    val selectedUsbSerial: String? = null,
    val usbScansRootPath: String? = null,
    val usbNeedsFolderSetup: Boolean = false,
    val projects: List<ProjectRow> = emptyList(),
    /** Card data per projectId (thumbnail, size, counts), filled in after the list arrives. */
    val summaries: Map<String, ProjectSummary> = emptyMap(),
    val refreshing: Boolean = false,
    val busy: BusyOp? = null,
    val log: List<LogLine> = emptyList(),
) {
    val connected: ConnectionState.Connected? get() = connection as? ConnectionState.Connected
    val selectedUsbDrive: UsbDriveInfo? get() = usbDrives.firstOrNull { it.volumeSerial == selectedUsbSerial }
    val isUsbReady: Boolean get() = selectedUsbDrive != null && usbScansRootPath != null && !usbNeedsFolderSetup
}

/**
 * The PC Link state machine behind the window (and the CLI): device polling, connect + HELLO,
 * heartbeats, checkout / check-in / release through [LinkSync], and USB pendrive workflows
 * via [FileSystemScanEndpoint] + [ScanSyncEngine]. One transfer at a time.
 *
 * Unplug at any step is a normal event: the operation fails with a friendly message, the working
 * copy keeps what it has, and pressing the same button after replug resumes.
 */
class LinkController(
    private val bridge: PhoneBridge?,
    private val env: DesktopEnvironment,
    adbPath: String?,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    private val pollIntervalMs: Long = 2_000L,
    private val heartbeatIntervalMs: Long = 5_000L,
    /** Pull thumbnails / sizes of phone & USB scans for the list (off in tests that count transfers). */
    private val fetchPreviews: Boolean = true,
    private val pipelineFactory: () -> DesktopPipeline = {
        DesktopPipeline(File(env.home, "engine"), { id ->
            runCatching { io.github.mathumaker.yaps.core.link.LinkPaths.resolveSafeChild(env.workRoot, id, "projectId") }
                .getOrNull()?.takeIf { it.isDirectory }
        })
    },
    private val usbDriveDetector: UsbDriveDetector = WindowsUsbDriveDetector,
) {
    private val pipeline by lazy(pipelineFactory)
    private val previews = ScanPreviews(File(env.home, "previews"))
    private val usbRootStore = UsbRootStore(File(env.home, "usb_roots.json"))
    private val scanSyncEngine = ScanSyncEngine()
    private var previewJob: Job? = null

    private val _state = MutableStateFlow(DesktopState(adbPath = adbPath, hostName = env.hostName))
    val state: StateFlow<DesktopState> = _state.asStateFlow()

    private val opMutex = Mutex()
    private var client: PcLinkClient? = null
    private var sync: LinkSync? = null
    private var heartbeatJob: Job? = null
    private var pollJob: Job? = null
    private var readyLastPoll: Set<String> = emptySet()
    private var userExplicitSource: ActiveDesktopSource? = null
    private var lastPhoneProjects: List<LinkProjectInfo> = emptyList()

    /** Set when a live connection dropped while the phone may still be plugged in. */
    @Volatile
    private var reconnectWanted = false

    fun start() {
        cleanLeftovers()
        showLocalRows()
        if (bridge == null) {
            log("adb.exe was not found. Install Android platform-tools or set YAPS_ADB.", error = true)
        }
        if (pollJob != null) return
        pollJob = scope.launch {
            while (isActive) {
                pollDevices()
                delay(pollIntervalMs)
            }
        }
    }

    fun close() {
        scope.cancel()
        runCatching { client?.close() }
    }

    // ---- devices, USB drives & source switching --------------------------------------------

    suspend fun pollDevices() {
        if (bridge != null) {
            val devices = try {
                bridge.devices()
            } catch (e: IOException) {
                log("adb: ${e.message}", error = true)
                emptyList()
            }
            _state.update { it.copy(devices = devices) }
            val ready = devices.filter { it.isReady }.map { it.serial }.toSet()
            val newlyReady = ready - readyLastPoll
            readyLastPoll = ready

            val st = _state.value
            val selected = st.selectedSerial
            when {
                selected == null -> ready.singleOrNull()?.let { selectDevice(it) }
                selected !in ready && client != null -> {
                    dropConnection()
                    _state.update { it.copy(connection = ConnectionState.NoPhone) }
                    if (_state.value.activeSource == ActiveDesktopSource.PHONE) {
                        showLocalRows()
                    }
                    log("Phone unplugged. Your PC copies are safe; plug it in again to continue.")
                }
                selected in ready && client == null && (selected in newlyReady || reconnectWanted) -> connect(selected)
            }
        }
        pollUsbDrives()
    }

    private suspend fun pollUsbDrives() {
        val drives = runCatching { withContext(Dispatchers.IO) { usbDriveDetector.listDrives() } }
            .getOrDefault(emptyList())
        val prev = _state.value
        val prevSerial = prev.selectedUsbSerial
        val prevRoot = prev.usbScansRootPath
        val prevDrives = prev.usbDrives

        val nextSerial = when {
            prevSerial != null && drives.any { it.volumeSerial == prevSerial } -> prevSerial
            else -> drives.firstOrNull()?.volumeSerial
        }
        val nextDrive = drives.firstOrNull { it.volumeSerial == nextSerial }
        val resolvedRoot = nextDrive?.let { d ->
            withContext(Dispatchers.IO) { usbRootStore.resolveScansRoot(d) }
        }
        val nextRootPath = resolvedRoot?.absolutePath
        val nextNeedsSetup = nextDrive != null && resolvedRoot == null

        val noPhone = prev.connection !is ConnectionState.Connected &&
            prev.connection !is ConnectionState.Connecting &&
            prev.devices.none { it.isReady } &&
            client == null
        val shouldAutoSelectUsb = prev.activeSource == ActiveDesktopSource.PHONE &&
            noPhone &&
            userExplicitSource != ActiveDesktopSource.PHONE &&
            prev.busy == null &&
            nextDrive != null &&
            resolvedRoot != null

        val nextSource = if (shouldAutoSelectUsb) ActiveDesktopSource.USB else prev.activeSource
        val switchedToUsb = prev.activeSource != ActiveDesktopSource.USB && nextSource == ActiveDesktopSource.USB
        val usbChanged = prevDrives != drives || prevSerial != nextSerial || prevRoot != nextRootPath ||
            prev.usbNeedsFolderSetup != nextNeedsSetup

        _state.update {
            it.copy(
                activeSource = nextSource,
                usbDrives = drives,
                selectedUsbSerial = nextSerial,
                usbScansRootPath = nextRootPath,
                usbNeedsFolderSetup = nextNeedsSetup,
            )
        }

        if ((switchedToUsb || (nextSource == ActiveDesktopSource.USB && usbChanged)) && prev.busy == null) {
            if (opMutex.tryLock()) {
                try {
                    refreshUsbLocked()
                } finally {
                    opMutex.unlock()
                }
            }
        }
    }

    fun selectSource(source: ActiveDesktopSource): Job {
        userExplicitSource = source
        _state.update { it.copy(activeSource = source) }
        return refreshSoon()
    }

    fun selectUsbDrive(volumeSerial: String): Job {
        userExplicitSource = ActiveDesktopSource.USB
        val drive = _state.value.usbDrives.firstOrNull { it.volumeSerial == volumeSerial }
        val resolved = drive?.let { usbRootStore.resolveScansRoot(it) }
        _state.update {
            it.copy(
                activeSource = ActiveDesktopSource.USB,
                selectedUsbSerial = volumeSerial,
                usbScansRootPath = resolved?.absolutePath,
                usbNeedsFolderSetup = drive != null && resolved == null,
            )
        }
        return refreshSoon()
    }

    fun createDefaultYapsFolderOnUsb(): Job = scope.launch {
        val drive = _state.value.selectedUsbDrive ?: return@launch
        val created = try {
            withContext(Dispatchers.IO) { usbRootStore.createDefaultYapsFolder(drive) }
        } catch (e: Exception) {
            log("Could not create YAPS folder: ${e.message}", error = true)
            return@launch
        }
        userExplicitSource = ActiveDesktopSource.USB
        _state.update {
            it.copy(
                activeSource = ActiveDesktopSource.USB,
                usbScansRootPath = created.absolutePath,
                usbNeedsFolderSetup = false,
            )
        }
        log("Created YAPS folder on ${drive.displayName}")
        refresh()
    }

    fun setUsbScansFolder(chosenDir: File): Job = scope.launch {
        val drive = _state.value.selectedUsbDrive ?: return@launch
        val saved = withContext(Dispatchers.IO) { usbRootStore.saveChosenFolder(drive, chosenDir) }
        if (saved == null) {
            log("Choose a folder on ${drive.displayName}.", error = true)
            return@launch
        }
        userExplicitSource = ActiveDesktopSource.USB
        _state.update {
            it.copy(
                activeSource = ActiveDesktopSource.USB,
                usbScansRootPath = saved.absolutePath,
                usbNeedsFolderSetup = false,
            )
        }
        log("Using ${saved.absolutePath} on ${drive.displayName}")
        refresh()
    }

    fun selectDevice(serial: String) {
        if (_state.value.selectedSerial == serial && client != null) {
            if (_state.value.activeSource != ActiveDesktopSource.PHONE) {
                selectSource(ActiveDesktopSource.PHONE)
            }
            return
        }
        _state.update { it.copy(selectedSerial = serial) }
        scope.launch { connect(serial) }
    }

    suspend fun connect(serial: String) {
        val bridge = bridge ?: return
        if (!opMutex.tryLock()) return
        try {
            dropConnection()
            reconnectWanted = false
            val onPhoneView = _state.value.activeSource == ActiveDesktopSource.PHONE
            _state.update {
                it.copy(
                    selectedSerial = serial,
                    connection = ConnectionState.Connecting(serial),
                    projects = if (onPhoneView) emptyList() else it.projects,
                )
            }
            val c = try {
                bridge.connect(serial, env.hostId, env.hostName)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val msg = friendly(e)
                _state.update { it.copy(connection = ConnectionState.Failed(serial, msg)) }
                if (_state.value.activeSource == ActiveDesktopSource.PHONE) showLocalRows()
                log(msg, error = true)
                return
            }
            val hello = c.hello!!
            client = c
            sync = LinkSync(c, bridge.transfer(serial), env.workRoot, env.hostId)
            _state.update {
                it.copy(connection = ConnectionState.Connected(serial, hello.deviceId, hello.appVersion))
            }
            log("Connected to ${deviceLabel(serial)} (YAPS ${hello.appVersion})")
            refreshLocked()
            startHeartbeat(c)
        } finally {
            opMutex.unlock()
        }
    }

    private fun startHeartbeat(c: PcLinkClient) {
        heartbeatJob?.cancel()
        heartbeatJob = scope.launch {
            while (isActive) {
                delay(heartbeatIntervalMs)
                try {
                    c.heartbeat()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (client === c) onConnectionLost(e)
                    return@launch
                }
            }
        }
    }

    private fun dropConnection() {
        heartbeatJob?.cancel()
        heartbeatJob = null
        runCatching { client?.close() }
        client = null
        sync = null
    }

    private fun onConnectionLost(e: Exception) {
        val serial = _state.value.selectedSerial ?: return
        dropConnection()
        val msg = "Lost the connection to the phone (${e.message}). Nothing is lost; plug in again and retry."
        _state.update { it.copy(connection = ConnectionState.Failed(serial, msg)) }
        if (_state.value.activeSource == ActiveDesktopSource.PHONE) {
            showLocalRows()
        }
        // Let the next poll reconnect when the phone is (still) there.
        reconnectWanted = true
        log(msg, error = true)
    }

    // ---- projects --------------------------------------------------------------------------

    suspend fun refresh() = opMutex.withLock { refreshLocked() }

    /** Re-reads the scan list (e.g. after the editor changed a PC copy's page count). */
    fun refreshSoon(): Job = scope.launch { refresh() }

    private suspend fun refreshLocked() {
        if (_state.value.activeSource == ActiveDesktopSource.USB) {
            refreshUsbLocked()
            return
        }
        val c = client ?: run {
            showLocalRows()
            return
        }
        val s = sync ?: return
        val deviceId = c.hello?.deviceId ?: return
        _state.update { it.copy(refreshing = true) }
        val phone = try {
            c.list()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            _state.update { it.copy(refreshing = false) }
            onConnectionLost(e)
            return
        }
        lastPhoneProjects = phone
        s.rememberNames(phone)
        val rows = buildRows(phone, deviceId)
        _state.update { st -> st.copy(projects = rows, summaries = summariesFor(rows), refreshing = false) }
        fetchPhonePreviews(phone)
    }

    private suspend fun refreshUsbLocked() {
        val drive = _state.value.selectedUsbDrive
        val rootPath = _state.value.usbScansRootPath
        val usbRootDir = rootPath?.let(::File)?.takeIf { it.isDirectory }
        if (drive == null || usbRootDir == null) {
            val localUsbRows = localRows(WorkingCopyState.SOURCE_USB)
            _state.update { it.copy(projects = localUsbRows, summaries = summariesFor(localUsbRows), refreshing = false) }
            return
        }
        _state.update { it.copy(refreshing = true) }
        val usbEntries = withContext(Dispatchers.IO) {
            val endpoint = FileSystemScanEndpoint(usbRootDir)
            val dirs = usbRootDir.listFiles()?.filter {
                it.isDirectory && !it.name.startsWith(".") &&
                    !File(it, ScanSyncPaths.COPY_IN_PROGRESS_MARKER).exists()
            }.orEmpty().sortedBy { it.name.lowercase() }
            dirs.mapNotNull { dir ->
                val manifest = runCatching { endpoint.readManifest(dir.name) }.getOrNull() ?: return@mapNotNull null
                dir to manifest
            }
        }
        val rows = buildUsbRows(drive, usbEntries)
        val serial = drive.volumeSerial
        _state.update { st ->
            st.copy(
                projects = rows,
                summaries = summariesFor(rows, usbSerial = serial),
                refreshing = false,
            )
        }
        fetchUsbPreviews(drive, usbEntries)
    }

    private fun showLocalRows() {
        val kind = if (_state.value.activeSource == ActiveDesktopSource.USB) {
            WorkingCopyState.SOURCE_USB
        } else {
            WorkingCopyState.SOURCE_PHONE
        }
        val rows = localRows(kind)
        _state.update { it.copy(projects = rows, summaries = summariesFor(rows)) }
    }

    /** Card data available without the phone: the PC copy, else the last pulled/rendered preview. */
    private fun summariesFor(rows: List<ProjectRow>, usbSerial: String? = null): Map<String, ProjectSummary> =
        rows.mapNotNull { r ->
            val usbCacheKey = if (r.sourceKind == WorkingCopyState.SOURCE_USB && usbSerial != null) {
                usbPreviewKey(usbSerial, r.projectId)
            } else {
                null
            }
            val local = r.localDir?.let { dir ->
                if (r.status == RowStatus.ON_THIS_PC || r.status == RowStatus.TAKEN_BACK) {
                    previews.local(r.projectId, WorkingCopy(dir), fallbackCacheKey = usbCacheKey)
                } else {
                    null
                }
            }
            val cached = usbCacheKey?.let { previews.cached(it) } ?: previews.cached(r.projectId)
            (local ?: cached)?.let { r.projectId to it }
        }.toMap()

    /**
     * Pulls project.json + page 1 of every phone scan that changed since last time, one scan at a
     * time, so thumbnails and sizes fill in while the list is already usable.
     */
    private fun fetchPhonePreviews(phone: List<LinkProjectInfo>) {
        if (!fetchPreviews) return
        val serial = _state.value.connected?.serial ?: return
        val transfer = bridge?.transfer(serial) ?: return
        previewJob?.cancel()
        previewJob = scope.launch(Dispatchers.IO) {
            for (info in phone.filter {
                io.github.mathumaker.yaps.core.link.LinkPaths.isSafeId(it.projectId) && previews.isStale(it)
            }) {
                val summary = try {
                    previews.pullFromPhone(info, transfer)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: IOException) {
                    return@launch // unplugged: the next refresh tries again
                } ?: continue
                if (_state.value.activeSource != ActiveDesktopSource.PHONE) continue
                val row = _state.value.projects.firstOrNull { it.projectId == info.projectId } ?: continue
                // A PC copy's own data wins over the phone's.
                if (row.status == RowStatus.ON_THIS_PC || row.status == RowStatus.TAKEN_BACK) continue
                _state.update { it.copy(summaries = it.summaries + (info.projectId to summary)) }
            }
        }
    }

    private fun fetchUsbPreviews(drive: UsbDriveInfo, usbEntries: List<Pair<File, ProjectManifest>>) {
        if (!fetchPreviews) return
        previewJob?.cancel()
        previewJob = scope.launch(Dispatchers.IO) {
            for ((folder, manifest) in usbEntries) {
                val key = usbPreviewKey(drive.volumeSerial, manifest.projectId)
                val summary = runCatching { previews.previewFromLocalFolder(key, folder) }.getOrNull() ?: continue
                if (_state.value.activeSource != ActiveDesktopSource.USB ||
                    _state.value.selectedUsbSerial != drive.volumeSerial
                ) {
                    return@launch
                }
                val row = _state.value.projects.firstOrNull { it.projectId == manifest.projectId } ?: continue
                if (row.status == RowStatus.ON_THIS_PC || row.status == RowStatus.TAKEN_BACK) continue
                _state.update { it.copy(summaries = it.summaries + (manifest.projectId to summary)) }
            }
        }
    }

    /**
     * Makes [projectId] editable here: copies it from the phone or USB pendrive first when it is
     * not on this PC yet (the card shows the copy's progress). True when the PC copy is ready to open.
     */
    suspend fun prepareForEditing(projectId: String): Boolean {
        val row = _state.value.projects.firstOrNull { it.projectId == projectId } ?: return false
        when (row.status) {
            RowStatus.ON_THIS_PC, RowStatus.TAKEN_BACK -> return true
            RowStatus.LEASED_ELSEWHERE -> {
                log("${row.name} is being edited on ${row.leaseHostName ?: "another PC"}.", error = true)
                return false
            }
            RowStatus.ON_PHONE, RowStatus.COPYING -> {
                checkout(projectId).join()
                return _state.value.projects.firstOrNull { it.projectId == projectId }?.status == RowStatus.ON_THIS_PC
            }
        }
    }

    /** Scans this PC holds while no phone / USB is connected: they can still be processed here. */
    internal fun localRows(sourceKindFilter: String? = WorkingCopyState.SOURCE_PHONE): List<ProjectRow> =
        env.workRoot.listFiles().orEmpty().mapNotNull { dir ->
            val wc = WorkingCopy(dir)
            val st = wc.readState()?.takeIf { it.phase == WorkingCopyPhase.CHECKED_OUT } ?: return@mapNotNull null
            if (sourceKindFilter != null && st.sourceKind != sourceKindFilter) return@mapNotNull null
            val m = wc.readManifest()
            ProjectRow(
                projectId = st.projectId,
                name = m?.name ?: st.name,
                pages = m?.activePages()?.size ?: 0,
                status = RowStatus.ON_THIS_PC,
                localDir = dir,
                sourceKind = st.sourceKind,
                folderName = st.usbFolderName,
            )
        }.sortedBy { it.name.lowercase() }

    internal fun buildRows(phone: List<LinkProjectInfo>, deviceId: String): List<ProjectRow> =
        phone.filter { io.github.mathumaker.yaps.core.link.LinkPaths.isSafeId(it.projectId) }.map { p ->
            val wc = WorkingCopy(localDir(p.projectId))
            val local: WorkingCopyState? = wc.readState()?.takeIf {
                it.sourceKind == WorkingCopyState.SOURCE_PHONE && it.deviceId == deviceId
            }
            val lease = p.lease
            val status = when {
                lease == null && local?.phase == WorkingCopyPhase.CHECKED_OUT -> RowStatus.TAKEN_BACK
                lease == null -> RowStatus.ON_PHONE
                lease.hostId != env.hostId -> RowStatus.LEASED_ELSEWHERE
                local?.phase == WorkingCopyPhase.CHECKED_OUT &&
                    local.baseManifestHash == lease.baseManifestHash -> RowStatus.ON_THIS_PC
                else -> RowStatus.COPYING
            }
            ProjectRow(
                projectId = p.projectId,
                name = p.name,
                pages = p.pages,
                status = status,
                leaseHostName = lease?.hostName,
                localDir = wc.dir.takeIf { local != null },
                sourceKind = WorkingCopyState.SOURCE_PHONE,
            )
        }

    private fun buildUsbRows(
        drive: UsbDriveInfo,
        usbEntries: List<Pair<File, ProjectManifest>>,
    ): List<ProjectRow> {
        val seenIds = HashSet<String>()
        val rows = usbEntries.filter { (_, m) -> io.github.mathumaker.yaps.core.link.LinkPaths.isSafeId(m.projectId) }.map { (folder, m) ->
            seenIds.add(m.projectId)
            val wc = WorkingCopy(localDir(m.projectId))
            val local = wc.readState()?.takeIf {
                it.sourceKind == WorkingCopyState.SOURCE_USB && it.usbVolumeSerial == drive.volumeSerial
            }
            val lease = m.hostLease
            val status = when {
                lease == null && local?.phase == WorkingCopyPhase.CHECKED_OUT -> RowStatus.TAKEN_BACK
                lease == null -> RowStatus.ON_PHONE
                lease.hostId != env.hostId -> RowStatus.LEASED_ELSEWHERE
                local?.phase == WorkingCopyPhase.CHECKED_OUT &&
                    local.baseManifestHash == lease.baseManifestHash -> RowStatus.ON_THIS_PC
                else -> RowStatus.COPYING
            }
            ProjectRow(
                projectId = m.projectId,
                name = m.name,
                pages = m.activePages().size,
                status = status,
                leaseHostName = lease?.hostName,
                localDir = wc.dir.takeIf { local != null },
                sourceKind = WorkingCopyState.SOURCE_USB,
                folderName = folder.name,
            )
        }.toMutableList()

        // Include any checked-out scan from this pendrive whose folder was removed on USB while held on PC.
        for (dir in env.workRoot.listFiles().orEmpty()) {
            val wc = WorkingCopy(dir)
            val st = wc.readState() ?: continue
            if (st.sourceKind == WorkingCopyState.SOURCE_USB &&
                st.usbVolumeSerial == drive.volumeSerial &&
                st.phase == WorkingCopyPhase.CHECKED_OUT &&
                st.projectId !in seenIds
            ) {
                val m = wc.readManifest()
                rows.add(
                    ProjectRow(
                        projectId = st.projectId,
                        name = m?.name ?: st.name,
                        pages = m?.activePages()?.size ?: 0,
                        status = RowStatus.TAKEN_BACK,
                        localDir = dir,
                        sourceKind = WorkingCopyState.SOURCE_USB,
                        folderName = st.usbFolderName,
                    ),
                )
            }
        }
        return rows
    }

    /** "Continue on PC": lease + copy (or resume an interrupted copy). */
    fun checkout(projectId: String): Job {
        val row = _state.value.projects.firstOrNull { it.projectId == projectId }
        val isUsb = row?.sourceKind == WorkingCopyState.SOURCE_USB ||
            _state.value.activeSource == ActiveDesktopSource.USB
        return if (isUsb) {
            launchUsbOp(projectId, "Copying from USB") {
                checkoutUsbInternal(projectId)
            }
        } else {
            launchOp(projectId, "Copying from the phone") { s ->
                // Everything but the page renders crosses the cable; the PC renders pages when needed (CheckoutPlan).
                val wc = s.checkout(projectId, progressFor(projectId, "Copying from the phone"))
                log("${nameOf(projectId)} is ready on this PC: ${wc.dir}")
            }
        }
    }

    /** "Send back to phone / USB": push edits, commit; forks to "<name> (PC)" on conflict. */
    fun checkin(projectId: String): Job {
        val wcState = WorkingCopy(localDir(projectId)).readState()
        return if (wcState?.sourceKind == WorkingCopyState.SOURCE_USB) {
            launchUsbOp(projectId, "Sending to USB") {
                checkinUsbInternal(projectId)
            }
        } else {
            launchOp(projectId, "Sending to phone") { s ->
                when (val r = s.checkin(s.workingCopy(projectId), progressFor(projectId, "Sending to the phone"))) {
                    is CheckinResult.Committed -> log("${nameOf(projectId)} is back on the phone with the PC's changes.")
                    is CheckinResult.Forked -> log(
                        "The phone's copy had changed, so the PC's version was saved on the phone as a new scan: ${r.name}",
                    )
                }
                // The phone is the only copy: the PC's is temporary.
                deleteCopy(projectId)
            }
        }
    }

    fun sendBack(projectId: String): Job = checkin(projectId)

    /** "Discard PC changes": unlock the phone or USB scan and remove the temporary PC copy. */
    fun release(projectId: String): Job {
        val wcState = WorkingCopy(localDir(projectId)).readState()
        return if (wcState?.sourceKind == WorkingCopyState.SOURCE_USB) {
            launchUsbOp(projectId, "Unlocking") {
                releaseUsbInternal(projectId)
            }
        } else {
            launchOp(projectId, "Unlocking") { s ->
                s.release(s.workingCopy(projectId))
                deleteCopy(projectId)
                log("${nameOf(projectId)} is unlocked on the phone. PC changes were not sent.")
            }
        }
    }

    // ---- USB checkout / sendBack / release internals ---------------------------------------

    private suspend fun checkoutUsbInternal(projectId: String) {
        val drive = _state.value.selectedUsbDrive ?: run {
            log("Plug in a USB drive first.", error = true)
            return
        }
        val usbRootDir = _state.value.usbScansRootPath?.let(::File)?.takeIf { it.isDirectory } ?: run {
            log("Choose a YAPS scans folder on ${drive.displayName} first.", error = true)
            return
        }
        val endpoint = FileSystemScanEndpoint(usbRootDir)
        val usbProjects = withContext(Dispatchers.IO) { endpoint.listProjects() }
        val rowFolder = _state.value.projects.firstOrNull { it.projectId == projectId }?.folderName
        val folderName = rowFolder ?: usbProjects.firstOrNull { it.projectId == projectId }?.folderName ?: run {
            log("Scan not found on ${drive.displayName}.", error = true)
            return
        }
        val usbManifest = withContext(Dispatchers.IO) { endpoint.readManifest(folderName) } ?: run {
            log("Could not read project.json on ${drive.displayName}.", error = true)
            return
        }
        val existingLease = usbManifest.hostLease
        if (existingLease != null && existingLease.hostId != env.hostId) {
            log("Another PC (${existingLease.hostName}) is editing this scan. Take it back first.", error = true)
            return
        }

        val baseHash = ManifestHash.of(usbManifest)
        val wc = WorkingCopy(localDir(projectId))
        val prior = wc.readState()
        val sameLease = prior != null &&
            prior.sourceKind == WorkingCopyState.SOURCE_USB &&
            prior.usbVolumeSerial == drive.volumeSerial &&
            prior.baseManifestHash == baseHash &&
            prior.hostId == env.hostId
        if (sameLease && prior!!.phase == WorkingCopyPhase.CHECKED_OUT) {
            if (existingLease == null) {
                val lease = HostLease(env.hostId, env.hostName, nowIso(), baseHash)
                withContext(Dispatchers.IO) { endpoint.writeManifestAtomic(folderName, usbManifest.copy(hostLease = lease)) }
            }
            return
        }

        withContext(Dispatchers.IO) {
            wc.dir.mkdirs()
            if (!sameLease || prior!!.phase != WorkingCopyPhase.CHECKING_OUT) {
                wc.clearForFreshCheckout()
            }
            if (existingLease == null) {
                val lease = HostLease(env.hostId, env.hostName, nowIso(), baseHash)
                endpoint.writeManifestAtomic(folderName, usbManifest.copy(hostLease = lease))
            }
            val usbScanDir = File(usbRootDir, folderName)
            wc.writeState(
                WorkingCopyState(
                    projectId = projectId,
                    name = usbManifest.name,
                    deviceId = drive.deviceId,
                    phonePath = usbScanDir.absolutePath,
                    baseManifestHash = baseHash,
                    hostId = env.hostId,
                    phase = WorkingCopyPhase.CHECKING_OUT,
                    sourceKind = WorkingCopyState.SOURCE_USB,
                    usbVolumeSerial = drive.volumeSerial,
                    usbFolderName = folderName,
                    usbLabel = drive.label.ifBlank { drive.driveLetter },
                ),
            )

            val allFiles = endpoint.listProjectFiles(folderName)
            val needed = allFiles.entries
                .filter { (rel, _) ->
                    rel != LinkProtocol.MANIFEST_FILE &&
                        LinkPaths.isTransferable(rel) &&
                        CheckoutPlan.shouldPull(rel, usbManifest)
                }
                .sortedBy { it.key }
            val bytesTotal = needed.sumOf { it.value.sizeBytes }
            var bytesDone = 0L

            for ((rel, meta) in needed) {
                val norm = LinkPaths.normalize(rel)
                val local = wc.file(norm)
                if (!(local.isFile && local.length() == meta.sizeBytes)) {
                    _state.update {
                        it.copy(
                            busy = BusyOp(
                                projectId,
                                "Copying from USB · ${mb(bytesDone)} of ${mb(bytesTotal)} MB",
                                if (bytesTotal > 0) (bytesDone.toFloat() / bytesTotal).coerceIn(0f, 1f) else null,
                            ),
                        )
                    }
                    local.parentFile?.mkdirs()
                    val part = File(local.parentFile, local.name + WorkingCopy.PART_SUFFIX)
                    part.delete()
                    endpoint.openRead(folderName, norm).use { input ->
                        FileOutputStream(part).use { output -> input.copyTo(output) }
                    }
                    if (part.length() != meta.sizeBytes) {
                        part.delete()
                        throw IOException("Incomplete copy of $norm (${part.length()} of ${meta.sizeBytes} bytes)")
                    }
                    moveAtomic(part, local)
                }
                bytesDone += meta.sizeBytes
            }

            // Drop any stale processed renders not in pulled masks.
            val pulled = needed.map { LinkPaths.normalize(it.key) }.toSet()
            wc.file(LinkProtocol.PROCESSED_DIR).walkBottomUp().forEach { f ->
                val rel = f.relativeTo(wc.dir).invariantSeparatorsPath
                if (f.isFile && rel !in pulled) f.delete()
            }

            val prepared = CheckoutPlan.prepareManifest(usbManifest.copy(hostLease = null)) { rel ->
                runCatching { wc.file(LinkPaths.normalize(rel)).isFile }.getOrDefault(false)
            }
            wc.writeManifest(prepared)
            wc.writeState(wc.readState()!!.copy(phase = WorkingCopyPhase.CHECKED_OUT, name = prepared.name))
        }
        log("${usbManifest.name} is ready on this PC: ${wc.dir}")
    }

    private suspend fun checkinUsbInternal(projectId: String): Boolean {
        val wc = WorkingCopy(localDir(projectId))
        val st = wc.readState() ?: run {
            log("No local working copy for $projectId.", error = true)
            return false
        }
        check(st.phase == WorkingCopyPhase.CHECKED_OUT) { "Scan is not checked out (${st.phase})" }
        val serial = st.usbVolumeSerial ?: run {
            log("Missing USB volume serial for ${st.name}.", error = true)
            return false
        }
        val mounted = resolveMountedDrive(serial) ?: run {
            val label = st.usbLabel ?: "the USB drive"
            log("Plug in $label to send back.", error = true)
            return false
        }
        val usbRootDir = withContext(Dispatchers.IO) { usbRootStore.resolveScansRoot(mounted) }
            ?.takeIf { it.isDirectory }
            ?: run {
                log("Could not find the scans folder on ${mounted.displayName}.", error = true)
                return false
            }

        val pcManifest = wc.readManifest() ?: run {
            log("Local project.json is missing for ${st.name}.", error = true)
            return false
        }

        val endpoint = FileSystemScanEndpoint(usbRootDir)
        val folderName = st.usbFolderName
        val usbManifest = if (folderName != null) {
            withContext(Dispatchers.IO) { endpoint.readManifest(folderName) }
        } else {
            null
        }

        val unchangedOnUsb = usbManifest != null &&
            folderName != null &&
            ManifestHash.of(usbManifest) == st.baseManifestHash

        if (unchangedOnUsb) {
            val targetFolder = folderName!!
            val targetManifest = usbManifest!!
            withContext(Dispatchers.IO) {
                val usbFiles = endpoint.listProjectFiles(targetFolder)
                val localCheckin = wc.checkinFiles(includeSource = false)
                    .filter { it.rel != LinkProtocol.MANIFEST_FILE }

                val sameSizeToCheck = ArrayList<String>()
                val toCopy = ArrayList<LinkFile>()
                for (lf in localCheckin) {
                    val dst = usbFiles[lf.rel]
                    if (dst == null || dst.sizeBytes != lf.size) {
                        toCopy += lf
                    } else {
                        sameSizeToCheck += lf.rel
                    }
                }
                if (sameSizeToCheck.isNotEmpty()) {
                    val usbHashes = endpoint.sha256Batch(targetFolder, sameSizeToCheck)
                    val byRel = localCheckin.associateBy { it.rel }
                    for (rel in sameSizeToCheck) {
                        val lf = byRel.getValue(rel)
                        if (usbHashes[rel] != lf.sha256) {
                            toCopy += lf
                        }
                    }
                }

                val totalBytes = toCopy.sumOf { it.size }
                var bytesDone = 0L
                if (toCopy.isNotEmpty()) {
                    val providers = toCopy.map { lf ->
                        lf.rel to { FileInputStream(wc.file(lf.rel)) }
                    }
                    endpoint.stageAndApplyUpdateFiles(targetFolder, providers) { delta ->
                        bytesDone += delta
                        _state.update {
                            it.copy(
                                busy = BusyOp(
                                    projectId,
                                    "Sending to USB · ${mb(bytesDone)} of ${mb(totalBytes)} MB",
                                    if (totalBytes > 0) (bytesDone.toFloat() / totalBytes).coerceIn(0f, 1f) else null,
                                ),
                            )
                        }
                    }
                    // Verify sizes of all copied files
                    val afterFiles = endpoint.listProjectFiles(targetFolder)
                    for (lf in toCopy) {
                        val actual = afterFiles[lf.rel]
                            ?: throw IOException("Verification failed: missing ${lf.rel} on USB")
                        if (actual.sizeBytes != lf.size) {
                            throw IOException("Verification failed: size mismatch for ${lf.rel} on USB")
                        }
                    }
                }

                // Write project.json LAST atomically with hostLease cleared
                val finalManifest = pcManifest.copy(
                    projectId = targetManifest.projectId,
                    createdAt = targetManifest.createdAt,
                    updatedAt = nowIso(),
                    hostLease = null,
                )
                endpoint.writeManifestAtomic(targetFolder, finalManifest)
                val verified = endpoint.readManifest(targetFolder)
                    ?: throw IOException("Verification failed: project.json missing on USB after write")
                if (verified.hostLease != null) {
                    throw IOException("Verification failed: hostLease was not cleared on USB")
                }
            }
            deleteCopy(projectId)
            log("${pcManifest.name} is back on ${mounted.displayName} with the PC's changes.")
            return true
        }

        // Conflict: USB copy was modified or removed externally while checked out on PC.
        val forkName = "${pcManifest.name} (PC)"
        withContext(Dispatchers.IO) {
            val existingIds = endpoint.listProjects().map { it.projectId }.toHashSet()
            val newProjectId = if (pcManifest.projectId !in existingIds) {
                pcManifest.projectId
            } else {
                ScanSyncEngine.mintProjectId()
            }
            val files = wc.checkinFiles(includeSource = true).filter { it.rel != LinkProtocol.MANIFEST_FILE }
            val totalBytes = files.sumOf { it.size }
            var bytesDone = 0L
            val staged = endpoint.createStagingFolder(forkName)
            val finalFolder: String
            try {
                if (files.isNotEmpty()) {
                    val providers = files.map { lf -> lf.rel to { FileInputStream(wc.file(lf.rel)) } }
                    endpoint.writeFilesToFolder(staged, providers) { delta ->
                        bytesDone += delta
                        _state.update {
                            it.copy(
                                busy = BusyOp(
                                    projectId,
                                    "Saving new scan on USB · ${mb(bytesDone)} of ${mb(totalBytes)} MB",
                                    if (totalBytes > 0) (bytesDone.toFloat() / totalBytes).coerceIn(0f, 1f) else null,
                                ),
                            )
                        }
                    }
                }
                val forkedManifest = pcManifest.copy(
                    projectId = newProjectId,
                    name = forkName,
                    updatedAt = nowIso(),
                    hostLease = null,
                )
                endpoint.writeManifestAtomic(staged, forkedManifest)
                finalFolder = endpoint.promoteStagedFolder(staged, forkName)
            } catch (t: Throwable) {
                runCatching { endpoint.deleteProjectFolder(staged) }
                throw t
            }

            // Verify forked copy before deleting local working copy
            val actualFiles = endpoint.listProjectFiles(finalFolder)
            for (lf in files) {
                val actual = actualFiles[lf.rel]
                    ?: throw IOException("Verification failed: missing ${lf.rel} in $finalFolder")
                if (actual.sizeBytes != lf.size) {
                    throw IOException("Verification failed: size mismatch for ${lf.rel} in $finalFolder")
                }
            }
            val verifiedFork = endpoint.readManifest(finalFolder)
                ?: throw IOException("Verification failed: project.json missing in $finalFolder")
            if (verifiedFork.projectId != newProjectId) {
                throw IOException("Verification failed: projectId mismatch in $finalFolder")
            }

            // Release lease on original if still present and held by us
            if (folderName != null && usbManifest != null && usbManifest.hostLease?.hostId == env.hostId) {
                runCatching { endpoint.writeManifestAtomic(folderName, usbManifest.copy(hostLease = null)) }
            }
        }
        deleteCopy(projectId)
        log("The pendrive's copy had changed, so the PC's version was saved on USB as a new scan: $forkName")
        return true
    }

    private suspend fun releaseUsbInternal(projectId: String) {
        val wc = WorkingCopy(localDir(projectId))
        val st = wc.readState()
        if (st == null || st.sourceKind != WorkingCopyState.SOURCE_USB) {
            deleteCopy(projectId)
            return
        }
        val serial = st.usbVolumeSerial
        val mounted = serial?.let { resolveMountedDrive(it) }
        if (mounted == null) {
            log("Plug in ${st.usbLabel ?: "the USB drive"} to unlock, or close YAPS to discard local copies.", error = true)
            return
        }
        val usbRootDir = withContext(Dispatchers.IO) { usbRootStore.resolveScansRoot(mounted) }
        val folderName = st.usbFolderName
        if (usbRootDir != null && folderName != null) {
            val endpoint = FileSystemScanEndpoint(usbRootDir)
            withContext(Dispatchers.IO) {
                val usbManifest = endpoint.readManifest(folderName)
                if (usbManifest != null && usbManifest.hostLease?.hostId == env.hostId) {
                    endpoint.writeManifestAtomic(folderName, usbManifest.copy(hostLease = null))
                }
            }
        }
        deleteCopy(projectId)
        log("${st.name} is unlocked on ${mounted.displayName}. PC changes were discarded.")
    }

    private suspend fun tryReleaseUsbIfMounted(projectId: String) {
        val wc = WorkingCopy(localDir(projectId))
        val st = wc.readState() ?: return
        val serial = st.usbVolumeSerial ?: return
        val mounted = resolveMountedDrive(serial) ?: return
        val usbRootDir = withContext(Dispatchers.IO) { usbRootStore.resolveScansRoot(mounted) } ?: return
        val folder = st.usbFolderName ?: return
        val endpoint = FileSystemScanEndpoint(usbRootDir)
        withContext(Dispatchers.IO) {
            val m = endpoint.readManifest(folder)
            if (m != null && m.hostLease?.hostId == env.hostId) {
                endpoint.writeManifestAtomic(folder, m.copy(hostLease = null))
            }
        }
    }

    private suspend fun resolveMountedDrive(volumeSerial: String): UsbDriveInfo? {
        _state.value.usbDrives.firstOrNull { it.volumeSerial.equals(volumeSerial, ignoreCase = true) }
            ?.let { return it }
        val fresh = runCatching { withContext(Dispatchers.IO) { usbDriveDetector.listDrives() } }
            .getOrDefault(emptyList())
        return fresh.firstOrNull { it.volumeSerial.equals(volumeSerial, ignoreCase = true) }
    }

    // ---- Cross-source transfer (Phone <-> Pendrive) ----------------------------------------

    /**
     * Checks if a project matching [row] (`projectId` or case-insensitive `name`) already exists on
     * the opposite destination (`toUsb == true` checks the selected pendrive; `false` checks the phone).
     * Returns the matching project's display name if found, or `null`.
     */
    suspend fun findCrossSourceMatch(row: ProjectRow, toUsb: Boolean): String? = withContext(Dispatchers.IO) {
        val targetName = row.name.trim()
        if (toUsb) {
            val usbRoot = _state.value.usbScansRootPath?.let(::File)?.takeIf { it.isDirectory } ?: return@withContext null
            val projects = runCatching { FileSystemScanEndpoint(usbRoot).listProjects() }.getOrDefault(emptyList())
            projects.firstOrNull { it.projectId == row.projectId }?.name
                ?: projects.firstOrNull { targetName.isNotEmpty() && it.name.trim().equals(targetName, ignoreCase = true) }?.name
        } else {
            val phoneProjects = runCatching { client?.list() }.getOrNull() ?: lastPhoneProjects
            phoneProjects.firstOrNull { it.projectId == row.projectId }?.name
                ?: phoneProjects.firstOrNull { targetName.isNotEmpty() && it.name.trim().equals(targetName, ignoreCase = true) }?.name
        }
    }

    fun sendBetweenPhoneAndUsb(projectId: String, toUsb: Boolean, mode: TransferMode): Job = scope.launch {
        if (!opMutex.tryLock()) {
            log("Another transfer is running; wait for it to finish.", error = true)
            return@launch
        }
        try {
            val c = client ?: run {
                log("Connect a phone first.", error = true)
                return@launch
            }
            val serial = _state.value.connected?.serial ?: run {
                log("Connect a phone first.", error = true)
                return@launch
            }
            val b = bridge ?: run {
                log("Phone bridge is not available.", error = true)
                return@launch
            }
            val drive = _state.value.selectedUsbDrive ?: run {
                log("Plug in a USB drive first.", error = true)
                return@launch
            }
            val usbRootDir = _state.value.usbScansRootPath?.let(::File)?.takeIf { it.isDirectory } ?: run {
                log("Set up a YAPS scans folder on ${drive.displayName} first.", error = true)
                return@launch
            }
            val verb = when (mode) {
                TransferMode.COPY -> if (toUsb) "Copying to USB" else "Copying to phone"
                TransferMode.TRANSFER -> if (toUsb) "Moving to USB" else "Moving to phone"
                TransferMode.UPDATE -> if (toUsb) "Updating on USB" else "Updating on phone"
            }
            _state.update { it.copy(busy = BusyOp(projectId, verb, null)) }
            previewJob?.cancelAndJoin()
            try {
                if (toUsb) {
                    sendPhoneToUsbInternal(c, b, serial, projectId, drive, usbRootDir, mode, verb)
                } else {
                    sendUsbToPhoneInternal(c, b, serial, projectId, drive, usbRootDir, mode, verb)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val msg = friendly(e)
                log(msg, error = true)
                if (e is IOException) onConnectionLost(e)
            }
            refreshLocked()
        } finally {
            _state.update { it.copy(busy = null) }
            opMutex.unlock()
        }
    }

    private suspend fun sendPhoneToUsbInternal(
        c: PcLinkClient,
        b: PhoneBridge,
        serial: String,
        projectId: String,
        drive: UsbDriveInfo,
        usbRootDir: File,
        mode: TransferMode,
        verb: String,
    ) {
        val phoneInfo = c.list().firstOrNull { it.projectId == projectId }
            ?: throw IOException("Scan not found on phone.")
        if (mode == TransferMode.TRANSFER && phoneInfo.lease != null) {
            throw IllegalStateException("Project is currently being edited on ${phoneInfo.lease?.hostName ?: "PC"} — take back first")
        }
        val remotePath = phoneInfo.path ?: throw IOException("Phone scan folder cannot be reached over USB")
        val transfer = b.transfer(serial)
        val folderName = File(remotePath.replace('\\', '/')).name.ifBlank { projectId }
        io.github.mathumaker.yaps.core.link.LinkPaths.requireSafeId(folderName, "folderName")
        val xferDir = File(env.home, "xfer_tmp/${UUID.randomUUID().toString().replace("-", "").take(10)}")
        val srcRoot = File(xferDir, "src").apply { mkdirs() }
        val localStage = File(srcRoot, folderName).apply { mkdirs() }

        try {
            withContext(Dispatchers.IO) {
                val localManifestFile = File(localStage, LinkProtocol.MANIFEST_FILE)
                transfer.pull("$remotePath/${LinkProtocol.MANIFEST_FILE}", localManifestFile)
                val phoneManifest = ScanSyncPaths.manifestJson.decodeFromString(
                    ProjectManifest.serializer(),
                    localManifestFile.readText(Charsets.UTF_8),
                )
                val relPaths = collectSyncableManifestFiles(phoneManifest)
                val total = relPaths.size
                relPaths.forEachIndexed { idx, rel ->
                    _state.update {
                        it.copy(
                            busy = BusyOp(
                                projectId,
                                "$verb · pulling ${idx + 1}/$total",
                                if (total > 0) idx.toFloat() / total else null,
                            ),
                        )
                    }
                    val target = File(localStage, rel)
                    target.parentFile?.mkdirs()
                    transfer.pull("$remotePath/$rel", target)
                }
            }

            val srcEndpoint = FileSystemScanEndpoint(srcRoot)
            val usbEndpoint = FileSystemScanEndpoint(usbRootDir)
            val result = scanSyncEngine.execute(srcEndpoint, folderName, usbEndpoint, mode) { p: TransferProgress ->
                val f = if (p.bytesTotal > 0) (p.bytesDone.toFloat() / p.bytesTotal).coerceIn(0f, 1f) else null
                _state.update { it.copy(busy = BusyOp(projectId, "$verb · ${p.phase}", f)) }
            }

            val sourceDeleted = if (mode == TransferMode.TRANSFER) {
                b.deleteProjectFolder(serial, remotePath)
            } else {
                false
            }
            val msg = when {
                mode == TransferMode.TRANSFER && sourceDeleted ->
                    "Moved \"${phoneInfo.name}\" to ${drive.displayName} and removed it from the phone."
                mode == TransferMode.TRANSFER ->
                    "Copied \"${phoneInfo.name}\" to ${drive.displayName} (could not delete the phone copy automatically)."
                result.effectiveMode == TransferMode.UPDATE ->
                    "Updated \"${phoneInfo.name}\" on ${drive.displayName} (${result.filesCopied} updated, ${result.filesSkipped} unchanged)."
                else ->
                    "Copied \"${phoneInfo.name}\" to ${drive.displayName}."
            }
            log(msg)
        } finally {
            runCatching { xferDir.deleteRecursively() }
        }
    }

    private suspend fun sendUsbToPhoneInternal(
        c: PcLinkClient,
        b: PhoneBridge,
        serial: String,
        projectId: String,
        drive: UsbDriveInfo,
        usbRootDir: File,
        mode: TransferMode,
        verb: String,
    ) {
        val usbEndpoint = FileSystemScanEndpoint(usbRootDir)
        val usbInfo = withContext(Dispatchers.IO) {
            usbEndpoint.listProjects().firstOrNull { it.projectId == projectId }
        } ?: throw IOException("Scan not found on ${drive.displayName}.")

        val usbManifest = withContext(Dispatchers.IO) { usbEndpoint.readManifest(usbInfo.folderName) }
            ?: throw IOException("Could not read project.json on ${drive.displayName}.")

        if (mode == TransferMode.TRANSFER && usbManifest.hostLease != null) {
            throw IllegalStateException("Project is currently being edited on PC — send back or discard first")
        }

        val phoneProjects = c.list()
        val usbScanDir = File(usbRootDir, usbInfo.folderName)
        val transfer = b.transfer(serial)
        val xferDir = File(env.home, "xfer_tmp/${UUID.randomUUID().toString().replace("-", "").take(10)}")
        xferDir.mkdirs()

        try {
            val matchOnPhone = if (mode == TransferMode.UPDATE) {
                phoneProjects.firstOrNull { it.projectId == usbManifest.projectId }
                    ?: phoneProjects.firstOrNull {
                        usbManifest.name.trim().isNotEmpty() &&
                            it.name.trim().equals(usbManifest.name.trim(), ignoreCase = true)
                    }
            } else {
                null
            }

            if (mode == TransferMode.UPDATE && matchOnPhone != null) {
                if (matchOnPhone.lease != null) {
                    throw IllegalStateException("Phone scan is currently edited on ${matchOnPhone.lease?.hostName ?: "PC"}")
                }
                val checkout = c.checkout(matchOnPhone.projectId)
                try {
                    val phoneSourceSizes = checkout.files
                        .map { LinkPaths.normalize(it.rel) to it.size }
                        .filter { (rel, _) -> rel.startsWith("${LinkProtocol.SOURCE_DIR}/") }
                        .toMap()
                    val usbFilesMap = withContext(Dispatchers.IO) { usbEndpoint.listProjectFiles(usbInfo.folderName) }
                    val usbSourceSizes = usbFilesMap
                        .filterKeys { it.startsWith("${LinkProtocol.SOURCE_DIR}/") }
                        .mapValues { it.value.sizeBytes }

                    if (phoneSourceSizes == usbSourceSizes) {
                        val updatedManifestFile = File(xferDir, LinkProtocol.MANIFEST_FILE)
                        val updatedManifest = usbManifest.copy(
                            projectId = matchOnPhone.projectId,
                            hostLease = null,
                        )
                        updatedManifestFile.writeText(
                            ScanSyncPaths.manifestJson.encodeToString(ProjectManifest.serializer(), updatedManifest),
                            Charsets.UTF_8,
                        )
                        val checkinEntries = buildLocalLinkFiles(usbScanDir, updatedManifestFile, includeSource = false)
                        val begin = c.checkinBegin(
                            projectId = matchOnPhone.projectId,
                            files = checkinEntries.map { it.first },
                            baseManifestHash = checkout.manifestHash,
                            token = null,
                            fork = null,
                        )
                        val have = begin.have.toSet()
                        val toPush = checkinEntries.filter { it.first.rel !in have }
                        pushFilesToPhone(projectId, verb, transfer, begin.stagingDir, toPush)
                        val commit = c.checkinCommit(matchOnPhone.projectId, begin.token)
                        if (!commit.ok) {
                            throw IOException("Phone update failed (conflict=${commit.conflict}, missing=${commit.missing})")
                        }
                        log("Updated \"${usbManifest.name}\" on the phone (${toPush.size} files sent).")
                        return
                    } else {
                        c.release(matchOnPhone.projectId)
                    }
                } catch (t: Throwable) {
                    runCatching { c.release(matchOnPhone.projectId) }
                    throw t
                }
            }

            val anchorProjectId = phoneProjects.firstOrNull()?.projectId
                ?: throw IllegalStateException("Create at least one scan on the phone before sending from USB.")

            val cleanManifestFile = File(xferDir, LinkProtocol.MANIFEST_FILE)
            val cleanManifest = usbManifest.copy(hostLease = null)
            cleanManifestFile.writeText(
                ScanSyncPaths.manifestJson.encodeToString(ProjectManifest.serializer(), cleanManifest),
                Charsets.UTF_8,
            )

            val entries = buildLocalLinkFiles(usbScanDir, cleanManifestFile, includeSource = true)
            val begin = c.checkinBegin(
                projectId = anchorProjectId,
                files = entries.map { it.first },
                baseManifestHash = "",
                token = null,
                fork = ForkRequest(usbManifest.name),
            )
            val have = begin.have.toSet()
            val toPush = entries.filter { it.first.rel !in have }
            pushFilesToPhone(projectId, verb, transfer, begin.stagingDir, toPush)
            val commit = c.checkinCommit(anchorProjectId, begin.token)
            if (!commit.ok || commit.projectId.isNullOrBlank()) {
                throw IOException("Phone transfer failed (missing=${commit.missing})")
            }

            // Verification gate: confirm the newly created project appears on phone with expected page count
            val verified = c.list().firstOrNull { it.projectId == commit.projectId }
                ?: throw IOException("Verification failed: transferred scan not found on phone")
            if (verified.pages != usbManifest.activePages().size) {
                throw IOException(
                    "Verification failed: page count mismatch on phone (${verified.pages} vs ${usbManifest.activePages().size})",
                )
            }

            if (mode == TransferMode.TRANSFER) {
                val deleted = withContext(Dispatchers.IO) { usbEndpoint.deleteProjectFolder(usbInfo.folderName) }
                if (!deleted) {
                    throw IOException("Copied to phone, but failed to delete source folder on ${drive.displayName}")
                }
                log("Moved \"${usbManifest.name}\" from ${drive.displayName} to the phone.")
            } else {
                log("Copied \"${usbManifest.name}\" from ${drive.displayName} to the phone.")
            }
        } finally {
            runCatching { xferDir.deleteRecursively() }
        }
    }

    private suspend fun pushFilesToPhone(
        projectId: String,
        verb: String,
        transfer: DeviceFileTransfer,
        stagingDir: String,
        entries: List<Pair<LinkFile, File>>,
    ) {
        val totalBytes = entries.sumOf { it.first.size }
        var doneBytes = 0L
        withContext(Dispatchers.IO) {
            entries.forEachIndexed { idx, (lf, file) ->
                _state.update {
                    it.copy(
                        busy = BusyOp(
                            projectId,
                            "$verb · ${idx + 1}/${entries.size} (${mb(doneBytes)}/${mb(totalBytes)} MB)",
                            if (totalBytes > 0) (doneBytes.toFloat() / totalBytes).coerceIn(0f, 1f) else null,
                        ),
                    )
                }
                transfer.push(file, "$stagingDir/${lf.rel}")
                doneBytes += lf.size
            }
        }
    }

    private fun buildLocalLinkFiles(
        scanDir: File,
        manifestFileOverride: File,
        includeSource: Boolean,
    ): List<Pair<LinkFile, File>> {
        val allowed: (String) -> Boolean =
            if (includeSource) LinkPaths::isAllowedForFork else LinkPaths::isAllowedForCheckin
        val list = ArrayList<Pair<LinkFile, File>>()
        val manifestSha = manifestFileOverride.inputStream().use { Sha256.hex(it) }
        list += LinkFile(LinkProtocol.MANIFEST_FILE, manifestFileOverride.length(), manifestSha) to manifestFileOverride

        scanDir.walkTopDown()
            .onEnter { dir ->
                dir == scanDir || !dir.name.startsWith(".")
            }
            .filter { it.isFile }
            .forEach { file ->
                val rel = file.relativeTo(scanDir).invariantSeparatorsPath
                if (rel == LinkProtocol.MANIFEST_FILE) return@forEach
                if (!ScanSyncPaths.isSyncableRelativePath(rel) || !LinkPaths.isTransferable(rel)) return@forEach
                if (!allowed(rel)) return@forEach
                val sha = file.inputStream().use { Sha256.hex(it) }
                list += LinkFile(rel, file.length(), sha) to file
            }
        return list.sortedBy { it.first.rel }
    }

    private fun collectSyncableManifestFiles(manifest: ProjectManifest): List<String> {
        val set = LinkedHashSet<String>()
        for (page in manifest.pages) {
            page.sourceFile.takeIf { it.isNotBlank() }?.let {
                runCatching { LinkPaths.normalize(it) }.getOrNull()?.let { norm -> set += norm }
            }
            page.processed.file?.takeIf { it.isNotBlank() }?.let {
                runCatching { LinkPaths.normalize(it) }.getOrNull()?.let { norm -> set += norm }
            }
            for (mask in page.maskFiles()) {
                runCatching { LinkPaths.normalize(mask) }.getOrNull()?.let { norm -> set += norm }
            }
        }
        for (exp in manifest.exports) {
            runCatching { LinkPaths.normalize(exp.file) }.getOrNull()?.let { norm -> set += norm }
        }
        return set.toList()
    }

    // ---- the PC copy is temporary (the phone / USB is the only lasting copy) ---------------

    /** Scans this PC still holds (copied or half-copied, not sent back yet). */
    fun heldCopies(): List<HeldCopy> =
        env.workRoot.listFiles().orEmpty().mapNotNull { dir ->
            val wc = WorkingCopy(dir)
            val st = wc.readState() ?: return@mapNotNull null
            if (st.phase == WorkingCopyPhase.CHECKED_IN) return@mapNotNull null
            val row = _state.value.projects.firstOrNull { it.projectId == st.projectId }
            val sourceLabel = if (st.sourceKind == WorkingCopyState.SOURCE_USB) {
                val lbl = st.usbLabel?.takeIf { it.isNotBlank() }
                if (lbl != null) "USB ($lbl)" else "USB"
            } else {
                "Phone"
            }
            HeldCopy(
                projectId = st.projectId,
                name = wc.readManifest()?.name ?: st.name,
                sendable = st.phase == WorkingCopyPhase.CHECKED_OUT,
                takenBack = row?.status == RowStatus.TAKEN_BACK,
                sourceKind = st.sourceKind,
                sourceLabel = sourceLabel,
                usbVolumeSerial = st.usbVolumeSerial,
            )
        }.sortedBy { it.name.lowercase() }

    /**
     * Closing YAPS: [send] = send every finished copy back to its source (Phone or USB pendrive;
     * a taken-back scan becomes a new scan there), else unlock them without sending. Then every
     * scan file on this PC is deleted. False (and nothing deleted) when a send failed.
     */
    suspend fun closeOut(send: Boolean): Boolean {
        for (held in heldCopies()) {
            if (held.sourceKind == WorkingCopyState.SOURCE_USB) {
                if (send && held.sendable) {
                    var ok = false
                    runUsbOp(held.projectId, "Sending to USB") {
                        ok = checkinUsbInternal(held.projectId)
                    }
                    if (!ok) return false
                } else {
                    runCatching { tryReleaseUsbIfMounted(held.projectId) }
                }
            } else {
                if (send && held.sendable) {
                    var ok = false
                    runOp(held.projectId, "Sending to the phone") { s ->
                        s.checkin(s.workingCopy(held.projectId), progressFor(held.projectId, "Sending to the phone"))
                        ok = true
                    }
                    if (!ok) return false
                } else if (client != null) {
                    runOp(held.projectId, "Unlocking") { s -> runCatching { s.release(s.workingCopy(held.projectId)) } }
                }
            }
        }
        previewJob?.let {
            it.cancel()
            runCatching { it.join() }
        }
        deleteAllLocalData()
        return true
    }

    private fun deleteCopy(projectId: String) {
        runCatching { localDir(projectId).deleteRecursively() }
        runCatching {
            io.github.mathumaker.yaps.core.link.LinkPaths.resolveSafeChild(
                File(env.home, "previews"),
                projectId,
                "projectId",
            ).deleteRecursively()
        }
    }

    /** Scan copies, page renders and thumbnails: nothing of a scan outlives the app. */
    fun deleteAllLocalData() {
        previewJob?.cancel()
        env.workRoot.listFiles().orEmpty().forEach { runCatching { it.deleteRecursively() } }
        for (name in listOf("previews", "engine", "xfer_tmp")) runCatching { File(env.home, name).deleteRecursively() }
    }

    /** At start: what an earlier run left that holds no unsent work (sent copies, caches). */
    private fun cleanLeftovers() {
        env.workRoot.listFiles().orEmpty().forEach { dir ->
            val phase = WorkingCopy(dir).readState()?.phase
            if (phase != WorkingCopyPhase.CHECKING_OUT && phase != WorkingCopyPhase.CHECKED_OUT) {
                runCatching { dir.deleteRecursively() }
            }
        }
        for (name in listOf("previews", "engine", "xfer_tmp")) runCatching { File(env.home, name).deleteRecursively() }
    }

    /**
     * "Process all" on this PC's copy (no phone/USB needed): crop -> [straighten] -> [fingers] ->
     * filters -> PDF with the phone's own engine. Results go back with "Send back".
     */
    fun processAll(projectId: String, options: ProcessOptions = ProcessOptions()): Job = scope.launch {
        if (!opMutex.tryLock()) {
            log("Another job is running; wait for it to finish.", error = true)
            return@launch
        }
        try {
            _state.update { it.copy(busy = BusyOp(projectId, "Starting the engine", null)) }
            val started = System.currentTimeMillis()
            val result = try {
                pipeline.processAll(projectId, options) { p ->
                    val f = if (p.total > 0) (p.done.toFloat() / p.total).coerceIn(0f, 1f) else null
                    _state.update { it.copy(busy = BusyOp(projectId, "${p.label} ${p.done}/${p.total}", f)) }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                log("Processing failed: ${e.message ?: e::class.simpleName}", error = true)
                return@launch
            }
            val secs = (System.currentTimeMillis() - started) / 1000.0
            val stages = result.stageMillis.entries.joinToString(" · ") { "${it.key} ${"%.1f".format(it.value / 1000.0)} s" }
            val targetName = if (WorkingCopy(localDir(projectId)).readState()?.sourceKind == WorkingCopyState.SOURCE_USB) {
                "USB drive"
            } else {
                "phone"
            }
            log(
                "${nameOf(projectId)} processed on this PC in ${"%.1f".format(secs)} s ($stages)" +
                    (result.pdf?.let { ". PDF: output/${it.name}" } ?: "") + ". Send it back to the $targetName when ready.",
            )
            refreshLocked()
        } finally {
            _state.update { it.copy(busy = null) }
            opMutex.unlock()
        }
    }

    private fun launchOp(projectId: String, label: String, block: suspend (LinkSync) -> Unit): Job =
        scope.launch { runOp(projectId, label, block) }

    private fun launchUsbOp(projectId: String, label: String, block: suspend () -> Unit): Job =
        scope.launch { runUsbOp(projectId, label, block) }

    internal suspend fun runOp(projectId: String, label: String, block: suspend (LinkSync) -> Unit) {
        if (!opMutex.tryLock()) {
            log("Another transfer is running; wait for it to finish.", error = true)
            return
        }
        try {
            val s = sync ?: run {
                log("Connect a phone first.", error = true)
                return
            }
            _state.update { it.copy(busy = BusyOp(projectId, label, null)) }
            // Thumbnails wait: the copy gets the cable to itself (the refresh below restarts them).
            previewJob?.cancelAndJoin()
            try {
                block(s)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val msg = friendly(e)
                log(msg, error = true)
                if (e is IOException) onConnectionLost(e)
            }
            refreshLocked()
        } finally {
            _state.update { it.copy(busy = null) }
            opMutex.unlock()
        }
    }

    internal suspend fun runUsbOp(projectId: String, label: String, block: suspend () -> Unit) {
        if (!opMutex.tryLock()) {
            log("Another transfer is running; wait for it to finish.", error = true)
            return
        }
        try {
            _state.update { it.copy(busy = BusyOp(projectId, label, null)) }
            previewJob?.cancelAndJoin()
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log(friendly(e), error = true)
            }
            refreshLocked()
        } finally {
            _state.update { it.copy(busy = null) }
            opMutex.unlock()
        }
    }

    private fun progressFor(projectId: String, verb: String): (SyncProgress) -> Unit = { p ->
        _state.update { it.copy(busy = busyFor(projectId, verb, p)) }
    }

    private fun busyFor(projectId: String, verb: String, p: SyncProgress): BusyOp = when {
        // After a send: the phone checks every file (nothing to count yet), then moves them into the scan.
        p.label == LinkSync.PHONE_SAVING && p.filesDone == 0 -> BusyOp(projectId, "The phone is checking the files", null)
        p.label == LinkSync.PHONE_SAVING -> BusyOp(
            projectId,
            "The phone is saving the scan · ${p.filesDone} of ${p.filesTotal} files",
            p.filesDone.toFloat() / p.filesTotal.coerceAtLeast(1),
        )
        p.bytesTotal > 0 -> BusyOp(
            projectId,
            "$verb · ${mb(p.bytesDone)} of ${mb(p.bytesTotal)} MB",
            (p.bytesDone.toFloat() / p.bytesTotal).coerceIn(0f, 1f),
        )
        else -> BusyOp(projectId, "$verb · ${p.label}", null)
    }

    private fun mb(bytes: Long) = "%.0f".format(bytes / 1_048_576.0)

    fun localDir(projectId: String): File =
        io.github.mathumaker.yaps.core.link.LinkPaths.resolveSafeChild(env.workRoot, projectId, "projectId")

    private fun nameOf(projectId: String) =
        _state.value.projects.firstOrNull { it.projectId == projectId }?.name ?: projectId

    private fun deviceLabel(serial: String) =
        _state.value.devices.firstOrNull { it.serial == serial }?.label ?: serial

    private fun usbPreviewKey(volumeSerial: String, projectId: String): String {
        val safeSerial = volumeSerial.replace(Regex("[^A-Za-z0-9_-]"), "_").take(32)
        val safeProject = projectId.replace(Regex("[^A-Za-z0-9_.-]"), "_").trim('.').take(100).ifBlank { "scan" }
        return "usb_${safeSerial}_$safeProject"
    }

    private fun nowIso(): String = Instant.now().truncatedTo(ChronoUnit.MILLIS).toString()

    private fun moveAtomic(source: File, target: File) {
        try {
            Files.move(
                source.toPath(),
                target.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE,
            )
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(
                source.toPath(),
                target.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
            )
        }
    }

    private fun log(text: String, error: Boolean = false) {
        val line = LogLine(LocalTime.now().format(TIME), text, error)
        _state.update { it.copy(log = (it.log + line).takeLast(MAX_LOG)) }
    }

    companion object {
        private const val MAX_LOG = 60
        private val TIME = DateTimeFormatter.ofPattern("HH:mm:ss")

        fun friendly(e: Throwable): String = when {
            e is LinkException && e.code == LinkErrorCodes.LEASED_BY_OTHER ->
                "Another PC is editing this scan. Take it back on the phone first."
            e is LinkException && e.code == LinkErrorCodes.VERSION_MISMATCH ->
                "The phone app and this PC app are different versions. Update both."
            e is LinkException && e.code == LinkErrorCodes.NO_PATH ->
                "The phone's scan folder can't be reached over USB (${e.message})."
            e is LinkException -> e.message ?: e.code
            e is LinkDisconnectedException ->
                "The phone stopped answering (cable unplugged or app closed). Plug in and press the same button to resume."
            e is IOException ->
                "Transfer cut: ${e.message}. Nothing is lost; plug in and press the same button to resume."
            else -> e.message ?: e::class.simpleName ?: "Unknown error"
        }
    }
}
