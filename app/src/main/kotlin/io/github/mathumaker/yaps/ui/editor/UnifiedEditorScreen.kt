package io.github.mathumaker.yaps.ui.editor

import android.app.Activity
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.outlined.CameraAlt
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Home
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Snackbar
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.mathumaker.yaps.ui.link.EditingOnPcScreen
import io.github.mathumaker.yaps.core.designsystem.theme.YapsColors
import io.github.mathumaker.yaps.core.designsystem.theme.LocalYapsMono
import io.github.mathumaker.yaps.core.model.EditTab
import io.github.mathumaker.yaps.core.model.PageWorkStage
import io.github.mathumaker.yaps.core.pipeline.BatchProgressSummary
import io.github.mathumaker.yaps.ui.editor.arrange.ArrangeTabContent
import io.github.mathumaker.yaps.ui.editor.crop.CropTabContent
import io.github.mathumaker.yaps.ui.editor.export.ExportTabContent
import io.github.mathumaker.yaps.ui.editor.filters.FiltersTabContent
import io.github.mathumaker.yaps.ui.editor.refine.RefineTabContent

@Composable
fun UnifiedEditorScreen(
    projectId: String,
    initialTab: String,
    initialPageId: String,
    onBackToHome: () -> Unit,
    onBackToScanner: (String) -> Unit,
    onInsertAtScanner: (projectId: String, insertAtIndex: Int) -> Unit = { _, _ -> },
    onRescanPage: (projectId: String, pageId: String) -> Unit,
    onDiscardExit: () -> Unit,
    viewModel: EditorViewModel = hiltViewModel(),
    // The PC editor has no scanner: it hides "Save & Back to Scanner" and names its own way out.
    scannerAvailable: Boolean = true,
    saveAndLeaveLabel: String = "Save & Back to Home",
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val isExiting by viewModel.isExiting.collectAsStateWithLifecycle()
    val exitProgress by viewModel.exitProgress.collectAsStateWithLifecycle()
    val adaptiveNudgeNotice by viewModel.adaptiveCropNudgeNotice.collectAsStateWithLifecycle()
    val snackbarHostState = remember { SnackbarHostState() }
    var showExitDialog by remember { mutableStateOf(false) }
    var pageActionTargetId by remember { mutableStateOf<String?>(null) }
    var exitingToScanner by remember { mutableStateOf(false) }

    val onAttemptExit: () -> Unit = {
        if (!isExiting) {
            when {
                pageActionTargetId != null -> {
                    pageActionTargetId = null
                }
                state.fingerEditActive || state.fingerReviewBatchMode -> {
                    viewModel.onCancelFingerEdit()
                }
                state.pendingExportOverwritePrompt != null -> {
                    viewModel.onDismissExportOverwritePrompt()
                }
                state.exportProgress != null -> {
                    viewModel.onPauseExportFromBack()
                }
                else -> {
                    showExitDialog = true
                }
            }
        }
    }

    BackHandler(enabled = !showExitDialog && !isExiting) {
        onAttemptExit()
    }

    LaunchedEffect(projectId, initialTab, initialPageId) {
        viewModel.initialize(
            projectId = projectId,
            initialTab = initialTab,
            initialPageId = initialPageId,
        )
    }

    // PC Link: while the scan is checked out to a PC the editor is replaced by a full-screen
    // state; pending edits were already flushed by the checkout (LinkEditorHooks.quiesceForLink).
    val pcLease = state.manifest?.hostLease
    if (pcLease != null) {
        BackHandler { onBackToHome() }
        EditingOnPcScreen(
            hostName = pcLease.hostName,
            onTakeBack = viewModel::takeBackFromPc,
            onBack = onBackToHome,
        )
        return
    }

    LaunchedEffect(state.activeTab) {
        pageActionTargetId = null
        snackbarHostState.currentSnackbarData?.dismiss()
    }

    LaunchedEffect(state.snackbarMessage) {
        val message = state.snackbarMessage ?: return@LaunchedEffect
        val dismissJob = launch {
            delay(1500L)
            val current = snackbarHostState.currentSnackbarData
            if (current != null && current.visuals.message == message && current.visuals.actionLabel == null) {
                current.dismiss()
            }
        }
        try {
            snackbarHostState.showSnackbar(
                message = message,
                duration = SnackbarDuration.Indefinite,
            )
        } finally {
            dismissJob.cancel()
        }
        viewModel.consumeSnackbar()
    }

    LaunchedEffect(adaptiveNudgeNotice?.batchId) {
        val notice = adaptiveNudgeNotice ?: return@LaunchedEffect
        snackbarHostState.currentSnackbarData?.dismiss()
        val dismissJob = launch {
            delay(4500L)
            val current = snackbarHostState.currentSnackbarData
            if (current != null &&
                current.visuals.message == notice.message &&
                current.visuals.actionLabel == notice.actionLabel
            ) {
                current.dismiss()
            }
        }
        val result = try {
            snackbarHostState.showSnackbar(
                message = notice.message,
                actionLabel = notice.actionLabel,
                duration = SnackbarDuration.Indefinite,
            )
        } finally {
            dismissJob.cancel()
        }
        viewModel.consumeAdaptiveCropNudgeNotice(notice.batchId)
        if (result == SnackbarResult.ActionPerformed) {
            viewModel.onUndoAdaptiveCropNudge()
        }
    }

    // Critical YAPS Theme Split:
    // Crop / Refine / Filters / Arrange -> Always Deep Graphite Studio (#111315)
    // Export -> Dual-Theme (Porcelain White light / Deep Graphite dark)
    val isStudioDark = state.activeTab != EditTab.EXPORT
    val colorScheme = MaterialTheme.colorScheme
    val appIsDark = colorScheme.surface.luminance() < 0.5f

    // Synchronize system status bar icon contrast with active editor tab surface.
    // Restore to app theme contrast (!appIsDark) on dispose rather than snapshotting the
    // previous window flag, because entering Editor from dark ScannerScreen would otherwise
    // snapshot dark icons and leave Home with invisible white-on-white bars on exit.
    val view = LocalView.current
    val latestIsStudioDark by rememberUpdatedState(isStudioDark)
    val latestAppIsDark by rememberUpdatedState(appIsDark)

    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        exitingToScanner = false
        val window = (view.context as? Activity)?.window
        val insetsController = window?.let { WindowCompat.getInsetsController(it, view) }
        if (insetsController != null) {
            val useDarkChrome = latestIsStudioDark || latestAppIsDark
            insetsController.isAppearanceLightStatusBars = !useDarkChrome
            insetsController.isAppearanceLightNavigationBars = !useDarkChrome
        }
    }

    DisposableEffect(view, isStudioDark, appIsDark) {
        val window = (view.context as? Activity)?.window
        val insetsController = window?.let { WindowCompat.getInsetsController(it, view) }
        if (insetsController != null) {
            val useDarkChrome = isStudioDark || appIsDark
            insetsController.isAppearanceLightStatusBars = !useDarkChrome
            insetsController.isAppearanceLightNavigationBars = !useDarkChrome
        }
        onDispose {
            if (insetsController != null && !exitingToScanner) {
                insetsController.isAppearanceLightStatusBars = !appIsDark
                insetsController.isAppearanceLightNavigationBars = !appIsDark
            }
        }
    }

    val canvasBackground = if (isStudioDark) YapsColors.StudioCanvas else colorScheme.surface
    val headerBackground = when {
        isStudioDark -> YapsColors.StudioCanvas
        appIsDark -> colorScheme.surfaceContainerLow
        else -> colorScheme.surfaceContainerLowest
    }
    val headerBorder = if (isStudioDark) YapsColors.StudioBorder else colorScheme.outlineVariant

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(canvasBackground)
            .navigationBarsPadding(),
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            EditorTopChrome(
                state = state,
                isStudioDark = isStudioDark,
                appIsDark = appIsDark,
                headerBackground = headerBackground,
                headerBorder = headerBorder,
                onBack = onAttemptExit,
                onSelectTab = viewModel::selectTab,
            )

            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
            ) {
                when (state.activeTab) {
                    EditTab.CROP -> CropTabContent(
                        state = state,
                        callbacks = viewModel,
                        onLongPressPage = { targetId -> pageActionTargetId = targetId },
                    )

                    EditTab.REFINE -> RefineTabContent(
                        state = state,
                        callbacks = viewModel,
                        onLongPressPage = { targetId -> pageActionTargetId = targetId },
                    )

                    EditTab.FILTERS -> FiltersTabContent(
                        state = state,
                        callbacks = viewModel,
                        onLongPressPage = { targetId -> pageActionTargetId = targetId },
                    )

                    // Wave 10: no Re-scan popup in Arrange — long-press there means "pick up and
                    // move", and opening the popup on the same gesture fired both actions at once.
                    EditTab.ARRANGE -> ArrangeTabContent(
                        state = state,
                        callbacks = viewModel,
                        scannerAvailable = scannerAvailable,
                        onInsertAtIndex = { insertIdx ->
                            viewModel.flushPendingCommitsAndExit {
                                exitingToScanner = true
                                onInsertAtScanner(projectId, insertIdx)
                            }
                        },
                        onLongPressPage = {},
                        onDismissPageActionPopup = { pageActionTargetId = null },
                    )

                    EditTab.EXPORT -> ExportTabContent(
                        state = state,
                        callbacks = viewModel,
                    )
                }
            }
        }

        // Non-intrusive status SnackbarHost — positioned above bottom toolbars/CTA so it NEVER blocks clicks!
        val snackbarBottomOffset = if (state.activeTab == EditTab.EXPORT && state.lastExportedRecord != null) {
            156.dp
        } else {
            92.dp
        }
        SnackbarHost(
            hostState = snackbarHostState,
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .padding(start = 16.dp, end = 16.dp, bottom = snackbarBottomOffset),
        ) { data ->
            val containerColor = if (isStudioDark) YapsColors.StudioElevated else colorScheme.onSurface
            val contentColor = if (isStudioDark) YapsColors.OnStudio else colorScheme.surface
            val actionColor = if (isStudioDark) YapsColors.Primary else colorScheme.inversePrimary
            Snackbar(
                snackbarData = data,
                shape = RoundedCornerShape(6.dp),
                containerColor = containerColor,
                contentColor = contentColor,
                actionColor = actionColor,
            )
        }

        // In-window long-press page action popup ("Re-scan") shared across Crop, Refine, and Arrange.
        // Rendered inside the same Activity window so Arrange drag-to-reorder never loses its pointer stream!
        AnimatedVisibility(
            visible = pageActionTargetId != null,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier.fillMaxSize(),
        ) {
            val targetId = pageActionTargetId
            if (targetId != null) {
                val targetIndex = state.activePages.indexOfFirst { it.pageId == targetId }
                val targetPageNum = if (targetIndex >= 0) targetIndex + 1 else (state.currentPageIndex + 1)
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(Color.Black.copy(alpha = 0.45f))
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                            onClick = { pageActionTargetId = null },
                        )
                        .testTag("page_action_popup_scrim"),
                    contentAlignment = Alignment.Center,
                ) {
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = YapsColors.StudioElevated,
                        border = BorderStroke(1.dp, YapsColors.StudioBorder),
                        shadowElevation = 12.dp,
                        modifier = Modifier
                            .padding(horizontal = 36.dp)
                            .fillMaxWidth()
                            .clickable(
                                interactionSource = remember { MutableInteractionSource() },
                                indication = null,
                                onClick = {},
                            )
                            .testTag("page_action_popup"),
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp, vertical = 14.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Text(
                                text = "Page $targetPageNum",
                                style = MaterialTheme.typography.titleSmall,
                                color = YapsColors.StudioMuted,
                            )
                            Button(
                                onClick = {
                                    pageActionTargetId = null
                                    if (targetIndex >= 0) {
                                        viewModel.onPageSelected(targetIndex)
                                    }
                                    viewModel.flushPendingCommitsBeforeNavigation {
                                        exitingToScanner = true
                                        onRescanPage(projectId, targetId)
                                    }
                                },
                                shape = RoundedCornerShape(6.dp),
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = YapsColors.Primary,
                                    contentColor = YapsColors.OnPrimary,
                                ),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("page_action_rescan_btn"),
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Refresh,
                                    contentDescription = null,
                                    tint = YapsColors.OnPrimary,
                                    modifier = Modifier.size(18.dp),
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                                Text(
                                    text = "Re-scan",
                                    style = MaterialTheme.typography.labelLarge,
                                )
                            }
                            OutlinedButton(
                                onClick = {
                                    pageActionTargetId = null
                                    viewModel.onSoftDeletePage(targetId)
                                },
                                shape = RoundedCornerShape(6.dp),
                                border = BorderStroke(1.dp, YapsColors.Danger.copy(alpha = 0.65f)),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("page_action_delete_btn"),
                            ) {
                                Icon(
                                    imageVector = Icons.Outlined.Delete,
                                    contentDescription = null,
                                    tint = YapsColors.Danger,
                                    modifier = Modifier.size(18.dp),
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                                Text(
                                    text = "Delete page",
                                    style = MaterialTheme.typography.labelLarge,
                                    color = YapsColors.Danger,
                                )
                            }
                        }
                    }
                }
            }
        }

        if (showExitDialog) {
            val dialogBg = if (isStudioDark) YapsColors.StudioElevated else colorScheme.surfaceContainerLowest
            val dialogTitle = if (isStudioDark) YapsColors.OnStudio else colorScheme.onSurface
            val dialogText = if (isStudioDark) YapsColors.StudioMuted else colorScheme.onSurfaceVariant
            val dangerColor = if (isStudioDark || appIsDark) YapsColors.Danger else YapsColors.DangerStrong

            AlertDialog(
                onDismissRequest = { if (!isExiting) showExitDialog = false },
                containerColor = dialogBg,
                titleContentColor = dialogTitle,
                textContentColor = dialogText,
                shape = RoundedCornerShape(8.dp),
                modifier = Modifier.testTag("editor_exit_dialog"),
                title = {
                    Text(
                        text = "Leave editor?",
                        style = MaterialTheme.typography.titleMedium,
                    )
                },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text(
                            text = if (scannerAvailable) {
                                "Save your edits and go back to Scanner or Home, or discard changes made in this session."
                            } else {
                                "Save your edits, or discard changes made in this session."
                            },
                            style = MaterialTheme.typography.bodySmall,
                        )
                        Column(
                            modifier = Modifier.fillMaxWidth(),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            if (scannerAvailable) OutlinedButton(
                                enabled = !isExiting,
                                onClick = {
                                    showExitDialog = false
                                    viewModel.flushPendingCommitsAndExit {
                                        exitingToScanner = true
                                        onBackToScanner(projectId)
                                    }
                                },
                                shape = RoundedCornerShape(6.dp),
                                border = BorderStroke(1.dp, YapsColors.Primary.copy(alpha = 0.65f)),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("editor_exit_save_scanner_btn"),
                            ) {
                                Icon(
                                    imageVector = Icons.Outlined.CameraAlt,
                                    contentDescription = null,
                                    tint = dialogTitle,
                                    modifier = Modifier.size(16.dp),
                                )
                                Spacer(modifier = Modifier.width(6.dp))
                                Text(
                                    text = "Save & Back to Scanner",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = dialogTitle,
                                )
                            }
                            Button(
                                enabled = !isExiting,
                                onClick = {
                                    showExitDialog = false
                                    viewModel.flushPendingCommitsAndExit(onFinished = onBackToHome)
                                },
                                shape = RoundedCornerShape(6.dp),
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = YapsColors.Primary,
                                    contentColor = YapsColors.OnPrimary,
                                ),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("editor_exit_save_home_btn"),
                            ) {
                                Icon(
                                    imageVector = Icons.Outlined.Home,
                                    contentDescription = null,
                                    tint = YapsColors.OnPrimary,
                                    modifier = Modifier.size(16.dp),
                                )
                                Spacer(modifier = Modifier.width(6.dp))
                                Text(
                                    text = saveAndLeaveLabel,
                                    style = MaterialTheme.typography.labelMedium,
                                )
                            }
                        }
                    }
                },
                confirmButton = {
                    TextButton(
                        enabled = !isExiting,
                        onClick = { showExitDialog = false },
                        modifier = Modifier.testTag("editor_exit_cancel_btn"),
                    ) {
                        Text(
                            text = "Cancel",
                            style = MaterialTheme.typography.labelMedium,
                            color = dialogText,
                        )
                    }
                },
                dismissButton = {
                    TextButton(
                        enabled = !isExiting,
                        onClick = {
                            showExitDialog = false
                            viewModel.discardSessionChangesAndExit(onFinished = onDiscardExit)
                        },
                        modifier = Modifier.testTag("editor_exit_discard_btn"),
                    ) {
                        Text(
                            text = "Discard",
                            style = MaterialTheme.typography.labelMedium,
                            color = dangerColor,
                        )
                    }
                },
            )
        }

        // Leaving the editor: block every interaction (taps AND system Back) until the save is on
        // disk, and show what is happening.
        exitProgress?.let { progress ->
            SavingOverlayDialog(
                progress = progress,
                containerColor = if (isStudioDark) YapsColors.StudioElevated else colorScheme.surfaceContainerLowest,
                textColor = if (isStudioDark) YapsColors.OnStudio else colorScheme.onSurface,
            )
        }
    }
}

