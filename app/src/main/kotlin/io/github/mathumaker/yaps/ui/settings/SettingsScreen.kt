package io.github.mathumaker.yaps.ui.settings

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material.icons.outlined.Gavel
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.mathumaker.yaps.BuildConfig
import io.github.mathumaker.yaps.core.designsystem.components.ClockCostBadge
import io.github.mathumaker.yaps.core.designsystem.components.HairlineDivider
import io.github.mathumaker.yaps.core.designsystem.theme.YapsColors
import io.github.mathumaker.yaps.core.designsystem.theme.LocalYapsMono
import io.github.mathumaker.yaps.core.model.CaptureAnimationStyle
import io.github.mathumaker.yaps.core.model.FingerRemovalMethod
import io.github.mathumaker.yaps.core.model.ThemePreference
import io.github.mathumaker.yaps.core.model.TorchMode
import io.github.mathumaker.yaps.core.model.formatByteSize

@Composable
fun SettingsScreen(
    onBack: () -> Unit,
    onChangeMasterFolder: () -> Unit,
    viewModel: SettingsViewModel = hiltViewModel(),
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val settings = uiState.settings

    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        viewModel.refreshStorageInfo()
    }

    Scaffold(
        modifier = Modifier.fillMaxSize(),
        containerColor = MaterialTheme.colorScheme.surface,
        contentColor = MaterialTheme.colorScheme.onSurface,
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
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
                        .testTag("settings_back_btn"),
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Outlined.ArrowBack,
                        contentDescription = "Back",
                        tint = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.size(20.dp),
                    )
                }

                Text(
                    text = "Settings",
                    style = MaterialTheme.typography.titleLarge,
                    color = MaterialTheme.colorScheme.onSurface,
                )
            }

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp, vertical = 4.dp)
                    .padding(bottom = 28.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                // 1. Master Storage Folder Card
                SettingsSectionHeader(title = "Storage")
                SettingsCard {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(16.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Surface(
                            modifier = Modifier.size(36.dp),
                            shape = RoundedCornerShape(6.dp),
                            color = MaterialTheme.colorScheme.surfaceVariant,
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Icon(
                                    imageVector = Icons.Outlined.FolderOpen,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onSurface,
                                    modifier = Modifier.size(20.dp),
                                )
                            }
                        }

                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            Text(
                                text = "Master Folder",
                                style = MaterialTheme.typography.titleMedium,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                            Text(
                                text = settings.masterFolderDisplayPath.ifBlank { "Not configured" },
                                style = LocalYapsMono.current.monoSm,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            val freeLabel = when {
                                !uiState.masterAccessible -> "Unavailable — tap Change"
                                uiState.availableSpaceBytes != null ->
                                    "${formatByteSize(uiState.availableSpaceBytes!!)} available"
                                else -> null
                            }
                            if (freeLabel != null) {
                                Text(
                                    text = freeLabel,
                                    style = LocalYapsMono.current.monoSm,
                                    color = if (uiState.masterAccessible) {
                                        MaterialTheme.colorScheme.onSurfaceVariant
                                    } else {
                                        MaterialTheme.colorScheme.error
                                    },
                                )
                            }
                        }

                        Surface(
                            modifier = Modifier
                                .clip(RoundedCornerShape(6.dp))
                                .clickable(role = Role.Button, onClick = onChangeMasterFolder)
                                .testTag("settings_change_folder_btn"),
                            shape = RoundedCornerShape(6.dp),
                            color = MaterialTheme.colorScheme.surfaceVariant,
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                        ) {
                            Text(
                                text = "Change",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurface,
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                            )
                        }
                    }
                }

                // 2. Capture & Scanner Card
                SettingsSectionHeader(title = "Capture & Camera")
                SettingsCard {
                    SettingsToggleRow(
                        title = "Continuous Scanning",
                        subtitle = "Stay in the viewfinder after each shot for rapid multi-page capture.",
                        checked = settings.continuousScanningEnabled,
                        onCheckedChange = viewModel::setContinuousScanning,
                        testTag = "settings_continuous_scan_toggle",
                    )

                    HairlineDivider(modifier = Modifier.fillMaxWidth())

                    // Preview Tap Action Selector (Tap to Capture vs Tap to Focus)
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                text = "Preview Tap Action",
                                style = MaterialTheme.typography.titleMedium,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                            Text(
                                text = "Choose whether tapping the camera preview captures a photo or focuses on that spot.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .selectableGroup(),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            SegmentedOptionChip(
                                label = "Tap to Capture",
                                selected = settings.tapAnywhereToCapture,
                                onClick = { viewModel.setTapAnywhereToCapture(true) },
                                modifier = Modifier
                                    .weight(1f)
                                    .testTag("settings_tap_action_capture"),
                            )
                            SegmentedOptionChip(
                                label = "Tap to Focus",
                                selected = !settings.tapAnywhereToCapture,
                                onClick = { viewModel.setTapAnywhereToCapture(false) },
                                modifier = Modifier
                                    .weight(1f)
                                    .testTag("settings_tap_action_focus"),
                            )
                        }
                    }

                    HairlineDivider(modifier = Modifier.fillMaxWidth())

                    // Default Torch Mode Selector
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                text = "Default Torch Mode",
                                style = MaterialTheme.typography.titleMedium,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                            Text(
                                text = "Lighting state applied when opening the document camera.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .selectableGroup(),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            TorchMode.entries.forEach { mode ->
                                SegmentedOptionChip(
                                    label = mode.label,
                                    selected = uiState.activeTorchMode == mode,
                                    onClick = { viewModel.setDefaultTorchMode(mode) },
                                    modifier = Modifier
                                        .weight(1f)
                                        .testTag("settings_torch_${mode.name}"),
                                )
                            }
                        }
                    }

                    HairlineDivider(modifier = Modifier.fillMaxWidth())

                    // Shutter Animation Selector (Iris vs Prominent Flash)
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                text = "Shutter Animation",
                                style = MaterialTheme.typography.titleMedium,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                            Text(
                                text = "Choose a mechanical camera iris aperture or a bright viewfinder flash on capture.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .selectableGroup(),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            CaptureAnimationStyle.entries.forEach { style ->
                                SegmentedOptionChip(
                                    label = style.label,
                                    selected = uiState.activeCaptureAnimationStyle == style,
                                    onClick = { viewModel.setCaptureAnimationStyle(style) },
                                    modifier = Modifier
                                        .weight(1f)
                                        .testTag("settings_capture_anim_${style.name}"),
                                )
                            }
                        }
                    }

                    HairlineDivider(modifier = Modifier.fillMaxWidth())

                    SettingsToggleRow(
                        title = "Pre-warm Accurate Crops",
                        subtitle = "Run multi-candidate box detection asynchronously right after capture.",
                        checked = settings.prewarmCropsDuringScan,
                        onCheckedChange = viewModel::setPrewarmCropsDuringScan,
                        testTag = "settings_prewarm_crops_toggle",
                    )

                    HairlineDivider(modifier = Modifier.fillMaxWidth())

                    SettingsToggleRow(
                        title = "Perspective Grid",
                        subtitle = "Overlay a perspective alignment grid inside the crop box.",
                        checked = settings.showPerspectiveGrid,
                        onCheckedChange = viewModel::setShowPerspectiveGrid,
                        testTag = "settings_perspective_grid_toggle",
                    )

                    HairlineDivider(modifier = Modifier.fillMaxWidth())

                    SettingsToggleRow(
                        title = "Corner Auto-Zoom",
                        subtitle = "Zoom to 3× and pin the corner under a center reticle while dragging corners.",
                        checked = settings.cropCornerAutoZoom,
                        onCheckedChange = viewModel::setCropCornerAutoZoom,
                        testTag = "settings_crop_corner_zoom_toggle",
                    )

                    HairlineDivider(modifier = Modifier.fillMaxWidth())

                    SettingsToggleRow(
                        title = "Edge Snap Haptics",
                        subtitle = "Subtle tactile click when crop handles snap onto paper edges.",
                        checked = settings.edgeSnapHapticsEnabled,
                        onCheckedChange = viewModel::setEdgeSnapHaptics,
                        testTag = "settings_edge_haptics_toggle",
                    )
                }

                // 3. Processing & Finger Removal Card
                SettingsSectionHeader(title = "Processing")
                SettingsCard {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                text = "Default Finger Removal Method",
                                style = MaterialTheme.typography.titleMedium,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                            Text(
                                text = "Applied automatically before document filters when fingers are masked.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }

                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .selectableGroup(),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            FingerRemovalMethod.entries.forEach { method ->
                                val selected = settings.defaultFingerMethod == method
                                FingerMethodRow(
                                    method = method,
                                    description = fingerMethodDescription(method),
                                    selected = selected,
                                    onClick = { viewModel.setDefaultFingerMethod(method) },
                                )
                            }
                        }
                    }

                    HairlineDivider(modifier = Modifier.fillMaxWidth())

                    SettingsToggleRow(
                        title = "Hardware Acceleration",
                        subtitle = "Enable native SIMD acceleration for perspective warps and filters.",
                        checked = settings.hardwareAccelerationEnabled,
                        onCheckedChange = viewModel::setHardwareAcceleration,
                        testTag = "settings_hw_accel_toggle",
                    )
                }

                // 4. Appearance / Theme Card
                SettingsSectionHeader(title = "Appearance")
                SettingsCard {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                text = "Theme",
                                style = MaterialTheme.typography.titleMedium,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                            Text(
                                text = "Applies to Library, Setup, and Settings. Camera and Editor always use Deep Graphite Studio.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .selectableGroup(),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            ThemePreference.entries.forEach { pref ->
                                val label = when (pref) {
                                    ThemePreference.SYSTEM -> "System"
                                    ThemePreference.LIGHT -> "Light"
                                    ThemePreference.DARK -> "Dark"
                                }
                                SegmentedOptionChip(
                                    label = label,
                                    selected = uiState.activeThemePreference == pref,
                                    onClick = { viewModel.setThemePreference(pref) },
                                    modifier = Modifier
                                        .weight(1f)
                                        .testTag("settings_theme_${pref.name}"),
                                )
                            }
                        }
                    }
                }

                // 5. Open-Source License Summary Card (Apache-2.0)
                SettingsSectionHeader(title = "About & License")
                SettingsCard {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Icon(
                                    imageVector = Icons.Outlined.Gavel,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(18.dp),
                                )
                                Text(
                                    text = "YAPS Open Source",
                                    style = MaterialTheme.typography.titleMedium,
                                    color = MaterialTheme.colorScheme.onSurface,
                                )
                            }

                            Surface(
                                shape = CircleShape,
                                color = MaterialTheme.colorScheme.primaryContainer,
                                border = BorderStroke(1.dp, YapsColors.Primary.copy(alpha = 0.6f)),
                            ) {
                                Text(
                                    text = "Apache-2.0",
                                    style = LocalYapsMono.current.monoSm,
                                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                                )
                            }
                        }

                        Text(
                            text = "Strictly offline, non-destructive document scanner. No accounts, no telemetry, and no internet permission requested. Licensed under the Apache License, Version 2.0.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )

                        Text(
                            text = "Version ${BuildConfig.VERSION_NAME} · Jetpack Compose · CameraX · OpenCV · Coil",
                            style = LocalYapsMono.current.monoSm,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SettingsSectionHeader(title: String) {
    Text(
        text = title,
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(start = 2.dp),
    )
}

@Composable
private fun SettingsCard(content: @Composable () -> Unit) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(6.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLowest,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            content()
        }
    }
}

