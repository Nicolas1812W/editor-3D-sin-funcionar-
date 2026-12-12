package com.example

import android.graphics.Color
import android.content.ActivityNotFoundException
import android.net.Uri
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import com.example.data.FirebaseSetup
import com.example.data.SessionPreferences
import com.example.data.db.LOCAL_OWNER_ID
import com.example.ui.screens.CameraCaptureFiles
import com.example.ui.screens.CaptureSessionBar
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.withContext
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Snackbar
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.credentials.CredentialManager
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.example.ai.configureAppCheck
import com.example.data.PerformancePreferences
import com.example.data.ScanRepository
import com.example.data.cloud.CloudSyncRepository
import com.example.ui.EditorViewModel
import com.example.ui.auth.AuthScreen
import com.example.ui.auth.authStateFlow
import com.example.ui.auth.signOutFromGoogle
import com.example.ui.screens.EditorScreen
import com.example.ui.screens.ProjectLibraryScreen
import com.example.ui.theme.Editor3DTheme
import com.google.firebase.Firebase
import com.google.firebase.auth.auth
import com.google.firebase.firestore.FirebaseFirestore

class MainActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // STEP 1: Configure Firebase App Check with launch Intent BEFORE Compose UI or ViewModels
        configureAppCheck(this, intent)

        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(Color.TRANSPARENT)
        )

        setContent {
            Editor3DTheme {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background
                ) {
                    AuthenticatedAppGate()
                }
            }
        }
    }
}

/** Who the editor is working for: a signed-in Google account (with cloud backup) or this device only. */
private data class AppSessionInfo(
    val ownerId: String,
    val label: String,
    val cloudEnabled: Boolean,
)

@Composable
private fun AuthenticatedAppGate() {
    val context = LocalContext.current
    val appContext = context.applicationContext
    val firebaseReady = remember(appContext) { FirebaseSetup.isConfigured(appContext) }
    val googleSignInAvailable = remember(appContext, firebaseReady) {
        firebaseReady && FirebaseSetup.webClientId(appContext) != null
    }
    val sessionPreferences = remember(appContext) { SessionPreferences(appContext) }
    var localMode by remember {
        mutableStateOf(sessionPreferences.isLocalMode() || !googleSignInAvailable)
    }

    // Firebase Auth is only touched when this build really has a Firebase configuration.
    val authFlow = remember(firebaseReady) {
        if (firebaseReady) Firebase.auth.authStateFlow() else flowOf(null)
    }
    val initialUser = remember(firebaseReady) {
        if (firebaseReady) runCatching { Firebase.auth.currentUser }.getOrNull() else null
    }
    val currentUser by authFlow.collectAsStateWithLifecycle(initialValue = initialUser)

    val user = currentUser
    LaunchedEffect(user?.uid) {
        if (user != null && localMode) {
            // Signing in from local mode switches to the account; local projects stay on the device.
            sessionPreferences.setLocalMode(false)
            localMode = false
        }
    }

    val session: AppSessionInfo? = when {
        user != null -> AppSessionInfo(
            ownerId = user.uid,
            label = user.email?.takeIf { it.isNotBlank() }
                ?: user.displayName?.takeIf { it.isNotBlank() }
                ?: "Cuenta Google",
            cloudEnabled = true
        )
        localMode -> AppSessionInfo(
            ownerId = LOCAL_OWNER_ID,
            label = "Solo en este dispositivo",
            cloudEnabled = false
        )
        else -> null
    }

    if (session == null) {
        AuthScreen(
            onAuthSuccess = {},
            onUseWithoutAccount = {
                sessionPreferences.setLocalMode(true)
                localMode = true
            },
            googleSignInAvailable = googleSignInAvailable
        )
        return
    }

    val credentialManager = remember(context) { CredentialManager.create(context) }
    val scope = rememberCoroutineScope()

    // Scope the ViewModel to the owner so switching accounts tears down listeners and state cleanly.
    key(session.ownerId) {
        val editorViewModel: EditorViewModel = viewModel(
            key = "editor_${session.ownerId}",
            factory = viewModelFactory {
                initializer {
                    val cloudSync = if (session.cloudEnabled) {
                        runCatching {
                            val databaseId = FirebaseSetup.firestoreDatabaseId(appContext)
                            val firestore = if (databaseId != null) {
                                FirebaseFirestore.getInstance(databaseId)
                            } else {
                                FirebaseFirestore.getInstance()
                            }
                            CloudSyncRepository(firestore)
                        }.getOrNull()
                    } else {
                        null
                    }
                    val repository = ScanRepository(appContext, cloudSync, session.ownerId)
                    val perfPrefs = PerformancePreferences(appContext)
                    EditorViewModel(
                        repository = repository,
                        performancePreferences = perfPrefs
                    )
                }
            }
        )

        val onAccountAction: (() -> Unit)? = when {
            session.cloudEnabled -> {
                {
                    editorViewModel.closeActiveProject()
                    signOutFromGoogle(
                        credentialManager = credentialManager,
                        scope = scope
                    )
                }
            }
            googleSignInAvailable -> {
                {
                    editorViewModel.closeActiveProject()
                    sessionPreferences.setLocalMode(false)
                    localMode = false
                }
            }
            else -> null
        }

        Editor3DAppRoot(
            viewModel = editorViewModel,
            userLabel = session.label,
            isLocalSession = !session.cloudEnabled,
            onAccountAction = onAccountAction
        )
    }
}

