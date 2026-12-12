package com.example.ui.screens

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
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
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.DirectionsWalk
import androidx.compose.material.icons.outlined.AddLocationAlt
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.Save
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.AddPhotoAlternate
import androidx.compose.material.icons.rounded.BlurOn
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.material.icons.rounded.Label
import androidx.compose.material.icons.rounded.LabelOff
import androidx.compose.material.icons.rounded.Layers
import androidx.compose.material.icons.rounded.Map
import androidx.compose.material.icons.rounded.PhotoLibrary
import androidx.compose.material.icons.rounded.Speed
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material.icons.rounded.ViewInAr
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.data.PerformanceConfig
import com.example.data.TargetFpsMode
import com.example.data.db.ProjectPhotoEntity
import com.example.data.db.ScanProjectEntity
import com.example.data.db.SpatialNoteEntity
import com.example.data.db.SpatialZoneEntity
import com.example.engine.BatchProgress
import com.example.ui.CameraMode
import com.example.ui.EditorTab
import com.example.ui.EditorViewModel
import com.example.ui.LayerVisibilityConfig
import com.example.ui.ViewportTelemetry
import com.example.ui.components.WebGLViewport
import com.example.ui.components.rememberViewportController
import java.util.Locale

@Composable
fun EditorScreen(
    project: ScanProjectEntity,
    zones: List<SpatialZoneEntity>,
    photos: List<ProjectPhotoEntity>,
    notes: List<SpatialNoteEntity>,
    showFloatingLabels: Boolean,
    layerVisibility: LayerVisibilityConfig,
    reliefIntensity: Float,
    telemetry: ViewportTelemetry,
    performanceConfig: PerformanceConfig,
    batchProgress: BatchProgress?,
    activeTab: EditorTab,
    cameraMode: CameraMode,
    highlightedPhoto: ProjectPhotoEntity?,
    viewModel: EditorViewModel,
    onBackToLibrary: () -> Unit,
    onPickFromGallery: () -> Unit,
    onPickFromFiles: () -> Unit,
    onTakePhoto: () -> Unit,
    onExportJsonClick: () -> Unit,
    onExportGlbClick: () -> Unit,
) {
    val context = LocalContext.current
    val viewportController = rememberViewportController()
    var leftOutlinerOpen by remember { mutableStateOf(false) }
    var rightToolsOpen by remember { mutableStateOf(false) }
    var layersPanelOpen by remember { mutableStateOf(false) }
    var hudQuickBarExpanded by remember { mutableStateOf(false) }
    var showRenameDialog by remember { mutableStateOf(false) }
    var showPhotoSourceDialog by remember { mutableStateOf(false) }
    var showCreateZoneDialog by remember { mutableStateOf(false) }
    var editingZone by remember { mutableStateOf<SpatialZoneEntity?>(null) }
    var showCreateNoteDialog by remember { mutableStateOf(false) }
    var noteInitialZoneId by remember { mutableStateOf<String?>(null) }
    var editingNote by remember { mutableStateOf<SpatialNoteEntity?>(null) }

    // System back button returns smoothly from tabs/drawers or back to Project Library
    BackHandler {
        when {
            layersPanelOpen -> layersPanelOpen = false
            leftOutlinerOpen -> leftOutlinerOpen = false
            rightToolsOpen -> rightToolsOpen = false
            hudQuickBarExpanded -> hudQuickBarExpanded = false
            activeTab == EditorTab.PHOTOS -> viewModel.setActiveTab(EditorTab.VIEWPORT)
            else -> onBackToLibrary()
        }
    }

    // Push performance config (30/60/Adaptive FPS, Auto-Optimizer, resolution scale) to engine
    LaunchedEffect(performanceConfig) {
        viewportController.setPerformanceConfig(performanceConfig.toEngineJson())
    }

    // Pause WebGL2 render loop while Photos tab covers the viewport to save GPU/battery
    LaunchedEffect(activeTab) {
        viewportController.setPaused(activeTab != EditorTab.VIEWPORT)
    }

    // Push full scene payload whenever zones, photos, notes, or project changes.
    // The camera is only re-framed the first time a project shows geometry or right after a
    // photo reconstruction finishes, so ordinary edits never yank the user's viewpoint away.
    val refitRequest by viewModel.refitRequest.collectAsState()
    var framedProjectId by remember { mutableStateOf<String?>(null) }
    var appliedRefitRequest by remember { mutableStateOf(refitRequest) }
    val sceneSignature = remember(project.id, zones, photos, notes, refitRequest) {
        listOf(project.id, zones, photos, notes, refitRequest)
    }
    LaunchedEffect(sceneSignature) {
        val firstFrameForProject = zones.isNotEmpty() && framedProjectId != project.id
        val reconstructionFinished = zones.isNotEmpty() && refitRequest != appliedRefitRequest
        val payload = viewModel.buildScenePayloadJson(
            project = project,
            zones = zones,
            photos = photos,
            notes = notes,
            showFloatingLabels = showFloatingLabels,
            layerVisibility = layerVisibility,
            reliefIntensity = reliefIntensity,
            filesDirPath = context.filesDir.absolutePath,
            refitCamera = firstFrameForProject || reconstructionFinished
        )
        viewportController.loadScene(payload)
        if (zones.isNotEmpty()) framedProjectId = project.id
        appliedRefitRequest = refitRequest
    }

    // Instant floating labels visibility sync without rebuilding 3D geometry
    LaunchedEffect(showFloatingLabels) {
        viewportController.setShowLabels(showFloatingLabels)
    }

    // Instant 3-state architectural layer visibility sync (Sólido / Difuminado / Oculto)
    LaunchedEffect(layerVisibility) {
        viewportController.setLayerVisibility(layerVisibility.toEngineJson())
    }

    // Photo-driven 3D relief depth sync
    LaunchedEffect(reliefIntensity) {
        viewportController.setReliefIntensity(reliefIntensity)
    }

    // Real-time QEM decimation sync
    LaunchedEffect(project.decimationPercent) {
        viewportController.setDecimation(project.decimationPercent)
    }

    // Render mode sync
    LaunchedEffect(project.renderMode) {
        viewportController.setRenderMode(project.renderMode)
    }

    // Reference grid sync
    LaunchedEffect(project.showGrid) {
        viewportController.setShowGrid(project.showGrid)
    }

    // Maqueta 3D (ORBIT) / Plano 2D (PLAN_2D) / Caminar (FPS) camera sync
    LaunchedEffect(cameraMode) {
        viewportController.setCameraMode(cameraMode.name)
    }

    // Photo-to-mesh highlight sync
    LaunchedEffect(highlightedPhoto) {
        if (highlightedPhoto != null) {
            viewportController.highlightPhotoSegments(
                zoneId = highlightedPhoto.zoneId,
                segmentIdsJson = highlightedPhoto.meshSegmentIdsJson
            )
        } else {
            viewportController.clearHighlight()
        }
    }

    val photoCountByZone = remember(photos) { photos.groupingBy { it.zoneId }.eachCount() }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
    ) {
        // 85-90% Central WebGL2 Viewport (kept alive underneath Photos tab, paused when hidden)
        WebGLViewport(
            controller = viewportController,
            onTelemetry = viewModel::onWebTelemetryJson,
            onSaveSnapshot = viewModel::onSaveSnapshotFromWeb,
            onOptimizeResult = viewModel::onOptimizeResultJson,
            onZoneLabelClick = { zoneId ->
                zones.firstOrNull { it.id == zoneId }?.let { editingZone = it }
            },
            onNotePinClick = { noteId ->
                notes.firstOrNull { it.id == noteId }?.let { editingNote = it }
            },
            onEngineError = { code, _ ->
                viewModel.showError(
                    when (code) {
                        "NO_WEBGL2" -> "Este dispositivo no admite WebGL2: el visor 3D no está disponible, " +
                            "pero el escaneo funciona y puedes exportar el modelo (GLB/JSON)."
                        "RENDER_PROCESS_GONE" -> "El visor 3D se cerró varias veces. Cierra y vuelve a abrir el proyecto."
                        else -> "El visor 3D no pudo iniciarse en este dispositivo."
                    }
                )
            },
            modifier = Modifier.fillMaxSize()
        )

        // Empty-project centered onboarding overlay inside viewport when no photos have been scanned yet
        if (activeTab == EditorTab.VIEWPORT && zones.isEmpty() && batchProgress == null) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = 28.dp),
                contentAlignment = Alignment.Center
            ) {
                Surface(
                    color = MaterialTheme.colorScheme.surface.copy(alpha = 0.88f),
                    shape = RoundedCornerShape(16.dp),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline)
                ) {
                    Column(
                        modifier = Modifier.padding(22.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Icon(
                            Icons.Rounded.ViewInAr,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(36.dp)
                        )
                        Spacer(modifier = Modifier.height(10.dp))
                        Text(
                            text = stringResource(R.string.editor_empty_viewport_title),
                            style = MaterialTheme.typography.titleMedium
                        )
                        Spacer(modifier = Modifier.height(6.dp))
                        Text(
                            text = stringResource(R.string.editor_empty_viewport_desc),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            textAlign = TextAlign.Center
                        )
                        Spacer(modifier = Modifier.height(16.dp))
                        Button(
                            onClick = { showPhotoSourceDialog = true },
                            shape = RoundedCornerShape(10.dp),
                            modifier = Modifier.testTag("viewport_empty_upload_button")
                        ) {
                            Icon(Icons.Rounded.AddPhotoAlternate, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(stringResource(R.string.editor_upload_photos_cta))
                        }
                        Spacer(modifier = Modifier.height(8.dp))
                        OutlinedButton(
                            onClick = { showCreateZoneDialog = true },
                            shape = RoundedCornerShape(10.dp),
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                            modifier = Modifier.testTag("viewport_empty_create_zone_button")
                        ) {
                            Icon(Icons.Rounded.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(stringResource(R.string.zone_new_cta))
                        }
                    }
                }
            }
        }

        // Dedicated "Fotos del Proyecto" tab overlay
        if (activeTab == EditorTab.PHOTOS) {
            ProjectPhotosTab(
                zones = zones,
                photos = photos,
                onAddMorePhotosClick = { showPhotoSourceDialog = true },
                onInspectPhotoIn3D = viewModel::inspectPhotoIn3D,
                onDeletePhotoAndRegenerate = viewModel::deletePhotoAndRegenerateZone,
                modifier = Modifier
                    .fillMaxSize()
                    .statusBarsPadding()
                    .padding(top = 104.dp, bottom = 68.dp)
            )
        }

        // Interactive Live Performance & Optimizer HUD (FPS / Target · ms · Quick Controls)
        if (activeTab == EditorTab.VIEWPORT) {
            val statusColor = when {
                telemetry.optimizerState == "OPTIMIZANDO" -> MaterialTheme.colorScheme.secondary
                telemetry.fps < (telemetry.targetFps * 0.75f) -> MaterialTheme.colorScheme.error
                else -> MaterialTheme.colorScheme.primary
            }
            val frameMsFormatted = remember(telemetry.frameTimeMs) {
                String.format(Locale.US, "%.0fms", telemetry.frameTimeMs)
            }

            Column(
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .statusBarsPadding()
                    .padding(start = 12.dp, top = 108.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Surface(
                    color = MaterialTheme.colorScheme.surface.copy(alpha = 0.88f),
                    shape = RoundedCornerShape(10.dp),
                    border = BorderStroke(
                        1.dp,
                        if (hudQuickBarExpanded) MaterialTheme.colorScheme.primary
                        else MaterialTheme.colorScheme.outline
                    ),
                    modifier = Modifier
                        .defaultMinSize(minHeight = 40.dp)
                        .testTag("fps_hud_pill")
                        .clickable { hudQuickBarExpanded = !hudQuickBarExpanded }
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Box(
                            modifier = Modifier
                                .size(8.dp)
                                .clip(CircleShape)
                                .background(statusColor)
                        )
                        Text(
                            text = "${telemetry.fps}/${telemetry.targetFps} FPS",
                            style = MaterialTheme.typography.labelSmall,
                            color = statusColor
                        )
                        Text(
                            text = frameMsFormatted,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Text(
                            text = "${telemetry.effectiveScalePercent}%",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        if (performanceConfig.autoOptimizerEnabled) {
                            Surface(
                                color = MaterialTheme.colorScheme.primaryContainer,
                                shape = RoundedCornerShape(4.dp)
                            ) {
                                Text(
                                    text = "AUTO",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.padding(horizontal = 4.dp, vertical = 1.dp)
                                )
                            }
                        }
                    }
                }

                AnimatedVisibility(
                    visible = hudQuickBarExpanded,
                    enter = expandVertically() + fadeIn(),
                    exit = shrinkVertically() + fadeOut()
                ) {
                    Surface(
                        color = MaterialTheme.colorScheme.surface.copy(alpha = 0.94f),
                        shape = RoundedCornerShape(12.dp),
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline)
                    ) {
                        Column(
                            modifier = Modifier.padding(8.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                HudQuickChip(
                                    label = stringResource(R.string.optimizer_fps_30),
                                    selected = performanceConfig.fpsMode == TargetFpsMode.FPS_30,
                                    tag = "hud_quick_30fps",
                                    onClick = { viewModel.setTargetFpsMode(TargetFpsMode.FPS_30) }
                                )
                                HudQuickChip(
                                    label = stringResource(R.string.optimizer_fps_60),
                                    selected = performanceConfig.fpsMode == TargetFpsMode.FPS_60,
                                    tag = "hud_quick_60fps",
                                    onClick = { viewModel.setTargetFpsMode(TargetFpsMode.FPS_60) }
                                )
                                HudQuickChip(
                                    label = stringResource(R.string.optimizer_fps_adaptive_short),
                                    selected = performanceConfig.fpsMode == TargetFpsMode.ADAPTIVE,
                                    tag = "hud_quick_adaptive",
                                    onClick = { viewModel.setTargetFpsMode(TargetFpsMode.ADAPTIVE) }
                                )
                            }

                            Row(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                HudQuickChip(
                                    label = if (performanceConfig.autoOptimizerEnabled) "Auto: ON" else "Auto: OFF",
                                    selected = performanceConfig.autoOptimizerEnabled,
                                    tag = "hud_quick_auto_toggle",
                                    onClick = {
                                        viewModel.setAutoOptimizerEnabled(!performanceConfig.autoOptimizerEnabled)
                                    }
                                )
                                Surface(
                                    color = MaterialTheme.colorScheme.secondaryContainer,
                                    shape = RoundedCornerShape(8.dp),
                                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.secondary),
                                    modifier = Modifier
                                        .defaultMinSize(minHeight = 36.dp)
                                        .testTag("hud_quick_optimize_now")
                                        .clickable {
                                            viewportController.optimizeNow()
                                        }
                                ) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        modifier = Modifier.padding(horizontal = 9.dp, vertical = 6.dp)
                                    ) {
                                        Icon(
                                            Icons.Rounded.Bolt,
                                            contentDescription = stringResource(R.string.optimizer_now_cta),
                                            tint = MaterialTheme.colorScheme.secondary,
                                            modifier = Modifier.size(14.dp)
                                        )
                                        Spacer(modifier = Modifier.width(3.dp))
                                        Text(
                                            text = "Optimizar",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.secondary
                                        )
                                    }
                                }
                                Surface(
                                    color = MaterialTheme.colorScheme.surfaceVariant,
                                    shape = RoundedCornerShape(8.dp),
                                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                                    modifier = Modifier
                                        .defaultMinSize(minHeight = 36.dp)
                                        .testTag("hud_open_optimizer_drawer")
                                        .clickable {
                                            hudQuickBarExpanded = false
                                            leftOutlinerOpen = false
                                            rightToolsOpen = true
                                        }
                                ) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp)
                                    ) {
                                        Icon(
                                            Icons.Rounded.Speed,
                                            contentDescription = stringResource(R.string.optimizer_title),
                                            tint = MaterialTheme.colorScheme.primary,
                                            modifier = Modifier.size(14.dp)
                                        )
                                        Spacer(modifier = Modifier.width(3.dp))
                                        Text(
                                            text = "Panel",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurface
                                        )
                                    }
                                }
                            }

                            Text(
                                text = "${telemetry.optimizerActionLabel} · V:${telemetry.vertices} · T:${telemetry.triangles}",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
            }
        }

        // Highlighted photo inspection banner in 3D viewport
        if (activeTab == EditorTab.VIEWPORT && highlightedPhoto != null) {
            Surface(
                color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.94f),
                shape = RoundedCornerShape(10.dp),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.secondary),
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .statusBarsPadding()
                    .padding(end = 12.dp, top = 108.dp)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.padding(start = 10.dp, end = 4.dp, top = 2.dp, bottom = 2.dp)
                ) {
                    Text(
                        text = "Resaltado: ${highlightedPhoto.assignedSide}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.secondary
                    )
                    IconButton(
                        onClick = viewModel::clearHighlightedPhoto,
                        modifier = Modifier.size(28.dp)
                    ) {
                        Icon(
                            Icons.Outlined.Close,
                            contentDescription = stringResource(R.string.action_close),
                            tint = MaterialTheme.colorScheme.secondary,
                            modifier = Modifier.size(15.dp)
                        )
                    }
                }
            }
        }

        // Minimalist Top Bar (Back · Editable Title · Walk Simulator · Save · Quick Render Modes)
        Surface(
            color = MaterialTheme.colorScheme.surface.copy(alpha = 0.94f),
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
            modifier = Modifier
                .align(Alignment.TopCenter)
                .fillMaxWidth()
        ) {
            Column(modifier = Modifier.statusBarsPadding()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 6.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    IconButton(
                        onClick = onBackToLibrary,
                        modifier = Modifier.testTag("editor_back_button")
                    ) {
                        Icon(
                            Icons.AutoMirrored.Rounded.ArrowBack,
                            contentDescription = stringResource(R.string.editor_back_cd),
                            tint = MaterialTheme.colorScheme.onSurface
                        )
                    }

                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier
                            .weight(1f)
                            .clickable { showRenameDialog = true }
                            .padding(horizontal = 4.dp, vertical = 6.dp)
                    ) {
                        Text(
                            text = project.name,
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false)
                        )
                        Spacer(modifier = Modifier.width(5.dp))
                        Icon(
                            Icons.Outlined.Edit,
                            contentDescription = stringResource(R.string.action_rename),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(14.dp)
                        )
                    }

                    // 3-Way Camera Mode Switcher: Maqueta 3D · Plano 2D · Caminar
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.padding(end = 4.dp)
                    ) {
                        val camOptions = listOf(
                            Triple(CameraMode.ORBIT, Icons.Rounded.ViewInAr, stringResource(R.string.view_mode_3d_short)),
                            Triple(CameraMode.PLAN_2D, Icons.Rounded.Map, stringResource(R.string.view_mode_2d_short)),
                            Triple(CameraMode.FPS, Icons.AutoMirrored.Rounded.DirectionsWalk, stringResource(R.string.view_mode_fps_short))
                        )
                        camOptions.forEach { (mode, icon, label) ->
                            val selected = cameraMode == mode
                            Surface(
                                color = if (selected) MaterialTheme.colorScheme.primaryContainer
                                else MaterialTheme.colorScheme.surfaceVariant,
                                shape = RoundedCornerShape(8.dp),
                                border = BorderStroke(
                                    1.dp,
                                    if (selected) MaterialTheme.colorScheme.primary
                                    else MaterialTheme.colorScheme.outline
                                ),
                                modifier = Modifier
                                    .testTag("camera_mode_${mode.name.lowercase()}")
                                    .clickable {
                                        viewModel.setActiveTab(EditorTab.VIEWPORT)
                                        viewModel.setCameraMode(mode)
                                    }
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    modifier = Modifier.padding(horizontal = 7.dp, vertical = 6.dp)
                                ) {
                                    Icon(
                                        imageVector = icon,
                                        contentDescription = label,
                                        tint = if (selected) MaterialTheme.colorScheme.primary
                                        else MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.size(14.dp)
                                    )
                                    Spacer(modifier = Modifier.width(3.dp))
                                    Text(
                                        text = label,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = if (selected) MaterialTheme.colorScheme.primary
                                        else MaterialTheme.colorScheme.onSurface
                                    )
                                }
                            }
                        }
                    }

                    // Manual Save Button
                    IconButton(
                        onClick = { viewportController.saveAndCaptureThumbnail() },
                        modifier = Modifier.testTag("editor_save_button")
                    ) {
                        Icon(
                            Icons.Outlined.Save,
                            contentDescription = stringResource(R.string.action_save),
                            tint = MaterialTheme.colorScheme.primary
                        )
                    }
                }

                // Quick Render Mode Bar + Floating 3D Labels Visibility Toggle & + Nota 3D
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState())
                        .padding(start = 12.dp, end = 12.dp, bottom = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    val modes = listOf(
                        "TEXTURED" to stringResource(R.string.mode_textured),
                        "SOLID" to stringResource(R.string.mode_solid),
                        "WIREFRAME" to stringResource(R.string.mode_wireframe),
                        "ZONE_MAP" to stringResource(R.string.mode_zone_map)
                    )
                    modes.forEach { (modeId, label) ->
                        val selected = project.renderMode == modeId
                        Surface(
                            color = if (selected) MaterialTheme.colorScheme.primaryContainer
                            else MaterialTheme.colorScheme.surfaceVariant,
                            shape = RoundedCornerShape(7.dp),
                            border = BorderStroke(
                                1.dp,
                                if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline
                            ),
                            modifier = Modifier
                                .testTag("render_mode_$modeId")
                                .clickable {
                                    viewModel.setActiveTab(EditorTab.VIEWPORT)
                                    viewModel.setRenderMode(modeId)
                                }
                        ) {
                            Text(
                                text = label,
                                style = MaterialTheme.typography.labelSmall,
                                color = if (selected) MaterialTheme.colorScheme.primary
                                else MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp)
                            )
                        }
                    }

                    // Architectural 3D Layers & Ghost/Fade Toggle Chip
                    val layersHighlighted = layersPanelOpen || layerVisibility.hasAnyFadedOrHidden
                    Surface(
                        color = if (layersHighlighted) MaterialTheme.colorScheme.secondaryContainer
                        else MaterialTheme.colorScheme.surfaceVariant,
                        shape = RoundedCornerShape(7.dp),
                        border = BorderStroke(
                            1.dp,
                            if (layersHighlighted) MaterialTheme.colorScheme.secondary
                            else MaterialTheme.colorScheme.outline
                        ),
                        modifier = Modifier
                            .testTag("toggle_layers_panel_button")
                            .clickable {
                                viewModel.setActiveTab(EditorTab.VIEWPORT)
                                leftOutlinerOpen = false
                                rightToolsOpen = false
                                layersPanelOpen = !layersPanelOpen
                            }
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.padding(horizontal = 9.dp, vertical = 5.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.BlurOn,
                                contentDescription = stringResource(R.string.layers_chip_label),
                                tint = if (layersHighlighted) MaterialTheme.colorScheme.secondary
                                else MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(13.dp)
                            )
                            Spacer(modifier = Modifier.width(4.dp))
                            Text(
                                text = stringResource(R.string.layers_chip_label),
                                style = MaterialTheme.typography.labelSmall,
                                color = if (layersHighlighted) MaterialTheme.colorScheme.secondary
                                else MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }

                    // Floating 3D Labels Visibility Toggle
                    Surface(
                        color = if (showFloatingLabels) MaterialTheme.colorScheme.secondaryContainer
                        else MaterialTheme.colorScheme.surfaceVariant,
                        shape = RoundedCornerShape(7.dp),
                        border = BorderStroke(
                            1.dp,
                            if (showFloatingLabels) MaterialTheme.colorScheme.secondary
                            else MaterialTheme.colorScheme.outline
                        ),
                        modifier = Modifier
                            .testTag("toggle_floating_labels_button")
                            .clickable {
                                viewModel.setActiveTab(EditorTab.VIEWPORT)
                                viewModel.toggleFloatingLabels()
                            }
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.padding(horizontal = 9.dp, vertical = 5.dp)
                        ) {
                            Icon(
                                imageVector = if (showFloatingLabels) Icons.Rounded.Label else Icons.Rounded.LabelOff,
                                contentDescription = stringResource(R.string.labels_toggle_cd),
                                tint = if (showFloatingLabels) MaterialTheme.colorScheme.secondary
                                else MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(13.dp)
                            )
                            Spacer(modifier = Modifier.width(4.dp))
                            Text(
                                text = if (notes.isNotEmpty()) {
                                    "${stringResource(R.string.labels_toggle_label)} (${notes.size})"
                                } else {
                                    stringResource(R.string.labels_toggle_label)
                                },
                                style = MaterialTheme.typography.labelSmall,
                                color = if (showFloatingLabels) MaterialTheme.colorScheme.secondary
                                else MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }

                    // Create Floating 3D Note CTA
                    Surface(
                        color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.85f),
                        shape = RoundedCornerShape(7.dp),
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary),
                        modifier = Modifier
                            .testTag("add_floating_note_button")
                            .clickable {
                                viewModel.setActiveTab(EditorTab.VIEWPORT)
                                noteInitialZoneId = zones.firstOrNull { it.isVisible }?.id
                                showCreateNoteDialog = true
                            }
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.padding(horizontal = 9.dp, vertical = 5.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.AddLocationAlt,
                                contentDescription = stringResource(R.string.note_new_cta),
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(13.dp)
                            )
                            Spacer(modifier = Modifier.width(4.dp))
                            Text(
                                text = stringResource(R.string.note_new_cta),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.primary
                            )
                        }
                    }
                }
            }
        }

        // Collapsible Left Outliner Drawer
        ZonesOutlinerDrawer(
            visible = leftOutlinerOpen,
            zones = zones,
            photoCountByZone = photoCountByZone,
            onDismiss = { leftOutlinerOpen = false },
            onToggleVisibility = viewModel::toggleZoneVisibility,
            onIsolateZone = viewModel::isolateZone,
            onFocusZone = { zoneId ->
                viewModel.setActiveTab(EditorTab.VIEWPORT)
                viewportController.focusZone(zoneId)
            },
            onEditZone = { zone ->
                leftOutlinerOpen = false
                editingZone = zone
            },
            onCreateZoneClick = {
                leftOutlinerOpen = false
                showCreateZoneDialog = true
            },
            onShowAllZones = viewModel::showAllZones
        )

        // Collapsible Right Tools, Optimizer & Ingestion Drawer
        ToolsAndIngestDrawer(
            visible = rightToolsOpen,
            decimationPercent = project.decimationPercent,
            showGrid = project.showGrid,
            telemetry = telemetry,
            performanceConfig = performanceConfig,
            hasZones = zones.isNotEmpty(),
            onDismiss = { rightToolsOpen = false },
            onUploadPhotosClick = {
                rightToolsOpen = false
                showPhotoSourceDialog = true
            },
            onDecimationChange = viewModel::setDecimationPercent,
            onToggleGrid = viewModel::setShowGrid,
            onTargetFpsModeChange = viewModel::setTargetFpsMode,
            onApplyProfile = viewModel::applyPerformanceProfile,
            onAutoOptimizerChange = viewModel::setAutoOptimizerEnabled,
            onResolutionScaleChange = viewModel::setResolutionScale,
            onIdleThrottleChange = viewModel::setIdleThrottleEnabled,
            onOptimizeNowClick = { viewportController.optimizeNow() },
            onExportJsonClick = onExportJsonClick,
            onExportGlbClick = onExportGlbClick
        )

        // Floating 3-State Architectural Layers & Relief Control Panel (Techo / Muros / Suelo / Objetos)
        LayerControlsPanel(
            visible = layersPanelOpen && activeTab == EditorTab.VIEWPORT,
            config = layerVisibility,
            reliefIntensity = reliefIntensity,
            onSetLayerState = viewModel::setLayerState,
            onApplyPreset = viewModel::applyLayerConfig,
            onReliefChange = viewModel::setReliefIntensity,
            onDismiss = { layersPanelOpen = false },
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .navigationBarsPadding()
                .padding(start = 12.dp, end = 12.dp, bottom = 78.dp)
        )

        // Compact Floating Bottom Dock (respects navigationBarsPadding cleanly)
        Surface(
            color = MaterialTheme.colorScheme.surface.copy(alpha = 0.95f),
            shape = RoundedCornerShape(16.dp),
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .navigationBarsPadding()
                .padding(horizontal = 12.dp, vertical = 10.dp)
                .fillMaxWidth()
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 6.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                DockAction(
                    icon = Icons.Rounded.Layers,
                    label = "Zonas (${zones.size})",
                    active = leftOutlinerOpen,
                    tag = "dock_zones_button",
                    onClick = {
                        rightToolsOpen = false
                        layersPanelOpen = false
                        leftOutlinerOpen = !leftOutlinerOpen
                    }
                )

                DockAction(
                    icon = Icons.Rounded.ViewInAr,
                    label = "Visor 3D",
                    active = activeTab == EditorTab.VIEWPORT && !leftOutlinerOpen && !rightToolsOpen,
                    tag = "dock_viewport_tab",
                    onClick = {
                        leftOutlinerOpen = false
                        rightToolsOpen = false
                        viewModel.setActiveTab(EditorTab.VIEWPORT)
                    }
                )

                DockAction(
                    icon = Icons.Rounded.PhotoLibrary,
                    label = "${stringResource(R.string.editor_photos_tab)} (${photos.size})",
                    active = activeTab == EditorTab.PHOTOS,
                    tag = "dock_photos_tab",
                    onClick = {
                        leftOutlinerOpen = false
                        rightToolsOpen = false
                        layersPanelOpen = false
                        viewModel.setActiveTab(
                            if (activeTab == EditorTab.PHOTOS) EditorTab.VIEWPORT else EditorTab.PHOTOS
                        )
                    }
                )

                DockAction(
                    icon = Icons.Rounded.AddPhotoAlternate,
                    label = "+ Fotos",
                    active = false,
                    accent = true,
                    tag = "dock_upload_photos_button",
                    onClick = { showPhotoSourceDialog = true }
                )

                DockAction(
                    icon = Icons.Rounded.Tune,
                    label = "QEM ${project.decimationPercent}%",
                    active = rightToolsOpen,
                    tag = "dock_tools_button",
                    onClick = {
                        leftOutlinerOpen = false
                        layersPanelOpen = false
                        rightToolsOpen = !rightToolsOpen
                    }
                )
            }
        }

        // Batch Processing Multi-Stage Progress Overlay
        batchProgress?.let { progress ->
            BatchProgressOverlay(
                progress = progress,
                onCancel = viewModel::cancelBatchIngestion
            )
        }
    }

    if (showRenameDialog) {
        ProjectNameDialog(
            title = stringResource(R.string.action_rename),
            initialValue = project.name,
            confirmLabel = stringResource(R.string.action_save),
            onDismiss = { showRenameDialog = false },
            onConfirm = { newName ->
                viewModel.renameProject(project.id, newName)
                showRenameDialog = false
            }
        )
    }

    if (showPhotoSourceDialog) {
        PhotoSourcePickerDialog(
            onDismiss = { showPhotoSourceDialog = false },
            onPickFromGallery = onPickFromGallery,
            onPickFromFiles = onPickFromFiles,
            onTakePhoto = onTakePhoto
        )
    }

    if (showCreateZoneDialog || editingZone != null) {
        ZoneEditorDialog(
            existingZone = editingZone,
            onDismiss = {
                showCreateZoneDialog = false
                editingZone = null
            },
            onSaveNew = { name, zoneType, width, length, height, floorLevel, headingDeg, colorHex, floorMat, wallMat, ceilMat ->
                viewModel.createManualZone(
                    name = name,
                    zoneType = zoneType,
                    width = width,
                    length = length,
                    height = height,
                    floorLevel = floorLevel,
                    headingDeg = headingDeg,
                    colorHex = colorHex,
                    floorMaterial = floorMat,
                    wallMaterial = wallMat,
                    ceilingMaterial = ceilMat
                )
            },
            onSaveExisting = viewModel::updateZoneDetails,
            onDeleteZone = viewModel::deleteZone,
            onAddNoteForZone = { z ->
                noteInitialZoneId = z.id
                showCreateNoteDialog = true
            }
        )
    }

    if (showCreateNoteDialog || editingNote != null) {
        SpatialNoteDialog(
            existingNote = editingNote,
            zones = zones,
            initialZoneId = noteInitialZoneId,
            defaultPosX = telemetry.orbitTargetX,
            defaultPosY = telemetry.orbitTargetY,
            defaultPosZ = telemetry.orbitTargetZ,
            onDismiss = {
                showCreateNoteDialog = false
                editingNote = null
                noteInitialZoneId = null
            },
            onSaveNew = { zoneId, title, desc, cat, color, px, py, pz ->
                viewModel.createNote(
                    zoneId = zoneId,
                    title = title,
                    description = desc,
                    category = cat,
                    colorHex = color,
                    posX = px,
                    posY = py,
                    posZ = pz
                )
            },
            onSaveExisting = viewModel::updateNote,
            onDeleteNote = viewModel::deleteNote,
            onEditLinkedZone = { z -> editingZone = z }
        )
    }
}

@Composable
private fun DockAction(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    active: Boolean,
    accent: Boolean = false,
    tag: String,
    onClick: () -> Unit,
) {
    val tint = when {
        accent -> MaterialTheme.colorScheme.primary
        active -> MaterialTheme.colorScheme.primary
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
        modifier = Modifier
            .height(48.dp)
            .testTag(tag)
            .clickable(onClick = onClick)
            .padding(horizontal = 6.dp)
    ) {
        Icon(
            imageVector = icon,
            contentDescription = label,
            tint = tint,
            modifier = Modifier.size(20.dp)
        )
        Spacer(modifier = Modifier.height(2.dp))
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = tint,
            maxLines = 1
        )
    }
}

@Composable
private fun HudQuickChip(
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
            .defaultMinSize(minHeight = 36.dp)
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
                else MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}
