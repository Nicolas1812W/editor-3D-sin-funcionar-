package com.example.ui.screens

import android.content.Context
import android.net.Uri
import android.util.Log
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.MeetingRoom
import androidx.compose.material.icons.rounded.PhotoCamera
import androidx.compose.material.icons.rounded.ViewInAr
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import java.io.File

/**
 * Floating bar shown while the person is taking photos with the camera app. Shots accumulate so a
 * whole room (or house) can be captured first and reconstructed in a single batch, which gives the
 * scene assembler the full sequence to segment rooms correctly.
 */
@Composable
fun CaptureSessionBar(
    capturedCount: Int,
    roomNumber: Int,
    photosInCurrentRoom: Int,
    busy: Boolean,
    onTakeAnother: () -> Unit,
    onNextRoom: () -> Unit,
    onReconstruct: () -> Unit,
    onDiscard: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        shape = RoundedCornerShape(16.dp),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.55f)),
        shadowElevation = 6.dp,
        modifier = modifier
            .fillMaxWidth()
            .testTag("capture_session_bar")
    ) {
        Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    imageVector = Icons.Rounded.PhotoCamera,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(20.dp)
                )
                Text(
                    text = buildString {
                        append(if (capturedCount == 1) "1 foto lista" else "$capturedCount fotos listas")
                        append(" · Habitación ").append(roomNumber)
                        append(" (").append(photosInCurrentRoom).append(")")
                    },
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier
                        .padding(start = 8.dp)
                        .weight(1f)
                )
                IconButton(
                    onClick = onDiscard,
                    enabled = !busy,
                    modifier = Modifier.testTag("capture_discard_button")
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Close,
                        contentDescription = "Descartar fotos",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
            Text(
                text = "Fotografía cada pared en orden. Al pasar a otra estancia pulsa «Nueva habitación» para que no se mezclen.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Row(
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 8.dp)
            ) {
                OutlinedButton(
                    onClick = onTakeAnother,
                    enabled = !busy,
                    contentPadding = ButtonDefaults.ButtonWithIconContentPadding,
                    modifier = Modifier
                        .weight(1f)
                        .testTag("capture_another_button")
                ) {
                    Icon(Icons.Rounded.PhotoCamera, contentDescription = null, modifier = Modifier.size(18.dp))
                    Text("Otra foto", modifier = Modifier.padding(start = 6.dp), maxLines = 1)
                }
                OutlinedButton(
                    onClick = onNextRoom,
                    enabled = !busy && photosInCurrentRoom > 0,
                    contentPadding = ButtonDefaults.ButtonWithIconContentPadding,
                    modifier = Modifier
                        .weight(1f)
                        .testTag("capture_next_room_button")
                ) {
                    Icon(Icons.Rounded.MeetingRoom, contentDescription = null, modifier = Modifier.size(18.dp))
                    Text("Nueva habitación", modifier = Modifier.padding(start = 6.dp), maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 6.dp)
            ) {
                Button(
                    onClick = onReconstruct,
                    enabled = !busy && capturedCount > 0,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("capture_reconstruct_button")
                ) {
                    Icon(Icons.Rounded.ViewInAr, contentDescription = null, modifier = Modifier.size(18.dp))
                    Text("Reconstruir modelo 3D ($capturedCount fotos)", modifier = Modifier.padding(start = 6.dp))
                }
            }
        }
    }
}

/**
 * Files for in-app camera captures, stored in `cache/captures` and exposed through the app's
 * FileProvider (see res/xml/capture_paths.xml). They are deleted once reconstructed or discarded.
 */
object CameraCaptureFiles {
    private const val DIR = "captures"
    private const val STALE_AFTER_MS = 3L * 24 * 60 * 60 * 1000

    private fun authority(context: Context) = "${context.packageName}.fileprovider"

    private fun captureDir(context: Context): File = File(context.cacheDir, DIR)

    fun newCaptureUri(context: Context): Uri? = try {
        val dir = captureDir(context).apply { mkdirs() }
        val file = File(dir, "captura_${System.currentTimeMillis()}.jpg")
        FileProvider.getUriForFile(context, authority(context), file)
    } catch (e: Exception) {
        Log.w("CameraCapture", "Cannot create capture file", e)
        null
    }

    /** Maps one of our own FileProvider URIs back to its file; anything else returns null. */
    private fun fileFor(context: Context, uriString: String): File? {
        val uri = runCatching { Uri.parse(uriString) }.getOrNull() ?: return null
        if (uri.authority != authority(context)) return null
        val name = uri.lastPathSegment?.substringAfterLast('/') ?: return null
        if (name.isBlank() || name.contains("..")) return null
        return File(captureDir(context), name)
    }

    fun hasContent(context: Context, uriString: String): Boolean =
        (fileFor(context, uriString)?.length() ?: 0L) > 0L

    fun delete(context: Context, uriString: String) {
        fileFor(context, uriString)?.delete()
    }

    /** Removes leftovers from sessions that were never reconstructed (e.g. the app was killed). */
    fun deleteStale(context: Context, keep: List<String>) {
        val keepNames = keep.mapNotNull { fileFor(context, it)?.name }.toSet()
        val now = System.currentTimeMillis()
        captureDir(context).listFiles()?.forEach { file ->
            val empty = file.length() == 0L
            val old = now - file.lastModified() > STALE_AFTER_MS
            if (file.name !in keepNames && (empty || old)) file.delete()
        }
    }
}
