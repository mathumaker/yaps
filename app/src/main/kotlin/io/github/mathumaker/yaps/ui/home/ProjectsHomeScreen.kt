package io.github.mathumaker.yaps.ui.home

import android.content.ActivityNotFoundException
import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.DriveFileMove
import androidx.compose.material.icons.outlined.Camera
import androidx.compose.material.icons.outlined.CleaningServices
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.Contrast
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.DocumentScanner
import androidx.compose.material.icons.outlined.DriveFileRenameOutline
import androidx.compose.material.icons.outlined.FileCopy
import androidx.compose.material.icons.outlined.IosShare
import androidx.compose.material.icons.outlined.PhotoLibrary
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.SdCard
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.Smartphone
import androidx.compose.material.icons.outlined.Sync
import androidx.compose.material.icons.outlined.Usb
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.mathumaker.yaps.core.designsystem.components.HairlineDivider
import io.github.mathumaker.yaps.core.designsystem.theme.YapsColors
import io.github.mathumaker.yaps.core.designsystem.theme.LocalYapsMono
import io.github.mathumaker.yaps.core.link.TransferMode
import io.github.mathumaker.yaps.core.model.ProjectSummary
import io.github.mathumaker.yaps.core.model.formatByteSize
import io.github.mathumaker.yaps.core.storage.DetectedUsbDrive
import io.github.mathumaker.yaps.core.storage.StorageSource

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ProjectsHomeScreen(
    onOpenProject: (String) -> Unit,
    onStartNewScan: (String) -> Unit,
    onOpenEditorAfterImport: (String) -> Unit,
    onOpenClearStorage: (String) -> Unit,
    onOpenSettings: () -> Unit,
    onOpenOnboarding: () -> Unit,
    onToggleTheme: () -> Unit,
    viewModel: ProjectsHomeViewModel = hiltViewModel(),
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val haptic = LocalHapticFeedback.current
    val snackbarHostState = remember { SnackbarHostState() }

    var sheetProject by remember { mutableStateOf<ProjectSummary?>(null) }
    var renameTarget by remember { mutableStateOf<ProjectSummary?>(null) }
    var deleteTarget by remember { mutableStateOf<ProjectSummary?>(null) }

    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        viewModel.onScreenResumed()
    }

    LifecycleEventEffect(Lifecycle.Event.ON_PAUSE) {
        viewModel.onScreenPaused()
    }

    val importPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenMultipleDocuments(),
    ) { uris ->
        if (uris.isNotEmpty()) {
            viewModel.importImagesAsNewProject(uris)
        }
    }

    val usbGrantLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        viewModel.onUsbGrantResult(result.data?.data)
    }

    LaunchedEffect(viewModel) {
        viewModel.events.collect { event ->
            when (event) {
                is ProjectsHomeEvent.OpenScanner -> onStartNewScan(event.projectId)
                is ProjectsHomeEvent.OpenEditorAfterImport -> onOpenEditorAfterImport(event.projectId)
                is ProjectsHomeEvent.LaunchUsbGrant -> {
                    try {
                        usbGrantLauncher.launch(event.intent)
                    } catch (_: ActivityNotFoundException) {
                        viewModel.showMessage("No system folder picker available for USB drive.")
                    }
                }
                is ProjectsHomeEvent.SharePdf -> {
                    val shareIntent = Intent(Intent.ACTION_SEND).apply {
                        type = "application/pdf"
                        putExtra(Intent.EXTRA_STREAM, event.uri)
                        putExtra(Intent.EXTRA_SUBJECT, event.fileName)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    try {
                        context.startActivity(Intent.createChooser(shareIntent, "Share ${event.fileName}"))
                    } catch (_: ActivityNotFoundException) {
                        val dismissJob = launch {
                            delay(1500L)
                            snackbarHostState.currentSnackbarData?.dismiss()
                        }
                        try {
                            snackbarHostState.showSnackbar("No app available to share PDFs.", duration = SnackbarDuration.Indefinite)
                        } finally {
                            dismissJob.cancel()
                        }
                    }
                }
                is ProjectsHomeEvent.ShowMessage -> {
                    val dismissJob = launch {
                        delay(1500L)
                        snackbarHostState.currentSnackbarData?.dismiss()
                    }
                    try {
                        snackbarHostState.showSnackbar(event.message, duration = SnackbarDuration.Indefinite)
                    } finally {
                        dismissJob.cancel()
                    }
                }
            }
        }
    }

    val isDark = MaterialTheme.colorScheme.surface.luminance() < 0.5f
    val dangerTint = if (isDark) YapsColors.Danger else YapsColors.DangerStrong

    Scaffold(
        modifier = Modifier.fillMaxSize(),
        containerColor = MaterialTheme.colorScheme.surface,
        contentColor = MaterialTheme.colorScheme.onSurface,
        snackbarHost = {
            SnackbarHost(
                hostState = snackbarHostState,
                modifier = Modifier
                    .navigationBarsPadding()
                    .padding(bottom = 84.dp),
            )
        },
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .statusBarsPadding(),
            ) {
                // Minimal Top Bar
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 16.dp, end = 10.dp, top = 16.dp, bottom = 12.dp),
                    verticalAlignment = Alignment.Top,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            text = "Scans",
                            style = MaterialTheme.typography.headlineLarge,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        StorageSourceSwitcherRow(
                            primaryDisplayPath = uiState.primaryDisplayPath.ifBlank { uiState.masterDisplayPath },
                            activeSource = uiState.activeSource,
                            detectedUsbDrives = uiState.detectedUsbDrives,
                            onPrimaryClick = {
                                if (uiState.activeSource is StorageSource.UsbPendrive) {
                                    viewModel.switchToPrimary()
                                } else {
                                    onOpenOnboarding()
                                }
                            },
                            onUsbClick = { drive -> viewModel.onUsbPillClicked(drive) },
                        )
                    }

                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        IconButton(
                            onClick = onToggleTheme,
                            modifier = Modifier
                                .size(40.dp)
                                .testTag("home_theme_toggle_btn"),
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.Contrast,
                                contentDescription = "Toggle light or dark mode",
                                tint = MaterialTheme.colorScheme.onSurface,
                                modifier = Modifier.size(20.dp),
                            )
                        }
                        IconButton(
                            onClick = onOpenSettings,
                            modifier = Modifier
                                .size(40.dp)
                                .testTag("home_settings_btn"),
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.Settings,
                                contentDescription = "Settings",
                                tint = MaterialTheme.colorScheme.onSurface,
                                modifier = Modifier.size(20.dp),
                            )
                        }
                    }
                }

                // Subtle non-blocking refresh bar when updating existing list
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(2.dp),
                ) {
                    if (uiState.isRefreshing && uiState.projects.isNotEmpty()) {
                        LinearProgressIndicator(
                            modifier = Modifier
                                .fillMaxSize()
                                .testTag("home_refresh_indicator"),
                            color = YapsColors.Primary,
                            trackColor = Color.Transparent,
                        )
                    }
                }

                // Inline Busy Banner (import/duplicate/create)
                if (uiState.isBusy && uiState.busyLabel != null) {
                    Surface(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 4.dp),
                        shape = RoundedCornerShape(6.dp),
                        color = MaterialTheme.colorScheme.surfaceVariant,
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(16.dp),
                                strokeWidth = 2.dp,
                                color = YapsColors.Primary,
                            )
                            Text(
                                text = uiState.busyLabel.orEmpty(),
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                        }
                    }
                }

                // Main Content Area
                when {
                    uiState.isLoading -> {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .weight(1f),
                            contentAlignment = Alignment.Center,
                        ) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(24.dp),
                                strokeWidth = 2.dp,
                                color = YapsColors.Primary,
                            )
                        }
                    }

                    !uiState.masterAccessible -> {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .weight(1f)
                                .padding(horizontal = 16.dp, vertical = 8.dp),
                        ) {
                            MasterFolderRecoveryBanner(
                                displayPath = uiState.masterDisplayPath,
                                isDark = isDark,
                                onRetry = { viewModel.refresh() },
                                onSwitchFolder = onOpenOnboarding,
                            )
                        }
                    }

                    uiState.projects.isEmpty() -> {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .weight(1f)
                                .padding(horizontal = 16.dp, vertical = 24.dp),
                            contentAlignment = Alignment.TopCenter,
                        ) {
                            EmptyProjectsCard()
                        }
                    }

                    else -> {
                        LazyColumn(
                            modifier = Modifier
                                .fillMaxWidth()
                                .weight(1f)
                                .testTag("home_projects_list"),
                            contentPadding = PaddingValues(
                                start = 16.dp,
                                end = 16.dp,
                                top = 4.dp,
                                bottom = 112.dp,
                            ),
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            items(
                                items = uiState.projects,
                                key = { it.projectId },
                            ) { project ->
                                ProjectSummaryCard(
                                    project = project,
                                    onClick = { onOpenProject(project.projectId) },
                                    onLongClick = {
                                        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                        sheetProject = project
                                    },
                                )
                            }

                            item(key = "long_press_hint") {
                                Text(
                                    text = "Long-press any project folder for options",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    textAlign = TextAlign.Center,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(top = 8.dp),
                                )
                            }
                        }
                    }
                }
            }

            // Fixed Bottom Floating Dual Pills: Scan & Import
            Row(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .navigationBarsPadding()
                    .padding(bottom = 24.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                val pillBg = if (isDark) {
                    MaterialTheme.colorScheme.surfaceContainer
                } else {
                    MaterialTheme.colorScheme.surfaceContainerLowest
                }
                val actionsEnabled = uiState.masterAccessible && !uiState.isBusy

                FloatingActionPill(
                    label = "Scan",
                    icon = Icons.Outlined.Camera,
                    containerColor = pillBg,
                    enabled = actionsEnabled,
                    onClick = { viewModel.startNewScanProject() },
                    modifier = Modifier.testTag("home_scan_btn"),
                )
                FloatingActionPill(
                    label = "Import",
                    icon = Icons.Outlined.PhotoLibrary,
                    containerColor = pillBg,
                    enabled = actionsEnabled,
                    onClick = {
                        try {
                            importPickerLauncher.launch(arrayOf("image/*"))
                        } catch (_: ActivityNotFoundException) {
                            viewModel.showMessage("No document picker available on this device.")
                        }
                    },
                    modifier = Modifier.testTag("home_import_btn"),
                )
            }
        }
    }

    // Long-press context sheet
    sheetProject?.let { activeProject ->
        val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        ModalBottomSheet(
            onDismissRequest = { sheetProject = null },
            sheetState = sheetState,
            containerColor = MaterialTheme.colorScheme.surfaceContainerLowest,
            contentColor = MaterialTheme.colorScheme.onSurface,
            shape = RoundedCornerShape(topStart = 8.dp, topEnd = 8.dp),
            dragHandle = {
                Box(
                    modifier = Modifier
                        .padding(top = 12.dp, bottom = 8.dp)
                        .size(width = 40.dp, height = 4.dp)
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.outlineVariant),
                )
            },
        ) {
            val sendLabel = when (uiState.activeSource) {
                is StorageSource.UsbPendrive -> "Send to Phone"
                is StorageSource.Primary -> "Send to Pendrive"
            }
            val sendIcon = when (uiState.activeSource) {
                is StorageSource.UsbPendrive -> Icons.Outlined.Smartphone
                is StorageSource.Primary -> Icons.Outlined.Usb
            }
            val sendTag = when (uiState.activeSource) {
                is StorageSource.UsbPendrive -> "sheet_send_to_phone"
                is StorageSource.Primary -> "sheet_send_to_pendrive"
            }
            ProjectLongPressSheetContent(
                project = activeProject,
                dangerColor = dangerTint,
                showSendAction = uiState.detectedUsbDrives.isNotEmpty(),
                sendLabel = sendLabel,
                sendIcon = sendIcon,
                sendTag = sendTag,
                onSendToOtherStorage = {
                    sheetProject = null
                    viewModel.onSendToOtherStorageClicked(activeProject)
                },
                onRename = {
                    sheetProject = null
                    renameTarget = activeProject
                },
                onShareLatestPdf = {
                    sheetProject = null
                    viewModel.shareLatestPdf(activeProject.projectId)
                },
                onClearStorage = {
                    sheetProject = null
                    onOpenClearStorage(activeProject.projectId)
                },
                onDuplicate = {
                    sheetProject = null
                    viewModel.duplicateProject(activeProject.projectId)
                },
                onDelete = {
                    sheetProject = null
                    deleteTarget = activeProject
                },
            )
        }
    }

    // Transfer Mode Selection Dialog
    uiState.transferDialog?.let { dialog ->
        TransferProjectDialog(
            state = dialog,
            onDismiss = { viewModel.dismissTransferDialog() },
            onSelectMode = { mode -> viewModel.executeTransfer(mode) },
        )
    }

    // Non-dismissible Transfer Progress Dialog
    uiState.activeTransfer?.let { transfer ->
        TransferProgressDialog(transfer = transfer)
    }

    // Rename Dialog
    renameTarget?.let { target ->
        RenameProjectDialog(
            initialName = target.name,
            onDismiss = { renameTarget = null },
            onConfirm = { updatedName ->
                renameTarget = null
                viewModel.renameProject(target.projectId, updatedName)
            },
        )
    }

    // Delete Project Confirmation Dialog
    deleteTarget?.let { target ->
        AlertDialog(
            onDismissRequest = { deleteTarget = null },
            containerColor = MaterialTheme.colorScheme.surfaceContainerLowest,
            shape = RoundedCornerShape(8.dp),
            title = {
                Text(
                    text = "Delete project?",
                    style = MaterialTheme.typography.titleLarge,
                    color = MaterialTheme.colorScheme.onSurface,
                )
            },
            text = {
                Text(
                    text = "This permanently deletes \"${target.name}\" and all its source images, renders, and PDFs (${formatByteSize(target.totalBytes)} freed).",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        deleteTarget = null
                        viewModel.deleteProject(target)
                    },
                    modifier = Modifier.testTag("confirm_delete_project_btn"),
                ) {
                    Text(
                        text = "Delete",
                        style = MaterialTheme.typography.labelLarge,
                        color = dangerTint,
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = { deleteTarget = null }) {
                    Text(
                        text = "Cancel",
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            },
        )
    }
}

@Composable
private fun StorageSourceSwitcherRow(
    primaryDisplayPath: String,
    activeSource: StorageSource,
    detectedUsbDrives: List<DetectedUsbDrive>,
    onPrimaryClick: () -> Unit,
    onUsbClick: (DetectedUsbDrive) -> Unit,
) {
    val hasUsb = detectedUsbDrives.isNotEmpty()
    val isPrimaryActive = activeSource is StorageSource.Primary

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState()),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        val isSdCard = primaryDisplayPath.contains("SD Card", ignoreCase = true)
        StorageSourcePill(
            label = primaryDisplayPath.ifBlank { "Select storage folder" },
            icon = if (isSdCard) Icons.Outlined.SdCard else Icons.Outlined.Smartphone,
            isSelected = isPrimaryActive && hasUsb,
            onClick = onPrimaryClick,
            modifier = Modifier.testTag("home_source_primary_pill"),
        )

        detectedUsbDrives.forEachIndexed { index, drive ->
            val isUsbSelected = activeSource is StorageSource.UsbPendrive &&
                activeSource.uuid.equals(drive.uuid, ignoreCase = true)
            val usbTag = if (index == 0) "home_source_usb_pill" else "home_source_usb_pill_${drive.uuid}"
            val pillLabel = drive.label.ifBlank { "USB" }
            val driveIcon = if (pillLabel.contains("sd", ignoreCase = true) && !pillLabel.contains("usb", ignoreCase = true)) {
                Icons.Outlined.SdCard
            } else {
                Icons.Outlined.Usb
            }
            StorageSourcePill(
                label = pillLabel,
                icon = driveIcon,
                isSelected = isUsbSelected,
                onClick = { onUsbClick(drive) },
                modifier = Modifier.testTag(usbTag),
            )
        }
    }
}

