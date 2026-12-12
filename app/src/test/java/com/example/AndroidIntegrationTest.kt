package com.example

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.graphics.Bitmap
import android.graphics.Color
import android.media.ExifInterface
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.example.data.ScanRepository
import com.example.data.db.AppDatabase
import com.example.data.db.LOCAL_OWNER_ID
import com.example.engine.PhotoDecoder
import com.example.engine.SampleHouse
import com.example.engine.SpatialPhotogrammetryEngine
import com.example.engine.SyntheticCamera
import com.example.engine.SyntheticRoom
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/**
 * Runs the Android side of the scan pipeline on a simulated device: real SQLite + Room, real
 * Skia image decoding/encoding (native graphics), EXIF handling, file storage and exports.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AndroidIntegrationTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        AppDatabase.closeForTests()
        // Robolectric's native graphics are not thread-safe; devices decode two photos at a time.
        SpatialPhotogrammetryEngine.parallelismOverride = 1
    }

    @After
    fun tearDown() {
        AppDatabase.closeForTests()
        SpatialPhotogrammetryEngine.parallelismOverride = null
    }

    private fun writeRoomPhotos(room: SyntheticRoom, count: Int, seed: Long, dir: File): List<Uri> {
        dir.mkdirs()
        return SyntheticCamera.walkAround(room, count, seed).mapIndexed { i, shot ->
            val img = SyntheticCamera.render(room, shot, width = 640, height = 480, seed = seed * 10 + i)
            val file = File(dir, "${room.name}_$i.jpg")
            PhotoDecoder.writeJpeg(img, file, 90)
            Uri.fromFile(file)
        }
    }

    @Test
    fun migrationFromVersion3KeepsProjects() {
        val dbFile = context.getDatabasePath("editor_3d_planos.db")
        dbFile.parentFile?.mkdirs()
        dbFile.delete()
        // Schema exactly as version 3 created it (scan_projects without ownerId)
        SQLiteDatabase.openOrCreateDatabase(dbFile, null).use { db ->
            db.execSQL("CREATE TABLE IF NOT EXISTS `scan_projects` (`id` TEXT NOT NULL, `name` TEXT NOT NULL, `createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, `thumbnailPath` TEXT, `photoCount` INTEGER NOT NULL, `zoneCount` INTEGER NOT NULL, `vertexCount` INTEGER NOT NULL, `triangleCount` INTEGER NOT NULL, `originalTriangleCount` INTEGER NOT NULL, `decimationPercent` INTEGER NOT NULL, `renderMode` TEXT NOT NULL, `showGrid` INTEGER NOT NULL, `cameraStateJson` TEXT NOT NULL, PRIMARY KEY(`id`))")
            db.execSQL("CREATE TABLE IF NOT EXISTS `spatial_zones` (`id` TEXT NOT NULL, `projectId` TEXT NOT NULL, `name` TEXT NOT NULL, `zoneType` TEXT NOT NULL, `floorLevel` INTEGER NOT NULL, `colorHex` TEXT NOT NULL, `originX` REAL NOT NULL, `originY` REAL NOT NULL, `originZ` REAL NOT NULL, `width` REAL NOT NULL, `height` REAL NOT NULL, `length` REAL NOT NULL, `headingDeg` REAL NOT NULL, `parentZoneId` TEXT, `connectionType` TEXT NOT NULL, `isVisible` INTEGER NOT NULL, `isIsolated` INTEGER NOT NULL, `floorMaterial` TEXT NOT NULL, `wallMaterial` TEXT NOT NULL, `ceilingMaterial` TEXT NOT NULL, `elementsJson` TEXT NOT NULL, `orderIndex` INTEGER NOT NULL, PRIMARY KEY(`id`), FOREIGN KEY(`projectId`) REFERENCES `scan_projects`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE )")
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_spatial_zones_projectId` ON `spatial_zones` (`projectId`)")
            db.execSQL("CREATE TABLE IF NOT EXISTS `project_photos` (`id` TEXT NOT NULL, `projectId` TEXT NOT NULL, `zoneId` TEXT NOT NULL, `fileName` TEXT NOT NULL, `texturePath` TEXT NOT NULL, `thumbPath` TEXT NOT NULL, `floorTexturePath` TEXT NOT NULL, `ceilingTexturePath` TEXT NOT NULL, `depthGridJson` TEXT NOT NULL, `horizonY` REAL NOT NULL, `floorSplitY` REAL NOT NULL, `ceilSplitY` REAL NOT NULL, `widthPx` INTEGER NOT NULL, `heightPx` INTEGER NOT NULL, `assignedSide` TEXT NOT NULL, `continuityScore` REAL NOT NULL, `sharpnessScore` REAL NOT NULL, `dominantHue` REAL NOT NULL, `edgeDensity` REAL NOT NULL, `vanishingX` REAL NOT NULL, `vanishingY` REAL NOT NULL, `featureVectorJson` TEXT NOT NULL, `meshSegmentIdsJson` TEXT NOT NULL, `aiZoneLabel` TEXT NOT NULL, `aiMaterialsSummary` TEXT NOT NULL, `aiSummary` TEXT NOT NULL, `hasDoorway` INTEGER NOT NULL, `hasWindow` INTEGER NOT NULL, `isBlurry` INTEGER NOT NULL, `sequenceIndex` INTEGER NOT NULL, `createdAt` INTEGER NOT NULL, PRIMARY KEY(`id`), FOREIGN KEY(`projectId`) REFERENCES `scan_projects`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE , FOREIGN KEY(`zoneId`) REFERENCES `spatial_zones`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE )")
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_project_photos_projectId` ON `project_photos` (`projectId`)")
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_project_photos_zoneId` ON `project_photos` (`zoneId`)")
            db.execSQL("CREATE TABLE IF NOT EXISTS `spatial_notes` (`id` TEXT NOT NULL, `projectId` TEXT NOT NULL, `zoneId` TEXT NOT NULL, `title` TEXT NOT NULL, `description` TEXT NOT NULL, `category` TEXT NOT NULL, `colorHex` TEXT NOT NULL, `posX` REAL NOT NULL, `posY` REAL NOT NULL, `posZ` REAL NOT NULL, `createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, PRIMARY KEY(`id`), FOREIGN KEY(`projectId`) REFERENCES `scan_projects`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE )")
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_spatial_notes_projectId` ON `spatial_notes` (`projectId`)")
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_spatial_notes_zoneId` ON `spatial_notes` (`zoneId`)")
            db.execSQL("CREATE TABLE IF NOT EXISTS room_master_table (id INTEGER PRIMARY KEY,identity_hash TEXT)")
            db.execSQL("INSERT OR REPLACE INTO room_master_table (id,identity_hash) VALUES(42, 'v3-schema')")
            db.execSQL("INSERT INTO scan_projects VALUES('old-1','Casa antigua',1,2,NULL,3,1,0,0,0,100,'SOLID',1,'{}')")
            db.execSQL("INSERT INTO spatial_zones VALUES('zone-1','old-1','Salón','HABITACION',0,'#06B6D4',0,0,0,4,2.8,5,0,NULL,'DETACHED',1,0,'a','b','c','[]',0)")
            db.version = 3
        }

        runBlocking {
            val dao = AppDatabase.getInstance(context).scanDao()
            val project = dao.getProjectById("old-1")
            assertNotNull("project survived the migration", project)
            assertEquals("Casa antigua", project!!.name)
            assertEquals("", project.ownerId)
            assertEquals(1, dao.getZonesForProject("old-1").size)
        }
    }

    @Test
    fun decoderAppliesExifRotationAndReadsCaptureDate() {
        val file = File(context.cacheDir, "rotated.jpg")
        // Landscape 400x200 pixels stored with "rotate 90°" EXIF, like a phone held upright
        val bmp = Bitmap.createBitmap(400, 200, Bitmap.Config.ARGB_8888)
        bmp.eraseColor(Color.rgb(200, 30, 30))
        file.outputStream().use { bmp.compress(Bitmap.CompressFormat.JPEG, 92, it) }
        ExifInterface(file.absolutePath).apply {
            setAttribute(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_ROTATE_90.toString())
            setAttribute(ExifInterface.TAG_DATETIME_ORIGINAL, "2025:06:01 10:20:30")
            saveAttributes()
        }

        val decoded = PhotoDecoder(context).decode(Uri.fromFile(file), maxDim = 1024)
        assertNotNull(decoded)
        decoded!!
        assertEquals("rotated to portrait", 200, decoded.image.width)
        assertEquals(400, decoded.image.height)
        assertNotNull("capture date read from EXIF", decoded.captureTimeMs)
        val px = decoded.image.pixels[decoded.image.pixels.size / 2]
        assertTrue("colour preserved", Color.red(px) > 150 && Color.green(px) < 90)

        // Downscaling keeps the aspect ratio and the max dimension
        val small = PhotoDecoder(context).decode(Uri.fromFile(file), maxDim = 100)!!
        assertTrue(small.image.width <= 100 && small.image.height <= 100)
        assertTrue(small.image.height > small.image.width)

        // Garbage and missing files are rejected without crashing
        val junk = File(context.cacheDir, "junk.jpg").apply { writeText("esto no es una imagen") }
        assertEquals(null, PhotoDecoder(context).decode(Uri.fromFile(junk), 512))
        assertEquals(null, PhotoDecoder(context).decode(Uri.fromFile(File(context.cacheDir, "missing.jpg")), 512))
    }

    @Test
    fun photosBecomeA3DModelStoredOnTheDevice() = runBlocking {
        val repo = ScanRepository(context, cloudSync = null, ownerId = LOCAL_OWNER_ID)
        assertTrue(!repo.isCloudEnabled)
        val project = repo.createProject("Casa de prueba")
        val dir = File(context.cacheDir, "shots")
        val living = writeRoomPhotos(SampleHouse.living, 5, 301, dir)
        val kitchen = writeRoomPhotos(SampleHouse.kitchen, 5, 302, dir)
        val junk = Uri.fromFile(File(dir, "roto.jpg").apply { writeText("x") })
        val tiny = File(dir, "mini.jpg").also { f ->
            val b = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888)
            f.outputStream().use { b.compress(Bitmap.CompressFormat.JPEG, 90, it) }
        }

        val progress = mutableListOf<String>()
        val result = repo.ingestPhotosToProject(
            project.id,
            living + listOf(junk) + kitchen + listOf(Uri.fromFile(tiny)),
            onProgress = { progress += it.stageTitle }
        )
        assertEquals(10, result.addedPhotos.size)
        assertEquals(2, result.skippedInvalidCount)
        assertEquals(2, result.createdZoneCount)
        assertTrue(progress.any { it.startsWith("3/3") })

        val dao = AppDatabase.getInstance(context).scanDao()
        val zones = dao.getZonesForProject(project.id)
        val photos = dao.getPhotosForProject(project.id)
        assertEquals(2, zones.size)
        assertEquals(10, photos.size)
        for (p in photos) {
            assertTrue("texture ${p.texturePath}", File(p.texturePath).length() > 0)
            assertTrue("thumb", File(p.thumbPath).length() > 0)
            assertTrue("floor tile", File(p.floorTexturePath).length() > 0)
            assertTrue("ceiling tile", File(p.ceilingTexturePath).length() > 0)
            assertTrue(p.featureVectorJson.startsWith("["))
            assertEquals(256, org.json.JSONArray(p.depthGridJson).length())
        }
        // Each room's photos end in its own zone
        val livingZone = photos.first { it.fileName.startsWith("salon") }.zoneId
        assertTrue(photos.filter { it.fileName.startsWith("salon") }.all { it.zoneId == livingZone })
        assertTrue(photos.filter { it.fileName.startsWith("cocina") }.all { it.zoneId != livingZone })

        val stored = dao.getProjectById(project.id)!!
        assertEquals(10, stored.photoCount)
        assertEquals(2, stored.zoneCount)
        assertEquals(LOCAL_OWNER_ID, stored.ownerId)
        assertEquals(1, repo.observeUserProjects().first().size)

        // Removing a photo regenerates its zone and deletes its files
        val victim = photos.first { it.zoneId == livingZone }
        repo.deletePhotoAndRegenerateZone(victim)
        assertEquals(9, dao.getPhotosForProject(project.id).size)
        assertTrue(!File(victim.texturePath).exists())
        assertEquals(2, dao.getZonesForProject(project.id).size)

        // Exports
        val jsonFile = File(context.cacheDir, "backup.json")
        repo.exportJson(project.id, Uri.fromFile(jsonFile))
        assertTrue(jsonFile.length() > 100)
        val glbFile = File(context.cacheDir, "model.glb")
        repo.exportGlb(project.id, Uri.fromFile(glbFile))
        val header = glbFile.readBytes().copyOfRange(0, 4).toString(Charsets.US_ASCII)
        assertEquals("glTF", header)

        // Import as a new project for the same owner
        val imported = repo.importJson(Uri.fromFile(jsonFile))
        assertTrue(imported.id != project.id)
        assertEquals(2, dao.getZonesForProject(imported.id).size)
        assertEquals(2, repo.observeUserProjects().first().size)

        // Deleting the project removes its rows
        repo.deleteProject(project.id)
        assertEquals(null, dao.getProjectById(project.id))
        assertEquals(0, dao.getPhotosForProject(project.id).size)
    }

    @Test
    fun projectsAreScopedPerOwner() = runBlocking {
        val local = ScanRepository(context, cloudSync = null, ownerId = LOCAL_OWNER_ID)
        val other = ScanRepository(context, cloudSync = null, ownerId = "account-123")
        local.createProject("Local")
        other.createProject("Cuenta")
        assertEquals(listOf("Local"), local.observeUserProjects().first().map { it.name })
        assertEquals(listOf("Cuenta"), other.observeUserProjects().first().map { it.name })
    }
}
