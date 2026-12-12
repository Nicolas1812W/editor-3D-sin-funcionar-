package com.example.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.material.icons.rounded.PhotoCamera
import androidx.compose.material.icons.outlined.AddLocationAlt
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.PhotoLibrary
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.data.db.SpatialNoteEntity
import com.example.data.db.SpatialZoneEntity
import java.util.Locale
import kotlin.math.roundToInt

data class ZoneTypeOption(
    val id: String,
    val label: String,
    val defaultColorHex: String,
)

data class NoteCategoryOption(
    val id: String,
    val label: String,
    val defaultColorHex: String,
)

val ZONE_TYPE_OPTIONS = listOf(
    ZoneTypeOption("HABITACION", "Habitación", "#06B6D4"),
    ZoneTypeOption("SALA", "Sala / Estar", "#38BDF8"),
    ZoneTypeOption("COCINA", "Cocina", "#F59E0B"),
    ZoneTypeOption("BANO", "Baño", "#2DD4BF"),
    ZoneTypeOption("PASILLO", "Pasillo", "#8B5CF6"),
    ZoneTypeOption("OFICINA", "Oficina", "#6366F1"),
    ZoneTypeOption("ESCALERA", "Escalera", "#F97316"),
    ZoneTypeOption("BIFURCACION", "Bifurcación", "#EC4899"),
    ZoneTypeOption("PISO", "Planta / Piso", "#10B981"),
    ZoneTypeOption("GARAJE", "Garaje", "#94A3B8"),
    ZoneTypeOption("PATIO", "Patio / Terraza", "#84CC16"),
    ZoneTypeOption("EXTERIOR", "Exterior", "#22C55E"),
    ZoneTypeOption("OBJETO", "Objeto / Elemento", "#F43F5E"),
)

val NOTE_CATEGORY_OPTIONS = listOf(
    NoteCategoryOption("LUGAR", "Lugar", "#06B6D4"),
    NoteCategoryOption("ACCESO", "Acceso / Puerta", "#10B981"),
    NoteCategoryOption("MEDIDA", "Medida / Cota", "#8B5CF6"),
    NoteCategoryOption("OBJETO", "Objeto / Mueble", "#F59E0B"),
    NoteCategoryOption("AVISO", "Aviso / Nota", "#F43F5E"),
)

val ARCHITECTURAL_COLOR_PALETTE = listOf(
    "#06B6D4", "#38BDF8", "#10B981", "#84CC16", "#F59E0B",
    "#F97316", "#F43F5E", "#EC4899", "#8B5CF6", "#94A3B8"
)

fun zoneTypeLabel(zoneType: String): String {
    return ZONE_TYPE_OPTIONS.firstOrNull { it.id == zoneType }?.label ?: zoneType
}

/**
 * Photo source dialog. Every option is permission-free: the camera option hands the shot to the
 * device's camera app through a FileProvider URI, the gallery uses the system Photo Picker and the
 * files option uses the Storage Access Framework.
 */
@Composable
fun PhotoSourcePickerDialog(
    onDismiss: () -> Unit,
    onPickFromGallery: () -> Unit,
    onPickFromFiles: () -> Unit,
    onTakePhoto: (() -> Unit)? = null,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = MaterialTheme.colorScheme.surface,
        title = {
            Text(
                text = stringResource(R.string.photo_picker_title),
                style = MaterialTheme.typography.titleLarge
            )
        },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text(
                    text = stringResource(R.string.photo_picker_subtitle),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                if (onTakePhoto != null) {
                    PhotoSourceOption(
                        icon = Icons.Rounded.PhotoCamera,
                        title = stringResource(R.string.photo_picker_camera_title),
                        description = stringResource(R.string.photo_picker_camera_desc),
                        tag = "photo_source_camera_option",
                        highlighted = true,
                        onClick = {
                            onDismiss()
                            onTakePhoto()
                        }
                    )
                }

                PhotoSourceOption(
                    icon = Icons.Rounded.PhotoLibrary,
                    title = stringResource(R.string.photo_picker_gallery_title),
                    description = stringResource(R.string.photo_picker_gallery_desc),
                    tag = "photo_source_gallery_option",
                    highlighted = onTakePhoto == null,
                    onClick = {
                        onDismiss()
                        onPickFromGallery()
                    }
                )

                PhotoSourceOption(
                    icon = Icons.Rounded.FolderOpen,
                    title = stringResource(R.string.photo_picker_files_title),
                    description = stringResource(R.string.photo_picker_files_desc),
                    tag = "photo_source_files_option",
                    highlighted = false,
                    onClick = {
                        onDismiss()
                        onPickFromFiles()
                    }
                )

                Surface(
                    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.65f),
                    shape = RoundedCornerShape(8.dp)
                ) {
                    Column(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Text(
                            text = stringResource(R.string.photo_picker_capture_tip),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Text(
                            text = stringResource(R.string.photo_picker_formats_badge),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        },
        confirmButton = {},
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.action_cancel))
            }
        }
    )
}

