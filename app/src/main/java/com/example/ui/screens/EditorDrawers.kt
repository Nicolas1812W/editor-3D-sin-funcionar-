package com.example.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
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
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CenterFocusStrong
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.FilterCenterFocus
import androidx.compose.material.icons.outlined.GridOn
import androidx.compose.material.icons.outlined.Visibility
import androidx.compose.material.icons.outlined.VisibilityOff
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.AddPhotoAlternate
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.material.icons.rounded.Layers
import androidx.compose.material.icons.rounded.Speed
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material.icons.rounded.ViewInAr
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.data.PerformanceConfig
import com.example.data.PerformanceProfile
import com.example.data.TargetFpsMode
import com.example.data.db.SpatialZoneEntity
import com.example.engine.BatchProgress
import com.example.ui.ViewportTelemetry
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Left Collapsible Drawer: Hierarchical Outliner of floors, rooms, corridors & bifurcations.
 */
@Composable
fun ZonesOutlinerDrawer(
    visible: Boolean,
    zones: List<SpatialZoneEntity>,
    photoCountByZone: Map<String, Int>,
    onDismiss: () -> Unit,
    onToggleVisibility: (SpatialZoneEntity) -> Unit,
    onIsolateZone: (String) -> Unit,
    onFocusZone: (String) -> Unit,
    onEditZone: (SpatialZoneEntity) -> Unit,
    onCreateZoneClick: () -> Unit,
    onShowAllZones: () -> Unit,
) {
    AnimatedVisibility(
        visible = visible,
        enter = slideInHorizontally(initialOffsetX = { -it }) + fadeIn(),
        exit = slideOutHorizontally(targetOffsetX = { -it }) + fadeOut()
    ) {
        Surface(
            color = MaterialTheme.colorScheme.surface.copy(alpha = 0.96f),
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
            shape = RoundedCornerShape(topEnd = 16.dp, bottomEnd = 16.dp),
            modifier = Modifier
                .fillMaxHeight()
                .widthIn(min = 276.dp, max = 326.dp)
                .statusBarsPadding()
                .navigationBarsPadding()
                .padding(top = 62.dp, bottom = 74.dp)
        ) {
            Column(modifier = Modifier.fillMaxSize()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            Icons.Rounded.Layers,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = stringResource(R.string.outliner_title),
                            style = MaterialTheme.typography.titleMedium
                        )
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        if (zones.any { !it.isVisible }) {
                            TextButton(onClick = onShowAllZones) {
                                Text(
                                    stringResource(R.string.outliner_show_all),
                                    style = MaterialTheme.typography.labelSmall
                                )
                            }
                        }
                        IconButton(onClick = onDismiss) {
                            Icon(
                                Icons.Outlined.Close,
                                contentDescription = stringResource(R.string.action_close),
                                modifier = Modifier.size(18.dp)
                            )
                        }
                    }
                }

                HorizontalDivider(color = MaterialTheme.colorScheme.outline)

                // Prominent "+ Nueva zona" button so users can create custom rooms/elements anytime
                OutlinedButton(
                    onClick = onCreateZoneClick,
                    shape = RoundedCornerShape(10.dp),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.65f)),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 10.dp)
                        .height(42.dp)
                        .testTag("outliner_create_zone_button")
                ) {
                    Icon(
                        Icons.Rounded.Add,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = stringResource(R.string.zone_new_cta),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary
                    )
                }

                if (zones.isEmpty()) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(20.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = stringResource(R.string.outliner_empty),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                } else {
                    val groupedByFloor = zones.groupBy { it.floorLevel }.toSortedMap()
                    LazyColumn(
                        modifier = Modifier.fillMaxSize(),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                        contentPadding = androidx.compose.foundation.layout.PaddingValues(
                            start = 12.dp, end = 12.dp, bottom = 12.dp
                        )
                    ) {
                        groupedByFloor.forEach { (floorLevel, floorZones) ->
                            item(key = "floor_$floorLevel") {
                                Text(
                                    text = "NIVEL / PLANTA ${floorLevel + 1}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.padding(top = 4.dp, bottom = 2.dp, start = 4.dp)
                                )
                            }
                            items(floorZones, key = { it.id }) { zone ->
                                ZoneOutlinerRow(
                                    zone = zone,
                                    photoCount = photoCountByZone[zone.id] ?: 0,
                                    onToggleVisibility = { onToggleVisibility(zone) },
                                    onIsolate = { onIsolateZone(zone.id) },
                                    onFocus = { onFocusZone(zone.id) },
                                    onEdit = { onEditZone(zone) }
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
private fun ZoneOutlinerRow(
    zone: SpatialZoneEntity,
    photoCount: Int,
    onToggleVisibility: () -> Unit,
    onIsolate: () -> Unit,
    onFocus: () -> Unit,
    onEdit: () -> Unit,
) {
    val zoneColor = runCatching { Color(android.graphics.Color.parseColor(zone.colorHex)) }
        .getOrDefault(MaterialTheme.colorScheme.primary)

    Surface(
        color = if (zone.isIsolated) MaterialTheme.colorScheme.secondaryContainer
        else MaterialTheme.colorScheme.surfaceVariant,
        shape = RoundedCornerShape(10.dp),
        border = BorderStroke(
            1.dp,
            if (zone.isIsolated) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.outline
        ),
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onFocus)
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .size(10.dp)
                    .clip(CircleShape)
                    .background(zoneColor)
            )
            Spacer(modifier = Modifier.width(8.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = zone.name,
                    style = MaterialTheme.typography.titleSmall,
                    color = if (zone.isVisible) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = "${zoneTypeLabel(zone.zoneType)} · ${String.format(Locale.US, "%.1f×%.1fm", zone.width, zone.length)} · $photoCount f.",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            IconButton(
                onClick = onEdit,
                modifier = Modifier
                    .size(32.dp)
                    .testTag("zone_edit_${zone.id}")
            ) {
                Icon(
                    Icons.Outlined.Edit,
                    contentDescription = stringResource(R.string.zone_edit_cd),
                    tint = MaterialTheme.colorScheme.secondary,
                    modifier = Modifier.size(16.dp)
                )
            }
            IconButton(
                onClick = onFocus,
                modifier = Modifier.size(32.dp)
            ) {
                Icon(
                    Icons.Outlined.CenterFocusStrong,
                    contentDescription = stringResource(R.string.outliner_focus_cd),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(16.dp)
                )
            }
            IconButton(
                onClick = onIsolate,
                modifier = Modifier.size(32.dp)
            ) {
                Icon(
                    Icons.Outlined.FilterCenterFocus,
                    contentDescription = stringResource(R.string.outliner_isolate_cd),
                    tint = if (zone.isIsolated) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(16.dp)
                )
            }
            IconButton(
                onClick = onToggleVisibility,
                modifier = Modifier.size(32.dp)
            ) {
                Icon(
                    imageVector = if (zone.isVisible) Icons.Outlined.Visibility else Icons.Outlined.VisibilityOff,
                    contentDescription = stringResource(R.string.outliner_visibility_cd),
                    tint = if (zone.isVisible) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(17.dp)
                )
            }
        }
    }
}

/**
 * Right Collapsible Drawer: Batch Photo Ingestion (+100), Real-Time Performance Optimizer
 * (30/60/Adaptive FPS, Auto-Optimizer, DPR scale, 1-tap Boost), QEM Decimation, Metrics,
 * Reference Grid Toggle, and .JSON / .GLB Export.
 */
@Composable
fun ToolsAndIngestDrawer(
    visible: Boolean,
    decimationPercent: Int,
    showGrid: Boolean,
    telemetry: ViewportTelemetry,
    performanceConfig: PerformanceConfig,
    hasZones: Boolean,
    onDismiss: () -> Unit,
    onUploadPhotosClick: () -> Unit,
    onDecimationChange: (Int) -> Unit,
    onToggleGrid: (Boolean) -> Unit,
    onTargetFpsModeChange: (TargetFpsMode) -> Unit,
    onApplyProfile: (PerformanceProfile) -> Unit,
    onAutoOptimizerChange: (Boolean) -> Unit,
    onResolutionScaleChange: (Int) -> Unit,
    onIdleThrottleChange: (Boolean) -> Unit,
    onOptimizeNowClick: () -> Unit,
    onExportJsonClick: () -> Unit,
    onExportGlbClick: () -> Unit,
) {
    AnimatedVisibility(
        visible = visible,
        enter = slideInHorizontally(initialOffsetX = { it }) + fadeIn(),
        exit = slideOutHorizontally(targetOffsetX = { it }) + fadeOut()
    ) {
        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.CenterEnd) {
            Surface(
                color = MaterialTheme.colorScheme.surface.copy(alpha = 0.96f),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                shape = RoundedCornerShape(topStart = 16.dp, bottomStart = 16.dp),
                modifier = Modifier
                    .fillMaxHeight()
                    .widthIn(min = 280.dp, max = 330.dp)
                    .statusBarsPadding()
                    .navigationBarsPadding()
                    .padding(top = 62.dp, bottom = 74.dp)
            ) {
                Column(modifier = Modifier.fillMaxSize()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(
                                Icons.Rounded.Tune,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = stringResource(R.string.tools_title),
                                style = MaterialTheme.typography.titleMedium
                            )
                        }
                        IconButton(onClick = onDismiss) {
                            Icon(
                                Icons.Outlined.Close,
                                contentDescription = stringResource(R.string.action_close),
                                modifier = Modifier.size(18.dp)
                            )
                        }
                    }

                    HorizontalDivider(color = MaterialTheme.colorScheme.outline)

                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .verticalScroll(rememberScrollState())
                            .padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(16.dp)
                    ) {
                        // Prominent +100 Photos Batch Upload CTA
                        Button(
                            onClick = onUploadPhotosClick,
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(50.dp)
                                .testTag("drawer_upload_batch_button"),
                            shape = RoundedCornerShape(10.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = MaterialTheme.colorScheme.primary,
                                contentColor = MaterialTheme.colorScheme.onPrimary
                            )
                        ) {
                            Icon(Icons.Rounded.AddPhotoAlternate, contentDescription = null, modifier = Modifier.size(20.dp))
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = stringResource(R.string.editor_upload_photos_cta),
                                style = MaterialTheme.typography.labelLarge
                            )
                        }

                        // Real-Time Performance Optimizer (30 / 60 / Adaptive FPS + Auto-Optimizer)
                        PerformanceOptimizerCard(
                            config = performanceConfig,
                            telemetry = telemetry,
                            onTargetFpsModeChange = onTargetFpsModeChange,
                            onApplyProfile = onApplyProfile,
                            onAutoOptimizerChange = onAutoOptimizerChange,
                            onResolutionScaleChange = onResolutionScaleChange,
                            onIdleThrottleChange = onIdleThrottleChange,
                            onOptimizeNowClick = onOptimizeNowClick
                        )

                        // Real-time QEM Polygon Reduction Slider (100% -> 15%)
                        Surface(
                            color = MaterialTheme.colorScheme.surfaceVariant,
                            shape = RoundedCornerShape(12.dp),
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline)
                        ) {
                            Column(modifier = Modifier.padding(12.dp)) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        text = stringResource(R.string.tools_decimation_title),
                                        style = MaterialTheme.typography.titleSmall
                                    )
                                    Text(
                                        text = "$decimationPercent%",
                                        style = MaterialTheme.typography.labelMedium,
                                        color = MaterialTheme.colorScheme.primary
                                    )
                                }
                                Spacer(modifier = Modifier.height(4.dp))
                                Text(
                                    text = stringResource(R.string.tools_decimation_hint),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                Slider(
                                    value = decimationPercent.toFloat(),
                                    onValueChange = { onDecimationChange(it.roundToInt()) },
                                    valueRange = 15f..100f,
                                    steps = 16,
                                    colors = SliderDefaults.colors(
                                        thumbColor = MaterialTheme.colorScheme.primary,
                                        activeTrackColor = MaterialTheme.colorScheme.primary,
                                        inactiveTrackColor = MaterialTheme.colorScheme.outline
                                    ),
                                    modifier = Modifier.testTag("qem_decimation_slider")
                                )
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween
                                ) {
                                    Text("15% Ultra-ligero", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    Text("100% Máximo", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                            }
                        }

                        // Live Optimization Metrics
                        Surface(
                            color = MaterialTheme.colorScheme.surfaceVariant,
                            shape = RoundedCornerShape(12.dp),
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline)
                        ) {
                            Column(
                                modifier = Modifier.padding(12.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Text(
                                    text = stringResource(R.string.tools_metrics_title),
                                    style = MaterialTheme.typography.titleSmall
                                )
                                val savedPct = if (telemetry.originalTriangles > 0) {
                                    (((telemetry.originalTriangles - telemetry.triangles).toFloat() / telemetry.originalTriangles) * 100f)
                                        .roundToInt().coerceIn(0, 99)
                                } else 0

                                MetricRow(
                                    "Fluidez real",
                                    "${telemetry.fps} / ${telemetry.targetFps} FPS (${String.format(Locale.US, "%.1f", telemetry.frameTimeMs)} ms)",
                                    highlight = telemetry.optimizerState == "OPTIMIZANDO"
                                )
                                MetricRow("Resolución activa", "${telemetry.effectiveScalePercent}% DPR")
                                MetricRow("QEM efectivo", "${telemetry.effectiveQemPercent}%")
                                MetricRow("Vértices activos", "${telemetry.vertices}")
                                MetricRow("Triángulos", "${telemetry.triangles} / ${telemetry.originalTriangles}")
                                MetricRow("Ahorro QEM", "-$savedPct% polígonos", highlight = savedPct > 0)
                                MetricRow("Draw calls", "${telemetry.drawCalls}")
                                MetricRow("Frustum culled", "${telemetry.culledZones} zonas")
                                MetricRow("VRAM estimada", "${telemetry.gpuMemoryKb} KB")
                            }
                        }

                        // Ground Reference Grid Toggle
                        Surface(
                            color = MaterialTheme.colorScheme.surfaceVariant,
                            shape = RoundedCornerShape(12.dp),
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline)
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 12.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Icon(
                                        Icons.Outlined.GridOn,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.primary,
                                        modifier = Modifier.size(18.dp)
                                    )
                                    Spacer(modifier = Modifier.width(8.dp))
                                    Text(
                                        text = stringResource(R.string.tools_grid_toggle),
                                        style = MaterialTheme.typography.bodyMedium
                                    )
                                }
                                Switch(
                                    checked = showGrid,
                                    onCheckedChange = onToggleGrid,
                                    colors = SwitchDefaults.colors(
                                        checkedThumbColor = MaterialTheme.colorScheme.onPrimary,
                                        checkedTrackColor = MaterialTheme.colorScheme.primary
                                    )
                                )
                            }
                        }

                        // Export Actions (.JSON Backup + .GLB 3D Mesh)
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(
                                onClick = onExportJsonClick,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(46.dp)
                                    .testTag("export_json_button"),
                                shape = RoundedCornerShape(10.dp),
                                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
                            ) {
                                Icon(Icons.Outlined.Download, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(modifier = Modifier.width(8.dp))
                                Text(stringResource(R.string.tools_export_json))
                            }

                            OutlinedButton(
                                onClick = onExportGlbClick,
                                enabled = hasZones,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(46.dp)
                                    .testTag("export_glb_button"),
                                shape = RoundedCornerShape(10.dp),
                                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
                            ) {
                                Icon(Icons.Rounded.ViewInAr, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(modifier = Modifier.width(8.dp))
                                Text(stringResource(R.string.tools_export_glb))
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun PerformanceOptimizerCard(
    config: PerformanceConfig,
    telemetry: ViewportTelemetry,
    onTargetFpsModeChange: (TargetFpsMode) -> Unit,
    onApplyProfile: (PerformanceProfile) -> Unit,
    onAutoOptimizerChange: (Boolean) -> Unit,
    onResolutionScaleChange: (Int) -> Unit,
    onIdleThrottleChange: (Boolean) -> Unit,
    onOptimizeNowClick: () -> Unit,
) {
    val badgeColor = when (telemetry.optimizerState) {
        "OPTIMIZANDO" -> MaterialTheme.colorScheme.secondary
        "AHORRO_REPOSO" -> MaterialTheme.colorScheme.onSurfaceVariant
        else -> MaterialTheme.colorScheme.primary
    }

    Surface(
        color = MaterialTheme.colorScheme.surfaceVariant,
        shape = RoundedCornerShape(12.dp),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.4f))
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        Icons.Rounded.Speed,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = stringResource(R.string.optimizer_title),
                        style = MaterialTheme.typography.titleSmall
                    )
                }
                Text(
                    text = "${telemetry.fps}/${telemetry.targetFps} FPS",
                    style = MaterialTheme.typography.labelMedium,
                    color = badgeColor
                )
            }

            // Live Governor Status Line
            Surface(
                color = MaterialTheme.colorScheme.surface,
                shape = RoundedCornerShape(8.dp),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline)
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 10.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .size(7.dp)
                            .clip(CircleShape)
                            .background(badgeColor)
                    )
                    Text(
                        text = telemetry.optimizerActionLabel,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }

            // FPS Selector (30 FPS / 60 FPS / Adaptive)
            Text(
                text = stringResource(R.string.optimizer_fps_target),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                OptimizerChoiceChip(
                    label = stringResource(R.string.optimizer_fps_30),
                    selected = config.fpsMode == TargetFpsMode.FPS_30,
                    tag = "fps_mode_30",
                    modifier = Modifier.weight(1f),
                    onClick = { onTargetFpsModeChange(TargetFpsMode.FPS_30) }
                )
                OptimizerChoiceChip(
                    label = stringResource(R.string.optimizer_fps_60),
                    selected = config.fpsMode == TargetFpsMode.FPS_60,
                    tag = "fps_mode_60",
                    modifier = Modifier.weight(1f),
                    onClick = { onTargetFpsModeChange(TargetFpsMode.FPS_60) }
                )
                OptimizerChoiceChip(
                    label = stringResource(R.string.optimizer_fps_adaptive_short),
                    selected = config.fpsMode == TargetFpsMode.ADAPTIVE,
                    tag = "fps_mode_adaptive",
                    modifier = Modifier.weight(1f),
                    onClick = { onTargetFpsModeChange(TargetFpsMode.ADAPTIVE) }
                )
            }

            // Quick Performance Profiles
            Text(
                text = stringResource(R.string.optimizer_profiles_label),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                OptimizerChoiceChip(
                    label = stringResource(R.string.optimizer_profile_saver),
                    selected = config.profile == PerformanceProfile.POWER_SAVER,
                    tag = "profile_power_saver",
                    modifier = Modifier.weight(1f),
                    onClick = { onApplyProfile(PerformanceProfile.POWER_SAVER) }
                )
                OptimizerChoiceChip(
                    label = stringResource(R.string.optimizer_profile_balanced),
                    selected = config.profile == PerformanceProfile.BALANCED,
                    tag = "profile_balanced",
                    modifier = Modifier.weight(1f),
                    onClick = { onApplyProfile(PerformanceProfile.BALANCED) }
                )
                OptimizerChoiceChip(
                    label = stringResource(R.string.optimizer_profile_performance),
                    selected = config.profile == PerformanceProfile.PERFORMANCE,
                    tag = "profile_performance",
                    modifier = Modifier.weight(1f),
                    onClick = { onApplyProfile(PerformanceProfile.PERFORMANCE) }
                )
            }

            // Auto-Optimizer Toggle
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                    Text(
                        text = stringResource(R.string.optimizer_auto_title),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        text = stringResource(R.string.optimizer_auto_hint),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Switch(
                    checked = config.autoOptimizerEnabled,
                    onCheckedChange = onAutoOptimizerChange,
                    modifier = Modifier.testTag("auto_optimizer_switch"),
                    colors = SwitchDefaults.colors(
                        checkedThumbColor = MaterialTheme.colorScheme.onPrimary,
                        checkedTrackColor = MaterialTheme.colorScheme.primary
                    )
                )
            }

            // Idle Throttle Toggle
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                    Text(
                        text = stringResource(R.string.optimizer_idle_title),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        text = stringResource(R.string.optimizer_idle_hint),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Switch(
                    checked = config.idleThrottleEnabled,
                    onCheckedChange = onIdleThrottleChange,
                    modifier = Modifier.testTag("idle_throttle_switch"),
                    colors = SwitchDefaults.colors(
                        checkedThumbColor = MaterialTheme.colorScheme.onPrimary,
                        checkedTrackColor = MaterialTheme.colorScheme.primary
                    )
                )
            }

            // Internal Resolution Scale Slider (65%..100%)
            Column {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = stringResource(R.string.optimizer_resolution_title),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Text(
                        text = "${config.resolutionScale}% (act. ${telemetry.effectiveScalePercent}%)",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary
                    )
                }
                Slider(
                    value = config.resolutionScale.toFloat(),
                    onValueChange = { onResolutionScaleChange(it.roundToInt()) },
                    valueRange = 65f..100f,
                    steps = 6,
                    colors = SliderDefaults.colors(
                        thumbColor = MaterialTheme.colorScheme.primary,
                        activeTrackColor = MaterialTheme.colorScheme.primary,
                        inactiveTrackColor = MaterialTheme.colorScheme.outline
                    ),
                    modifier = Modifier.testTag("resolution_scale_slider")
                )
            }

            // One-Tap Immediate Scene Optimization Button
            Button(
                onClick = onOptimizeNowClick,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp)
                    .testTag("optimize_now_button"),
                shape = RoundedCornerShape(10.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.secondaryContainer,
                    contentColor = MaterialTheme.colorScheme.secondary
                ),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.secondary)
            ) {
                Icon(Icons.Rounded.Bolt, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(modifier = Modifier.width(6.dp))
                Text(
                    text = stringResource(R.string.optimizer_now_cta),
                    style = MaterialTheme.typography.labelLarge
                )
            }
        }
    }
}

