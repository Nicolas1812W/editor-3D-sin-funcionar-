package com.example

import android.app.Activity
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.provider.MediaStore
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.printToString
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import androidx.test.core.app.ApplicationProvider
import com.example.data.db.AppDatabase
import com.example.data.db.LOCAL_OWNER_ID
import com.example.engine.PhotoDecoder
import com.example.engine.SampleHouse
import com.example.engine.SpatialPhotogrammetryEngine
import com.example.engine.SyntheticCamera
import com.example.engine.SyntheticRoom
import com.example.ui.auth.AuthScreen
import com.example.ui.screens.CaptureSessionBar
import com.example.ui.screens.PhotoSourcePickerDialog
import com.example.ui.theme.Editor3DTheme
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/**
 * Drives the real app UI on a simulated device: start without Firebase configuration (local mode),
 * create a project, take photos through the camera flow (FileProvider + TakePicture, the camera app
 * is simulated) marking two rooms, reconstruct, and check what was stored.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AppUiFlowTest {

    @get:Rule
    val composeRule = createAndroidComposeRule<MainActivity>()

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    @Before
    fun setUp() {
        // Robolectric's native graphics are not thread-safe; devices decode two photos at a time.
        SpatialPhotogrammetryEngine.parallelismOverride = 1
    }

    @After
    fun tearDown() {
        AppDatabase.closeForTests()
        SpatialPhotogrammetryEngine.parallelismOverride = null
    }

    private fun waitForTag(tag: String, timeoutMs: Long = 15_000) {
        composeRule.waitUntil(timeoutMs) {
            composeRule.onAllNodesWithTagSafe(tag).isNotEmpty()
        }
    }

    private fun androidx.compose.ui.test.junit4.AndroidComposeTestRule<*, *>.onAllNodesWithTagSafe(tag: String) =
        onAllNodes(androidx.compose.ui.test.hasTestTag(tag)).fetchSemanticsNodes()

    /** Plays the camera app: writes a photo of [room] into the file the app offered and returns OK. */
    private fun answerCameraRequest(room: SyntheticRoom, shotIndex: Int, shotsInRoom: Int, seed: Long) {
        composeRule.waitForIdle()
        val activity = composeRule.activity
        val request = shadowOf(activity).nextStartedActivityForResult
        assertNotNull("the app did not open the camera", request)
        assertEquals(MediaStore.ACTION_IMAGE_CAPTURE, request.intent.action)
        @Suppress("DEPRECATION")
        val output = request.intent.getParcelableExtra<Uri>(MediaStore.EXTRA_OUTPUT)
        assertNotNull("camera intent without EXTRA_OUTPUT", output)
        assertEquals("content", output!!.scheme)
        assertEquals("${context.packageName}.fileprovider", output.authority)

        val shot = SyntheticCamera.walkAround(room, shotsInRoom, seed)[shotIndex]
        val image = SyntheticCamera.render(room, shot, width = 640, height = 480, seed = seed * 10 + shotIndex)
        val target = File(File(context.cacheDir, "captures"), output.lastPathSegment!!)
        assertTrue("the FileProvider URI must point to cache/captures", target.parentFile!!.isDirectory)
        PhotoDecoder.writeJpeg(image, target, 90)

        shadowOf(activity).receiveResult(request.intent, Activity.RESULT_OK, Intent())
        composeRule.waitForIdle()
    }

    @Test
    fun localModeCameraCaptureReconstructsTwoRooms() {
        // No google-services.json in this build: the app must go straight to local mode
        waitForTag("empty_new_project_button")
        composeRule.onNodeWithContentDescription(context.getString(R.string.cloud_status_local)).assertExists()
        composeRule.onNodeWithText("Solo en este dispositivo").assertExists()
        composeRule.onNodeWithTag("sign_out_button").assertDoesNotExist()

        composeRule.onNodeWithTag("empty_new_project_button").performClick()
        waitForTag("project_name_input")
        composeRule.onNodeWithTag("project_name_input").performTextReplacement("Casa de prueba")
        composeRule.onNodeWithTag("project_name_confirm_button").performClick()

        // Editor of the new, empty project
        waitForTag("viewport_empty_upload_button")
        composeRule.onNodeWithTag("viewport_empty_upload_button").performClick()
        waitForTag("photo_source_camera_option")
        composeRule.onNodeWithTag("photo_source_camera_option").performClick()

        // Room 1: living room, 4 photos
        val living = SampleHouse.living
        val bedroom = SampleHouse.bedroom
        answerCameraRequest(living, 0, 4, seed = 21)
        waitForTag("capture_session_bar")
        for (i in 1 until 4) {
            composeRule.onNodeWithTag("capture_another_button").performClick()
            answerCameraRequest(living, i, 4, seed = 21)
        }
        // A cancelled shot (camera app returned without a photo) must not be added
        composeRule.onNodeWithTag("capture_another_button").performClick()
        composeRule.waitForIdle()
        val cancelled = shadowOf(composeRule.activity).nextStartedActivityForResult
        shadowOf(composeRule.activity).receiveResult(cancelled.intent, Activity.RESULT_CANCELED, null)
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Reconstruir modelo 3D (4 fotos)", substring = true).assertExists()

        // Room 2: bedroom, marked with "Nueva habitación"
        composeRule.onNodeWithTag("capture_next_room_button").performClick()
        answerCameraRequest(bedroom, 0, 4, seed = 33)
        for (i in 1 until 4) {
            composeRule.onNodeWithTag("capture_another_button").performClick()
            answerCameraRequest(bedroom, i, 4, seed = 33)
        }
        composeRule.onNodeWithText("Reconstruir modelo 3D (8 fotos)", substring = true).assertExists()
        assertEquals(8, File(context.cacheDir, "captures").listFiles()!!.count { it.length() > 0 })

        composeRule.onNodeWithTag("capture_reconstruct_button").performClick()

        // The bar goes away once the photos are stored and the empty-project overlay disappears
        composeRule.waitUntil(180_000) {
            composeRule.onAllNodesWithTagSafe("capture_session_bar").isEmpty() &&
                composeRule.onAllNodesWithTagSafe("viewport_empty_upload_button").isEmpty()
        }

        runBlocking {
            val dao = AppDatabase.getInstance(context).scanDao()
            val projects = dao.observeProjectsForOwner(LOCAL_OWNER_ID).first()
            assertEquals(1, projects.size)
            val project = projects.single()
            assertEquals("Casa de prueba", project.name)
            val zones = dao.getZonesForProject(project.id)
            val photos = dao.getPhotosForProject(project.id)
            assertEquals("one zone per marked room", 2, zones.size)
            assertEquals(8, photos.size)
            // Photos of each room ended up together
            val zoneOfPhoto = photos.sortedBy { it.sequenceIndex }.map { it.zoneId }
            assertEquals(1, zoneOfPhoto.take(4).distinct().size)
            assertEquals(1, zoneOfPhoto.drop(4).distinct().size)
            photos.forEach { assertTrue("texture ${it.texturePath}", File(it.texturePath).length() > 0) }
        }
        // Captured originals are removed once reconstructed
        assertEquals(0, File(context.cacheDir, "captures").listFiles()?.size ?: 0)
    }

    /** Photos of [room] as files in several formats, like a mixed gallery or Downloads folder. */
    private fun writePickedPhotos(room: SyntheticRoom, formats: List<Bitmap.CompressFormat>, seed: Long): List<Uri> {
        val dir = File(context.cacheDir, "picked").apply { mkdirs() }
        val shots = SyntheticCamera.walkAround(room, formats.size, seed)
        return formats.mapIndexed { i, format ->
            val image = SyntheticCamera.render(room, shots[i], width = 640, height = 480, seed = seed * 10 + i)
            val ext = when (format) {
                Bitmap.CompressFormat.PNG -> "png"
                Bitmap.CompressFormat.JPEG -> "jpg"
                else -> "webp"
            }
            val file = File(dir, "${room.name}_$i.$ext")
            val bmp = Bitmap.createBitmap(image.pixels, 0, image.width, image.width, image.height, Bitmap.Config.ARGB_8888)
            file.outputStream().use { assertTrue(bmp.compress(format, 92, it)) }
            bmp.recycle()
            Uri.fromFile(file)
        }
    }

    private fun pickerResult(uris: List<Uri>): Intent = Intent().apply {
        data = uris.first()
        clipData = ClipData.newRawUri(null, uris.first()).apply { uris.drop(1).forEach { addItem(ClipData.Item(it)) } }
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }

    /** Waits for the import started by a picker to finish and checks how many photos were stored. */
    private fun waitForImport(projectId: String, expectedPhotos: Int) {
        try {
            composeRule.waitUntil(180_000) {
                composeRule.onAllNodesWithTagSafe("batch_progress_overlay").isEmpty()
            }
        } catch (e: androidx.compose.ui.test.ComposeTimeoutException) {
            val stacks = Thread.getAllStackTraces().entries.joinToString("\n") { (t, st) ->
                "${t.name}:\n  " + st.take(12).joinToString("\n  ")
            }
            throw AssertionError("photo import did not finish; threads:\n$stacks", e)
        }
        composeRule.waitForIdle()
        val stored = runBlocking { AppDatabase.getInstance(context).scanDao().getPhotosForProject(projectId).size }
        if (stored != expectedPhotos) {
            val screen = composeRule.onRoot(useUnmergedTree = true).printToString().take(4000)
            throw AssertionError("expected $expectedPhotos stored photos but found $stored. Screen:\n$screen")
        }
    }

    @Test
    fun galleryAndFilePickersBuildAndExtendTheScene() {
        waitForTag("empty_new_project_button")
        composeRule.onNodeWithTag("empty_new_project_button").performClick()
        waitForTag("project_name_input")
        composeRule.onNodeWithTag("project_name_input").performTextReplacement("Piso importado")
        composeRule.onNodeWithTag("project_name_confirm_button").performClick()
        waitForTag("viewport_empty_upload_button")
        val projectId = runBlocking {
            AppDatabase.getInstance(context).scanDao().observeProjectsForOwner(LOCAL_OWNER_ID).first().single().id
        }

        // 1) System photo picker: launching it must not crash (it used to ask for more photos
        //    than MediaStore allows) and the selected photos become the first room
        composeRule.onNodeWithTag("viewport_empty_upload_button").performClick()
        waitForTag("photo_source_gallery_option")
        composeRule.onNodeWithTag("photo_source_gallery_option").performClick()
        composeRule.waitForIdle()
        val pick = shadowOf(composeRule.activity).nextStartedActivityForResult
        assertNotNull("the photo picker was not opened", pick)
        val living = writePickedPhotos(SampleHouse.living, List(5) { Bitmap.CompressFormat.JPEG }, seed = 301)
        shadowOf(composeRule.activity).receiveResult(pick.intent, Activity.RESULT_OK, pickerResult(living))
        waitForImport(projectId, 5)
        val zonesAfterGallery = runBlocking { AppDatabase.getInstance(context).scanDao().getZonesForProject(projectId) }
        assertEquals(1, zonesAfterGallery.size)

        // 2) File picker with PNG/WEBP/JPEG photos of another room: the scene grows with a new room
        waitForTag("dock_upload_photos_button")
        composeRule.onNodeWithTag("dock_upload_photos_button").performClick()
        waitForTag("photo_source_files_option")
        composeRule.onNodeWithTag("photo_source_files_option").performClick()
        composeRule.waitForIdle()
        val open = shadowOf(composeRule.activity).nextStartedActivityForResult
        assertNotNull("the file picker was not opened", open)
        assertEquals(Intent.ACTION_OPEN_DOCUMENT, open.intent.action)
        @Suppress("DEPRECATION")
        val webp = Bitmap.CompressFormat.WEBP
        val kitchen = writePickedPhotos(
            SampleHouse.kitchen,
            listOf(Bitmap.CompressFormat.PNG, webp, Bitmap.CompressFormat.JPEG, Bitmap.CompressFormat.PNG, webp),
            seed = 302
        )
        shadowOf(composeRule.activity).receiveResult(open.intent, Activity.RESULT_OK, pickerResult(kitchen))
        waitForImport(projectId, 10)

        runBlocking {
            val dao = AppDatabase.getInstance(context).scanDao()
            val zones = dao.getZonesForProject(projectId)
            val photos = dao.getPhotosForProject(projectId)
            assertEquals(10, photos.size)
            assertEquals("the second batch adds the kitchen as a new room", 2, zones.size)
            assertTrue("the first room is kept", zones.any { it.id == zonesAfterGallery.single().id })
            val byName = photos.groupBy { it.zoneId }.mapValues { (_, p) -> p.map { it.fileName.substringBefore('_') }.toSet() }
            assertTrue("each room holds the photos of one place: $byName", byName.values.all { it.size == 1 })
        }
    }
}