@Composable
private fun StorageSourcePill(
    label: String,
    icon: ImageVector,
    isSelected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val bgColor = if (isSelected) {
        MaterialTheme.colorScheme.primaryContainer
    } else {
        MaterialTheme.colorScheme.surfaceVariant
    }
    val borderColor = if (isSelected) {
        YapsColors.Primary
    } else {
        MaterialTheme.colorScheme.outlineVariant
    }
    val contentColor = if (isSelected) {
        MaterialTheme.colorScheme.onPrimaryContainer
    } else {
        MaterialTheme.colorScheme.onSurfaceVariant
    }

    Surface(
        modifier = modifier
            .clip(CircleShape)
            .clickable(role = Role.Button, onClick = onClick),
        shape = CircleShape,
        color = bgColor,
        border = BorderStroke(if (isSelected) 1.5.dp else 1.dp, borderColor),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = contentColor,
                modifier = Modifier.size(13.dp),
            )
            Text(
                text = label,
                style = LocalYapsMono.current.monoSm,
                color = contentColor,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun MasterFolderRecoveryBanner(
    displayPath: String,
    isDark: Boolean,
    onRetry: () -> Unit,
    onSwitchFolder: () -> Unit,
) {
    val warningIconTint = if (isDark) YapsColors.Warning else YapsColors.OnWarning
    val warningBadgeBg = if (isDark) {
        YapsColors.Warning.copy(alpha = 0.16f)
    } else {
        YapsColors.Warning.copy(alpha = 0.35f)
    }
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("home_recovery_banner"),
        shape = RoundedCornerShape(6.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLowest,
        border = BorderStroke(1.dp, YapsColors.Warning.copy(alpha = 0.75f)),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Surface(
                    modifier = Modifier.size(36.dp),
                    shape = RoundedCornerShape(6.dp),
                    color = warningBadgeBg,
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            imageVector = Icons.Outlined.WarningAmber,
                            contentDescription = null,
                            tint = warningIconTint,
                            modifier = Modifier.size(20.dp),
                        )
                    }
                }
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = "Master folder unavailable",
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    if (displayPath.isNotBlank()) {
                        Text(
                            text = displayPath,
                            style = LocalYapsMono.current.monoSm,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }

            Text(
                text = "Your scans folder couldn't be accessed. If stored on an SD card, reinsert it and tap Retry, or switch to another folder.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedButton(
                    onClick = onRetry,
                    shape = RoundedCornerShape(6.dp),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    modifier = Modifier
                        .weight(1f)
                        .testTag("home_recovery_retry_btn"),
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Refresh,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                    )
                    Spacer(modifier = Modifier.size(6.dp))
                    Text(
                        text = "Retry",
                        style = MaterialTheme.typography.labelMedium,
                    )
                }

                Button(
                    onClick = onSwitchFolder,
                    shape = RoundedCornerShape(6.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = YapsColors.Primary,
                        contentColor = YapsColors.OnPrimary,
                    ),
                    modifier = Modifier
                        .weight(1f)
                        .testTag("home_recovery_switch_btn"),
                ) {
                    Text(
                        text = "Switch Folder",
                        style = MaterialTheme.typography.labelMedium,
                    )
                }
            }
        }
    }
}