@Composable
private fun OptimizerChoiceChip(
    label: String,
    selected: Boolean,
    tag: String,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    Surface(
        color = if (selected) MaterialTheme.colorScheme.primaryContainer
        else MaterialTheme.colorScheme.surface,
        shape = RoundedCornerShape(8.dp),
        border = BorderStroke(
            1.dp,
            if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline
        ),
        modifier = modifier
            .height(38.dp)
            .testTag(tag)
            .clickable(onClick = onClick)
    ) {
        Box(contentAlignment = Alignment.Center, modifier = Modifier.fillMaxSize()) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                color = if (selected) MaterialTheme.colorScheme.primary
                else MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun MetricRow(label: String, value: String, highlight: Boolean = false) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Text(
            text = value,
            style = MaterialTheme.typography.labelMedium,
            color = if (highlight) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.onSurface
        )
    }
}

/**
 * Multi-stage Batch Ingestion Progress Overlay with explicit cancel support.
 */
@Composable
fun BatchProgressOverlay(
    progress: BatchProgress,
    onCancel: () -> Unit,
) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background.copy(alpha = 0.78f))
            .testTag("batch_progress_overlay"),
        contentAlignment = Alignment.Center
    ) {
        Surface(
            color = MaterialTheme.colorScheme.surface,
            shape = RoundedCornerShape(16.dp),
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.55f)),
            modifier = Modifier
                .padding(24.dp)
                .widthIn(max = 380.dp)
                .fillMaxWidth()
        ) {
            Column(
                modifier = Modifier.padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = progress.stageTitle,
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.primary
                    )
                    Text(
                        text = "${(progress.fraction * 100).roundToInt()}%",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                }

                LinearProgressIndicator(
                    progress = { progress.fraction },
                    color = MaterialTheme.colorScheme.primary,
                    trackColor = MaterialTheme.colorScheme.surfaceVariant,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(6.dp)
                        .clip(RoundedCornerShape(3.dp))
                )

                Text(
                    text = progress.detail,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                if (progress.skippedCount > 0) {
                    Text(
                        text = "Archivos corruptos/omitidos: ${progress.skippedCount}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.secondary
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End
                ) {
                    OutlinedButton(
                        onClick = onCancel,
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.6f)),
                        modifier = Modifier.testTag("cancel_batch_button")
                    ) {
                        Text(
                            text = stringResource(R.string.batch_cancel),
                            color = MaterialTheme.colorScheme.error
                        )
                    }
                }
            }
        }
    }
}
