package com.example

import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.example.data.PerformancePreferences
import com.example.data.ScanRepository
import com.example.data.db.AppDatabase
import com.example.data.db.LOCAL_OWNER_ID
import com.example.engine.PhotoDecoder
import com.example.engine.SampleHouse
import com.example.engine.SpatialPhotogrammetryEngine
import com.example.engine.SyntheticCamera
import com.example.engine.SyntheticRoom
import com.example.ui.EditorViewModel
import com.example.ui.LayerVisibilityConfig
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/**
 * Produces a real scene (photos → engine → Room → the payload the app sends to the WebView) under
 * build/viewer-fixture, so tools/viewer-check can render it in Chromium exactly as the app would.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ViewerFixtureTest {

    @Test
    fun writeViewerFixture(): Unit = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        AppDatabase.closeForTests()
        SpatialPhotogrammetryEngine.parallelismOverride = 1
        try {
            val repo = ScanRepository(context, null, LOCAL_OWNER_ID)
            val project = repo.createProject("Casa visor")
            val shots = File(context.cacheDir, "fixture-shots").apply { mkdirs() }
            fun photos(room: SyntheticRoom, n: Int, seed: Long): List<Uri> {
                val list = if (room === SampleHouse.corridor) SyntheticCamera.corridorShots(room, n, seed)
                else SyntheticCamera.walkAround(room, n, seed)
                return list.mapIndexed { i, s ->
                    val f = File(shots, "${room.name}_$i.jpg")
                    PhotoDecoder.writeJpeg(SyntheticCamera.render(room, s, 800, 600, seed * 10 + i), f, 88)
                    Uri.fromFile(f)
                }
            }
            val uris = photos(SampleHouse.living, 6, 401) + photos(SampleHouse.corridor, 3, 402) +
                photos(SampleHouse.kitchen, 5, 403) + photos(SampleHouse.bedroom, 5, 404)
            val result = repo.ingestPhotosToProject(project.id, uris, onProgress = {})
            assertTrue(result.addedPhotos.size == uris.size)

            val dao = AppDatabase.getInstance(context).scanDao()
            val vm = EditorViewModel(repo, PerformancePreferences(context))
            val payload = vm.buildScenePayloadJson(
                project = dao.getProjectById(project.id)!!,
                zones = dao.getZonesForProject(project.id),
                photos = dao.getPhotosForProject(project.id),
                notes = emptyList(),
                showFloatingLabels = true,
                layerVisibility = LayerVisibilityConfig(),
                reliefIntensity = 0.72f,
                filesDirPath = context.filesDir.absolutePath,
                refitCamera = true
            )
            val out = File("build/viewer-fixture").apply { deleteRecursively(); mkdirs() }
            File(out, "payload.json").writeText(payload)
            context.filesDir.copyRecursively(File(out, "files"), overwrite = true)
            shots.copyRecursively(File(out, "inputs"), overwrite = true)

            // What the app's photo list shows for each photo (thumbnail, wall it became, detections),
            // for tools that present the scene outside the app.
            val filesRoot = context.filesDir.absolutePath.trimEnd('/') + "/"
            val meta = org.json.JSONArray()
            dao.getPhotosForProject(project.id).sortedBy { it.sequenceIndex }.forEach { p ->
                meta.put(
                    org.json.JSONObject()
                        .put("id", p.id)
                        .put("zoneId", p.zoneId)
                        .put("fileName", p.fileName)
                        .put("sequenceIndex", p.sequenceIndex)
                        .put("assignedSide", p.assignedSide)
                        .put("thumb", p.thumbPath.removePrefix(filesRoot))
                        .put("segments", org.json.JSONArray(p.meshSegmentIdsJson))
                        .put("hasDoorway", p.hasDoorway)
                        .put("hasWindow", p.hasWindow)
                        .put("isBlurry", p.isBlurry)
                        .put("summary", p.aiSummary)
                )
            }
            File(out, "photos.json").writeText(meta.toString(1))
        } finally {
            SpatialPhotogrammetryEngine.parallelismOverride = null
            AppDatabase.closeForTests()
        }
    }
}