@Composable
private fun Editor3DAppRoot(
    viewModel: EditorViewModel,
    userLabel: String,
    isLocalSession: Boolean,
    onAccountAction: (() -> Unit)?,
) {
    val projects by viewModel.projects.collectAsStateWithLifecycle()
    val cloudSyncState by viewModel.cloudSyncState.collectAsStateWithLifecycle()
    val activeProject by viewModel.activeProject.collectAsStateWithLifecycle()
    val activeZones by viewModel.activeZones.collectAsStateWithLifecycle()
    val activePhotos by viewModel.activePhotos.collectAsStateWithLifecycle()
    val activeNotes by viewModel.activeNotes.collectAsStateWithLifecycle()
    val showFloatingLabels by viewModel.showFloatingLabels.collectAsStateWithLifecycle()
    val layerVisibility by viewModel.layerVisibility.collectAsStateWithLifecycle()
    val reliefIntensity by viewModel.reliefIntensity.collectAsStateWithLifecycle()
    val telemetry by viewModel.telemetry.collectAsStateWithLifecycle()
    val performanceConfig by viewModel.performanceConfig.collectAsStateWithLifecycle()
    val batchProgress by viewModel.batchProgress.collectAsStateWithLifecycle()
    val activeTab by viewModel.activeTab.collectAsStateWithLifecycle()
    val cameraMode by viewModel.cameraMode.collectAsStateWithLifecycle()
    val highlightedPhoto by viewModel.highlightedPhoto.collectAsStateWithLifecycle()
    val statusMessage by viewModel.statusMessage.collectAsStateWithLifecycle()
    val errorMessage by viewModel.errorMessage.collectAsStateWithLifecycle()

    val snackbarHostState = remember { SnackbarHostState() }

    LaunchedEffect(statusMessage) {
        statusMessage?.let { msg ->
            snackbarHostState.showSnackbar(msg, duration = SnackbarDuration.Short)
            viewModel.clearStatusMessage()
        }
    }

    LaunchedEffect(errorMessage) {
        errorMessage?.let { msg ->
            snackbarHostState.showSnackbar(msg, duration = SnackbarDuration.Long)
            viewModel.clearErrorMessage()
        }
    }

    // System Photo Picker (no storage permission). The selection limit is left to the platform:
    // asking for more than MediaStore.getPickImagesMaxLimit() makes the picker throw on launch.
    val multiPhotoPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickMultipleVisualMedia(),
        onResult = { uris ->
            if (uris.isNotEmpty()) {
                viewModel.ingestPhotos(uris)
            }
        }
    )

    // Storage Access Framework picker for every image format (JPG, PNG, WEBP, HEIC, AVIF, BMP, GIF, DNG)
    val multiFileImagePicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenMultipleDocuments(),
        onResult = { uris ->
            if (uris.isNotEmpty()) {
                viewModel.ingestPhotos(uris)
            }
        }
    )

    // Camera capture session: each shot is handed to the camera app through a FileProvider URI
    // (no CAMERA permission needed) and kept until the person taps "Reconstruir".
    val context = LocalContext.current
    var pendingCaptureUri by rememberSaveable { mutableStateOf<String?>(null) }
    var capturedUris by rememberSaveable { mutableStateOf(emptyList<String>()) }
    // Room marked for each captured photo (same order as capturedUris) and the room being shot now.
    var capturedRooms by rememberSaveable { mutableStateOf(emptyList<Int>()) }
    var currentCaptureRoom by rememberSaveable { mutableStateOf(0) }
    var captureProjectId by rememberSaveable { mutableStateOf<String?>(null) }
    var reconstructingCaptures by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        withContext(Dispatchers.IO) {
            CameraCaptureFiles.deleteStale(context, keep = capturedUris + listOfNotNull(pendingCaptureUri))
        }
    }

    val takePictureLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.TakePicture(),
        onResult = { saved ->
            val uri = pendingCaptureUri
            pendingCaptureUri = null
            if (uri != null) {
                if (saved && CameraCaptureFiles.hasContent(context, uri)) {
                    capturedUris = capturedUris + uri
                    capturedRooms = capturedRooms + currentCaptureRoom
                } else {
                    CameraCaptureFiles.delete(context, uri)
                }
            }
        }
    )

    val launchCamera: () -> Unit = launch@{
        val projectId = viewModel.activeProjectId.value ?: return@launch
        if (captureProjectId != projectId) {
            capturedUris.forEach { CameraCaptureFiles.delete(context, it) }
            capturedUris = emptyList()
            capturedRooms = emptyList()
            currentCaptureRoom = 0
            captureProjectId = projectId
        }
        val target = CameraCaptureFiles.newCaptureUri(context)
        if (target == null) {
            viewModel.showError("No se pudo preparar el archivo para la foto.")
            return@launch
        }
        pendingCaptureUri = target.toString()
        try {
            takePictureLauncher.launch(target)
        } catch (e: ActivityNotFoundException) {
            CameraCaptureFiles.delete(context, target.toString())
            pendingCaptureUri = null
            viewModel.showError("No hay ninguna app de cámara disponible en este dispositivo.")
        }
    }

    // SAF launcher for portable JSON full-project export
    val exportJsonLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/json"),
        onResult = { uri -> uri?.let { viewModel.exportActiveProjectJson(it) } }
    )

    // SAF launcher for binary glTF 2.0 (.glb) 3D model export
    val exportGlbLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("model/gltf-binary"),
        onResult = { uri -> uri?.let { viewModel.exportActiveProjectGlb(it) } }
    )

    // SAF launcher for importing JSON backup
    val importJsonLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
        onResult = { uri -> uri?.let { viewModel.importProjectJson(it) } }
    )

    Box(modifier = Modifier.fillMaxSize()) {
        val currentProject = activeProject
        if (currentProject == null) {
            ProjectLibraryScreen(
                projects = projects,
                userLabel = userLabel,
                cloudSyncState = cloudSyncState,
                onCreateProject = viewModel::createAndOpenProject,
                onOpenProject = viewModel::openProject,
                onRenameProject = viewModel::renameProject,
                onDeleteProject = viewModel::deleteProject,
                onImportBackupClick = {
                    importJsonLauncher.launch(arrayOf("application/json", "text/plain", "*/*"))
                },
                isLocalSession = isLocalSession,
                onRetryCloudSync = viewModel::retryCloudSync,
                onAccountAction = onAccountAction
            )
        } else {
            EditorScreen(
                project = currentProject,
                zones = activeZones,
                photos = activePhotos,
                notes = activeNotes,
                showFloatingLabels = showFloatingLabels,
                layerVisibility = layerVisibility,
                reliefIntensity = reliefIntensity,
                telemetry = telemetry,
                performanceConfig = performanceConfig,
                batchProgress = batchProgress,
                activeTab = activeTab,
                cameraMode = cameraMode,
                highlightedPhoto = highlightedPhoto,
                viewModel = viewModel,
                onBackToLibrary = viewModel::closeActiveProject,
                onPickFromGallery = {
                    try {
                        multiPhotoPicker.launch(
                            PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
                        )
                    } catch (e: ActivityNotFoundException) {
                        viewModel.showError("No se pudo abrir la galería. Usa el explorador de archivos.")
                    }
                },
                onTakePhoto = launchCamera,
                onPickFromFiles = {
                    try {
                        multiFileImagePicker.launch(arrayOf("image/*", "application/octet-stream"))
                    } catch (e: ActivityNotFoundException) {
                        viewModel.showError("No hay un explorador de archivos disponible.")
                    }
                },
                onExportJsonClick = {
                    val safeName = currentProject.name.replace(Regex("[^a-zA-Z0-9_-]"), "_")
                    exportJsonLauncher.launch("${safeName}_respaldo.json")
                },
                onExportGlbClick = {
                    val safeName = currentProject.name.replace(Regex("[^a-zA-Z0-9_-]"), "_")
                    exportGlbLauncher.launch("${safeName}_modelo3d.glb")
                }
            )
        }

        val showCaptureBar = currentProject != null &&
            currentProject.id == captureProjectId &&
            capturedUris.isNotEmpty()
        if (showCaptureBar) {
            val roomsMarked = capturedRooms.distinct().size
            CaptureSessionBar(
                capturedCount = capturedUris.size,
                roomNumber = roomsMarked + if (currentCaptureRoom in capturedRooms) 0 else 1,
                photosInCurrentRoom = capturedRooms.count { it == currentCaptureRoom },
                busy = reconstructingCaptures || batchProgress != null,
                onTakeAnother = launchCamera,
                onNextRoom = {
                    if (currentCaptureRoom in capturedRooms) {
                        currentCaptureRoom += 1
                        launchCamera()
                    }
                },
                onReconstruct = {
                    val batch = capturedUris
                    val rooms = capturedRooms
                    // Without "Nueva habitación" the rooms are detected automatically.
                    val hints = if (rooms.size == batch.size && rooms.distinct().size > 1) rooms else null
                    reconstructingCaptures = true
                    viewModel.ingestPhotos(batch.map(Uri::parse), hints) { success ->
                        reconstructingCaptures = false
                        if (success) {
                            batch.forEach { CameraCaptureFiles.delete(context, it) }
                            capturedUris = emptyList()
                            capturedRooms = emptyList()
                            currentCaptureRoom = 0
                        }
                    }
                },
                onDiscard = {
                    capturedUris.forEach { CameraCaptureFiles.delete(context, it) }
                    capturedUris = emptyList()
                    capturedRooms = emptyList()
                    currentCaptureRoom = 0
                },
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .navigationBarsPadding()
                    .padding(start = 12.dp, end = 12.dp, bottom = 84.dp)
            )
        }

        SnackbarHost(
            hostState = snackbarHostState,
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .navigationBarsPadding()
                .padding(bottom = 76.dp, start = 16.dp, end = 16.dp)
        ) { data ->
            Snackbar(
                snackbarData = data,
                containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                contentColor = MaterialTheme.colorScheme.onSurface
            )
        }
    }
}
