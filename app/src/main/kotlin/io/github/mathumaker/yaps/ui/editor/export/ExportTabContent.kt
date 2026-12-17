package io.github.mathumaker.yaps.ui.editor.export

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.History
import androidx.compose.material.icons.rounded.OpenInNew
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.mathumaker.yaps.core.designsystem.theme.YapsColors
import io.github.mathumaker.yaps.core.designsystem.theme.LocalYapsMono
import io.github.mathumaker.yaps.core.model.ExportCodec
import io.github.mathumaker.yaps.core.model.ExportProfile
import io.github.mathumaker.yaps.core.model.ExportRecord
import io.github.mathumaker.yaps.core.model.PageSizeMode
import io.github.mathumaker.yaps.core.model.clockEmojiBadge
import io.github.mathumaker.yaps.core.model.formatByteSize
import io.github.mathumaker.yaps.core.pdf.EstimateStage
import io.github.mathumaker.yaps.core.pdf.ExportPhase
import io.github.mathumaker.yaps.core.pdf.ExportProgress
import io.github.mathumaker.yaps.core.pdf.PdfSizeEstimate
import io.github.mathumaker.yaps.ui.editor.EditorUiState
import io.github.mathumaker.yaps.ui.editor.ExportTabCallbacks
import kotlin.math.roundToInt

