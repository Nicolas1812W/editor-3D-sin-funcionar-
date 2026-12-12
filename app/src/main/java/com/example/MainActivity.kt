package com.example

import android.graphics.Color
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

@Composable
private fun AuthenticatedAppGate() {
    val authFlow = remember { Firebase.auth.authStateFlow() }
    val currentUser by authFlow.collectAsStateWithLifecycle(initialValue = Firebase.auth.currentUser)

    val user = currentUser
    if (user == null) {
        AuthScreen(onAuthSuccess = {})
        return
    }

    val context = LocalContext.current
    val appContext = context.applicationContext
    val credentialManager = remember(context) { CredentialManager.create(context) }
    val scope = rememberCoroutineScope()
    val userLabel = remember(user.uid, user.displayName, user.email) {
        user.email?.takeIf { it.isNotBlank() }
            ?: user.displayName?.takeIf { it.isNotBlank() }
            ?: "Cuenta Google"
    }

    // Scope ViewModel strictly to user.uid so account switching tears down Firestore listeners cleanly
    key(user.uid) {
        val editorViewModel: EditorViewModel = viewModel(
            key = user.uid,
            factory = viewModelFactory {
                initializer {
                    val firestore = FirebaseFirestore.getInstance(
                        appContext.getString(R.string.firestore_database_id)
                    )
                    val cloudSync = CloudSyncRepository(firestore)
                    val repository = ScanRepository(appContext, cloudSync)
                    val perfPrefs = PerformancePreferences(appContext)
                    EditorViewModel(
                        repository = repository,
                        performancePreferences = perfPrefs,
                        currentUserId = user.uid
                    )
                }
            }
        )

        Editor3DAppRoot(
            viewModel = editorViewModel,
            userLabel = userLabel,
            onSignOutClick = {
                editorViewModel.closeActiveProject()
                signOutFromGoogle(
                    credentialManager = credentialManager,
                    scope = scope
                )
            }
        )
    }
}

@Composable
private fun Editor3DAppRoot(
    viewModel: EditorViewModel,
    userLabel: String,
    onSignOutClick: () -> Unit,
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

    // Zero-permission Android Photo Picker supporting +100 photos per batch (Google Play compliant)
    val multiPhotoPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickMultipleVisualMedia(maxItems = 200),
        onResult = { uris ->
            if (uris.isNotEmpty()) {
                viewModel.ingestPhotos(uris)
            }
        }
    )

    // Zero-permission SAF File Explorer supporting all image extensions (JPG, PNG, WEBP, HEIC, AVIF, BMP, GIF, DNG)
    val multiFileImagePicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenMultipleDocuments(),
        onResult = { uris ->
            if (uris.isNotEmpty()) {
                viewModel.ingestPhotos(uris)
            }
        }
    )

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
                onSignOutClick = onSignOutClick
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
                    multiPhotoPicker.launch(
                        PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
                    )
                },
                onPickFromFiles = {
                    multiFileImagePicker.launch(
                        arrayOf(
                            "image/*",
                            "application/octet-stream"
                        )
                    )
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