@Composable
internal fun SavingOverlayDialog(
    progress: ExitProgress,
    containerColor: Color,
    textColor: Color,
) {
    Dialog(
        onDismissRequest = {},
        properties = DialogProperties(dismissOnBackPress = false, dismissOnClickOutside = false),
    ) {
        Surface(
            shape = RoundedCornerShape(8.dp),
            color = containerColor,
            modifier = Modifier.testTag("editor_saving_dialog"),
        ) {
            Column(
                modifier = Modifier
                    .width(280.dp)
                    .padding(horizontal = 20.dp, vertical = 18.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    text = progress.label,
                    style = MaterialTheme.typography.titleSmall,
                    color = textColor,
                )
                val fraction = progress.fraction
                if (fraction != null) {
                    LinearProgressIndicator(
                        progress = { fraction.coerceIn(0f, 1f) },
                        color = YapsColors.Primary,
                        trackColor = textColor.copy(alpha = 0.15f),
                        modifier = Modifier.fillMaxWidth(),
                    )
                } else {
                    LinearProgressIndicator(
                        color = YapsColors.Primary,
                        trackColor = textColor.copy(alpha = 0.15f),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        }
    }
}

@Composable
private fun EditorTopChrome(
    state: EditorUiState,
    isStudioDark: Boolean,
    appIsDark: Boolean,
    headerBackground: Color,
    headerBorder: Color,
    onBack: () -> Unit,
    onSelectTab: (EditTab) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val mono = LocalYapsMono.current
    val primaryInk = if (isStudioDark) YapsColors.OnStudio else colors.onSurface
    val mutedInk = if (isStudioDark) YapsColors.StudioMuted else colors.onSurfaceVariant
    val tabContainerBg = when {
        isStudioDark -> YapsColors.StudioElevated
        appIsDark -> colors.surfaceContainer
        else -> colors.surfaceContainerLow
    }
    val pageCount = state.activePages.size

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(headerBackground)
            .statusBarsPadding(),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            // Top Navigation Row: Left Back pill | Center Page Indicator / Title | Right Status/Count
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    modifier = Modifier.weight(1f),
                    contentAlignment = Alignment.CenterStart,
                ) {
                    Row(
                        modifier = Modifier
                            .clip(CircleShape)
                            .clickable(role = Role.Button, onClick = onBack)
                            .padding(horizontal = 6.dp, vertical = 6.dp)
                            .testTag("editor_back_btn"),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                            contentDescription = "Back",
                            tint = primaryInk,
                            modifier = Modifier.size(18.dp),
                        )
                        Text(
                            text = "Back",
                            style = MaterialTheme.typography.labelMedium,
                            color = primaryInk,
                            maxLines = 1,
                        )
                    }
                }

                // Center title / counter
                Box(
                    modifier = Modifier.weight(1.4f),
                    contentAlignment = Alignment.Center,
                ) {
                    when (state.activeTab) {
                        EditTab.EXPORT -> {
                            Text(
                                text = state.projectName.ifBlank { "Export PDF" },
                                style = MaterialTheme.typography.titleMedium,
                                color = primaryInk,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                textAlign = TextAlign.Center,
                            )
                        }

                        EditTab.ARRANGE -> {
                            Text(
                                text = "$pageCount ${if (pageCount == 1) "page" else "pages"}",
                                style = mono.monoMd,
                                color = primaryInk,
                                maxLines = 1,
                                textAlign = TextAlign.Center,
                            )
                        }

                        EditTab.CROP, EditTab.REFINE, EditTab.FILTERS -> {
                            val currentNumber = if (pageCount > 0) {
                                state.currentPageIndex.coerceIn(0, pageCount - 1) + 1
                            } else {
                                0
                            }
                            Text(
                                text = "$currentNumber / $pageCount",
                                style = mono.monoMd,
                                color = primaryInk,
                                maxLines = 1,
                                textAlign = TextAlign.Center,
                                modifier = Modifier.testTag("editor_page_counter"),
                            )
                        }
                    }
                }

                // Right slot: non-blocking batch progress badge and/or "<N>p" on Export
                Box(
                    modifier = Modifier.weight(1f),
                    contentAlignment = Alignment.CenterEnd,
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        if (state.batchSummary.isActive) {
                            BatchProgressBadge(
                                summary = state.batchSummary,
                                isStudioDark = isStudioDark,
                            )
                        }
                        if (state.activeTab == EditTab.EXPORT) {
                            Text(
                                text = "${pageCount}p",
                                style = mono.monoSm,
                                color = mutedInk,
                                maxLines = 1,
                            )
                        }
                    }
                }
            }

            // 5-Tab Segmented Mode Bar (Crop | Refine | Filters | Arrange | Export)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(6.dp))
                    .background(tabContainerBg)
                    .border(1.dp, headerBorder, RoundedCornerShape(6.dp))
                    .padding(4.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                EditTab.entries.forEach { tab ->
                    val isSelected = state.activeTab == tab
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .clip(RoundedCornerShape(4.dp))
                            .background(if (isSelected) YapsColors.Primary else Color.Transparent)
                            .semantics { selected = isSelected }
                            .clickable(role = Role.Tab) { onSelectTab(tab) }
                            .padding(vertical = 6.dp)
                            .testTag("editor_tab_${tab.name}"),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = tab.title,
                            style = MaterialTheme.typography.labelMedium,
                            color = if (isSelected) YapsColors.OnPrimary else mutedInk,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }

        HorizontalDivider(thickness = 1.dp, color = headerBorder)
    }
}