/** Screen components on their own, without the activity. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class UiComponentsTest {

    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun signInScreenWithoutGoogleOffersLocalMode() {
        var localChosen = false
        composeRule.setContent {
            Editor3DTheme {
                AuthScreen(onAuthSuccess = {}, onUseWithoutAccount = { localChosen = true }, googleSignInAvailable = false)
            }
        }
        composeRule.onNodeWithTag("google_sign_in_button").assertDoesNotExist()
        composeRule.onNodeWithTag("use_without_account_button").performClick()
        assertTrue(localChosen)
    }

    @Test
    fun captureBarOnlyAllowsANewRoomAfterAPhoto() {
        val clicks = mutableListOf<String>()
        composeRule.setContent {
            Editor3DTheme {
                CaptureSessionBar(
                    capturedCount = 3,
                    roomNumber = 2,
                    photosInCurrentRoom = 0,
                    busy = false,
                    onTakeAnother = { clicks += "another" },
                    onNextRoom = { clicks += "room" },
                    onReconstruct = { clicks += "reconstruct" },
                    onDiscard = { clicks += "discard" },
                )
            }
        }
        composeRule.onNodeWithTag("capture_next_room_button").assertIsNotEnabled()
        composeRule.onNodeWithTag("capture_reconstruct_button").assertIsEnabled().performClick()
        composeRule.onNodeWithTag("capture_another_button").performClick()
        composeRule.onNodeWithTag("capture_discard_button").performClick()
        assertEquals(listOf("reconstruct", "another", "discard"), clicks)
    }

    @Test
    fun busyCaptureBarCannotStartASecondReconstruction() {
        var reconstructions = 0
        composeRule.setContent {
            Editor3DTheme {
                CaptureSessionBar(
                    capturedCount = 5, roomNumber = 1, photosInCurrentRoom = 5, busy = true,
                    onTakeAnother = {}, onNextRoom = {}, onReconstruct = { reconstructions++ }, onDiscard = {},
                )
            }
        }
        composeRule.onNodeWithTag("capture_reconstruct_button").assertIsNotEnabled()
        assertEquals(0, reconstructions)
    }

    @Test
    fun photoSourceDialogOffersCameraGalleryAndFiles() {
        val picked = mutableListOf<String>()
        composeRule.setContent {
            Editor3DTheme {
                PhotoSourcePickerDialog(
                    onDismiss = {},
                    onPickFromGallery = { picked += "gallery" },
                    onPickFromFiles = { picked += "files" },
                    onTakePhoto = { picked += "camera" },
                )
            }
        }
        composeRule.onNodeWithTag("photo_source_camera_option").performClick()
        composeRule.onNodeWithText(context().getString(R.string.photo_picker_camera_title)).assertExists()
        assertEquals(listOf("camera"), picked)
    }

    private fun context(): Context = ApplicationProvider.getApplicationContext()
}