private val DPI_STEP_VALUES = listOf(72, 150, 200, 300, 0)
private val DPI_STEP_LABELS = listOf("72", "150", "200", "300", "Native")
private val PRESET_PROFILES = listOf(
    ExportProfile.ORIGINAL,
    ExportProfile.LARGE,
    ExportProfile.MEDIUM,
    ExportProfile.SMALL,
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ExportTabContent(
    state: EditorUiState,
    callbacks: ExportTabCallbacks,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    val mono = LocalYapsMono.current
    val settings = state.exportSettings
    val pageCount = state.activePages.size
    val isExporting = state.exportProgress != null

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(colors.surface)
            .imePadding(),
    ) {
        // Scrollable configuration form
        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            // 1. Live 2-Stage Size Comparison Card
            SizeComparisonCard(
                estimate = state.sizeEstimate,
                pageCount = pageCount,
            )

            // 2. Crash-Resume Indicator Pill (if interrupted checkpoint exists)
            if (state.hasResumableCheckpoint && !isExporting) {
                Surface(
                    shape = RoundedCornerShape(6.dp),
                    color = colors.primaryContainer,
                    border = BorderStroke(1.dp, YapsColors.Primary.copy(alpha = 0.65f)),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("export_resume_pill"),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.History,
                            contentDescription = null,
                            tint = colors.onPrimaryContainer,
                            modifier = Modifier.size(16.dp),
                        )
                        Text(
                            text = "Interrupted export found — will resume from cache",
                            style = MaterialTheme.typography.labelSmall,
                            color = colors.onPrimaryContainer,
                        )
                    }
                }
            }

            // 3. 4-Profile Segmented Selector + Custom Badge
            Column(
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(6.dp))
                        .background(colors.surfaceContainerLow)
                        .border(1.dp, colors.outlineVariant, RoundedCornerShape(6.dp))
                        .padding(4.dp),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    PRESET_PROFILES.forEach { profile ->
                        val active = settings.profile == profile
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .clip(RoundedCornerShape(4.dp))
                                .background(if (active) colors.primaryContainer else Color.Transparent)
                                .then(
                                    if (active) {
                                        Modifier.border(1.dp, YapsColors.Primary, RoundedCornerShape(4.dp))
                                    } else {
                                        Modifier
                                    },
                                )
                                .clickable(enabled = !isExporting) {
                                    callbacks.onSelectProfile(profile)
                                }
                                .padding(vertical = 8.dp)
                                .testTag("export_profile_${profile.name}"),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = profile.displayName,
                                style = MaterialTheme.typography.labelMedium,
                                color = if (active) colors.onPrimaryContainer else colors.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = "Adjusting any slider below switches profile badge to Custom.",
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.onSurfaceVariant,
                        modifier = Modifier.weight(1f),
                    )
                    if (settings.profile == ExportProfile.CUSTOM) {
                        Surface(
                            shape = CircleShape,
                            color = YapsColors.Primary,
                            modifier = Modifier.testTag("export_profile_custom_badge"),
                        ) {
                            Text(
                                text = ExportProfile.CUSTOM.displayName,
                                style = MaterialTheme.typography.labelSmall,
                                color = YapsColors.OnPrimary,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                            )
                        }
                    }
                }
            }

            // 4. Fine-Tune Controls Card (DPI, Quality, Codec, Page Size)
            Surface(
                shape = RoundedCornerShape(6.dp),
                color = colors.surfaceContainerLowest,
                border = BorderStroke(1.dp, colors.outlineVariant),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    // Resolution (DPI) 5-step discrete slider
                    val currentDpiStep = DPI_STEP_VALUES.indexOf(settings.dpi).let { idx ->
                        if (idx >= 0) idx else 2
                    }
                    val dpiDisplayText = if (settings.dpi <= 0) "Native" else "${settings.dpi} DPI"

                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = "Resolution (DPI)",
                                style = MaterialTheme.typography.labelMedium,
                                color = colors.onSurface,
                            )
                            Text(
                                text = dpiDisplayText,
                                style = mono.monoMd,
                                color = YapsColors.Primary,
                            )
                        }

                        Slider(
                            value = currentDpiStep.toFloat(),
                            onValueChange = { raw ->
                                val idx = raw.roundToInt().coerceIn(0, DPI_STEP_VALUES.lastIndex)
                                val newDpi = DPI_STEP_VALUES[idx]
                                if (newDpi != settings.dpi) {
                                    callbacks.onUpdateDpi(newDpi)
                                }
                            },
                            enabled = !isExporting,
                            valueRange = 0f..4f,
                            steps = 3,
                            colors = SliderDefaults.colors(
                                thumbColor = YapsColors.Primary,
                                activeTrackColor = YapsColors.Primary,
                                inactiveTrackColor = colors.surfaceContainerHigh,
                                activeTickColor = YapsColors.OnPrimary,
                                inactiveTickColor = colors.outline,
                            ),
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(28.dp)
                                .testTag("export_dpi_slider"),
                        )

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            DPI_STEP_LABELS.forEachIndexed { idx, label ->
                                val isCurrent = idx == currentDpiStep
                                Text(
                                    text = label,
                                    style = mono.monoSm.copy(
                                        fontWeight = if (isCurrent) FontWeight.SemiBold else FontWeight.Medium,
                                    ),
                                    color = if (isCurrent) YapsColors.Primary else colors.onSurfaceVariant,
                                )
                            }
                        }
                    }

                    HorizontalDivider(thickness = 1.dp, color = colors.outlineVariant)

                    // Compression Quality continuous slider (10..100%)
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = "Compression Quality",
                                style = MaterialTheme.typography.labelMedium,
                                color = colors.onSurface,
                            )
                            Text(
                                text = "${settings.quality}%",
                                style = mono.monoMd,
                                color = colors.onSurface,
                            )
                        }

                        Slider(
                            value = settings.quality.toFloat(),
                            onValueChange = { raw ->
                                val q = raw.roundToInt().coerceIn(10, 100)
                                if (q != settings.quality) {
                                    callbacks.onUpdateQuality(q)
                                }
                            },
                            enabled = !isExporting,
                            valueRange = 10f..100f,
                            colors = SliderDefaults.colors(
                                thumbColor = YapsColors.Primary,
                                activeTrackColor = YapsColors.Primary,
                                inactiveTrackColor = colors.surfaceContainerHigh,
                            ),
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(28.dp)
                                .testTag("export_quality_slider"),
                        )
                    }

                    HorizontalDivider(thickness = 1.dp, color = colors.outlineVariant)

                    // Compression Algorithm FlowRow with clock-emoji compute badges
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            text = "Compression Algorithm",
                            style = MaterialTheme.typography.labelMedium,
                            color = colors.onSurface,
                        )

                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            ExportCodec.entries.forEach { codec ->
                                val active = settings.codec == codec
                                Surface(
                                    onClick = {
                                        if (!isExporting) callbacks.onSelectCodec(codec)
                                    },
                                    enabled = !isExporting,
                                    shape = CircleShape,
                                    color = if (active) colors.primaryContainer else colors.surfaceContainerLow,
                                    border = BorderStroke(
                                        width = 1.dp,
                                        color = if (active) YapsColors.Primary else colors.outlineVariant,
                                    ),
                                    modifier = Modifier.testTag("export_codec_${codec.name}"),
                                ) {
                                    Text(
                                        text = "${codec.displayName} ${clockEmojiBadge(codec.computeClocks)}",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = if (active) colors.onPrimaryContainer else colors.onSurface,
                                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                                    )
                                }
                            }
                        }
                    }

                    HorizontalDivider(thickness = 1.dp, color = colors.outlineVariant)

                    // Page Size compact selector (Auto-Fit | A4 | US Letter)
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            text = "Page Size",
                            style = MaterialTheme.typography.labelMedium,
                            color = colors.onSurface,
                        )

                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(6.dp))
                                .background(colors.surfaceContainerLow)
                                .border(1.dp, colors.outlineVariant, RoundedCornerShape(6.dp))
                                .padding(3.dp),
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            PageSizeMode.entries.forEach { mode ->
                                val active = settings.pageSizeMode == mode
                                Box(
                                    modifier = Modifier
                                        .weight(1f)
                                        .clip(RoundedCornerShape(4.dp))
                                        .background(if (active) colors.primaryContainer else Color.Transparent)
                                        .then(
                                            if (active) {
                                                Modifier.border(1.dp, YapsColors.Primary, RoundedCornerShape(4.dp))
                                            } else {
                                                Modifier
                                            },
                                        )
                                        .clickable(enabled = !isExporting) {
                                            callbacks.onSelectPageSizeMode(mode)
                                        }
                                        .padding(vertical = 7.dp)
                                        .testTag("export_pagesize_${mode.name}"),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Text(
                                        text = mode.displayName,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = if (active) colors.onPrimaryContainer else colors.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                        }
                    }
                }
            }

            // 5. Minimal Output Filename Input ("Saves to output/")
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "Output Filename",
                        style = MaterialTheme.typography.labelMedium,
                        color = colors.onSurface,
                    )
                    Text(
                        text = "Saves to output/",
                        style = mono.monoSm,
                        color = colors.onSurfaceVariant,
                    )
                }

                var isFocused by remember { mutableStateOf(false) }
                val inputShape = RoundedCornerShape(6.dp)
                val borderColor = if (isFocused) YapsColors.Primary else colors.outlineVariant

                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(inputShape)
                        .background(colors.surfaceContainerLowest)
                        .border(if (isFocused) 1.5.dp else 1.dp, borderColor, inputShape)
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                ) {
                    BasicTextField(
                        value = state.exportFilename,
                        onValueChange = { if (!isExporting) callbacks.onUpdateFilename(it) },
                        enabled = !isExporting,
                        singleLine = true,
                        textStyle = mono.monoMd.copy(color = colors.onSurface),
                        cursorBrush = SolidColor(YapsColors.Primary),
                        modifier = Modifier
                            .fillMaxWidth()
                            .onFocusChanged { isFocused = it.isFocused }
                            .testTag("export_filename_input"),
                        decorationBox = { innerTextField ->
                            if (state.exportFilename.isEmpty()) {
                                Text(
                                    text = "Document.pdf",
                                    style = mono.monoMd,
                                    color = colors.onSurfaceVariant.copy(alpha = 0.6f),
                                )
                            }
                            innerTextField()
                        },
                    )
                }
            }

            Spacer(modifier = Modifier.height(4.dp))
        }

        // Pinned Footer Primary CTA (Idle / Exporting / Completed)
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .background(colors.surface),
        ) {
            HorizontalDivider(thickness = 1.dp, color = colors.outlineVariant)
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 12.dp),
            ) {
                val progress = state.exportProgress
                val completedRecord = state.lastExportedRecord
                when {
                    progress != null -> ExportProgressFooter(
                        progress = progress,
                        onCancel = callbacks::onCancelExport,
                    )

                    completedRecord != null -> ExportCompletedFooter(
                        record = completedRecord,
                        onOpen = { callbacks.onOpenExportedPdf(completedRecord.file) },
                        onShare = { callbacks.onShareExportedPdf(completedRecord.file) },
                        onExportAgain = callbacks::onStartExport,
                    )

                    else -> Button(
                        onClick = callbacks::onStartExport,
                        enabled = pageCount > 0,
                        shape = RoundedCornerShape(6.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = YapsColors.Primary,
                            contentColor = YapsColors.OnPrimary,
                        ),
                        contentPadding = PaddingValues(vertical = 14.dp, horizontal = 16.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("export_pdf_btn"),
                    ) {
                        Text(
                            text = "Export PDF ($pageCount ${if (pageCount == 1) "page" else "pages"})",
                            style = MaterialTheme.typography.labelLarge,
                        )
                    }
                }
            }
        }
    }

    val overwritePrompt = state.pendingExportOverwritePrompt
    if (overwritePrompt != null) {
        AlertDialog(
            onDismissRequest = callbacks::onDismissExportOverwritePrompt,
            title = { Text("File already exists") },
            text = {
                Text(
                    "\"${overwritePrompt.requestedFileName}\" already exists in this project folder. " +
                        "Save as \"${overwritePrompt.suggestedUniqueName}\" instead, or overwrite the existing PDF?",
                )
            },
            confirmButton = {
                Button(
                    onClick = callbacks::onConfirmExportUniqueName,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = YapsColors.Primary,
                        contentColor = YapsColors.OnPrimary,
                    ),
                    modifier = Modifier.testTag("export_save_unique_btn"),
                ) {
                    Text("Save as Copy")
                }
            },
            dismissButton = {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(
                        onClick = callbacks::onDismissExportOverwritePrompt,
                        modifier = Modifier.testTag("export_overwrite_cancel_btn"),
                    ) {
                        Text("Cancel")
                    }
                    TextButton(
                        onClick = callbacks::onConfirmExportOverwrite,
                        modifier = Modifier.testTag("export_overwrite_confirm_btn"),
                    ) {
                        Text("Overwrite", color = colors.error)
                    }
                }
            },
        )
    }
}