@Composable
private fun BatchProgressBadge(
    summary: BatchProgressSummary,
    isStudioDark: Boolean,
) {
    val colors = MaterialTheme.colorScheme
    val mono = LocalYapsMono.current
    val bg = if (isStudioDark) YapsColors.StudioElevated else colors.surfaceContainer
    val border = if (isStudioDark) YapsColors.StudioBorder else colors.outlineVariant
    val textColor = if (isStudioDark) YapsColors.OnStudio else colors.onSurface

    // Wave 10: headline the stage that is actually being worked on, counted in PAGES for that
    // stage (the old "completed/total" summed tasks across every stage, so a 143-page scan read
    // like "412/530"). Tap to see every stage.
    val headline = summary.headlineStage
    val headProgress = headline?.let { summary.stageProgress[it] }
    val otherActive = summary.stageProgress.count { (stage, p) -> stage != headline && p.pending > 0 }
    var expanded by remember { mutableStateOf(false) }

    Box {
        Surface(
            shape = CircleShape,
            color = bg,
            border = BorderStroke(1.dp, border),
            modifier = Modifier
                .clip(CircleShape)
                .clickable { expanded = true }
                .testTag("editor_batch_badge"),
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                CircularProgressIndicator(
                    modifier = Modifier.size(10.dp),
                    strokeWidth = 1.5.dp,
                    color = YapsColors.Primary,
                    trackColor = border,
                )
                // Two compact lines so the count never gets clipped in the narrow header slot:
                //   🎨 Filters
                //   12/143 +1
                Column(horizontalAlignment = Alignment.Start) {
                    if (headline != null && headProgress != null) {
                        Text(
                            text = "${stageEmoji(headline)} ${stageShortLabel(headline)}",
                            style = mono.monoSm,
                            color = textColor,
                            maxLines = 1,
                            softWrap = false,
                            modifier = Modifier.testTag("editor_batch_badge_label"),
                        )
                        Text(
                            text = "${headProgress.done}/${headProgress.total}" + if (otherActive > 0) " +$otherActive" else "",
                            style = mono.monoSm,
                            color = textColor.copy(alpha = 0.75f),
                            maxLines = 1,
                            softWrap = false,
                            modifier = Modifier.testTag("editor_batch_badge_count"),
                        )
                    } else {
                        Text(
                            text = "${summary.completedCount}/${summary.totalCount}",
                            style = mono.monoSm,
                            color = textColor,
                            maxLines = 1,
                            softWrap = false,
                            modifier = Modifier.testTag("editor_batch_badge_label"),
                        )
                    }
                }
            }
        }
        androidx.compose.material3.DropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false },
        ) {
            Text(
                text = "Background processing (pages)",
                style = MaterialTheme.typography.labelMedium,
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp),
            )
            summary.stageProgress.forEach { (stage, p) ->
                val state = when {
                    p.running > 0 -> "⏳ working"
                    p.pending > 0 -> "🕒 waiting"
                    p.failed > 0 -> "⚠️ ${p.failed} failed"
                    else -> "✅ done"
                }
                Text(
                    text = "${stageEmoji(stage)} ${stageLongLabel(stage)}  ${p.done}/${p.total}  $state",
                    style = mono.monoSm,
                    modifier = Modifier
                        .padding(horizontal = 14.dp, vertical = 5.dp)
                        .testTag("editor_batch_stage_${stage.name}"),
                )
            }
        }
    }
}

