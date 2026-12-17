package io.github.mathumaker.yaps.desktop.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Contrast
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Smartphone
import androidx.compose.material.icons.outlined.Usb
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.isSecondaryPressed
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.mathumaker.yaps.core.designsystem.theme.YapsColors
import io.github.mathumaker.yaps.core.link.TransferMode
import io.github.mathumaker.yaps.core.link.WorkingCopyState
import io.github.mathumaker.yaps.core.model.ProjectSummary
import io.github.mathumaker.yaps.desktop.ActiveDesktopSource
import io.github.mathumaker.yaps.desktop.ConnectionState
import io.github.mathumaker.yaps.desktop.DesktopState
import io.github.mathumaker.yaps.desktop.LinkController
import io.github.mathumaker.yaps.desktop.ProjectRow
import io.github.mathumaker.yaps.desktop.RowStatus
import io.github.mathumaker.yaps.desktop.UsbDriveInfo
import io.github.mathumaker.yaps.desktop.engine.ProcessOptions
import io.github.mathumaker.yaps.ui.home.ProjectSummaryCard
import io.github.mathumaker.yaps.ui.link.EditingOnPcBadge
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.swing.Swing
import kotlinx.coroutines.withContext
import java.awt.Desktop
import java.io.File
import javax.swing.JFileChooser

