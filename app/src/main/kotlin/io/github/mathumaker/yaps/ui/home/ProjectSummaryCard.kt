package io.github.mathumaker.yaps.ui.home

import android.net.Uri
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AutoFixHigh
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material.icons.outlined.PhotoCamera
import androidx.compose.material.icons.outlined.PictureAsPdf
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import coil3.compose.LocalPlatformContext
import coil3.request.ImageRequest
import coil3.request.crossfade
import io.github.mathumaker.yaps.core.designsystem.theme.LocalYapsMono
import io.github.mathumaker.yaps.core.model.ProjectSummary
import io.github.mathumaker.yaps.core.model.formatByteSize
import io.github.mathumaker.yaps.ui.link.EditingOnPcBadge
import java.io.File

// The scan card of the Scans (home) screen. Shared with the PC app, which lists the phone's scans
// with the same card (it compiles this file for the desktop).

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun ProjectSummaryCard(
    project: ProjectSummary,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    modifier: Modifier = Modifier,
    /** Replaces the "Editing on PC" badge line (the PC app shows where each scan is). */
    footer: (@Composable () -> Unit)? = null,
    /** Right end of the card (the PC app: copy progress, Send to phone). */
    trailing: (@Composable () -> Unit)? = null,
) {
    Surface(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(6.dp))
            .combinedClickable(
                onClick = onClick,
                onLongClick = onLongClick,
            )
            .testTag("project_card_${project.projectId}"),
        shape = RoundedCornerShape(6.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLowest,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // 48x64dp Thumbnail
            ProjectThumbnailBox(
                thumbnailPath = project.thumbnailPath,
                updatedAt = project.updatedAt,
                processedCount = project.processedCount,
                contentDescription = "${project.name} preview",
                modifier = Modifier.size(width = 48.dp, height = 64.dp),
            )

            // Info Column (ZERO 3-dot overflow button!)
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = project.name,
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    Text(
                        text = formatByteSize(project.totalBytes),
                        style = LocalYapsMono.current.monoSm,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                // Icon-count row
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    StatIconCount(
                        icon = Icons.Outlined.PhotoCamera,
                        count = project.sourceCount,
                        contentDescription = "${project.sourceCount} source images",
                    )
                    StatIconCount(
                        icon = Icons.Outlined.AutoFixHigh,
                        count = project.processedCount,
                        contentDescription = "${project.processedCount} processed pages",
                    )
                    StatIconCount(
                        icon = Icons.Outlined.PictureAsPdf,
                        count = project.pdfCount,
                        contentDescription = "${project.pdfCount} exported PDFs",
                    )
                }
                if (footer != null) {
                    footer()
                } else {
                    project.hostLease?.let { lease -> EditingOnPcBadge(lease.hostName) }
                }
            }
            trailing?.invoke()
        }
    }
}

@Composable
internal fun StatIconCount(
    icon: ImageVector,
    count: Int,
    contentDescription: String,
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Icon(
            imageVector = icon,
            contentDescription = contentDescription,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(15.dp),
        )
        Text(
            text = count.toString(),
            style = LocalYapsMono.current.monoSm,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
internal fun ProjectThumbnailBox(
    thumbnailPath: String?,
    updatedAt: String = "",
    processedCount: Int = 0,
    contentDescription: String,
    modifier: Modifier = Modifier,
) {
    val context = LocalPlatformContext.current
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(4.dp),
        color = MaterialTheme.colorScheme.surfaceContainer,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Box(
            modifier = Modifier.fillMaxSize(),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = Icons.Outlined.Description,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.65f),
                modifier = Modifier.size(20.dp),
            )
            if (!thumbnailPath.isNullOrBlank()) {
                val cacheKey = remember(thumbnailPath, updatedAt, processedCount) {
                    "${thumbnailPath}_${updatedAt}_${processedCount}"
                }
                val model = remember(thumbnailPath, cacheKey) {
                    val data: Any = if (
                        thumbnailPath.startsWith("content://", ignoreCase = true) ||
                        thumbnailPath.startsWith("file://", ignoreCase = true)
                    ) {
                        Uri.parse(thumbnailPath)
                    } else {
                        File(thumbnailPath)
                    }
                    ImageRequest.Builder(context)
                        .data(data)
                        .memoryCacheKey(cacheKey)
                        .crossfade(true)
                        .build()
                }
                AsyncImage(
                    model = model,
                    contentDescription = contentDescription,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }
    }
}