@Composable
private fun SettingsToggleRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    testTag: String,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(
                role = Role.Switch,
                onClick = { onCheckedChange(!checked) },
            )
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            modifier = Modifier.testTag(testTag),
            colors = SwitchDefaults.colors(
                checkedThumbColor = YapsColors.OnPrimary,
                checkedTrackColor = YapsColors.Primary,
                uncheckedThumbColor = MaterialTheme.colorScheme.onSurfaceVariant,
                uncheckedTrackColor = MaterialTheme.colorScheme.surfaceVariant,
                uncheckedBorderColor = MaterialTheme.colorScheme.outlineVariant,
            ),
        )
    }
}

@Composable
private fun SegmentedOptionChip(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val bgColor = if (selected) {
        MaterialTheme.colorScheme.primaryContainer
    } else {
        MaterialTheme.colorScheme.surfaceVariant
    }
    val borderColor = if (selected) {
        YapsColors.Primary
    } else {
        MaterialTheme.colorScheme.outlineVariant
    }
    val textColor = if (selected) {
        MaterialTheme.colorScheme.onPrimaryContainer
    } else {
        MaterialTheme.colorScheme.onSurfaceVariant
    }

    Surface(
        modifier = modifier
            .clip(RoundedCornerShape(6.dp))
            .selectable(
                selected = selected,
                role = Role.RadioButton,
                onClick = onClick,
            ),
        shape = RoundedCornerShape(6.dp),
        color = bgColor,
        border = BorderStroke(1.dp, borderColor),
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 6.dp, vertical = 9.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium,
                color = textColor,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun FingerMethodRow(
    method: FingerRemovalMethod,
    description: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val bgColor = if (selected) {
        MaterialTheme.colorScheme.primaryContainer
    } else {
        MaterialTheme.colorScheme.surfaceVariant
    }
    val borderColor = if (selected) {
        YapsColors.Primary
    } else {
        MaterialTheme.colorScheme.outlineVariant
    }
    val titleColor = if (selected) {
        MaterialTheme.colorScheme.onPrimaryContainer
    } else {
        MaterialTheme.colorScheme.onSurface
    }
    val subColor = if (selected) {
        MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.8f)
    } else {
        MaterialTheme.colorScheme.onSurfaceVariant
    }

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(6.dp))
            .selectable(
                selected = selected,
                role = Role.RadioButton,
                onClick = onClick,
            )
            .testTag("settings_finger_${method.name}"),
        shape = RoundedCornerShape(6.dp),
        color = bgColor,
        border = BorderStroke(1.dp, borderColor),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = method.displayName,
                        style = MaterialTheme.typography.labelLarge,
                        color = titleColor,
                    )
                    ClockCostBadge(
                        clocks = method.computeClocks,
                        studioDark = false,
                    )
                }
                Text(
                    text = description,
                    style = MaterialTheme.typography.bodySmall,
                    color = subColor,
                )
            }

            if (selected) {
                Spacer(modifier = Modifier.width(8.dp))
                Icon(
                    imageVector = Icons.Outlined.Check,
                    contentDescription = "Selected",
                    tint = titleColor,
                    modifier = Modifier.size(18.dp),
                )
            }
        }
    }
}

private fun fingerMethodDescription(method: FingerRemovalMethod): String = when (method) {
    FingerRemovalMethod.FAST_PAPER_FILL -> "Fast paper-color reconstruction for clean margins."
    FingerRemovalMethod.RULED_TEXTURE_FILL -> "Continues ruled notebook lines and subtle paper grain."
    FingerRemovalMethod.SMART_HYBRID_FILL -> "Structure-aware hybrid inpainting for tricky edges."
}