@Composable
private fun PhotoSourceOption(
    icon: ImageVector,
    title: String,
    description: String,
    tag: String,
    highlighted: Boolean,
    onClick: () -> Unit,
) {
    Surface(
        color = if (highlighted) {
            MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.35f)
        } else {
            MaterialTheme.colorScheme.surfaceVariant
        },
        shape = RoundedCornerShape(12.dp),
        border = BorderStroke(
            1.dp,
            if (highlighted) MaterialTheme.colorScheme.primary.copy(alpha = 0.6f) else MaterialTheme.colorScheme.outline
        ),
        modifier = Modifier
            .fillMaxWidth()
            .testTag(tag)
            .clickable(onClick = onClick)
    ) {
        Row(
            modifier = Modifier.padding(14.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = if (highlighted) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.secondary,
                modifier = Modifier.size(26.dp)
            )
            Spacer(modifier = Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = description,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

/**
 * Full Zone Creator & Editor Dialog: rename, select from 13 architectural/element types,
 * edit width/length/height/floor/rotation, pick zone color, edit materials, add floating note, or delete.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ZoneEditorDialog(
    existingZone: SpatialZoneEntity?,
    onDismiss: () -> Unit,
    onSaveNew: (
        name: String,
        zoneType: String,
        width: Float,
        length: Float,
        height: Float,
        floorLevel: Int,
        headingDeg: Float,
        colorHex: String,
        floorMaterial: String,
        wallMaterial: String,
        ceilingMaterial: String,
    ) -> Unit,
    onSaveExisting: (SpatialZoneEntity) -> Unit,
    onDeleteZone: ((SpatialZoneEntity) -> Unit)? = null,
    onAddNoteForZone: ((SpatialZoneEntity) -> Unit)? = null,
) {
    val isEditing = existingZone != null
    var name by remember(existingZone?.id) {
        mutableStateOf(existingZone?.name ?: "Nueva Zona")
    }
    var zoneType by remember(existingZone?.id) {
        mutableStateOf(existingZone?.zoneType ?: "HABITACION")
    }
    var width by remember(existingZone?.id) {
        mutableFloatStateOf(existingZone?.width ?: 4.2f)
    }
    var length by remember(existingZone?.id) {
        mutableFloatStateOf(existingZone?.length ?: 5.0f)
    }
    var height by remember(existingZone?.id) {
        mutableFloatStateOf(existingZone?.height ?: 2.8f)
    }
    var floorLevel by remember(existingZone?.id) {
        mutableIntStateOf(existingZone?.floorLevel ?: 0)
    }
    var headingDeg by remember(existingZone?.id) {
        mutableFloatStateOf(existingZone?.headingDeg ?: 0f)
    }
    var colorHex by remember(existingZone?.id) {
        mutableStateOf(existingZone?.colorHex ?: "#06B6D4")
    }
    var floorMaterial by remember(existingZone?.id) {
        mutableStateOf(existingZone?.floorMaterial ?: "Pavimento arquitectónico")
    }
    var wallMaterial by remember(existingZone?.id) {
        mutableStateOf(existingZone?.wallMaterial ?: "Muro estructural")
    }
    var ceilingMaterial by remember(existingZone?.id) {
        mutableStateOf(existingZone?.ceilingMaterial ?: "Techo plano")
    }
    var confirmDelete by remember { mutableStateOf(false) }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = MaterialTheme.colorScheme.surface,
        title = {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = stringResource(
                        if (isEditing) R.string.zone_editor_edit_title else R.string.zone_editor_new_title
                    ),
                    style = MaterialTheme.typography.titleLarge,
                    modifier = Modifier.weight(1f)
                )
                if (existingZone != null && onAddNoteForZone != null) {
                    IconButton(
                        onClick = {
                            onDismiss()
                            onAddNoteForZone(existingZone)
                        },
                        modifier = Modifier.testTag("zone_editor_add_note_button")
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.AddLocationAlt,
                            contentDescription = stringResource(R.string.note_new_cta),
                            tint = MaterialTheme.colorScheme.secondary
                        )
                    }
                }
            }
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { if (it.length <= 120) name = it },
                    label = { Text(stringResource(R.string.zone_name_label)) },
                    singleLine = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("zone_name_input")
                )

                // 13 architectural & scanned object types
                Text(
                    text = stringResource(R.string.zone_type_label),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    ZONE_TYPE_OPTIONS.forEach { opt ->
                        val selected = zoneType == opt.id
                        SelectableTagChip(
                            label = opt.label,
                            selected = selected,
                            tag = "zone_type_${opt.id}",
                            onClick = {
                                zoneType = opt.id
                                if (!isEditing) {
                                    colorHex = opt.defaultColorHex
                                    if (name == "Nueva Zona" || ZONE_TYPE_OPTIONS.any { it.label == name }) {
                                        name = opt.label
                                    }
                                }
                            }
                        )
                    }
                }

                // Dimensions & Level
                Text(
                    text = stringResource(R.string.zone_dims_label),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary
                )

                DimensionSliderRow(
                    label = "Ancho",
                    value = width,
                    valueRange = 1.0f..25.0f,
                    unit = "m",
                    onValueChange = { width = (it * 10f).roundToInt() / 10f }
                )
                DimensionSliderRow(
                    label = "Largo",
                    value = length,
                    valueRange = 1.0f..25.0f,
                    unit = "m",
                    onValueChange = { length = (it * 10f).roundToInt() / 10f }
                )
                DimensionSliderRow(
                    label = "Altura",
                    value = height,
                    valueRange = 1.5f..10.0f,
                    unit = "m",
                    onValueChange = { height = (it * 10f).roundToInt() / 10f }
                )

                // Floor level & Orientation row
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = "Nivel / Planta:",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        OutlinedButton(
                            onClick = { if (floorLevel > -2) floorLevel-- },
                            modifier = Modifier.defaultMinSize(minWidth = 38.dp, minHeight = 36.dp),
                            contentPadding = androidx.compose.foundation.layout.PaddingValues(0.dp)
                        ) { Text("-") }
                        Text(
                            text = "${floorLevel + 1}",
                            style = MaterialTheme.typography.titleSmall,
                            modifier = Modifier.padding(horizontal = 10.dp)
                        )
                        OutlinedButton(
                            onClick = { if (floorLevel < 15) floorLevel++ },
                            modifier = Modifier.defaultMinSize(minWidth = 38.dp, minHeight = 36.dp),
                            contentPadding = androidx.compose.foundation.layout.PaddingValues(0.dp)
                        ) { Text("+") }
                    }

                    OutlinedButton(
                        onClick = { headingDeg = (headingDeg + 45f) % 360f },
                        modifier = Modifier.defaultMinSize(minHeight = 36.dp),
                        contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                    ) {
                        Text(
                            text = "Giro ${headingDeg.roundToInt()}°",
                            style = MaterialTheme.typography.labelSmall
                        )
                    }
                }

                // Color swatch picker
                Text(
                    text = stringResource(R.string.zone_color_label),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary
                )
                ColorSwatchRow(
                    selectedHex = colorHex,
                    onSelectHex = { colorHex = it }
                )

                // Materials
                Text(
                    text = stringResource(R.string.zone_materials_label),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary
                )
                OutlinedTextField(
                    value = floorMaterial,
                    onValueChange = { if (it.length <= 120) floorMaterial = it },
                    label = { Text("Suelo") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = wallMaterial,
                    onValueChange = { if (it.length <= 120) wallMaterial = it },
                    label = { Text("Muros") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = ceilingMaterial,
                    onValueChange = { if (it.length <= 120) ceilingMaterial = it },
                    label = { Text("Techo") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )

                // Delete zone option when editing
                if (existingZone != null && onDeleteZone != null) {
                    if (!confirmDelete) {
                        OutlinedButton(
                            onClick = { confirmDelete = true },
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.6f)),
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("zone_editor_delete_button")
                        ) {
                            Icon(
                                Icons.Outlined.Delete,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.error,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(
                                text = stringResource(R.string.zone_delete_cta),
                                color = MaterialTheme.colorScheme.error
                            )
                        }
                    } else {
                        Surface(
                            color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.35f),
                            shape = RoundedCornerShape(10.dp),
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.error)
                        ) {
                            Column(
                                modifier = Modifier.padding(10.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Text(
                                    text = stringResource(R.string.zone_delete_confirm),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.End
                                ) {
                                    TextButton(onClick = { confirmDelete = false }) {
                                        Text(stringResource(R.string.action_cancel))
                                    }
                                    Button(
                                        onClick = {
                                            onDeleteZone(existingZone)
                                            onDismiss()
                                        },
                                        colors = ButtonDefaults.buttonColors(
                                            containerColor = MaterialTheme.colorScheme.error
                                        ),
                                        modifier = Modifier.testTag("zone_editor_confirm_delete")
                                    ) {
                                        Text(stringResource(R.string.action_delete))
                                    }
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    val cleanName = name.trim().ifBlank { zoneTypeLabel(zoneType) }
                    if (existingZone == null) {
                        onSaveNew(
                            cleanName, zoneType, width, length, height,
                            floorLevel, headingDeg, colorHex,
                            floorMaterial, wallMaterial, ceilingMaterial
                        )
                    } else {
                        onSaveExisting(
                            existingZone.copy(
                                name = cleanName,
                                zoneType = zoneType,
                                width = width,
                                length = length,
                                height = height,
                                floorLevel = floorLevel,
                                headingDeg = headingDeg,
                                colorHex = colorHex,
                                floorMaterial = floorMaterial,
                                wallMaterial = wallMaterial,
                                ceilingMaterial = ceilingMaterial,
                            )
                        )
                    }
                    onDismiss()
                },
                modifier = Modifier.testTag("zone_editor_save_button")
            ) {
                Text(
                    stringResource(if (isEditing) R.string.action_save else R.string.action_create)
                )
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.action_cancel))
            }
        }
    )
}

/**
 * Editable Floating 3D Note Dialog: create, inspect, move (anchor to any zone or camera target),
 * categorize, recolor, or delete floating 3D pins in the scanned model.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SpatialNoteDialog(
    existingNote: SpatialNoteEntity?,
    zones: List<SpatialZoneEntity>,
    initialZoneId: String?,
    defaultPosX: Float,
    defaultPosY: Float,
    defaultPosZ: Float,
    onDismiss: () -> Unit,
    onSaveNew: (
        zoneId: String,
        title: String,
        description: String,
        category: String,
        colorHex: String,
        posX: Float,
        posY: Float,
        posZ: Float,
    ) -> Unit,
    onSaveExisting: (SpatialNoteEntity) -> Unit,
    onDeleteNote: ((SpatialNoteEntity) -> Unit)? = null,
    onEditLinkedZone: ((SpatialZoneEntity) -> Unit)? = null,
) {
    val isEditing = existingNote != null
    val initialZone = remember(existingNote?.id, initialZoneId, zones) {
        val targetId = existingNote?.zoneId?.takeIf { it.isNotBlank() } ?: initialZoneId
        zones.firstOrNull { it.id == targetId }
    }

    var title by remember(existingNote?.id) {
        mutableStateOf(existingNote?.title ?: "")
    }
    var description by remember(existingNote?.id) {
        mutableStateOf(existingNote?.description ?: "")
    }
    var category by remember(existingNote?.id) {
        mutableStateOf(existingNote?.category ?: "LUGAR")
    }
    var colorHex by remember(existingNote?.id) {
        mutableStateOf(existingNote?.colorHex ?: "#F59E0B")
    }
    var selectedZoneId by remember(existingNote?.id, initialZoneId) {
        mutableStateOf(existingNote?.zoneId ?: initialZone?.id.orEmpty())
    }
    var posX by remember(existingNote?.id, initialZoneId) {
        mutableFloatStateOf(existingNote?.posX ?: initialZone?.originX ?: defaultPosX)
    }
    var posY by remember(existingNote?.id, initialZoneId) {
        mutableFloatStateOf(
            existingNote?.posY
                ?: initialZone?.let { it.originY + it.height * 0.65f }
                ?: defaultPosY.coerceIn(0.6f, 5.0f)
        )
    }
    var posZ by remember(existingNote?.id, initialZoneId) {
        mutableFloatStateOf(existingNote?.posZ ?: initialZone?.originZ ?: defaultPosZ)
    }

    val linkedZone = zones.firstOrNull { it.id == selectedZoneId }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = MaterialTheme.colorScheme.surface,
        title = {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = stringResource(
                        if (isEditing) R.string.note_editor_edit_title else R.string.note_editor_new_title
                    ),
                    style = MaterialTheme.typography.titleLarge,
                    modifier = Modifier.weight(1f)
                )
                if (linkedZone != null && onEditLinkedZone != null) {
                    TextButton(
                        onClick = {
                            onDismiss()
                            onEditLinkedZone(linkedZone)
                        }
                    ) {
                        Icon(
                            Icons.Outlined.Edit,
                            contentDescription = null,
                            modifier = Modifier.size(15.dp)
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                        Text(
                            text = stringResource(R.string.note_edit_linked_zone),
                            style = MaterialTheme.typography.labelSmall
                        )
                    }
                }
            }
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                OutlinedTextField(
                    value = title,
                    onValueChange = { if (it.length <= 80) title = it },
                    label = { Text(stringResource(R.string.note_title_label)) },
                    placeholder = { Text(stringResource(R.string.note_title_hint)) },
                    singleLine = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("note_title_input")
                )

                OutlinedTextField(
                    value = description,
                    onValueChange = { if (it.length <= 300) description = it },
                    label = { Text(stringResource(R.string.note_desc_label)) },
                    placeholder = { Text(stringResource(R.string.note_desc_hint)) },
                    minLines = 2,
                    maxLines = 4,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("note_description_input")
                )

                Text(
                    text = stringResource(R.string.note_category_label),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    NOTE_CATEGORY_OPTIONS.forEach { cat ->
                        SelectableTagChip(
                            label = cat.label,
                            selected = category == cat.id,
                            tag = "note_cat_${cat.id}",
                            onClick = {
                                category = cat.id
                                if (!isEditing) colorHex = cat.defaultColorHex
                            }
                        )
                    }
                }

                Text(
                    text = stringResource(R.string.note_zone_link_label),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    SelectableTagChip(
                        label = stringResource(R.string.note_free_position),
                        selected = selectedZoneId.isBlank(),
                        tag = "note_zone_free",
                        onClick = {
                            selectedZoneId = ""
                            posX = defaultPosX
                            posY = defaultPosY.coerceIn(0.6f, 5.5f)
                            posZ = defaultPosZ
                        }
                    )
                    zones.forEach { z ->
                        SelectableTagChip(
                            label = z.name,
                            selected = selectedZoneId == z.id,
                            tag = "note_zone_${z.id}",
                            onClick = {
                                selectedZoneId = z.id
                                posX = z.originX
                                posY = (z.originY + z.height * 0.65f).coerceIn(0.6f, 8.0f)
                                posZ = z.originZ
                            }
                        )
                    }
                }

                DimensionSliderRow(
                    label = stringResource(R.string.note_height_label),
                    value = posY,
                    valueRange = 0.4f..6.5f,
                    unit = "m",
                    onValueChange = { posY = (it * 10f).roundToInt() / 10f }
                )

                Text(
                    text = stringResource(R.string.zone_color_label),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary
                )
                ColorSwatchRow(
                    selectedHex = colorHex,
                    onSelectHex = { colorHex = it }
                )

                if (existingNote != null && onDeleteNote != null) {
                    OutlinedButton(
                        onClick = {
                            onDeleteNote(existingNote)
                            onDismiss()
                        },
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.6f)),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("note_editor_delete_button")
                    ) {
                        Icon(
                            Icons.Outlined.Delete,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.error,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            text = stringResource(R.string.note_delete_cta),
                            color = MaterialTheme.colorScheme.error
                        )
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    val cleanTitle = title.trim().ifBlank {
                        linkedZone?.name ?: "Nota 3D"
                    }
                    if (existingNote == null) {
                        onSaveNew(
                            selectedZoneId,
                            cleanTitle,
                            description.trim(),
                            category,
                            colorHex,
                            posX,
                            posY,
                            posZ
                        )
                    } else {
                        onSaveExisting(
                            existingNote.copy(
                                zoneId = selectedZoneId,
                                title = cleanTitle,
                                description = description.trim(),
                                category = category,
                                colorHex = colorHex,
                                posX = posX,
                                posY = posY,
                                posZ = posZ
                            )
                        )
                    }
                    onDismiss()
                },
                modifier = Modifier.testTag("note_editor_save_button")
            ) {
                Text(
                    stringResource(if (isEditing) R.string.action_save else R.string.action_create)
                )
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.action_cancel))
            }
        }
    )
}

@Composable
private fun SelectableTagChip(
    label: String,
    selected: Boolean,
    tag: String,
    onClick: () -> Unit,
) {
    Surface(
        color = if (selected) MaterialTheme.colorScheme.primaryContainer
        else MaterialTheme.colorScheme.surfaceVariant,
        shape = RoundedCornerShape(8.dp),
        border = BorderStroke(
            1.dp,
            if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline
        ),
        modifier = Modifier
            .defaultMinSize(minHeight = 34.dp)
            .testTag(tag)
            .clickable(onClick = onClick)
    ) {
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
        ) {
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
private fun DimensionSliderRow(
    label: String,
    value: Float,
    valueRange: ClosedFloatingPointRange<Float>,
    unit: String,
    onValueChange: (Float) -> Unit,
) {
    Column {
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
                text = "${String.format(Locale.US, "%.1f", value)} $unit",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.primary
            )
        }
        Slider(
            value = value.coerceIn(valueRange.start, valueRange.endInclusive),
            onValueChange = onValueChange,
            valueRange = valueRange,
            colors = SliderDefaults.colors(
                thumbColor = MaterialTheme.colorScheme.primary,
                activeTrackColor = MaterialTheme.colorScheme.primary,
                inactiveTrackColor = MaterialTheme.colorScheme.outline
            )
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ColorSwatchRow(
    selectedHex: String,
    onSelectHex: (String) -> Unit,
) {
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        ARCHITECTURAL_COLOR_PALETTE.forEach { hex ->
            val swatchColor = runCatching { Color(android.graphics.Color.parseColor(hex)) }
                .getOrDefault(MaterialTheme.colorScheme.primary)
            val isSelected = selectedHex.equals(hex, ignoreCase = true)
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .size(32.dp)
                    .clip(CircleShape)
                    .background(swatchColor)
                    .border(
                        width = if (isSelected) 2.5.dp else 1.dp,
                        color = if (isSelected) Color.White else MaterialTheme.colorScheme.outline,
                        shape = CircleShape
                    )
                    .clickable { onSelectHex(hex) }
            ) {
                if (isSelected) {
                    Icon(
                        imageVector = Icons.Rounded.Check,
                        contentDescription = null,
                        tint = Color(0xFF09090B),
                        modifier = Modifier.size(16.dp)
                    )
                }
            }
        }
    }
}
