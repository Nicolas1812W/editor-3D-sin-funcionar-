package com.example.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.material.icons.rounded.AddPhotoAlternate
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.PhotoLibrary
import androidx.compose.material.icons.rounded.ViewInAr
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import com.example.R
import com.example.data.db.ProjectPhotoEntity
import com.example.data.db.SpatialZoneEntity
import java.io.File
import kotlin.math.roundToInt

/**
 * Dedicated "Fotos del Proyecto" tab showing exclusively the active project's photos
 * tagged with their assigned architectural zone, corridor side, continuity score, and AI labels.
 */
@Composable
fun ProjectPhotosTab(
    zones: List<SpatialZoneEntity>,
    photos: List<ProjectPhotoEntity>,
    onAddMorePhotosClick: () -> Unit,
    onInspectPhotoIn3D: (ProjectPhotoEntity) -> Unit,
    onDeletePhotoAndRegenerate: (ProjectPhotoEntity) -> Unit,
    modifier: Modifier = Modifier,
) {
    var selectedZoneFilterId by remember { mutableStateOf<String?>(null) }
    var inspectedPhoto by remember { mutableStateOf<ProjectPhotoEntity?>(null) }

    val zoneMap = remember(zones) { zones.associateBy { it.id } }
    val filteredPhotos = remember(photos, selectedZoneFilterId) {
        if (selectedZoneFilterId == null) photos else photos.filter { it.zoneId == selectedZoneFilterId }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
    ) {
        // Header Bar
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = stringResource(R.string.photos_tab_title),
                    style = MaterialTheme.typography.titleLarge
                )
                Text(
                    text = "${photos.size} fotografías vinculadas · ${zones.size} zonas",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Button(
                onClick = onAddMorePhotosClick,
                shape = RoundedCornerShape(10.dp),
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                modifier = Modifier.testTag("photos_add_batch_button")
            ) {
                Icon(Icons.Rounded.AddPhotoAlternate, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(modifier = Modifier.width(6.dp))
                Text(stringResource(R.string.photos_add_batch), style = MaterialTheme.typography.labelLarge)
            }
        }

        // Zone Filter Chips
        if (zones.isNotEmpty()) {
            LazyRow(
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                item {
                    FilterChip(
                        selected = selectedZoneFilterId == null,
                        onClick = { selectedZoneFilterId = null },
                        label = { Text("${stringResource(R.string.photos_filter_all)} (${photos.size})") },
                        colors = FilterChipDefaults.filterChipColors(
                            selectedContainerColor = MaterialTheme.colorScheme.primaryContainer,
                            selectedLabelColor = MaterialTheme.colorScheme.primary
                        )
                    )
                }
                items(zones, key = { it.id }) { zone ->
                    val zColor = runCatching { Color(android.graphics.Color.parseColor(zone.colorHex)) }
                        .getOrDefault(MaterialTheme.colorScheme.primary)
                    val count = photos.count { it.zoneId == zone.id }
                    FilterChip(
                        selected = selectedZoneFilterId == zone.id,
                        onClick = { selectedZoneFilterId = zone.id },
                        leadingIcon = {
                            Box(
                                modifier = Modifier
                                    .size(8.dp)
                                    .clip(CircleShape)
                                    .background(zColor)
                            )
                        },
                        label = { Text("${zone.name} ($count)") },
                        colors = FilterChipDefaults.filterChipColors(
                            selectedContainerColor = MaterialTheme.colorScheme.primaryContainer,
                            selectedLabelColor = MaterialTheme.colorScheme.primary
                        )
                    )
                }
            }
        }

        if (filteredPhotos.isEmpty()) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(32.dp),
                contentAlignment = Alignment.Center
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Icon(
                        Icons.Rounded.PhotoLibrary,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(44.dp)
                    )
                    Spacer(modifier = Modifier.height(12.dp))
                    Text(
                        text = stringResource(R.string.photos_empty_title),
                        style = MaterialTheme.typography.titleMedium
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = stringResource(R.string.photos_empty_desc),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        } else {
            LazyVerticalGrid(
                columns = GridCells.Adaptive(minSize = 156.dp),
                contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 10.dp, bottom = 100.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.fillMaxSize()
            ) {
                items(filteredPhotos, key = { it.id }) { photo ->
                    val zone = zoneMap[photo.zoneId]
                    PhotoScanCard(
                        photo = photo,
                        zone = zone,
                        onClick = { inspectedPhoto = photo }
                    )
                }
            }
        }
    }

    inspectedPhoto?.let { photo ->
        val zone = zoneMap[photo.zoneId]
        PhotoInspectDialog(
            photo = photo,
            zone = zone,
            onDismiss = { inspectedPhoto = null },
            onInspect3D = {
                inspectedPhoto = null
                onInspectPhotoIn3D(photo)
            },
            onDeleteAndRegen = {
                inspectedPhoto = null
                onDeletePhotoAndRegenerate(photo)
            }
        )
    }
}