/**
 * The PC's Scans screen: the phone's home list (same cards) for the scans on the connected phone
 * or USB pendrive plus the ones this PC holds. Clicking a scan copies it to PC if needed (progress
 * ring on its card) and opens it in the editor in this window. Right-click (or long-press) a card
 * for Send back / Process all / Open folder / Discard / Cross-source Send.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ScansHome(
    controller: LinkController,
    onOpenEditor: (ProjectRow) -> Unit,
    onToggleTheme: () -> Unit,
) {
    val state by controller.state.collectAsState()
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }
    var processRow by remember { mutableStateOf<ProjectRow?>(null) }
    var discardRow by remember { mutableStateOf<ProjectRow?>(null) }
    var crossSendTarget by remember { mutableStateOf<Pair<ProjectRow, Boolean>?>(null) }

    // Each new log line (copy finished, errors, unplugged...) as a short snackbar, like the phone's messages.
    LaunchedEffect(state.log.size) {
        val line = state.log.lastOrNull() ?: return@LaunchedEffect
        snackbar.currentSnackbarData?.dismiss()
        snackbar.showSnackbar(line.text, duration = if (line.isError) SnackbarDuration.Long else SnackbarDuration.Short)
    }

    fun open(row: ProjectRow) {
        scope.launch { if (controller.prepareForEditing(row.projectId)) onOpenEditor(currentRow(controller, row)) }
    }

    fun pickUsbFolder(drive: UsbDriveInfo) {
        scope.launch {
            val chosen = chooseUsbFolderDialog(drive)
            if (chosen != null) {
                controller.setUsbScansFolder(chosen)
            }
        }
    }

    Scaffold(
        modifier = Modifier.fillMaxSize(),
        containerColor = MaterialTheme.colorScheme.surface,
        contentColor = MaterialTheme.colorScheme.onSurface,
        snackbarHost = { SnackbarHost(snackbar) },
    ) { inner ->
        Box(Modifier.fillMaxSize().padding(inner), contentAlignment = Alignment.TopCenter) {
            Column(Modifier.widthIn(max = 860.dp).fillMaxSize()) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 10.dp, top = 16.dp, bottom = 12.dp),
                    verticalAlignment = Alignment.Top,
                ) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("Scans", style = MaterialTheme.typography.headlineLarge)
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            PhonePill(
                                state = state,
                                active = state.activeSource == ActiveDesktopSource.PHONE,
                                onActivate = { controller.selectSource(ActiveDesktopSource.PHONE) },
                                onSelectDevice = controller::selectDevice,
                            )
                            UsbPill(
                                state = state,
                                active = state.activeSource == ActiveDesktopSource.USB,
                                onActivate = { controller.selectSource(ActiveDesktopSource.USB) },
                                onSelectDrive = controller::selectUsbDrive,
                                onChangeFolder = { state.selectedUsbDrive?.let(::pickUsbFolder) },
                            )
                        }
                    }
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                        val canRefresh = if (state.activeSource == ActiveDesktopSource.USB) {
                            state.selectedUsbDrive != null
                        } else {
                            state.connected != null
                        }
                        IconButton(
                            onClick = { controller.refreshSoon() },
                            enabled = canRefresh && state.busy == null,
                            modifier = Modifier.size(40.dp),
                        ) {
                            Icon(Icons.Outlined.Refresh, "Refresh the list", modifier = Modifier.size(20.dp))
                        }
                        IconButton(onClick = onToggleTheme, modifier = Modifier.size(40.dp)) {
                            Icon(Icons.Outlined.Contrast, "Toggle light or dark mode", modifier = Modifier.size(20.dp))
                        }
                    }
                }
                Box(Modifier.fillMaxWidth().height(2.dp)) {
                    if (state.refreshing) {
                        LinearProgressIndicator(Modifier.fillMaxSize(), color = YapsColors.Primary, trackColor = Color.Transparent)
                    }
                }
                if (state.activeSource == ActiveDesktopSource.USB && state.usbNeedsFolderSetup && state.selectedUsbDrive != null) {
                    UsbSetupCard(
                        drive = state.selectedUsbDrive!!,
                        onCreateDefault = { controller.createDefaultYapsFolderOnUsb() },
                        onChooseFolder = { pickUsbFolder(state.selectedUsbDrive!!) },
                    )
                } else if (state.projects.isEmpty()) {
                    EmptyState(
                        state = state,
                        onChangeUsbFolder = { state.selectedUsbDrive?.let(::pickUsbFolder) },
                    )
                } else {
                    LazyColumn(
                        modifier = Modifier.fillMaxWidth().weight(1f).testTag("pc_scans_list"),
                        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 32.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        items(state.projects, key = { it.projectId }) { row ->
                            ScanCard(
                                row = row,
                                summary = state.summaries[row.projectId],
                                state = state,
                                onOpen = { open(row) },
                                onSend = { controller.checkin(row.projectId) },
                                onCopy = { controller.checkout(row.projectId) },
                                onProcess = { processRow = row },
                                onDiscard = { discardRow = row },
                                onOpenFolder = {
                                    val dir = if (row.status == RowStatus.ON_THIS_PC || row.status == RowStatus.TAKEN_BACK) {
                                        controller.localDir(row.projectId)
                                    } else if (row.sourceKind == WorkingCopyState.SOURCE_USB &&
                                        state.usbScansRootPath != null &&
                                        row.folderName != null
                                    ) {
                                        File(state.usbScansRootPath!!, row.folderName)
                                    } else {
                                        controller.localDir(row.projectId)
                                    }
                                    openFolder(dir)
                                },
                                onCrossSend = { toUsb -> crossSendTarget = row to toUsb },
                            )
                        }
                        item(key = "hint") {
                            Text(
                                "Click a scan to edit it on this PC · right-click for more",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                textAlign = TextAlign.Center,
                                modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                            )
                        }
                    }
                }
            }
        }
    }

    processRow?.let { row -> ProcessAllDialog(row, onDismiss = { processRow = null }) { opts -> controller.processAll(row.projectId, opts) } }
    discardRow?.let { row ->
        val isUsb = row.sourceKind == WorkingCopyState.SOURCE_USB
        AlertDialog(
            onDismissRequest = { discardRow = null },
            title = { Text(if (isUsb) "Discard PC copy?" else "Discard PC changes?") },
            text = {
                Text(
                    if (isUsb) {
                        "\"${row.name}\" is unlocked on the USB drive and the temporary PC copy in " +
                            "${controller.localDir(row.projectId)} is removed."
                    } else {
                        "\"${row.name}\" is unlocked on the phone and nothing is sent back. " +
                            "The PC copy stays in ${controller.localDir(row.projectId)} until you open it again."
                    },
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    controller.release(row.projectId)
                    discardRow = null
                }) { Text(if (isUsb) "Discard and unlock" else "Discard and unlock") }
            },
            dismissButton = { TextButton(onClick = { discardRow = null }) { Text("Cancel") } },
        )
    }
    crossSendTarget?.let { (row, toUsb) ->
        CrossSourceTransferDialog(
            controller = controller,
            row = row,
            toUsb = toUsb,
            usbDriveName = state.selectedUsbDrive?.displayName ?: "Pendrive",
            onDismiss = { crossSendTarget = null },
            onStart = { mode ->
                controller.sendBetweenPhoneAndUsb(row.projectId, toUsb = toUsb, mode = mode)
                crossSendTarget = null
            },
        )
    }
}

private fun currentRow(controller: LinkController, row: ProjectRow): ProjectRow =
    controller.state.value.projects.firstOrNull { it.projectId == row.projectId } ?: row

@Composable
private fun PhonePill(
    state: DesktopState,
    active: Boolean,
    onActivate: () -> Unit,
    onSelectDevice: (String) -> Unit,
) {
    var menu by remember { mutableStateOf(false) }
    val selected = state.devices.firstOrNull { it.serial == state.selectedSerial }
    val c = state.connection
    val (text, isError) = when {
        state.adbPath == null -> "adb not found · install Android platform-tools" to true
        state.devices.isEmpty() -> "Plug in your phone (USB debugging on)" to false
        selected?.hint != null -> selected.hint!! to true
        c is ConnectionState.Connecting -> "Connecting to ${selected?.label ?: c.serial}…" to false
        c is ConnectionState.Connected -> "${selected?.label ?: c.serial} · connected" to false
        c is ConnectionState.Failed -> c.message to true
        else -> "${state.devices.first().label} · click to connect" to false
    }
    val containerColor = if (active) {
        YapsColors.Primary.copy(alpha = 0.14f)
    } else {
        MaterialTheme.colorScheme.surfaceVariant
    }
    val border = if (active) {
        BorderStroke(1.5.dp, YapsColors.Primary)
    } else {
        BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
    }
    Box {
        Surface(
            modifier = Modifier.clip(CircleShape).testTag("phone_source_pill").clickable {
                onActivate()
                val ready = state.devices.filter { it.isReady }
                if (ready.size > 1) menu = true else ready.firstOrNull()?.let { onSelectDevice(it.serial) }
            },
            shape = CircleShape,
            color = containerColor,
            border = border,
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                Icon(
                    Icons.Outlined.Smartphone,
                    null,
                    tint = if (c is ConnectionState.Connected || active) YapsColors.Primary else MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(14.dp),
                )
                Text(
                    text,
                    style = MaterialTheme.typography.labelMedium,
                    color = when {
                        isError -> MaterialTheme.colorScheme.error
                        active -> MaterialTheme.colorScheme.onSurface
                        else -> MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
            state.devices.filter { it.isReady }.forEach { d ->
                DropdownMenuItem(text = { Text("${d.label} (${d.serial})") }, onClick = {
                    menu = false
                    onActivate()
                    onSelectDevice(d.serial)
                })
            }
        }
    }
}

@Composable
private fun UsbPill(
    state: DesktopState,
    active: Boolean,
    onActivate: () -> Unit,
    onSelectDrive: (String) -> Unit,
    onChangeFolder: () -> Unit,
) {
    var menu by remember { mutableStateOf(false) }
    val drive = state.selectedUsbDrive
    val text = when {
        state.usbDrives.isEmpty() -> "No USB"
        drive != null && state.usbNeedsFolderSetup -> "USB · ${drive.driveLetter} · Set up"
        drive != null -> "USB · ${drive.displayName}"
        else -> "No USB"
    }
    val containerColor = if (active) {
        YapsColors.Primary.copy(alpha = 0.14f)
    } else {
        MaterialTheme.colorScheme.surfaceVariant
    }
    val border = if (active) {
        BorderStroke(1.5.dp, YapsColors.Primary)
    } else {
        BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
    }
    Box {
        Surface(
            modifier = Modifier.clip(CircleShape).testTag("usb_source_pill").clickable {
                when {
                    state.usbDrives.isEmpty() -> onActivate()
                    !active && state.usbDrives.size <= 1 -> onActivate()
                    else -> menu = true
                }
            },
            shape = CircleShape,
            color = containerColor,
            border = border,
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                Icon(
                    Icons.Outlined.Usb,
                    null,
                    tint = if (state.isUsbReady || active) YapsColors.Primary else MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(14.dp),
                )
                Text(
                    text,
                    style = MaterialTheme.typography.labelMedium,
                    color = if (active) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
            state.usbDrives.forEach { d ->
                DropdownMenuItem(
                    text = {
                        val suffix = if (d.volumeSerial == state.selectedUsbSerial) " ✓" else ""
                        Text("${d.displayName}$suffix")
                    },
                    onClick = {
                        menu = false
                        onSelectDrive(d.volumeSerial)
                    },
                )
            }
            if (drive != null) {
                if (state.usbDrives.isNotEmpty()) HorizontalDivider()
                DropdownMenuItem(
                    text = { Text("Change folder…") },
                    onClick = {
                        menu = false
                        onActivate()
                        onChangeFolder()
                    },
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun UsbSetupCard(
    drive: UsbDriveInfo,
    onCreateDefault: () -> Unit,
    onChooseFolder: () -> Unit,
) {
    Box(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 24.dp)) {
        Surface(
            shape = RoundedCornerShape(6.dp),
            color = MaterialTheme.colorScheme.surfaceContainerLowest,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            modifier = Modifier.fillMaxWidth().testTag("usb_setup_card"),
        ) {
            Column(
                modifier = Modifier.fillMaxWidth().padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    "Set up ${drive.displayName}",
                    style = MaterialTheme.typography.titleMedium,
                )
                Text(
                    "No YAPS scans folder was found on this USB drive yet. Create a YAPS folder or choose an existing scans folder.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Button(onClick = onCreateDefault) {
                        Text("Create YAPS folder on ${drive.driveLetter}\\")
                    }
                    OutlinedButton(onClick = onChooseFolder) {
                        Text("Choose existing folder…")
                    }
                }
            }
        }
    }
}

@Composable
private fun EmptyState(
    state: DesktopState,
    onChangeUsbFolder: () -> Unit,
) {
    val isUsb = state.activeSource == ActiveDesktopSource.USB
    val text = when {
        isUsb && state.usbDrives.isEmpty() ->
            "Plug in a USB pendrive to browse, edit, and process scans stored on it."
        isUsb && state.isUsbReady ->
            "No YAPS scans found in ${state.usbScansRootPath}."
        state.adbPath == null ->
            "YAPS needs adb.exe to reach the phone. Install Android platform-tools, or set YAPS_ADB to its path."
        state.connected == null ->
            "Plug in your phone with a USB cable (USB debugging on) to see its scans. Scans copied to this PC show here too."
        else ->
            "No scans on this phone yet (or no master folder chosen in YAPS)."
    }
    Box(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 24.dp)) {
        Surface(
            shape = RoundedCornerShape(6.dp),
            color = MaterialTheme.colorScheme.surfaceContainerLowest,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(
                modifier = Modifier.fillMaxWidth().padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    text,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                )
                if (isUsb && state.isUsbReady) {
                    OutlinedButton(onClick = onChangeUsbFolder) {
                        Text("Change folder…")
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalComposeUiApi::class, ExperimentalFoundationApi::class)
@Composable
private fun ScanCard(
    row: ProjectRow,
    summary: ProjectSummary?,
    state: DesktopState,
    onOpen: () -> Unit,
    onSend: () -> Unit,
    onCopy: () -> Unit,
    onProcess: () -> Unit,
    onDiscard: () -> Unit,
    onOpenFolder: () -> Unit,
    onCrossSend: (toUsb: Boolean) -> Unit,
) {
    var menu by remember { mutableStateOf(false) }
    val busy = state.busy?.takeIf { it.projectId == row.projectId }
    val isUsbRow = row.sourceKind == WorkingCopyState.SOURCE_USB
    val phoneOnline = state.connected != null
    val usbOnline = state.usbDrives.isNotEmpty()
    val sourceOnline = if (isUsbRow) usbOnline else phoneOnline
    val canCrossSend = phoneOnline && state.isUsbReady
    val idle = state.busy == null
    val onPc = row.status == RowStatus.ON_THIS_PC || row.status == RowStatus.TAKEN_BACK
    Box {
        ProjectSummaryCard(
            project = summary?.copy(name = row.name) ?: placeholderSummary(row),
            onClick = { if (busy == null) onOpen() },
            onLongClick = { menu = true },
            modifier = Modifier.onPointerEvent(PointerEventType.Press) { e ->
                if (e.buttons.isSecondaryPressed) menu = true
            },
            footer = { StatusLine(row, busy?.label) },
            trailing = {
                when {
                    busy != null -> ProgressRing(busy.fraction)
                    onPc && sourceOnline && idle -> OutlinedButton(onClick = onSend) {
                        Text(
                            when {
                                row.status == RowStatus.TAKEN_BACK -> "Send as new scan"
                                isUsbRow -> "Send to USB"
                                else -> "Send to phone"
                            },
                        )
                    }
                }
            },
        )
        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
            fun item(label: String, enabled: Boolean = true, action: () -> Unit) =
                @Composable { DropdownMenuItem(text = { Text(label) }, enabled = enabled, onClick = { menu = false; action() }) }
            val items = buildList {
                if (isUsbRow) {
                    when (row.status) {
                        RowStatus.ON_PHONE -> {
                            add(item("Open on this PC", idle, onOpen))
                            add(item("Copy to this PC only", idle && usbOnline, onCopy))
                            if (canCrossSend) {
                                add(item("Send to Phone…", idle) { onCrossSend(false) })
                            }
                        }
                        RowStatus.COPYING -> {
                            add(item("Finish copying and open", idle && usbOnline, onOpen))
                            add(item("Unlock on USB (don't copy)", idle && usbOnline, onDiscard))
                        }
                        RowStatus.ON_THIS_PC -> {
                            add(item("Open", busy == null, onOpen))
                            add(item("Send to USB", idle && usbOnline, onSend))
                            add(item("Process all pages…", idle, onProcess))
                            add(item("Open folder", true, onOpenFolder))
                            add(item("Discard PC copy", idle && usbOnline, onDiscard))
                            if (canCrossSend) {
                                add(item("Send to Phone…", idle) { onCrossSend(false) })
                            }
                        }
                        RowStatus.TAKEN_BACK -> {
                            add(item("Open", busy == null, onOpen))
                            add(item("Send to USB as a new scan", idle && usbOnline, onSend))
                            add(item("Open folder", true, onOpenFolder))
                        }
                        RowStatus.LEASED_ELSEWHERE ->
                            add(item("Being edited on ${row.leaseHostName ?: "another PC"}", false) {})
                    }
                } else {
                    when (row.status) {
                        RowStatus.ON_PHONE -> {
                            add(item("Open on this PC", idle, onOpen))
                            add(item("Copy to this PC only", idle && phoneOnline, onCopy))
                            if (canCrossSend) {
                                add(item("Send to Pendrive…", idle) { onCrossSend(true) })
                            }
                        }
                        RowStatus.COPYING -> {
                            add(item("Finish copying and open", idle && phoneOnline, onOpen))
                            add(item("Unlock on the phone (don't copy)", idle && phoneOnline, onDiscard))
                        }
                        RowStatus.ON_THIS_PC -> {
                            add(item("Open", busy == null, onOpen))
                            add(item("Send back to phone", idle && phoneOnline, onSend))
                            add(item("Process all pages…", idle, onProcess))
                            add(item("Open folder", true, onOpenFolder))
                            add(item("Discard PC changes…", idle && phoneOnline, onDiscard))
                            if (canCrossSend) {
                                add(item("Send to Pendrive…", idle) { onCrossSend(true) })
                            }
                        }
                        RowStatus.TAKEN_BACK -> {
                            add(item("Open", busy == null, onOpen))
                            add(item("Send to phone as a new scan", idle && phoneOnline, onSend))
                            add(item("Open folder", true, onOpenFolder))
                        }
                        RowStatus.LEASED_ELSEWHERE ->
                            add(item("Being edited on ${row.leaseHostName ?: "another PC"}", false) {})
                    }
                }
            }
            items.forEach { it() }
        }
    }
}

private fun placeholderSummary(row: ProjectRow) = ProjectSummary(
    projectId = row.projectId,
    folderName = row.projectId,
    name = row.name,
    totalBytes = 0,
    sourceCount = row.pages,
    activeSourceCount = row.pages,
    deletedSourceCount = 0,
    processedCount = 0,
    pdfCount = 0,
    thumbnailPath = null,
    updatedAt = "",
)

/** Where the scan is (or what is happening to it right now). */
@Composable
private fun StatusLine(row: ProjectRow, busyLabel: String?) {
    if (row.status == RowStatus.LEASED_ELSEWHERE && busyLabel == null) {
        EditingOnPcBadge(row.leaseHostName ?: "another PC")
        return
    }
    val isUsb = row.sourceKind == WorkingCopyState.SOURCE_USB
    val (text, color) = when {
        busyLabel != null -> busyLabel to YapsColors.Primary
        isUsb && row.status == RowStatus.ON_PHONE ->
            "💾 On pendrive · click to edit here" to MaterialTheme.colorScheme.onSurfaceVariant
        isUsb && row.status == RowStatus.COPYING ->
            "💻 Copy not finished · click to resume" to MaterialTheme.colorScheme.tertiary
        isUsb && row.status == RowStatus.TAKEN_BACK ->
            "Changed on pendrive · this PC kept its copy" to MaterialTheme.colorScheme.tertiary
        isUsb && row.leaseHostName == null ->
            "💻 On this PC (USB not connected)" to MaterialTheme.colorScheme.secondary
        isUsb ->
            "💻 On this PC · locked on pendrive" to MaterialTheme.colorScheme.secondary
        row.status == RowStatus.ON_PHONE ->
            "📱 On the phone · click to edit here" to MaterialTheme.colorScheme.onSurfaceVariant
        row.status == RowStatus.COPYING ->
            "💻 Copy not finished · click to resume" to MaterialTheme.colorScheme.tertiary
        row.status == RowStatus.TAKEN_BACK ->
            "Taken back on the phone · this PC kept its copy" to MaterialTheme.colorScheme.tertiary
        row.leaseHostName == null ->
            "💻 On this PC (phone not connected)" to MaterialTheme.colorScheme.secondary
        else ->
            "💻 On this PC · locked on the phone" to MaterialTheme.colorScheme.secondary
    }
    Text(text, style = MaterialTheme.typography.labelMedium, color = color, maxLines = 1, overflow = TextOverflow.Ellipsis)
}