@Composable
private fun SizeComparisonCard(
    estimate: PdfSizeEstimate?,
    pageCount: Int,
) {
    val colors = MaterialTheme.colorScheme
    val mono = LocalYapsMono.current
    val rawLabel = if (estimate != null && pageCount > 0) {
        val sourceBytes = if (estimate.sourceDiskBytes > 0L) {
            estimate.sourceDiskBytes
        } else {
            estimate.rawUncompressedBytes
        }
        formatByteSize(sourceBytes)
    } else {
        "—"
    }
    val estLabel = if (estimate != null && pageCount > 0) {
        formatByteSize(estimate.estimatedPdfBytes)
    } else {
        "—"
    }
    val savingsPct = estimate?.diskSavingsPercent?.roundToInt()?.coerceIn(0, 99) ?: 0

    Surface(
        shape = RoundedCornerShape(6.dp),
        color = colors.surfaceContainerLowest,
        border = BorderStroke(1.dp, colors.outlineVariant),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("export_size_card"),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "Source images: $rawLabel",
                    style = mono.monoSm,
                    color = colors.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )

                if (pageCount > 0) {
                    Spacer(modifier = Modifier.width(8.dp))
                    when (estimate?.stage) {
                        EstimateStage.CALIBRATED -> {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                                modifier = Modifier.testTag("export_estimate_exact"),
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(6.dp)
                                        .clip(CircleShape)
                                        .background(YapsColors.Success),
                                )
                                Text(
                                    text = "Exact",
                                    style = mono.monoSm,
                                    color = YapsColors.OnSuccessContainer,
                                )
                            }
                        }

                        EstimateStage.INSTANT -> {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(5.dp),
                                modifier = Modifier.testTag("export_estimate_calibrating"),
                            ) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(10.dp),
                                    strokeWidth = 1.5.dp,
                                    color = YapsColors.Primary,
                                    trackColor = colors.outlineVariant,
                                )
                                Text(
                                    text = "Calibrating...",
                                    style = mono.monoSm,
                                    color = colors.onSurfaceVariant,
                                )
                            }
                        }

                        null -> Unit
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    verticalAlignment = Alignment.Bottom,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = "Estimated PDF:",
                        style = MaterialTheme.typography.bodyMedium,
                        color = colors.onSurface,
                        modifier = Modifier.padding(bottom = 2.dp),
                    )
                    Text(
                        text = estLabel,
                        style = mono.monoLg,
                        color = colors.onSurface,
                    )
                }

                if (estimate != null && pageCount > 0 && savingsPct > 0) {
                    Surface(
                        shape = CircleShape,
                        color = YapsColors.SuccessContainer,
                    ) {
                        Text(
                            text = "-$savingsPct%",
                            style = mono.monoSm,
                            color = YapsColors.OnSuccessContainer,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ExportProgressFooter(
    progress: ExportProgress,
    onCancel: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val mono = LocalYapsMono.current

    val statusText = when (progress.phase) {
        ExportPhase.PREPARING -> "Preparing export..."
        ExportPhase.RESUMING_CHECKPOINT -> "Resuming (${progress.resumedFromCacheCount} cached)..."
        ExportPhase.ENCODING_PAGES -> {
            val base = "Encoding page ${progress.completedPages} / ${progress.totalPages}"
            if (progress.resumedFromCacheCount > 0) {
                "$base (${progress.resumedFromCacheCount} cached)"
            } else {
                base
            }
        }
        ExportPhase.ASSEMBLING_PDF -> "Streaming PDF (${progress.completedPages} / ${progress.totalPages})..."
        ExportPhase.COMPLETED -> "Saving PDF..."
    }

    Surface(
        shape = RoundedCornerShape(6.dp),
        color = colors.surfaceContainerLowest,
        border = BorderStroke(1.dp, colors.outlineVariant),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("export_progress_card"),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = statusText,
                    style = mono.monoSm,
                    color = colors.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = "${(progress.fraction * 100f).roundToInt()}%",
                    style = mono.monoSm,
                    color = YapsColors.Primary,
                )
            }

            LinearProgressIndicator(
                progress = { progress.fraction },
                color = YapsColors.Primary,
                trackColor = colors.surfaceContainerHigh,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(6.dp)
                    .clip(CircleShape),
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
            ) {
                OutlinedButton(
                    onClick = onCancel,
                    shape = RoundedCornerShape(6.dp),
                    border = BorderStroke(1.dp, colors.outlineVariant),
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
                    modifier = Modifier.testTag("export_cancel_btn"),
                ) {
                    Text(
                        text = "Cancel",
                        style = MaterialTheme.typography.labelMedium,
                        color = colors.onSurface,
                    )
                }
            }
        }
    }
}