@Composable
private fun PhotoScanCard(
    photo: ProjectPhotoEntity,
    zone: SpatialZoneEntity?,
    onClick: () -> Unit,
) {
    val zoneColor = runCatching { Color(android.graphics.Color.parseColor(zone?.colorHex ?: "#06B6D4")) }
        .getOrDefault(MaterialTheme.colorScheme.primary)
    val thumbFile = remember(photo.thumbPath) { File(photo.thumbPath) }

    Surface(
        color = MaterialTheme.colorScheme.surface,
        shape = RoundedCornerShape(12.dp),
        border = BorderStroke(
            1.dp,
            if (photo.isBlurry) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.outline
        ),
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
    ) {
        Column {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .aspectRatio(4f / 3f)
                    .background(MaterialTheme.colorScheme.surfaceVariant)
            ) {
                AsyncImage(
                    model = thumbFile,
                    contentDescription = "Foto ${photo.fileName}",
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize()
                )

                // Assigned Corridor Side Pill
                Surface(
                    color = MaterialTheme.colorScheme.background.copy(alpha = 0.85f),
                    shape = RoundedCornerShape(6.dp),
                    modifier = Modifier
                        .align(Alignment.TopStart)
                        .padding(6.dp)
                ) {
                    Text(
                        text = photo.assignedSide,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                    )
                }

                if (photo.isBlurry) {
                    Surface(
                        color = MaterialTheme.colorScheme.secondaryContainer,
                        shape = RoundedCornerShape(6.dp),
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            .padding(6.dp)
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.padding(horizontal = 5.dp, vertical = 2.dp)
                        ) {
                            Icon(
                                Icons.Outlined.WarningAmber,
                                contentDescription = "Desenfocada",
                                tint = MaterialTheme.colorScheme.secondary,
                                modifier = Modifier.size(12.dp)
                            )
                            Spacer(modifier = Modifier.width(3.dp))
                            Text(
                                text = "Baja nitidez",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.secondary
                            )
                        }
                    }
                }
            }

            Column(modifier = Modifier.padding(10.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        modifier = Modifier
                            .size(8.dp)
                            .clip(CircleShape)
                            .background(zoneColor)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = zone?.name ?: photo.aiZoneLabel,
                        style = MaterialTheme.typography.titleSmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Spacer(modifier = Modifier.height(3.dp))
                Text(
                    text = "Cont. ${(photo.continuityScore * 100).roundToInt()}% · ${photo.fileName}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

@Composable
private fun PhotoInspectDialog(
    photo: ProjectPhotoEntity,
    zone: SpatialZoneEntity?,
    onDismiss: () -> Unit,
    onInspect3D: () -> Unit,
    onDeleteAndRegen: () -> Unit,
) {
    val fullFile = remember(photo.texturePath) { File(photo.texturePath) }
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
                    text = zone?.name ?: "Inspección de Foto",
                    style = MaterialTheme.typography.titleLarge,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                IconButton(onClick = onDismiss) {
                    Icon(Icons.Rounded.Close, contentDescription = stringResource(R.string.action_close))
                }
            }
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                AsyncImage(
                    model = fullFile,
                    contentDescription = photo.fileName,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier
                        .fillMaxWidth()
                        .aspectRatio(16f / 10f)
                        .clip(RoundedCornerShape(10.dp))
                        .border(1.dp, MaterialTheme.colorScheme.outline, RoundedCornerShape(10.dp))
                )

                Text(
                    text = "Zona: ${zone?.name ?: photo.aiZoneLabel} (${zone?.zoneType ?: "ESPACIO"}) · Lado: ${photo.assignedSide}",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary
                )

                if (photo.aiMaterialsSummary.isNotBlank()) {
                    Text(
                        text = "Materiales: ${photo.aiMaterialsSummary}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                }

                if (photo.aiSummary.isNotBlank()) {
                    Text(
                        text = photo.aiSummary,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                val flags = buildList {
                    add("Continuidad ${(photo.continuityScore * 100).roundToInt()}%")
                    add("Nitidez ${photo.sharpnessScore.roundToInt()}")
                    if (photo.hasDoorway) add("Puerta detectada")
                    if (photo.hasWindow) add("Ventana detectada")
                    if (photo.isBlurry) add("Desenfocada")
                }.joinToString(" · ")

                Text(
                    text = flags,
                    style = MaterialTheme.typography.labelSmall,
                    color = if (photo.isBlurry) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.onSurfaceVariant
                )

                Spacer(modifier = Modifier.height(4.dp))

                Button(
                    onClick = onInspect3D,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(46.dp)
                        .testTag("photo_inspect_3d_button"),
                    shape = RoundedCornerShape(10.dp)
                ) {
                    Icon(Icons.Rounded.ViewInAr, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(stringResource(R.string.photos_inspect_3d))
                }

                OutlinedButton(
                    onClick = onDeleteAndRegen,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(46.dp)
                        .testTag("photo_delete_regen_button"),
                    shape = RoundedCornerShape(10.dp),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.65f)),
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error)
                ) {
                    Icon(Icons.Outlined.DeleteOutline, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(stringResource(R.string.photos_delete_regen))
                }
            }
        },
        confirmButton = {}
    )
}