@Composable
private fun ProgressRing(fraction: Float?) {
    Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
        if (fraction != null) {
            CircularProgressIndicator(
                progress = { fraction },
                modifier = Modifier.size(44.dp),
                strokeWidth = 3.dp,
                color = YapsColors.Primary,
                trackColor = MaterialTheme.colorScheme.surfaceVariant,
            )
            Text("${(fraction * 100).toInt()}%", style = MaterialTheme.typography.labelSmall)
        } else {
            CircularProgressIndicator(modifier = Modifier.size(44.dp), strokeWidth = 3.dp, color = YapsColors.Primary)
        }
    }
}

@Composable
private fun ProcessAllDialog(row: ProjectRow, onDismiss: () -> Unit, onStart: (ProcessOptions) -> Unit) {
    var straighten by remember { mutableStateOf(false) }
    var fingers by remember { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Process all pages on this PC") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    "Finds missing crops, renders every page with its filters and writes the PDF with " +
                        "\"${row.name}\"'s export settings. Your edits are kept.",
                )
                Spacer(Modifier.height(6.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = straighten, onCheckedChange = { straighten = it })
                    Text("Straighten text on every page")
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = fingers, onCheckedChange = { fingers = it })
                    Text("Find and erase fingers on every page")
                }
            }
        },
        confirmButton = {
            Button(onClick = {
                onStart(ProcessOptions(straightenAll = straighten, detectFingersAll = fingers))
                onDismiss()
            }) { Text("Start") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
private fun CrossSourceTransferDialog(
    controller: LinkController,
    row: ProjectRow,
    toUsb: Boolean,
    usbDriveName: String,
    onDismiss: () -> Unit,
    onStart: (TransferMode) -> Unit,
) {
    val destLabel = if (toUsb) usbDriveName else "Phone"
    var existingMatch by remember { mutableStateOf<String?>(null) }
    var checked by remember { mutableStateOf(false) }
    LaunchedEffect(row.projectId, toUsb) {
        existingMatch = controller.findCrossSourceMatch(row, toUsb = toUsb)
        checked = true
    }
    var selectedMode by remember(existingMatch, checked) {
        mutableStateOf(if (existingMatch != null) TransferMode.UPDATE else TransferMode.COPY)
    }
    val transferAllowed = row.status == RowStatus.ON_PHONE && row.leaseHostName == null

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Send \"${row.name}\" to $destLabel") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (checked && existingMatch != null) {
                    Text(
                        "A matching scan (\"$existingMatch\") already exists on $destLabel.",
                        style = MaterialTheme.typography.bodySmall,
                        color = YapsColors.Primary,
                    )
                } else if (checked) {
                    Text(
                        "No matching scan found on $destLabel yet.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                TransferModeOption(
                    title = "Copy",
                    subtitle = "Keep on source and create a copy on $destLabel.",
                    selected = selectedMode == TransferMode.COPY,
                    enabled = true,
                    onClick = { selectedMode = TransferMode.COPY },
                )
                TransferModeOption(
                    title = "Transfer (Move)",
                    subtitle = if (transferAllowed) {
                        "Copy, verify every file, then delete the source copy."
                    } else {
                        "Unavailable while edited on PC — send back first."
                    },
                    selected = selectedMode == TransferMode.TRANSFER,
                    enabled = transferAllowed,
                    onClick = { if (transferAllowed) selectedMode = TransferMode.TRANSFER },
                )
                TransferModeOption(
                    title = "Update",
                    subtitle = if (existingMatch != null) {
                        "Sync only changed renders, masks, and PDFs into \"$existingMatch\"."
                    } else {
                        "No match on $destLabel — behaves like Copy."
                    },
                    selected = selectedMode == TransferMode.UPDATE,
                    enabled = true,
                    onClick = { selectedMode = TransferMode.UPDATE },
                )
            }
        },
        confirmButton = {
            Button(onClick = { onStart(selectedMode) }) {
                Text(
                    when (selectedMode) {
                        TransferMode.COPY -> "Copy"
                        TransferMode.TRANSFER -> "Move"
                        TransferMode.UPDATE -> "Update"
                    },
                )
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
private fun TransferModeOption(
    title: String,
    subtitle: String,
    selected: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    Surface(
        modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(6.dp)).clickable(enabled = enabled, onClick = onClick),
        shape = RoundedCornerShape(6.dp),
        color = if (selected) YapsColors.Primary.copy(alpha = 0.08f) else MaterialTheme.colorScheme.surfaceContainerLowest,
        border = BorderStroke(
            1.dp,
            if (selected) YapsColors.Primary else MaterialTheme.colorScheme.outlineVariant,
        ),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            RadioButton(selected = selected, onClick = onClick, enabled = enabled)
            Column(Modifier.weight(1f)) {
                Text(
                    title,
                    style = MaterialTheme.typography.titleSmall,
                    color = if (enabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

private suspend fun chooseUsbFolderDialog(drive: UsbDriveInfo): File? = withContext(Dispatchers.Swing) {
    val chooser = JFileChooser(File(drive.rootPath)).apply {
        dialogTitle = "Choose YAPS scans folder on ${drive.displayName}"
        fileSelectionMode = JFileChooser.DIRECTORIES_ONLY
        isAcceptAllFileFilterUsed = false
    }
    if (chooser.showOpenDialog(null) == JFileChooser.APPROVE_OPTION) {
        chooser.selectedFile
    } else {
        null
    }
}

private fun openFolder(dir: File) {
    runCatching { if (Desktop.isDesktopSupported()) Desktop.getDesktop().open(dir) }
}

/**
 * Closing YAPS while scans are still on this PC: the phone / USB pendrive keeps the only lasting
 * copy, so they are sent back (or discarded) and every scan file on the PC is deleted before exit.
 */
@Composable
fun CloseDialog(controller: LinkController, onExit: () -> Unit, onCancel: () -> Unit) {
    val state by controller.state.collectAsState()
    val scope = rememberCoroutineScope()
    val held = remember { controller.heldCopies() }
    var working by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf<String?>(null) }

    val phoneOnline = state.connected != null
    val needPhone = held.any { it.sendable && it.sourceKind != WorkingCopyState.SOURCE_USB }
    val missingUsbLabels = held
        .filter { it.sendable && it.sourceKind == WorkingCopyState.SOURCE_USB }
        .filter { h ->
            h.usbVolumeSerial == null ||
                state.usbDrives.none { it.volumeSerial.equals(h.usbVolumeSerial, ignoreCase = true) }
        }
        .map { it.sourceLabel }
        .distinct()
    val allSendableReady = (!needPhone || phoneOnline) && missingUsbLabels.isEmpty()

    fun run(send: Boolean) {
        working = true
        failed = null
        scope.launch {
            if (controller.closeOut(send)) {
                onExit()
            } else {
                working = false
                failed = state.log.lastOrNull { it.isError }?.text ?: "Sending failed."
            }
        }
    }
    AlertDialog(
        onDismissRequest = { if (!working) onCancel() },
        title = { Text("Close YAPS?") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Your phone / USB drives keep the only lasting copy of your scans; this PC's temporary copies are deleted when YAPS closes. Still on this PC:")
                held.forEach { h ->
                    Text(
                        "• ${h.name} (${h.sourceLabel})" + when {
                            !h.sendable -> " (copy not finished: nothing to send)"
                            h.takenBack -> " (changed on source: goes back as a new scan)"
                            else -> ""
                        },
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
                if (needPhone && !phoneOnline) {
                    Text(
                        "The phone is not connected. Plug it in to send Phone scans back.",
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                if (missingUsbLabels.isNotEmpty()) {
                    Text(
                        "Plug in ${missingUsbLabels.joinToString(", ")} to send USB scans back.",
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                if (working) {
                    Text(state.busy?.label ?: "Cleaning up…", style = MaterialTheme.typography.labelMedium, color = YapsColors.Primary)
                    val f = state.busy?.fraction
                    if (f != null) LinearProgressIndicator(progress = { f }, modifier = Modifier.fillMaxWidth())
                    else LinearProgressIndicator(Modifier.fillMaxWidth())
                }
                failed?.let {
                    Text("$it Nothing was deleted.", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                }
            }
        },
        confirmButton = {
            Button(onClick = { run(send = true) }, enabled = !working && allSendableReady && held.any { it.sendable }) {
                Text("Send back and close")
            }
        },
        dismissButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                TextButton(onClick = { run(send = false) }, enabled = !working) { Text("Discard and close") }
                TextButton(onClick = onCancel, enabled = !working) { Text("Cancel") }
            }
        },
    )
}