@Composable
private fun EmptyProjectsCard() {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("home_empty_state"),
        shape = RoundedCornerShape(6.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLowest,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 24.dp, vertical = 32.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Surface(
                modifier = Modifier.size(48.dp),
                shape = RoundedCornerShape(8.dp),
                color = MaterialTheme.colorScheme.surfaceVariant,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = Icons.Outlined.DocumentScanner,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(24.dp),
                    )
                }
            }
            Text(
                text = "No scan projects yet",
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Text(
                text = "Tap Scan to capture documents with live edge detection, or Import to pick photos from your device.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
        }
    }
}

@Composable
private fun FloatingActionPill(
    label: String,
    icon: ImageVector,
    containerColor: Color,
    enabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val alpha = if (enabled) 1f else 0.45f
    Surface(
        modifier = modifier
            .clip(CircleShape)
            .clickable(
                enabled = enabled,
                role = Role.Button,
                onClick = onClick,
            ),
        shape = CircleShape,
        color = containerColor,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        shadowElevation = 3.dp,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 24.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurface.copy(alpha = alpha),
                modifier = Modifier.size(18.dp),
            )
            Text(
                text = label,
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = alpha),
            )
        }
    }
}

@Composable
private fun ProjectLongPressSheetContent(
    project: ProjectSummary,
    dangerColor: Color,
    showSendAction: Boolean,
    sendLabel: String,
    sendIcon: ImageVector,
    sendTag: String,
    onSendToOtherStorage: () -> Unit,
    onRename: () -> Unit,
    onShareLatestPdf: () -> Unit,
    onClearStorage: () -> Unit,
    onDuplicate: () -> Unit,
    onDelete: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .navigationBarsPadding()
            .padding(horizontal = 16.dp)
            .padding(bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // Sheet Header
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            ProjectThumbnailBox(
                thumbnailPath = project.thumbnailPath,
                updatedAt = project.updatedAt,
                processedCount = project.processedCount,
                contentDescription = "${project.name} thumbnail",
                modifier = Modifier.size(width = 44.dp, height = 56.dp),
            )
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    text = project.name,
                    style = MaterialTheme.typography.titleLarge,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                val pdfWord = if (project.pdfCount == 1) "PDF" else "PDFs"
                Text(
                    text = "${formatByteSize(project.totalBytes)} · ${project.sourceCount} source · ${project.pdfCount} $pdfWord",
                    style = LocalYapsMono.current.monoSm,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }

        HairlineDivider(modifier = Modifier.fillMaxWidth())

        // Action Rows
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            if (showSendAction) {
                val leaseSubtitle = project.hostLease?.let { "Editing on PC — take back first" }
                SheetActionRow(
                    label = sendLabel,
                    subtitle = leaseSubtitle,
                    icon = sendIcon,
                    iconColor = YapsColors.Primary,
                    onClick = onSendToOtherStorage,
                    modifier = Modifier.testTag(sendTag),
                )
            }
            SheetActionRow(
                label = "Rename",
                icon = Icons.Outlined.DriveFileRenameOutline,
                onClick = onRename,
                modifier = Modifier.testTag("sheet_action_rename"),
            )
            SheetActionRow(
                label = "Share Latest PDF",
                icon = Icons.Outlined.IosShare,
                onClick = onShareLatestPdf,
                modifier = Modifier.testTag("sheet_action_share_pdf"),
            )
            SheetActionRow(
                label = "Storage & Clear",
                icon = Icons.Outlined.CleaningServices,
                onClick = onClearStorage,
                modifier = Modifier.testTag("sheet_action_clear_storage"),
            )
            SheetActionRow(
                label = "Duplicate",
                icon = Icons.Outlined.ContentCopy,
                onClick = onDuplicate,
                modifier = Modifier.testTag("sheet_action_duplicate"),
            )
        }

        HairlineDivider(modifier = Modifier.fillMaxWidth())

        // Separated Destructive Row
        SheetActionRow(
            label = "Delete Project",
            icon = Icons.Outlined.DeleteOutline,
            contentColor = dangerColor,
            iconColor = dangerColor,
            onClick = onDelete,
            modifier = Modifier.testTag("sheet_action_delete"),
        )
    }
}

