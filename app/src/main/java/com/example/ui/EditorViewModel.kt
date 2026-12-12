package com.example.ui

import android.net.Uri
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.data.PerformanceConfig
import com.example.data.PerformancePreferences
import com.example.data.PerformanceProfile
import com.example.data.ScanRepository
import com.example.data.TargetFpsMode
import com.example.data.db.ProjectPhotoEntity
import com.example.data.db.ScanProjectEntity
import com.example.data.db.SpatialNoteEntity
import com.example.data.db.SpatialZoneEntity
import com.example.data.cloud.CloudEvent
import com.example.engine.BatchProgress
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

private const val TAG = "EditorViewModel"

data class ViewportTelemetry(
    val fps: Int = 60,
    val targetFps: Int = 60,
    val frameTimeMs: Float = 16.6f,
    val effectiveScalePercent: Int = 100,
    val effectiveQemPercent: Int = 100,
    val optimizerState: String = "ESTABLE", // ESTABLE, OPTIMIZANDO, AHORRO_REPOSO
    val optimizerActionLabel: String = "Estable en objetivo",
    val vertices: Int = 0,
    val triangles: Int = 0,
    val originalTriangles: Int = 0,
    val drawCalls: Int = 0,
    val culledZones: Int = 0,
    val gpuMemoryKb: Int = 0,
    val orbitTargetX: Float = 0f,
    val orbitTargetY: Float = 1.6f,
    val orbitTargetZ: Float = 0f,
)

enum class EditorTab { VIEWPORT, PHOTOS }

enum class CameraMode { ORBIT, PLAN_2D, FPS }

enum class LayerRenderState { SOLID, GHOST, HIDDEN }

enum class ArchitecturalLayer { CEILING, WALLS, FLOOR, OBJECTS }

data class LayerVisibilityConfig(
    val ceiling: LayerRenderState = LayerRenderState.GHOST,
    val walls: LayerRenderState = LayerRenderState.SOLID,
    val floor: LayerRenderState = LayerRenderState.SOLID,
    val objects: LayerRenderState = LayerRenderState.SOLID,
) {
    fun toEngineJson(): String = JSONObject().apply {
        put("ceiling", ceiling.name)
        put("walls", walls.name)
        put("floor", floor.name)
        put("objects", objects.name)
    }.toString()

    val hasAnyFadedOrHidden: Boolean
        get() = ceiling != LayerRenderState.SOLID ||
            walls != LayerRenderState.SOLID ||
            floor != LayerRenderState.SOLID ||
            objects != LayerRenderState.SOLID
}

enum class CloudSyncState { SYNCING, SYNCED, ERROR, LOCAL_ONLY }