@Composable
private fun ExportCompletedFooter(
    record: ExportRecord,
    onOpen: () -> Unit,
    onShare: () -> Unit,
    onExportAgain: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val mono = LocalYapsMono.current
    val fileName = record.file.substringAfterLast('/')

    Surface(
        shape = RoundedCornerShape(6.dp),
        color = colors.surfaceContainerLowest,
        border = BorderStroke(1.dp, YapsColors.Success),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("export_success_card"),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Icon(
                    imageVector = Icons.Rounded.CheckCircle,
                    contentDescription = "Exported",
                    tint = YapsColors.OnSuccessContainer,
                    modifier = Modifier.size(20.dp),
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = fileName,
                        style = mono.monoMd,
                        color = colors.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = "${formatByteSize(record.sizeBytes)} · ${record.pageCount} ${if (record.pageCount == 1) "page" else "pages"}",
                        style = mono.monoSm,
                        color = colors.onSurfaceVariant,
                    )
                }
                TextButton(
                    onClick = onExportAgain,
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                ) {
                    Text(
                        text = "Re-export",
                        style = MaterialTheme.typography.labelSmall,
                        color = YapsColors.Primary,
                    )
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Button(
                    onClick = onOpen,
                    shape = RoundedCornerShape(6.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = YapsColors.Primary,
                        contentColor = YapsColors.OnPrimary,
                    ),
                    contentPadding = PaddingValues(vertical = 10.dp, horizontal = 12.dp),
                    modifier = Modifier
                        .weight(1f)
                        .testTag("export_open_pdf_btn"),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.OpenInNew,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = "Open PDF",
                        style = MaterialTheme.typography.labelMedium,
                    )
                }

                OutlinedButton(
                    onClick = onShare,
                    shape = RoundedCornerShape(6.dp),
                    border = BorderStroke(1.dp, colors.outlineVariant),
                    contentPadding = PaddingValues(vertical = 10.dp, horizontal = 12.dp),
                    modifier = Modifier
                        .weight(1f)
                        .testTag("export_share_pdf_btn"),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Share,
                        contentDescription = null,
                        tint = colors.onSurface,
                        modifier = Modifier.size(16.dp),
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = "Share PDF",
                        style = MaterialTheme.typography.labelMedium,
                        color = colors.onSurface,
                    )
                }
            }
        }
    }
}