private fun stageEmoji(stage: PageWorkStage): String = when (stage) {
    PageWorkStage.BOXING -> "📐"
    PageWorkStage.TEXT_UNSKEW -> "📏"
    PageWorkStage.FINGER_DETECT -> "🔍"
    PageWorkStage.CONTENT_DETECT -> "✂️"
    PageWorkStage.FINGER_INPAINT -> "🩹"
    PageWorkStage.FILTER_RENDER -> "🎨"
    PageWorkStage.EXPORT_ENCODE -> "📄"
}

private fun stageShortLabel(stage: PageWorkStage): String = when (stage) {
    PageWorkStage.BOXING -> "Crop"
    PageWorkStage.TEXT_UNSKEW -> "Straighten"
    PageWorkStage.FINGER_DETECT -> "Fingers"
    PageWorkStage.CONTENT_DETECT -> "Content"
    PageWorkStage.FINGER_INPAINT -> "Erase"
    PageWorkStage.FILTER_RENDER -> "Filters"
    PageWorkStage.EXPORT_ENCODE -> "PDF"
}

private fun stageLongLabel(stage: PageWorkStage): String = when (stage) {
    PageWorkStage.BOXING -> "Finding page edges"
    PageWorkStage.TEXT_UNSKEW -> "Straightening text"
    PageWorkStage.FINGER_DETECT -> "Detecting fingers"
    PageWorkStage.CONTENT_DETECT -> "Finding content"
    PageWorkStage.FINGER_INPAINT -> "Erasing fingers"
    PageWorkStage.FILTER_RENDER -> "Applying filters"
    PageWorkStage.EXPORT_ENCODE -> "Encoding PDF"
}