@OptIn(ExperimentalCoroutinesApi::class)
class EditorViewModel(
    private val repository: ScanRepository,
    private val performancePreferences: PerformancePreferences,
) : ViewModel() {

    private val _performanceConfig = MutableStateFlow(performancePreferences.load())
    val performanceConfig: StateFlow<PerformanceConfig> = _performanceConfig.asStateFlow()

    private val _cloudSyncState = MutableStateFlow(
        if (repository.isCloudEnabled) CloudSyncState.SYNCING else CloudSyncState.LOCAL_ONLY
    )
    val cloudSyncState: StateFlow<CloudSyncState> = _cloudSyncState.asStateFlow()

    private val _statusMessage = MutableStateFlow<String?>(null)
    val statusMessage: StateFlow<String?> = _statusMessage.asStateFlow()

    private val _errorMessage = MutableStateFlow<String?>(null)
    val errorMessage: StateFlow<String?> = _errorMessage.asStateFlow()

    /** Projects of the signed-in account (or of device-only mode), read from local storage. */
    val projects: StateFlow<List<ScanProjectEntity>> = repository.observeUserProjects()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    private var lastCloudErrorShownAt = 0L

    // Declared before init: init starts the listing and a later initializer would reset this field.
    private var cloudListingJob: Job? = null

    init {
        if (repository.isCloudEnabled) {
            viewModelScope.launch {
                repository.cloudEvents.collect { event ->
                    when (event) {
                        CloudEvent.Syncing -> _cloudSyncState.value = CloudSyncState.SYNCING
                        CloudEvent.Synced -> _cloudSyncState.value = CloudSyncState.SYNCED
                        is CloudEvent.Failed -> {
                            _cloudSyncState.value = CloudSyncState.ERROR
                            reportCloudProblem(event.message)
                        }
                    }
                }
            }
            startCloudProjectListing()
            repository.retryPendingCloudSync()
        }
    }

    /** Mirrors the account's cloud projects into local storage while the editor is alive. */
    private fun startCloudProjectListing() {
        if (cloudListingJob?.isActive == true) return
        cloudListingJob = viewModelScope.launch {
            repository.syncCloudProjectsIntoRoom()
                .catch { error ->
                    if (error is CancellationException) throw error
                    Log.w(TAG, "Cloud project listing failed", error)
                    _cloudSyncState.value = CloudSyncState.ERROR
                    reportCloudProblem(error.localizedMessage ?: "No se pudo leer la lista de proyectos de la nube.")
                }
                .collect {
                    if (_cloudSyncState.value != CloudSyncState.SYNCING) _cloudSyncState.value = CloudSyncState.SYNCED
                }
        }
    }

    /** Shows cloud problems without flooding the user: at most one message every 20 s. */
    private fun reportCloudProblem(message: String) {
        val now = System.currentTimeMillis()
        if (now - lastCloudErrorShownAt < 20_000L) return
        lastCloudErrorShownAt = now
        _errorMessage.value = "Nube: $message Tus cambios están guardados en el dispositivo."
    }

    /** Retries uploading everything that could not be synchronized (tap on the cloud status). */
    fun retryCloudSync() {
        if (!repository.isCloudEnabled) return
        lastCloudErrorShownAt = 0L
        val listingWasDown = cloudListingJob?.isActive != true
        _cloudSyncState.value = CloudSyncState.SYNCING
        startCloudProjectListing()
        val scheduled = repository.retryPendingCloudSync()
        if (scheduled == 0 && !listingWasDown) _cloudSyncState.value = CloudSyncState.SYNCED
        _activeProjectId.value?.let { startCloudZoneSync(it) }
    }

    /** One-off error banner raised by the UI layer (camera or picker unavailable, etc.). */
    fun showError(message: String) {
        _errorMessage.value = message
    }

    private val _activeProjectId = MutableStateFlow<String?>(null)
    val activeProjectId: StateFlow<String?> = _activeProjectId.asStateFlow()

    val activeProject: StateFlow<ScanProjectEntity?> = _activeProjectId
        .flatMapLatest { id -> if (id == null) flowOf(null) else repository.observeProject(id) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    val activeZones: StateFlow<List<SpatialZoneEntity>> = _activeProjectId
        .flatMapLatest { id -> if (id == null) flowOf(emptyList()) else repository.observeZones(id) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val activePhotos: StateFlow<List<ProjectPhotoEntity>> = _activeProjectId
        .flatMapLatest { id -> if (id == null) flowOf(emptyList()) else repository.observePhotos(id) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val activeNotes: StateFlow<List<SpatialNoteEntity>> = _activeProjectId
        .flatMapLatest { id -> if (id == null) flowOf(emptyList()) else repository.observeNotes(id) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    private val _showFloatingLabels = MutableStateFlow(true)
    val showFloatingLabels: StateFlow<Boolean> = _showFloatingLabels.asStateFlow()

    private val _layerVisibility = MutableStateFlow(LayerVisibilityConfig())
    val layerVisibility: StateFlow<LayerVisibilityConfig> = _layerVisibility.asStateFlow()

    private val _reliefIntensity = MutableStateFlow(0.72f)
    val reliefIntensity: StateFlow<Float> = _reliefIntensity.asStateFlow()

    private val _telemetry = MutableStateFlow(ViewportTelemetry())
    val telemetry: StateFlow<ViewportTelemetry> = _telemetry.asStateFlow()

    private val _batchProgress = MutableStateFlow<BatchProgress?>(null)
    val batchProgress: StateFlow<BatchProgress?> = _batchProgress.asStateFlow()

    private val _activeTab = MutableStateFlow(EditorTab.VIEWPORT)
    val activeTab: StateFlow<EditorTab> = _activeTab.asStateFlow()

    private val _cameraMode = MutableStateFlow(CameraMode.ORBIT)
    val cameraMode: StateFlow<CameraMode> = _cameraMode.asStateFlow()

    /** Incremented whenever new photos were reconstructed so the viewer re-frames the model. */
    private val _refitRequest = MutableStateFlow(0)
    val refitRequest: StateFlow<Int> = _refitRequest.asStateFlow()

    private val _highlightedPhoto = MutableStateFlow<ProjectPhotoEntity?>(null)
    val highlightedPhoto: StateFlow<ProjectPhotoEntity?> = _highlightedPhoto.asStateFlow()

    private var batchJob: Job? = null
    private var cloudZonesSyncJob: Job? = null
    private var cloudNotesSyncJob: Job? = null

    fun createAndOpenProject(name: String) {
        viewModelScope.launch {
            try {
                val created = repository.createProject(name)
                _activeProjectId.value = created.id
                _activeTab.value = EditorTab.VIEWPORT
                _cameraMode.value = CameraMode.ORBIT
                _highlightedPhoto.value = null
                startCloudZoneSync(created.id)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Failed to create project", e)
                _errorMessage.value = e.localizedMessage ?: "No se pudo crear el proyecto."
            }
        }
    }

    fun openProject(projectId: String) {
        _activeProjectId.value = projectId
        _activeTab.value = EditorTab.VIEWPORT
        _cameraMode.value = CameraMode.ORBIT
        _highlightedPhoto.value = null
        _telemetry.value = ViewportTelemetry()
        startCloudZoneSync(projectId)
    }

    private fun startCloudZoneSync(projectId: String) {
        cloudZonesSyncJob?.cancel()
        cloudNotesSyncJob?.cancel()
        if (!repository.isCloudEnabled) return
        cloudZonesSyncJob = viewModelScope.launch {
            repository.observeAndSyncCloudZones(projectId)
                .catch { error ->
                    if (error is CancellationException) throw error
                    Log.w(TAG, "Cloud zone sync failed", error)
                    _cloudSyncState.value = CloudSyncState.ERROR
                    reportCloudProblem(error.localizedMessage ?: "Error al sincronizar zonas.")
                }
                .collect { }
        }
        cloudNotesSyncJob = viewModelScope.launch {
            repository.observeAndSyncCloudNotes(projectId)
                .catch { error ->
                    if (error is CancellationException) throw error
                    Log.w(TAG, "Cloud note sync failed", error)
                    _cloudSyncState.value = CloudSyncState.ERROR
                    reportCloudProblem(error.localizedMessage ?: "Error al sincronizar notas 3D.")
                }
                .collect { }
        }
    }

    fun closeActiveProject() {
        cancelBatchIngestion()
        cloudZonesSyncJob?.cancel()
        cloudZonesSyncJob = null
        cloudNotesSyncJob?.cancel()
        cloudNotesSyncJob = null
        _activeProjectId.value = null
        _activeTab.value = EditorTab.VIEWPORT
        _cameraMode.value = CameraMode.ORBIT
        _highlightedPhoto.value = null
    }

    fun renameProject(projectId: String, newName: String) {
        viewModelScope.launch {
            repository.renameProject(projectId, newName)
        }
    }

    fun deleteProject(projectId: String) {
        viewModelScope.launch {
            try {
                if (_activeProjectId.value == projectId) {
                    closeActiveProject()
                }
                repository.deleteProject(projectId)
                _statusMessage.value = "Proyecto eliminado."
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Failed to delete project", e)
                _errorMessage.value = "No se pudo eliminar el proyecto."
            }
        }
    }

    fun setActiveTab(tab: EditorTab) {
        _activeTab.value = tab
    }

    fun setCameraMode(mode: CameraMode) {
        _cameraMode.value = mode
    }

    fun setLayerState(layer: ArchitecturalLayer, state: LayerRenderState) {
        val current = _layerVisibility.value
        _layerVisibility.value = when (layer) {
            ArchitecturalLayer.CEILING -> current.copy(ceiling = state)
            ArchitecturalLayer.WALLS -> current.copy(walls = state)
            ArchitecturalLayer.FLOOR -> current.copy(floor = state)
            ArchitecturalLayer.OBJECTS -> current.copy(objects = state)
        }
    }

    fun applyLayerConfig(config: LayerVisibilityConfig) {
        _layerVisibility.value = config
    }

    fun setReliefIntensity(intensity: Float) {
        _reliefIntensity.value = intensity.coerceIn(0f, 1f)
    }

    /**
     * Reconstructs [uris] into the active project. [roomHints] (one per uri, same order) carries the
     * rooms the person marked during a camera session; null lets the engine detect rooms itself.
     */
    fun ingestPhotos(uris: List<Uri>, roomHints: List<Int>? = null, onFinished: ((Boolean) -> Unit)? = null) {
        val projectId = _activeProjectId.value ?: run {
            onFinished?.invoke(false)
            return
        }
        val pairs = uris.mapIndexed { i, uri -> uri to roomHints?.getOrNull(i) }.distinctBy { it.first }
        val unique = pairs.map { it.first }
        val hints = if (roomHints != null) pairs.map { it.second ?: 0 } else null
        if (unique.isEmpty()) {
            onFinished?.invoke(false)
            return
        }

        batchJob?.cancel()
        batchJob = viewModelScope.launch {
            var success = false
            try {
                _batchProgress.value = BatchProgress(
                    stageTitle = "1/3 Analizando fotos",
                    detail = "Preparando ${unique.size} fotos…",
                    processedCount = 0,
                    totalCount = unique.size
                )
                val result = repository.ingestPhotosToProject(
                    projectId = projectId,
                    uris = unique,
                    onProgress = { progress -> _batchProgress.value = progress },
                    roomHints = hints
                )
                if (result.addedPhotos.isEmpty()) {
                    _errorMessage.value = if (result.skippedInvalidCount > 0) {
                        "No se pudo leer ninguna de las ${result.skippedInvalidCount} imágenes seleccionadas (formato no compatible, archivo dañado o demasiado pequeño)."
                    } else {
                        "No se encontraron imágenes válidas o compatibles en la selección."
                    }
                } else {
                    success = true
                    val skippedNote = if (result.skippedInvalidCount > 0) " · ${result.skippedInvalidCount} omitidas" else ""
                    val newZones = if (result.createdZoneCount > 0) " · ${result.createdZoneCount} zonas nuevas" else ""
                    val photosLabel = if (result.addedPhotos.size == 1) "1 foto colocada" else "${result.addedPhotos.size} fotos colocadas"
                    _statusMessage.value = "Modelo 3D actualizado: $photosLabel$newZones$skippedNote."
                    _refitRequest.value = _refitRequest.value + 1
                }
            } catch (e: CancellationException) {
                _statusMessage.value = "Carga de fotos cancelada."
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Batch photo ingestion failed", e)
                _errorMessage.value = e.localizedMessage ?: "Error al procesar el lote de fotografías."
            } catch (e: OutOfMemoryError) {
                Log.e(TAG, "Out of memory during ingestion", e)
                _errorMessage.value = "Memoria insuficiente al procesar las fotos. Prueba con menos fotos por lote."
            } finally {
                _batchProgress.value = null
                onFinished?.invoke(success)
            }
        }
    }

    fun cancelBatchIngestion() {
        batchJob?.cancel()
        batchJob = null
        _batchProgress.value = null
    }

    fun deletePhotoAndRegenerateZone(photo: ProjectPhotoEntity) {
        viewModelScope.launch {
            try {
                if (_highlightedPhoto.value?.id == photo.id) {
                    _highlightedPhoto.value = null
                }
                repository.deletePhotoAndRegenerateZone(photo)
                _statusMessage.value = "Fotografía eliminada y zona regenerada."
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Error deleting photo", e)
                _errorMessage.value = "No se pudo eliminar la fotografía."
            }
        }
    }

    fun inspectPhotoIn3D(photo: ProjectPhotoEntity) {
        _highlightedPhoto.value = photo
        _activeTab.value = EditorTab.VIEWPORT
    }

    fun clearHighlightedPhoto() {
        _highlightedPhoto.value = null
    }

    fun setDecimationPercent(percent: Int) {
        val projectId = _activeProjectId.value ?: return
        val clamped = percent.coerceIn(15, 100)
        viewModelScope.launch {
            repository.updateProjectViewportState(
                projectId = projectId,
                decimationPercent = clamped
            )
        }
    }

    fun setRenderMode(mode: String) {
        val projectId = _activeProjectId.value ?: return
        viewModelScope.launch {
            repository.updateProjectViewportState(
                projectId = projectId,
                renderMode = mode
            )
        }
    }

    fun setShowGrid(show: Boolean) {
        val projectId = _activeProjectId.value ?: return
        viewModelScope.launch {
            repository.updateProjectViewportState(
                projectId = projectId,
                showGrid = show
            )
        }
    }

    fun toggleZoneVisibility(zone: SpatialZoneEntity) {
        viewModelScope.launch {
            repository.toggleZoneVisibility(zone)
        }
    }

    fun isolateZone(zoneId: String) {
        val projectId = _activeProjectId.value ?: return
        viewModelScope.launch {
            repository.isolateZone(projectId, zoneId)
        }
    }

    fun showAllZones() {
        val projectId = _activeProjectId.value ?: return
        viewModelScope.launch {
            repository.showAllZones(projectId)
        }
    }

    fun toggleFloatingLabels() {
        _showFloatingLabels.value = !_showFloatingLabels.value
    }

    fun createManualZone(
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
    ) {
        val projectId = _activeProjectId.value ?: return
        viewModelScope.launch {
            try {
                val created = repository.createManualZone(
                    projectId = projectId,
                    name = name,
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
                _statusMessage.value = "Zona '${created.name}' creada en el modelo 3D."
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Failed to create manual zone", e)
                _errorMessage.value = "No se pudo crear la zona."
            }
        }
    }

    fun updateZoneDetails(zone: SpatialZoneEntity) {
        viewModelScope.launch {
            try {
                repository.updateZoneDetails(zone)
                _statusMessage.value = "Zona '${zone.name}' actualizada."
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Failed to update zone", e)
                _errorMessage.value = "No se pudo actualizar la zona."
            }
        }
    }

    fun deleteZone(zone: SpatialZoneEntity) {
        viewModelScope.launch {
            try {
                repository.deleteZone(zone)
                _statusMessage.value = "Zona '${zone.name}' eliminada."
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Failed to delete zone", e)
                _errorMessage.value = "No se pudo eliminar la zona."
            }
        }
    }

    fun createNote(
        zoneId: String,
        title: String,
        description: String,
        category: String,
        colorHex: String,
        posX: Float,
        posY: Float,
        posZ: Float,
    ) {
        val projectId = _activeProjectId.value ?: return
        viewModelScope.launch {
            try {
                val created = repository.createNote(
                    projectId = projectId,
                    zoneId = zoneId,
                    title = title,
                    description = description,
                    category = category,
                    colorHex = colorHex,
                    posX = posX,
                    posY = posY,
                    posZ = posZ,
                )
                _showFloatingLabels.value = true
                _statusMessage.value = "Nota 3D '${created.title}' añadida."
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Failed to create spatial note", e)
                _errorMessage.value = "No se pudo crear la nota 3D."
            }
        }
    }

    fun updateNote(note: SpatialNoteEntity) {
        viewModelScope.launch {
            try {
                repository.updateNote(note)
                _statusMessage.value = "Nota '${note.title}' actualizada."
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Failed to update spatial note", e)
                _errorMessage.value = "No se pudo actualizar la nota 3D."
            }
        }
    }

    fun deleteNote(note: SpatialNoteEntity) {
        viewModelScope.launch {
            try {
                repository.deleteNote(note)
                _statusMessage.value = "Nota '${note.title}' eliminada."
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Failed to delete spatial note", e)
                _errorMessage.value = "No se pudo eliminar la nota 3D."
            }
        }
    }

    fun setTargetFpsMode(mode: TargetFpsMode) {
        updatePerformanceConfig {
            it.copy(fpsMode = mode, profile = PerformanceProfile.CUSTOM)
        }
    }

    fun applyPerformanceProfile(profile: PerformanceProfile) {
        val next = when (profile) {
            PerformanceProfile.POWER_SAVER -> PerformanceConfig(
                fpsMode = TargetFpsMode.FPS_30,
                profile = PerformanceProfile.POWER_SAVER,
                autoOptimizerEnabled = true,
                resolutionScale = 75,
                idleThrottleEnabled = true
            )
            PerformanceProfile.BALANCED -> PerformanceConfig(
                fpsMode = TargetFpsMode.ADAPTIVE,
                profile = PerformanceProfile.BALANCED,
                autoOptimizerEnabled = true,
                resolutionScale = 90,
                idleThrottleEnabled = true
            )
            PerformanceProfile.PERFORMANCE -> PerformanceConfig(
                fpsMode = TargetFpsMode.FPS_60,
                profile = PerformanceProfile.PERFORMANCE,
                autoOptimizerEnabled = true,
                resolutionScale = 100,
                idleThrottleEnabled = false
            )
            PerformanceProfile.CUSTOM -> _performanceConfig.value
        }
        _performanceConfig.value = next
        performancePreferences.save(next)
        if (profile == PerformanceProfile.POWER_SAVER) {
            val proj = activeProject.value
            if (proj != null && proj.decimationPercent > 65) {
                setDecimationPercent(65)
            }
        }
    }

    fun setAutoOptimizerEnabled(enabled: Boolean) {
        updatePerformanceConfig {
            it.copy(autoOptimizerEnabled = enabled, profile = PerformanceProfile.CUSTOM)
        }
    }

    fun setResolutionScale(percent: Int) {
        val clamped = percent.coerceIn(65, 100)
        updatePerformanceConfig {
            it.copy(resolutionScale = clamped, profile = PerformanceProfile.CUSTOM)
        }
    }

    fun setIdleThrottleEnabled(enabled: Boolean) {
        updatePerformanceConfig {
            it.copy(idleThrottleEnabled = enabled, profile = PerformanceProfile.CUSTOM)
        }
    }

    private fun updatePerformanceConfig(transform: (PerformanceConfig) -> PerformanceConfig) {
        val updated = transform(_performanceConfig.value)
        _performanceConfig.value = updated
        performancePreferences.save(updated)
    }

    fun onOptimizeResultJson(jsonStr: String) {
        try {
            val obj = JSONObject(jsonStr)
            val freedTextures = obj.optInt("freedTextures", 0)
            val savedTris = obj.optInt("savedTriangles", 0)
            val savedVramKb = obj.optInt("savedVramKb", 0)
            val appliedDecimation = obj.optInt("appliedDecimationPercent", 100)
            val effectiveScale = obj.optInt("effectiveScalePercent", 100)
            val changedQem = obj.optBoolean("changedQem", false)

            if (changedQem) {
                setDecimationPercent(appliedDecimation)
            }

            val parts = mutableListOf<String>()
            if (savedTris > 0) parts += "-$savedTris tri."
            if (freedTextures > 0) parts += "$freedTextures texturas liberadas"
            if (savedVramKb > 0) parts += "-$savedVramKb KB VRAM"
            parts += "resolución $effectiveScale%"

            _statusMessage.value = "Escena optimizada: ${parts.joinToString(" · ")}"
        } catch (e: Exception) {
            Log.w(TAG, "Malformed optimize result payload", e)
            _statusMessage.value = "Optimización de escena aplicada."
        }
    }

    fun onWebTelemetryJson(jsonStr: String) {
        try {
            val obj = JSONObject(jsonStr)
            val stats = ViewportTelemetry(
                fps = obj.optInt("fps", 60),
                targetFps = obj.optInt("targetFps", 60),
                frameTimeMs = obj.optDouble("frameTimeMs", 16.6).toFloat(),
                effectiveScalePercent = obj.optInt("effectiveScalePercent", 100),
                effectiveQemPercent = obj.optInt("effectiveQemPercent", 100),
                optimizerState = obj.optString("optimizerState", "ESTABLE"),
                optimizerActionLabel = obj.optString("optimizerActionLabel", "Estable en objetivo"),
                vertices = obj.optInt("vertices", 0),
                triangles = obj.optInt("triangles", 0),
                originalTriangles = obj.optInt("originalTriangles", 0),
                drawCalls = obj.optInt("drawCalls", 0),
                culledZones = obj.optInt("culledZones", 0),
                gpuMemoryKb = obj.optInt("gpuMemoryKb", 0),
                orbitTargetX = obj.optDouble("orbitTargetX", 0.0).toFloat(),
                orbitTargetY = obj.optDouble("orbitTargetY", 1.6).toFloat(),
                orbitTargetZ = obj.optDouble("orbitTargetZ", 0.0).toFloat()
            )
            _telemetry.value = stats

            val projectId = _activeProjectId.value ?: return
            val proj = activeProject.value
            if (proj != null && (proj.triangleCount != stats.triangles || proj.vertexCount != stats.vertices)) {
                viewModelScope.launch {
                    repository.updateProjectViewportState(
                        projectId = projectId,
                        vertexCount = stats.vertices,
                        triangleCount = stats.triangles,
                        originalTriangleCount = stats.originalTriangles,
                        syncToCloud = false
                    )
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Malformed telemetry payload", e)
        }
    }

    fun onSaveSnapshotFromWeb(cameraJson: String, thumbnailDataUrl: String) {
        val projectId = _activeProjectId.value ?: return
        viewModelScope.launch {
            try {
                repository.updateProjectViewportState(
                    projectId = projectId,
                    cameraStateJson = cameraJson,
                    vertexCount = _telemetry.value.vertices,
                    triangleCount = _telemetry.value.triangles,
                    originalTriangleCount = _telemetry.value.originalTriangles,
                    syncToCloud = true
                )
                if (thumbnailDataUrl.isNotBlank()) {
                    repository.saveProjectThumbnailBase64(projectId, thumbnailDataUrl)
                }
                _statusMessage.value = if (repository.isCloudEnabled) {
                    "Proyecto guardado (se sincroniza con la nube en segundo plano)."
                } else {
                    "Proyecto guardado en el dispositivo."
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Failed saving project snapshot", e)
                _errorMessage.value = "Error al guardar el proyecto."
            }
        }
    }

    fun exportActiveProjectJson(uri: Uri) {
        val projectId = _activeProjectId.value ?: return
        viewModelScope.launch {
            try {
                repository.exportJson(projectId, uri)
                _statusMessage.value = "Respaldo .json exportado correctamente."
            } catch (e: Exception) {
                Log.e(TAG, "JSON export failed", e)
                _errorMessage.value = e.localizedMessage ?: "No se pudo exportar el respaldo .json."
            }
        }
    }

    fun exportActiveProjectGlb(uri: Uri) {
        val projectId = _activeProjectId.value ?: return
        viewModelScope.launch {
            try {
                repository.exportGlb(projectId, uri)
                _statusMessage.value = "Modelo 3D .glb exportado correctamente."
            } catch (e: Exception) {
                Log.e(TAG, "GLB export failed", e)
                _errorMessage.value = e.localizedMessage ?: "No se pudo exportar el archivo .glb."
            }
        }
    }

    fun importProjectJson(uri: Uri) {
        viewModelScope.launch {
            try {
                val imported = repository.importJson(uri)
                _statusMessage.value = "Proyecto '${imported.name}' importado (${imported.photoCount} fotos)."
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "JSON import failed", e)
                _errorMessage.value = e.localizedMessage ?: "El archivo de respaldo no es válido o está dañado."
            }
        }
    }

    fun clearStatusMessage() {
        _statusMessage.value = null
    }

    fun clearErrorMessage() {
        _errorMessage.value = null
    }

    /**
     * Serializes the active project's zones and photos for the WebGL2 engine, converting
     * local file paths into virtual HTTPS URLs served securely by WebViewClient.
     */
    fun buildScenePayloadJson(
        project: ScanProjectEntity,
        zones: List<SpatialZoneEntity>,
        photos: List<ProjectPhotoEntity>,
        notes: List<SpatialNoteEntity>,
        showFloatingLabels: Boolean,
        layerVisibility: LayerVisibilityConfig,
        reliefIntensity: Float,
        filesDirPath: String,
        refitCamera: Boolean = false
    ): String {
        fun toVirtualUrl(path: String): String {
            if (path.isBlank()) return ""
            val relPath = path.removePrefix(filesDirPath).trimStart('/')
            return "https://appassets.androidplatform.net/files/$relPath"
        }

        val root = JSONObject().apply {
            put("projectId", project.id)
            put("decimationPercent", project.decimationPercent)
            put("renderMode", project.renderMode)
            put("showGrid", project.showGrid)
            put("showFloatingLabels", showFloatingLabels)
            put("reliefIntensity", reliefIntensity.toDouble())
            put("layerVisibility", JSONObject(layerVisibility.toEngineJson()))
            put("refitCamera", refitCamera)

            val zArr = JSONArray()
            for (z in zones) {
                val parsedElements = try {
                    JSONArray(z.elementsJson)
                } catch (_: Exception) {
                    JSONArray()
                }
                zArr.put(JSONObject().apply {
                    put("id", z.id)
                    put("name", z.name)
                    put("zoneType", z.zoneType)
                    put("floorLevel", z.floorLevel)
                    put("colorHex", z.colorHex)
                    put("originX", z.originX.toDouble())
                    put("originY", z.originY.toDouble())
                    put("originZ", z.originZ.toDouble())
                    put("width", z.width.toDouble())
                    put("height", z.height.toDouble())
                    put("length", z.length.toDouble())
                    put("headingDeg", z.headingDeg.toDouble())
                    put("isVisible", z.isVisible)
                    put("connectionType", z.connectionType)
                    put("elements", parsedElements)
                })
            }
            put("zones", zArr)

            val pArr = JSONArray()
            for (p in photos) {
                val depthArr = try {
                    if (p.depthGridJson.isNotBlank()) JSONArray(p.depthGridJson) else null
                } catch (_: Exception) {
                    null
                }
                pArr.put(JSONObject().apply {
                    put("id", p.id)
                    put("zoneId", p.zoneId)
                    put("assignedSide", p.assignedSide)
                    put("textureUrl", toVirtualUrl(p.texturePath))
                    if (p.floorTexturePath.isNotBlank()) {
                        put("floorTextureUrl", toVirtualUrl(p.floorTexturePath))
                    }
                    if (p.ceilingTexturePath.isNotBlank()) {
                        put("ceilingTextureUrl", toVirtualUrl(p.ceilingTexturePath))
                    }
                    if (depthArr != null) {
                        put("depthGrid", depthArr)
                    }
                    put("hasDoorway", p.hasDoorway)
                    put("hasWindow", p.hasWindow)
                })
            }
            put("photos", pArr)

            val nArr = JSONArray()
            for (n in notes) {
                nArr.put(JSONObject().apply {
                    put("id", n.id)
                    put("zoneId", n.zoneId)
                    put("title", n.title)
                    put("description", n.description)
                    put("category", n.category)
                    put("colorHex", n.colorHex)
                    put("posX", n.posX.toDouble())
                    put("posY", n.posY.toDouble())
                    put("posZ", n.posZ.toDouble())
                })
            }
            put("notes", nArr)
        }
        return root.toString()
    }
}