@Composable
private fun SheetActionRow(
    label: String,
    icon: ImageVector,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    contentColor: Color = MaterialTheme.colorScheme.onSurface,
    iconColor: Color = MaterialTheme.colorScheme.onSurfaceVariant,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(6.dp))
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = iconColor,
            modifier = Modifier.size(20.dp),
        )
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.bodyMedium,
                color = contentColor,
            )
            if (!subtitle.isNullOrBlank()) {
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun TransferProjectDialog(
    state: TransferDialogState,
    onDismiss: () -> Unit,
    onSelectMode: (TransferMode) -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = MaterialTheme.colorScheme.surfaceContainerLowest,
        shape = RoundedCornerShape(8.dp),
        title = {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = "Send to ${state.targetTitle}",
                    style = MaterialTheme.typography.titleLarge,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    text = state.project.name,
                    style = LocalYapsMono.current.monoSm,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Surface(
                    shape = RoundedCornerShape(6.dp),
                    color = MaterialTheme.colorScheme.surfaceVariant,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 10.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        if (state.isCheckingMatch) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(14.dp),
                                strokeWidth = 2.dp,
                                color = YapsColors.Primary,
                            )
                        }
                        val statusText = when {
                            state.isCheckingMatch ->
                                "Checking ${state.targetShortLabel} for existing copy…"
                            state.matchingProject != null ->
                                "Matching project found on ${state.targetShortLabel} — Update will sync only modified files."
                            else ->
                                "Not on ${state.targetShortLabel} yet — choose Copy or Transfer."
                        }
                        Text(
                            text = statusText,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }

                TransferOptionCard(
                    title = "Update",
                    subtitle = if (state.matchingProject != null) {
                        "Sync modified files"
                    } else {
                        "Not found — will copy as new"
                    },
                    icon = Icons.Outlined.Sync,
                    enabled = !state.isCheckingMatch,
                    onClick = { onSelectMode(TransferMode.UPDATE) },
                    modifier = Modifier.testTag("transfer_mode_update"),
                )

                TransferOptionCard(
                    title = "Copy",
                    subtitle = "Copy full project and keep original on ${state.sourceShortLabel}",
                    icon = Icons.Outlined.FileCopy,
                    enabled = !state.isCheckingMatch,
                    onClick = { onSelectMode(TransferMode.COPY) },
                    modifier = Modifier.testTag("transfer_mode_copy"),
                )

                TransferOptionCard(
                    title = "Transfer",
                    subtitle = if (state.isLeasedOnPc) {
                        "Editing on ${state.leaseHostName ?: "PC"} — take back first"
                    } else {
                        "Moves project and removes it from ${state.sourceShortLabel} after verification"
                    },
                    icon = Icons.AutoMirrored.Outlined.DriveFileMove,
                    enabled = !state.isCheckingMatch && !state.isLeasedOnPc,
                    onClick = { onSelectMode(TransferMode.TRANSFER) },
                    modifier = Modifier.testTag("transfer_mode_transfer"),
                )
            }
        },
        confirmButton = {},
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(
                    text = "Cancel",
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
    )
}

