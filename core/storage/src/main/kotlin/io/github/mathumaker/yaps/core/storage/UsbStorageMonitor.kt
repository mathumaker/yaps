package io.github.mathumaker.yaps.core.storage

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.os.storage.StorageManager
import android.os.storage.StorageVolume
import android.provider.DocumentsContract
import androidx.core.content.ContextCompat
import io.github.mathumaker.yaps.core.model.PersistedUsbRoot
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.Executors

data class DetectedUsbDrive(
    val uuid: String,
    val label: String,
    val isMounted: Boolean,
    val grantedTreeUri: String?,
    val isReady: Boolean,
    val availableBytes: Long?,
)

class UsbStorageMonitor(
    private val context: Context,
    private val settingsRepository: SettingsRepository,
    private val masterFolderBridge: MasterFolderBridge,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    registerListeners: Boolean = true,
) {
    private val scope = CoroutineScope(SupervisorJob() + ioDispatcher)
    private val _drives = MutableStateFlow<List<DetectedUsbDrive>>(emptyList())
    val drives: StateFlow<List<DetectedUsbDrive>> = _drives.asStateFlow()

    @Volatile
    private var lastUsbAttachElapsedMs: Long = 0L

    private var delayedRescanJob: Job? = null
    private var storageVolumeCallback: Any? = null
    private var mediaReceiver: BroadcastReceiver? = null
    private var usbReceiver: BroadcastReceiver? = null

    init {
        scope.launch {
            settingsRepository.settings
                .map { it.masterFolderUri }
                .distinctUntilChanged()
                .collect { refreshInternal() }
        }
        scope.launch {
            settingsRepository.persistedUsbRoots
                .distinctUntilChanged()
                .collect { refreshInternal() }
        }
        if (registerListeners) {
            registerHotplugListeners()
        }
        refreshNow()
    }

    fun refreshNow() {
        scope.launch {
            refreshInternal()
        }
    }

    suspend fun refreshBlocking(): List<DetectedUsbDrive> = withContext(ioDispatcher) {
        refreshInternal()
    }

    fun createGrantIntent(uuid: String): Intent {
        val storageManager = context.getSystemService(Context.STORAGE_SERVICE) as? StorageManager
        val volume = storageManager?.storageVolumes?.firstOrNull { vol ->
            volumeUuid(vol).equals(uuid, ignoreCase = true)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && volume != null) {
            val volIntent = runCatching { volume.createOpenDocumentTreeIntent() }.getOrNull()
            if (volIntent != null) {
                return volIntent
            }
        }
        return Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
            val initialUri = DocumentsContract.buildDocumentUri(
                MasterFolderBridge.EXTERNAL_STORAGE_AUTHORITY,
                "$uuid:",
            )
            putExtra(DocumentsContract.EXTRA_INITIAL_URI, initialUri)
            addFlags(
                Intent.FLAG_GRANT_READ_URI_PERMISSION or
                    Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                    Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION or
                    Intent.FLAG_GRANT_PREFIX_URI_PERMISSION,
            )
        }
    }

    suspend fun onUsbTreeGranted(expectedUuid: String?, treeUri: Uri): PersistedUsbRoot? =
        withContext(ioDispatcher) {
            val uriStr = treeUri.toString()
            if (masterFolderBridge.isSafUri(uriStr)) {
                masterFolderBridge.takePersistablePermission(treeUri)
            }
            if (!masterFolderBridge.isAccessible(uriStr)) {
                return@withContext null
            }
            val resolvedUuid = masterFolderBridge.extractVolumeUuid(uriStr)
                ?: expectedUuid?.takeIf { it.isNotBlank() }
                ?: return@withContext null

            val storageManager = context.getSystemService(Context.STORAGE_SERVICE) as? StorageManager
            val matchingVol = storageManager?.storageVolumes?.firstOrNull {
                volumeUuid(it).equals(resolvedUuid, ignoreCase = true)
            }
            val label = resolveVolumeLabel(matchingVol, resolvedUuid, hasUsbMassStorageDevice())
            val root = PersistedUsbRoot(
                volumeUuid = resolvedUuid,
                treeUri = uriStr,
                label = label,
                lastUsedEpochMs = System.currentTimeMillis(),
            )
            settingsRepository.saveUsbRoot(root)
            refreshInternal()
            root
        }

    fun close() {
        delayedRescanJob?.cancel()
        runCatching { mediaReceiver?.let { context.unregisterReceiver(it) } }
        runCatching { usbReceiver?.let { context.unregisterReceiver(it) } }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val storageManager = context.getSystemService(Context.STORAGE_SERVICE) as? StorageManager
            val cb = storageVolumeCallback as? StorageManager.StorageVolumeCallback
            if (storageManager != null && cb != null) {
                runCatching { storageManager.unregisterStorageVolumeCallback(cb) }
            }
        }
    }

    private suspend fun refreshInternal(): List<DetectedUsbDrive> {
        val settings = runCatching { settingsRepository.getCurrentSettings() }.getOrNull()
        val primaryUuid = masterFolderBridge.extractVolumeUuid(settings?.masterFolderUri)
        val persistedRoots = runCatching { settingsRepository.getPersistedUsbRoots() }.getOrDefault(emptyList())
        val persistedByUuid = persistedRoots.associateBy { it.volumeUuid.lowercase() }

        val storageManager = context.getSystemService(Context.STORAGE_SERVICE) as? StorageManager
        val volumes = runCatching { storageManager?.storageVolumes.orEmpty() }.getOrDefault(emptyList())
        val usbMassStorageAttached = hasUsbMassStorageDevice()

        val detected = ArrayList<DetectedUsbDrive>()
        for (vol in volumes) {
            if (!vol.isRemovable || vol.isPrimary || vol.isEmulated) continue
            val state = vol.state
            val isMounted = state == Environment.MEDIA_MOUNTED || state == Environment.MEDIA_MOUNTED_READ_ONLY
            if (!isMounted) continue

            val uuid = volumeUuid(vol) ?: continue
            if (primaryUuid != null && uuid.equals(primaryUuid, ignoreCase = true)) {
                // Never treat the user's configured Primary SD card as an external USB pendrive
                continue
            }

            val saved = persistedByUuid[uuid.lowercase()]
            val grantedUri = saved?.treeUri
            val isReady = if (!grantedUri.isNullOrBlank()) {
                val uri = Uri.parse(grantedUri)
                val hasPerm = if (masterFolderBridge.isSafUri(grantedUri)) {
                    masterFolderBridge.hasPersistedPermission(uri)
                } else {
                    true
                }
                hasPerm && masterFolderBridge.isAccessible(grantedUri)
            } else {
                false
            }

            val label = resolveVolumeLabel(vol, uuid, usbMassStorageAttached)
            val availableBytes = when {
                isReady && grantedUri != null -> masterFolderBridge.getAvailableSpaceBytes(grantedUri)
                else -> probeVolumeAvailableBytes(vol, uuid)
            }

            detected.add(
                DetectedUsbDrive(
                    uuid = uuid,
                    label = label,
                    isMounted = true,
                    grantedTreeUri = grantedUri,
                    isReady = isReady,
                    availableBytes = availableBytes,
                ),
            )
        }

        val sorted = detected.sortedWith(
            compareByDescending<DetectedUsbDrive> { it.isReady }
                .thenBy { it.label.lowercase() },
        )
        _drives.value = sorted
        return sorted
    }

    private fun hasUsbMassStorageDevice(): Boolean {
        val usbManager = context.getSystemService(Context.USB_SERVICE) as? UsbManager ?: return false
        val devices = runCatching { usbManager.deviceList.values }.getOrDefault(emptyList())
        for (dev in devices) {
            if (dev.deviceClass == UsbConstants.USB_CLASS_MASS_STORAGE) return true
            for (i in 0 until dev.interfaceCount) {
                if (dev.getInterface(i).interfaceClass == UsbConstants.USB_CLASS_MASS_STORAGE) {
                    return true
                }
            }
        }
        return false
    }

    private fun volumeUuid(vol: StorageVolume): String? {
        val direct = vol.uuid?.takeIf { it.isNotBlank() }
        if (direct != null) return direct
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val dirName = runCatching { vol.directory?.name }.getOrNull()
            if (!dirName.isNullOrBlank()) return dirName
        }
        return null
    }

    private fun resolveVolumeLabel(
        vol: StorageVolume?,
        uuid: String,
        usbMassStorageAttached: Boolean,
    ): String {
        val desc = runCatching { vol?.getDescription(context) }.getOrNull()?.trim().orEmpty()
        if (desc.isNotBlank()) {
            if (desc.contains("USB", ignoreCase = true) ||
                desc.contains("drive", ignoreCase = true) ||
                usbMassStorageAttached
            ) {
                return desc
            }
            return desc
        }
        return "USB ($uuid)"
    }

    private fun probeVolumeAvailableBytes(vol: StorageVolume, uuid: String): Long? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val dir = runCatching { vol.directory }.getOrNull()
            if (dir != null && dir.exists()) {
                runCatching { StatFs(dir.absolutePath).availableBytes }.getOrNull()?.let { return it }
            }
        }
        val storageDir = File("/storage/$uuid")
        if (storageDir.exists()) {
            return runCatching { StatFs(storageDir.absolutePath).availableBytes }.getOrNull()
        }
        return null
    }

    private fun registerHotplugListeners() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val storageManager = context.getSystemService(Context.STORAGE_SERVICE) as? StorageManager
            if (storageManager != null) {
                val callback = object : StorageManager.StorageVolumeCallback() {
                    override fun onStateChanged(volume: StorageVolume) {
                        refreshNow()
                    }
                }
                storageVolumeCallback = callback
                runCatching {
                    storageManager.registerStorageVolumeCallback(
                        Executors.newSingleThreadExecutor(),
                        callback,
                    )
                }
            }
        }

        val mediaFilter = IntentFilter().apply {
            addAction(Intent.ACTION_MEDIA_MOUNTED)
            addAction(Intent.ACTION_MEDIA_UNMOUNTED)
            addAction(Intent.ACTION_MEDIA_EJECT)
            addAction(Intent.ACTION_MEDIA_BAD_REMOVAL)
            addDataScheme("file")
        }
        val mReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                refreshNow()
            }
        }
        mediaReceiver = mReceiver
        runCatching {
            ContextCompat.registerReceiver(context, mReceiver, mediaFilter, ContextCompat.RECEIVER_NOT_EXPORTED)
        }

        val usbFilter = IntentFilter().apply {
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
        }
        val uReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent?.action == UsbManager.ACTION_USB_DEVICE_ATTACHED) {
                    lastUsbAttachElapsedMs = System.currentTimeMillis()
                    refreshNow()
                    delayedRescanJob?.cancel()
                    delayedRescanJob = scope.launch {
                        delay(500L)
                        refreshInternal()
                        delay(700L)
                        refreshInternal()
                    }
                } else {
                    refreshNow()
                }
            }
        }
        usbReceiver = uReceiver
        runCatching {
            ContextCompat.registerReceiver(context, uReceiver, usbFilter, ContextCompat.RECEIVER_NOT_EXPORTED)
        }
    }
}
