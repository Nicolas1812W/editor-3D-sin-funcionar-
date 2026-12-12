package com.example.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.rounded.AutoAwesomeMosaic
import androidx.compose.material.icons.rounded.BlurOn
import androidx.compose.material.icons.rounded.Chair
import androidx.compose.material.icons.rounded.GridOn
import androidx.compose.material.icons.rounded.Roofing
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.ui.ArchitecturalLayer
import com.example.ui.LayerRenderState
import com.example.ui.LayerVisibilityConfig
import kotlin.math.roundToInt

/**
 * Floating 3-state Architectural Layers & Relief Control Panel.
 * Allows instant switching of Techo, Muros, Suelo, and Objetos 3D between
 * Sólido (100% opaque), Difuminado (Fresnel glass translucent), and Oculto (0%),
 * plus live photo-driven 3D relief intensity adjustment.
 */
@Composable
fun LayerControlsPanel(
    visible: Boolean,
    config: LayerVisibilityConfig,
    reliefIntensity: Float,
    onSetLayerState: (ArchitecturalLayer, LayerRenderState) -> Unit,
    onApplyPreset: (LayerVisibilityConfig) -> Unit,
    onReliefChange: (Float) -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    AnimatedVisibility(
        visible = visible,
        enter = slideInVertically(initialOffsetY = { it / 2 }) + fadeIn(),
        exit = slideOutVertically(targetOffsetY = { it / 2 }) + fadeOut(),
        modifier = modifier
    ) {
        Surface(
            color = MaterialTheme.colorScheme.surface.copy(alpha = 0.96f),
            shape = RoundedCornerShape(16.dp),
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
            modifier = Modifier
                .fillMaxWidth()
                .widthIn(max = 520.dp)
                .testTag("layers_control_panel")
        ) {
            Column(
                modifier = Modifier.padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                // Header
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        Icons.Rounded.BlurOn,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.secondary,
                        modifier = Modifier.size(20.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = stringResource(R.string.layers_panel_title),
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Text(
                            text = stringResource(R.string.layers_panel_subtitle),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    IconButton(
                        onClick = onDismiss,
                        modifier = Modifier
                            .size(40.dp)
                            .testTag("layers_panel_close")
                    ) {
                        Icon(
                            Icons.Outlined.Close,
                            contentDescription = stringResource(R.string.action_close),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }

                // Quick 1-tap Presets
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    val maquetaPreset = LayerVisibilityConfig(
                        ceiling = LayerRenderState.GHOST,
                        walls = LayerRenderState.SOLID,
                        floor = LayerRenderState.SOLID,
                        objects = LayerRenderState.SOLID
                    )
                    val xrayWallsPreset = LayerVisibilityConfig(
                        ceiling = LayerRenderState.HIDDEN,
                        walls = LayerRenderState.GHOST,
                        floor = LayerRenderState.SOLID,
                        objects = LayerRenderState.SOLID
                    )
                    val fullSolidPreset = LayerVisibilityConfig(
                        ceiling = LayerRenderState.SOLID,
                        walls = LayerRenderState.SOLID,
                        floor = LayerRenderState.SOLID,
                        objects = LayerRenderState.SOLID
                    )

                    LayerPresetChip(
                        label = stringResource(R.string.layer_preset_maqueta),
                        selected = config == maquetaPreset,
                        tag = "layer_preset_maqueta",
                        modifier = Modifier.weight(1f),
                        onClick = { onApplyPreset(maquetaPreset) }
                    )
                    LayerPresetChip(
                        label = stringResource(R.string.layer_preset_xray),
                        selected = config == xrayWallsPreset,
                        tag = "layer_preset_xray",
                        modifier = Modifier.weight(1f),
                        onClick = { onApplyPreset(xrayWallsPreset) }
                    )
                    LayerPresetChip(
                        label = stringResource(R.string.layer_preset_solid),
                        selected = config == fullSolidPreset,
                        tag = "layer_preset_solid",
                        modifier = Modifier.weight(1f),
                        onClick = { onApplyPreset(fullSolidPreset) }
                    )
                }

                HorizontalDivider(color = MaterialTheme.colorScheme.outline)

                // Per-Layer 3-State Controls
                LayerControlRow(
                    icon = Icons.Rounded.Roofing,
                    label = stringResource(R.string.layer_ceiling),
                    state = config.ceiling,
                    tagPrefix = "layer_ceiling",
                    onSelect = { onSetLayerState(ArchitecturalLayer.CEILING, it) }
                )
                LayerControlRow(
                    icon = Icons.Rounded.AutoAwesomeMosaic,
                    label = stringResource(R.string.layer_walls),
                    state = config.walls,
                    tagPrefix = "layer_walls",
                    onSelect = { onSetLayerState(ArchitecturalLayer.WALLS, it) }
                )
                LayerControlRow(
                    icon = Icons.Rounded.GridOn,
                    label = stringResource(R.string.layer_floor),
                    state = config.floor,
                    tagPrefix = "layer_floor",
                    onSelect = { onSetLayerState(ArchitecturalLayer.FLOOR, it) }
                )
                LayerControlRow(
                    icon = Icons.Rounded.Chair,
                    label = stringResource(R.string.layer_objects),
                    state = config.objects,
                    tagPrefix = "layer_objects",
                    onSelect = { onSetLayerState(ArchitecturalLayer.OBJECTS, it) }
                )

                HorizontalDivider(color = MaterialTheme.colorScheme.outline)

                // Photo-Driven 3D Relief Depth Slider
                Column {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = stringResource(R.string.layers_relief_title),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Text(
                            text = "${(reliefIntensity * 100f).roundToInt()}%",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                    Slider(
                        value = reliefIntensity,
                        onValueChange = onReliefChange,
                        valueRange = 0f..1f,
                        steps = 9,
                        colors = SliderDefaults.colors(
                            thumbColor = MaterialTheme.colorScheme.primary,
                            activeTrackColor = MaterialTheme.colorScheme.primary,
                            inactiveTrackColor = MaterialTheme.colorScheme.surfaceVariant
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(34.dp)
                            .testTag("layers_relief_slider")
                    )
                }
            }
        }
    }
}

@Composable
private fun LayerPresetChip(
    label: String,
    selected: Boolean,
    tag: String,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    Surface(
        color = if (selected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant,
        shape = RoundedCornerShape(8.dp),
        border = BorderStroke(
            1.dp,
            if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline
        ),
        modifier = modifier
            .defaultMinSize(minHeight = 36.dp)
            .testTag(tag)
            .clickable(onClick = onClick)
    ) {
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 6.dp)
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun LayerControlRow(
    icon: ImageVector,
    label: String,
    state: LayerRenderState,
    tagPrefix: String,
    onSelect: (LayerRenderState) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.width(96.dp)
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = when (state) {
                    LayerRenderState.SOLID -> MaterialTheme.colorScheme.primary
                    LayerRenderState.GHOST -> MaterialTheme.colorScheme.secondary
                    LayerRenderState.HIDDEN -> MaterialTheme.colorScheme.onSurfaceVariant
                },
                modifier = Modifier.size(16.dp)
            )
            Spacer(modifier = Modifier.width(6.dp))
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }

        LayerStatePill(
            icon = Icons.Rounded.Visibility,
            label = stringResource(R.string.layer_state_solid),
            selected = state == LayerRenderState.SOLID,
            accentSecondary = false,
            tag = "${tagPrefix}_solid",
            modifier = Modifier.weight(1f),
            onClick = { onSelect(LayerRenderState.SOLID) }
        )
        LayerStatePill(
            icon = Icons.Rounded.BlurOn,
            label = stringResource(R.string.layer_state_ghost),
            selected = state == LayerRenderState.GHOST,
            accentSecondary = true,
            tag = "${tagPrefix}_ghost",
            modifier = Modifier.weight(1.15f),
            onClick = { onSelect(LayerRenderState.GHOST) }
        )
        LayerStatePill(
            icon = Icons.Rounded.VisibilityOff,
            label = stringResource(R.string.layer_state_hidden),
            selected = state == LayerRenderState.HIDDEN,
            accentSecondary = false,
            tag = "${tagPrefix}_hidden",
            modifier = Modifier.weight(0.95f),
            onClick = { onSelect(LayerRenderState.HIDDEN) }
        )
    }
}

@Composable
private fun LayerStatePill(
    icon: ImageVector,
    label: String,
    selected: Boolean,
    accentSecondary: Boolean,
    tag: String,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val bg = when {
        selected && accentSecondary -> MaterialTheme.colorScheme.secondaryContainer
        selected -> MaterialTheme.colorScheme.primaryContainer
        else -> MaterialTheme.colorScheme.surfaceVariant
    }
    val border = when {
        selected && accentSecondary -> MaterialTheme.colorScheme.secondary
        selected -> MaterialTheme.colorScheme.primary
        else -> MaterialTheme.colorScheme.outline
    }
    val fg = when {
        selected && accentSecondary -> MaterialTheme.colorScheme.secondary
        selected -> MaterialTheme.colorScheme.primary
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }

    Surface(
        color = bg,
        shape = RoundedCornerShape(8.dp),
        border = BorderStroke(1.dp, border),
        modifier = modifier
            .defaultMinSize(minHeight = 38.dp)
            .testTag(tag)
            .clickable(onClick = onClick)
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center,
            modifier = Modifier.padding(horizontal = 4.dp, vertical = 6.dp)
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = fg,
                modifier = Modifier.size(13.dp)
            )
            Spacer(modifier = Modifier.width(3.dp))
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                color = fg,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}