@Composable
private fun TransferOptionCard(
    title: String,
    subtitle: String,
    icon: ImageVector,
    enabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val alpha = if (enabled) 1f else 0.45f
    Surface(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(6.dp))
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick),
        shape = RoundedCornerShape(6.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = YapsColors.Primary.copy(alpha = alpha),
                modifier = Modifier.size(20.dp),
            )
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = alpha),
                )
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = alpha),
                )
            }
        }
    }
}

@Composable
private fun TransferProgressDialog(
    transfer: ActiveTransferProgress,
) {
    val modeLabel = when (transfer.mode) {
        TransferMode.COPY -> "Copying"
        TransferMode.TRANSFER -> "Transferring"
        TransferMode.UPDATE -> "Updating"
    }
    val progress = transfer.progress
    val hasByteProgress = progress.bytesTotal > 0L

    AlertDialog(
        onDismissRequest = {},
        properties = DialogProperties(
            dismissOnBackPress = false,
            dismissOnClickOutside = false,
        ),
        containerColor = MaterialTheme.colorScheme.surfaceContainerLowest,
        shape = RoundedCornerShape(8.dp),
        title = {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = "$modeLabel to ${transfer.targetTitle}",
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    text = transfer.projectName,
                    style = LocalYapsMono.current.monoSm,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = progress.phase,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                if (hasByteProgress) {
                    val fraction = (progress.bytesDone.toFloat() / progress.bytesTotal.toFloat()).coerceIn(0f, 1f)
                    LinearProgressIndicator(
                        progress = { fraction },
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("transfer_progress_bar"),
                        color = YapsColors.Primary,
                    )
                } else {
                    LinearProgressIndicator(
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("transfer_progress_bar"),
                        color = YapsColors.Primary,
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    val filesText = if (progress.filesTotal > 0) {
                        "${progress.filesDone} / ${progress.filesTotal} files"
                    } else {
                        "Preparing…"
                    }
                    Text(
                        text = filesText,
                        style = LocalYapsMono.current.monoSm,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (hasByteProgress) {
                        Text(
                            text = "${formatByteSize(progress.bytesDone)} / ${formatByteSize(progress.bytesTotal)}",
                            style = LocalYapsMono.current.monoSm,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        },
        confirmButton = {},
    )
}

@Composable
private fun RenameProjectDialog(
    initialName: String,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit,
) {
    var text by remember(initialName) { mutableStateOf(initialName) }
    val trimmed = text.trim()

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = MaterialTheme.colorScheme.surfaceContainerLowest,
        shape = RoundedCornerShape(8.dp),
        title = {
            Text(
                text = "Rename project",
                style = MaterialTheme.typography.titleLarge,
                color = MaterialTheme.colorScheme.onSurface,
            )
        },
        text = {
            OutlinedTextField(
                value = text,
                onValueChange = { text = it },
                singleLine = true,
                label = { Text("Project name") },
                shape = RoundedCornerShape(6.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("rename_project_input"),
            )
        },
        confirmButton = {
            TextButton(
                enabled = trimmed.isNotEmpty(),
                onClick = { onConfirm(trimmed) },
                modifier = Modifier.testTag("rename_project_confirm_btn"),
            ) {
                Text(
                    text = "Rename",
                    style = MaterialTheme.typography.labelLarge,
                    color = if (trimmed.isNotEmpty()) YapsColors.Primary else MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(
                    text = "Cancel",
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
    )
}
