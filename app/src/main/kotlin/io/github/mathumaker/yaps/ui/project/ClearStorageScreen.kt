package io.github.mathumaker.yaps.ui.project

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.mathumaker.yaps.core.designsystem.components.HairlineDivider
import io.github.mathumaker.yaps.core.designsystem.theme.YapsColors
import io.github.mathumaker.yaps.core.designsystem.theme.LocalYapsMono
import io.github.mathumaker.yaps.core.model.StorageBreakdown
import io.github.mathumaker.yaps.core.model.formatByteSize

@Composable
fun ClearStorageScreen(
    projectId: String,
    onBack: () -> Unit,
    viewModel: ProjectDetailViewModel = hiltViewModel(),
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val snackbarHostState = remember { SnackbarHostState() }
    var showConfirmDeleteAllSources by remember { mutableStateOf(false) }

    LaunchedEffect(projectId) {
        viewModel.bind(projectId)
    }

    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        viewModel.onScreenResumed()
    }

    LifecycleEventEffect(Lifecycle.Event.ON_PAUSE) {
        viewModel.onScreenPaused()
    }

    LaunchedEffect(viewModel) {
        viewModel.events.collect { event ->
            if (event is ProjectDetailEvent.ShowMessage) {
                snackbarHostState.showSnackbar(event.message)
            }
        }
    }

    val isDark = MaterialTheme.colorScheme.surface.luminance() < 0.5f
    val dangerTint = if (isDark) YapsColors.Danger else YapsColors.DangerStrong

    val projectName = uiState.manifest?.name ?: "Project"
    val breakdown = uiState.breakdown

    Scaffold(
        modifier = Modifier.fillMaxSize(),
        containerColor = MaterialTheme.colorScheme.surface,
        contentColor = MaterialTheme.colorScheme.onSurface,
        snackbarHost = {
            SnackbarHost(
                hostState = snackbarHostState,
                modifier = Modifier.navigationBarsPadding(),
            )
        },
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .statusBarsPadding(),
        ) {
            // Top Bar
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 8.dp, end = 16.dp, top = 12.dp, bottom = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                IconButton(
                    onClick = onBack,
                    modifier = Modifier
                        .size(40.dp)
                        .testTag("clear_storage_back_btn"),
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Outlined.ArrowBack,
                        contentDescription = "Back to project",
                        tint = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.size(20.dp),
                    )
                }

                Text(
                    text = "Clear Storage — $projectName",
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )

                Surface(
                    shape = CircleShape,
                    color = MaterialTheme.colorScheme.surfaceVariant,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                ) {
                    Text(
                        text = formatByteSize(breakdown?.totalBytes ?: 0L),
                        style = LocalYapsMono.current.monoSm,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                    )
                }
            }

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

            when {
                uiState.isLoading || breakdown == null -> {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f),
                        contentAlignment = Alignment.Center,
                    ) {
                        if (uiState.notFound) {
                            Text(
                                text = "Project storage is unavailable.",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        } else {
                            CircularProgressIndicator(
                                modifier = Modifier.size(24.dp),
                                strokeWidth = 2.dp,
                                color = YapsColors.Primary,
                            )
                        }
                    }
                }

                else -> {
                    ClearStorageContent(
                        breakdown = breakdown,
                        isBusy = uiState.isBusy,
                        dangerColor = dangerTint,
                        onClearDeletedSources = { viewModel.clearDeletedSourceImages() },
                        onRequestClearAllSources = { showConfirmDeleteAllSources = true },
                        onClearDeletedProcessed = { viewModel.clearDeletedProcessedImages() },
                        onClearAllProcessed = { viewModel.clearAllProcessedImages() },
                        onDeletePdf = { fileName -> viewModel.deleteExportPdf(fileName) },
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f),
                    )
                }
            }
        }
    }

    if (showConfirmDeleteAllSources && breakdown != null) {
        val totalSourceCount = breakdown.sourceActiveCount + breakdown.sourceDeletedCount
        AlertDialog(
            onDismissRequest = { showConfirmDeleteAllSources = false },
            containerColor = MaterialTheme.colorScheme.surfaceContainerLowest,
            shape = RoundedCornerShape(8.dp),
            title = {
                Text(
                    text = "Delete all originals?",
                    style = MaterialTheme.typography.titleLarge,
                    color = MaterialTheme.colorScheme.onSurface,
                )
            },
            text = {
                Text(
                    text = "This permanently deletes all $totalSourceCount original files in source/ (${formatByteSize(breakdown.sourceTotalBytes)} freed). You will no longer be able to re-crop, unskew, or change filters on existing pages. Processed renders and exported PDFs remain intact.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showConfirmDeleteAllSources = false
                        viewModel.clearAllSourceImages()
                    },
                    modifier = Modifier.testTag("confirm_delete_all_sources_btn"),
                ) {
                    Text(
                        text = "Delete ALL",
                        style = MaterialTheme.typography.labelLarge,
                        color = dangerTint,
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = { showConfirmDeleteAllSources = false }) {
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

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ClearStorageContent(
    breakdown: StorageBreakdown,
    isBusy: Boolean,
    dangerColor: Color,
    onClearDeletedSources: () -> Unit,
    onRequestClearAllSources: () -> Unit,
    onClearDeletedProcessed: () -> Unit,
    onClearAllProcessed: () -> Unit,
    onDeletePdf: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val totalSourceCount = breakdown.sourceActiveCount + breakdown.sourceDeletedCount
    val totalProcessedCount = breakdown.processedActiveCount + breakdown.processedDeletedCount

    Column(
        modifier = modifier
            .verticalScroll(rememberScrollState())
            .navigationBarsPadding()
            .padding(horizontal = 16.dp, vertical = 8.dp)
            .padding(bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        // Card 1: source/ Originals
        StorageSectionCard(
            folderPrefix = "source/",
            sectionLabel = "Originals",
            totalBytes = breakdown.sourceTotalBytes,
        ) {
            SegmentedStorageBar(
                primaryBytes = breakdown.sourceActiveBytes,
                secondaryBytes = breakdown.sourceDeletedBytes,
                primaryColor = YapsColors.Primary,
                secondaryColor = YapsColors.Warning,
            )

            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                StorageLegendDot(
                    color = YapsColors.Primary,
                    text = "Active: ${formatByteSize(breakdown.sourceActiveBytes)} · ${breakdown.sourceActiveCount} ${fileNoun(breakdown.sourceActiveCount)}",
                )
                StorageLegendDot(
                    color = YapsColors.Warning,
                    text = "Soft-Deleted: ${formatByteSize(breakdown.sourceDeletedBytes)} · ${breakdown.sourceDeletedCount} ${fileNoun(breakdown.sourceDeletedCount)}",
                )
            }

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 4.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                ClearActionButton(
                    text = "Delete ${breakdown.sourceDeletedCount} soft-deleted originals (${formatByteSize(breakdown.sourceDeletedBytes)})",
                    enabled = breakdown.sourceDeletedCount > 0 && !isBusy,
                    isDestructive = false,
                    dangerColor = dangerColor,
                    onClick = onClearDeletedSources,
                    modifier = Modifier.testTag("clear_deleted_source_btn"),
                )

                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    ClearActionButton(
                        text = "Delete ALL $totalSourceCount originals (${formatByteSize(breakdown.sourceTotalBytes)})",
                        enabled = totalSourceCount > 0 && !isBusy,
                        isDestructive = true,
                        dangerColor = dangerColor,
                        onClick = onRequestClearAllSources,
                        modifier = Modifier.testTag("clear_all_source_btn"),
                    )
                    Text(
                        text = "Removes ability to re-crop or re-filter.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 4.dp),
                    )
                }
            }
        }

        // Card 2: processed/ Renders
        StorageSectionCard(
            folderPrefix = "processed/",
            sectionLabel = "Renders",
            totalBytes = breakdown.processedTotalBytes,
        ) {
            SegmentedStorageBar(
                primaryBytes = breakdown.processedActiveBytes,
                secondaryBytes = breakdown.processedDeletedBytes,
                primaryColor = YapsColors.Success,
                secondaryColor = YapsColors.Warning,
            )

            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                StorageLegendDot(
                    color = YapsColors.Success,
                    text = "Active: ${formatByteSize(breakdown.processedActiveBytes)} · ${breakdown.processedActiveCount} ${fileNoun(breakdown.processedActiveCount)}",
                )
                StorageLegendDot(
                    color = YapsColors.Warning,
                    text = "Orphaned: ${formatByteSize(breakdown.processedDeletedBytes)} · ${breakdown.processedDeletedCount} ${fileNoun(breakdown.processedDeletedCount)}",
                )
            }

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 4.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                ClearActionButton(
                    text = "Clear deleted renders (${formatByteSize(breakdown.processedDeletedBytes)})",
                    enabled = breakdown.processedDeletedCount > 0 && !isBusy,
                    isDestructive = false,
                    dangerColor = dangerColor,
                    onClick = onClearDeletedProcessed,
                    modifier = Modifier.testTag("clear_deleted_processed_btn"),
                )

                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    ClearActionButton(
                        text = "Clear ALL processed (${formatByteSize(breakdown.processedTotalBytes)})",
                        enabled = totalProcessedCount > 0 && !isBusy,
                        isDestructive = false,
                        dangerColor = dangerColor,
                        onClick = onClearAllProcessed,
                        modifier = Modifier.testTag("clear_all_processed_btn"),
                    )
                    Text(
                        text = "Regenerates automatically from source.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 4.dp),
                    )
                }
            }
        }

        // Card 3: output/ Exported PDFs
        StorageSectionCard(
            folderPrefix = "output/",
            sectionLabel = "Exported PDFs",
            totalBytes = breakdown.pdfTotalBytes,
        ) {
            if (breakdown.pdfs.isEmpty()) {
                Text(
                    text = "No exported PDFs in output/.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                Column(modifier = Modifier.fillMaxWidth()) {
                    breakdown.pdfs.forEachIndexed { index, pdf ->
                        if (index > 0) {
                            HairlineDivider(modifier = Modifier.fillMaxWidth())
                        }
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Column(
                                modifier = Modifier.weight(1f),
                                verticalArrangement = Arrangement.spacedBy(2.dp),
                            ) {
                                Text(
                                    text = pdf.fileName,
                                    style = MaterialTheme.typography.titleMedium,
                                    color = MaterialTheme.colorScheme.onSurface,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    text = formatByteSize(pdf.sizeBytes),
                                    style = LocalYapsMono.current.monoSm,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            Spacer(modifier = Modifier.width(8.dp))
                            IconButton(
                                enabled = !isBusy,
                                onClick = { onDeletePdf(pdf.fileName) },
                                modifier = Modifier
                                    .size(36.dp)
                                    .testTag("clear_pdf_${pdf.fileName}"),
                            ) {
                                Icon(
                                    imageVector = Icons.Outlined.DeleteOutline,
                                    contentDescription = "Delete ${pdf.fileName}",
                                    tint = if (!isBusy) dangerColor else dangerColor.copy(alpha = 0.4f),
                                    modifier = Modifier.size(18.dp),
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun StorageSectionCard(
    folderPrefix: String,
    sectionLabel: String,
    totalBytes: Long,
    content: @Composable () -> Unit,
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(6.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLowest,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = buildAnnotatedString {
                        withStyle(SpanStyle(fontFamily = FontFamily.Monospace)) {
                            append(folderPrefix)
                        }
                        append(" ")
                        append(sectionLabel)
                    },
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    text = formatByteSize(totalBytes),
                    style = LocalYapsMono.current.monoMd,
                    color = MaterialTheme.colorScheme.onSurface,
                )
            }

            content()
        }
    }
}

@Composable
private fun SegmentedStorageBar(
    primaryBytes: Long,
    secondaryBytes: Long,
    primaryColor: Color,
    secondaryColor: Color,
) {
    val total = (primaryBytes + secondaryBytes).coerceAtLeast(0L)
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(10.dp)
            .clip(CircleShape)
            .background(MaterialTheme.colorScheme.surfaceContainer),
    ) {
        if (total > 0L) {
            val primaryWeight = (primaryBytes.toFloat() / total.toFloat()).coerceIn(0f, 1f)
            val secondaryWeight = (secondaryBytes.toFloat() / total.toFloat()).coerceIn(0f, 1f)
            Row(
                modifier = Modifier.fillMaxSize(),
                horizontalArrangement = Arrangement.spacedBy(if (primaryBytes > 0L && secondaryBytes > 0L) 2.dp else 0.dp),
            ) {
                if (primaryBytes > 0L) {
                    Box(
                        modifier = Modifier
                            .weight(primaryWeight.coerceAtLeast(0.02f))
                            .fillMaxHeight()
                            .background(primaryColor),
                    )
                }
                if (secondaryBytes > 0L) {
                    Box(
                        modifier = Modifier
                            .weight(secondaryWeight.coerceAtLeast(0.02f))
                            .fillMaxHeight()
                            .background(secondaryColor),
                    )
                }
            }
        }
    }
}

@Composable
private fun StorageLegendDot(
    color: Color,
    text: String,
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Box(
            modifier = Modifier
                .size(8.dp)
                .clip(CircleShape)
                .background(color),
        )
        Text(
            text = text,
            style = LocalYapsMono.current.monoSm,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun ClearActionButton(
    text: String,
    enabled: Boolean,
    isDestructive: Boolean,
    dangerColor: Color,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val alpha = if (enabled) 1f else 0.42f
    val bgColor = if (isDestructive) {
        Color.Transparent
    } else {
        MaterialTheme.colorScheme.surfaceVariant
    }
    val borderColor = if (isDestructive) {
        dangerColor.copy(alpha = alpha)
    } else {
        MaterialTheme.colorScheme.outlineVariant
    }
    val textColor = if (isDestructive) {
        dangerColor.copy(alpha = alpha)
    } else {
        MaterialTheme.colorScheme.onSurface.copy(alpha = alpha)
    }

    Surface(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(6.dp))
            .clickable(
                enabled = enabled,
                role = Role.Button,
                onClick = onClick,
            ),
        shape = RoundedCornerShape(6.dp),
        color = bgColor,
        border = BorderStroke(1.dp, borderColor),
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = text,
                style = MaterialTheme.typography.labelMedium,
                color = textColor,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

private fun fileNoun(count: Int): String = if (count == 1) "file" else "files"
