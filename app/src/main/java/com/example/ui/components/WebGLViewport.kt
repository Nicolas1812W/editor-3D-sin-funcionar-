package com.example.ui.components

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream

private const val TAG = "WebGLViewport"
private const val VIRTUAL_HOST = "appassets.androidplatform.net"

@Stable
class ViewportBridgeController {
    internal var webView: WebView? = null
    internal var isReady: Boolean = false
    private var pendingSceneJson: String? = null
    private var pendingPerfConfigJson: String? = null
    private var pendingLayerConfigJson: String? = null
    private val mainHandler = Handler(Looper.getMainLooper())

    internal fun markReady() {
        isReady = true
        pendingPerfConfigJson?.let { cfg ->
            pendingPerfConfigJson = null
            setPerformanceConfig(cfg)
        }
        pendingLayerConfigJson?.let { cfg ->
            pendingLayerConfigJson = null
            setLayerVisibility(cfg)
        }
        pendingSceneJson?.let { json ->
            pendingSceneJson = null
            loadScene(json)
        }
    }

    fun loadScene(sceneJson: String) {
        if (!isReady || webView == null) {
            pendingSceneJson = sceneJson
            return
        }
        val quoted = JSONObject.quote(sceneJson)
        evalJs("window.EditorEngine && window.EditorEngine.loadScene($quoted);")
    }

    fun setPerformanceConfig(configJson: String) {
        if (!isReady || webView == null) {
            pendingPerfConfigJson = configJson
            return
        }
        val quoted = JSONObject.quote(configJson)
        evalJs("window.EditorEngine && window.EditorEngine.setPerformanceConfig($quoted);")
    }

    fun setPaused(paused: Boolean) {
        evalJs("window.EditorEngine && window.EditorEngine.setPaused($paused);")
    }

    fun optimizeNow() {
        evalJs("window.EditorEngine && window.EditorEngine.optimizeNow();")
    }

    fun setDecimation(percent: Int) {
        evalJs("window.EditorEngine && window.EditorEngine.setDecimation($percent);")
    }

    fun setRenderMode(mode: String) {
        val q = JSONObject.quote(mode)
        evalJs("window.EditorEngine && window.EditorEngine.setRenderMode($q);")
    }

    fun setShowGrid(show: Boolean) {
        evalJs("window.EditorEngine && window.EditorEngine.setShowGrid($show);")
    }

    fun setShowLabels(show: Boolean) {
        evalJs("window.EditorEngine && window.EditorEngine.setShowLabels($show);")
    }

    fun setLayerVisibility(configJson: String) {
        if (!isReady || webView == null) {
            pendingLayerConfigJson = configJson
            return
        }
        val quoted = JSONObject.quote(configJson)
        evalJs("window.EditorEngine && window.EditorEngine.setLayerVisibility($quoted);")
    }

    fun setReliefIntensity(intensity: Float) {
        val clamped = intensity.coerceIn(0f, 1f)
        evalJs("window.EditorEngine && window.EditorEngine.setReliefIntensity($clamped);")
    }

    fun setCameraMode(mode: String) {
        val q = JSONObject.quote(mode)
        evalJs("window.EditorEngine && window.EditorEngine.setCameraMode($q);")
    }

    fun focusZone(zoneId: String) {
        val q = JSONObject.quote(zoneId)
        evalJs("window.EditorEngine && window.EditorEngine.focusZone($q);")
    }

    fun highlightPhotoSegments(zoneId: String, segmentIdsJson: String) {
        val qZone = JSONObject.quote(zoneId)
        val arrSafe = try {
            JSONArray(segmentIdsJson).toString()
        } catch (_: Exception) {
            "[]"
        }
        evalJs("window.EditorEngine && window.EditorEngine.highlightPhotoSegments($qZone, $arrSafe);")
    }

    fun clearHighlight() {
        evalJs("window.EditorEngine && window.EditorEngine.clearHighlight();")
    }

    fun saveAndCaptureThumbnail() {
        evalJs("window.EditorEngine && window.EditorEngine.saveAndCaptureThumbnail();")
    }

    fun disposeGpu() {
        evalJs("window.EditorEngine && window.EditorEngine.disposeAll();")
    }

    private fun evalJs(script: String) {
        mainHandler.post {
            webView?.evaluateJavascript(script, null)
        }
    }
}

@Composable
fun rememberViewportController(): ViewportBridgeController {
    return remember { ViewportBridgeController() }
}

/**
 * Hardware-accelerated WebGL2 Android WebView hosting the modular 3D engine.
 * Serves local assets and private project texture files via a secure virtual HTTPS origin
 * so ES6 modules, IndexedDB, and WebGL textures work 100% offline with zero CORS issues.
 */
@SuppressLint("SetJavaScriptEnabled")
@Composable
fun WebGLViewport(
    controller: ViewportBridgeController,
    onTelemetry: (String) -> Unit,
    onSaveSnapshot: (cameraJson: String, thumbDataUrl: String) -> Unit,
    onOptimizeResult: (String) -> Unit,
    onZoneLabelClick: (zoneId: String) -> Unit,
    onNotePinClick: (noteId: String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val mainHandler = remember { Handler(Looper.getMainLooper()) }
    val currentOnTelemetry by rememberUpdatedState(onTelemetry)
    val currentOnSaveSnapshot by rememberUpdatedState(onSaveSnapshot)
    val currentOnOptimizeResult by rememberUpdatedState(onOptimizeResult)
    val currentOnZoneLabelClick by rememberUpdatedState(onZoneLabelClick)
    val currentOnNotePinClick by rememberUpdatedState(onNotePinClick)

    DisposableEffect(controller) {
        onDispose {
            controller.disposeGpu()
            controller.webView?.apply {
                removeJavascriptInterface("AndroidBridge")
                stopLoading()
                destroy()
            }
            controller.webView = null
            controller.isReady = false
        }
    }

    AndroidView(
        modifier = modifier,
        factory = { context ->
            WebView(context).apply {
                layoutParams = ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
                setBackgroundColor(Color.parseColor("#09090B"))
                setLayerType(View.LAYER_TYPE_HARDWARE, null)

                settings.apply {
                    javaScriptEnabled = true
                    domStorageEnabled = true
                    databaseEnabled = true
                    allowFileAccess = false
                    allowContentAccess = false
                    cacheMode = WebSettings.LOAD_DEFAULT
                    useWideViewPort = true
                    loadWithOverviewMode = true
                    builtInZoomControls = false
                    displayZoomControls = false
                }

                webChromeClient = WebChromeClient()
                webViewClient = LocalAssetWebViewClient(context.applicationContext)

                addJavascriptInterface(
                    object {
                        @JavascriptInterface
                        fun onEngineReady() {
                            mainHandler.post { controller.markReady() }
                        }

                        @JavascriptInterface
                        fun onTelemetryUpdate(json: String) {
                            mainHandler.post { currentOnTelemetry(json) }
                        }

                        @JavascriptInterface
                        fun onSaveSnapshot(cameraJson: String, thumbDataUrl: String) {
                            mainHandler.post { currentOnSaveSnapshot(cameraJson, thumbDataUrl) }
                        }

                        @JavascriptInterface
                        fun onOptimizeResult(json: String) {
                            mainHandler.post { currentOnOptimizeResult(json) }
                        }

                        @JavascriptInterface
                        fun onZoneLabelClick(zoneId: String) {
                            mainHandler.post { currentOnZoneLabelClick(zoneId) }
                        }

                        @JavascriptInterface
                        fun onNotePinClick(noteId: String) {
                            mainHandler.post { currentOnNotePinClick(noteId) }
                        }
                    },
                    "AndroidBridge"
                )

                controller.webView = this
                loadUrl("https://$VIRTUAL_HOST/assets/viewer/index.html")
            }
        }
    )
}

/**
 * Intercepts virtual origin requests to serve bundled ES6 viewer assets and app-private
 * compressed texture files safely (preventing path traversal outside filesDir).
 */
private class LocalAssetWebViewClient(private val appContext: Context) : WebViewClient() {

    private val canonicalFilesRoot: File = appContext.filesDir.canonicalFile

    override fun shouldInterceptRequest(
        view: WebView,
        request: WebResourceRequest
    ): WebResourceResponse? {
        val uri = request.url ?: return null
        if (uri.host != VIRTUAL_HOST) return null
        val path = uri.path ?: return null

        return try {
            when {
                path.startsWith("/assets/") -> {
                    val assetPath = path.removePrefix("/assets/").trimStart('/')
                    val stream = appContext.assets.open(assetPath)
                    WebResourceResponse(mimeTypeFor(assetPath), "UTF-8", stream).apply {
                        responseHeaders = mapOf("Access-Control-Allow-Origin" to "*")
                    }
                }

                path.startsWith("/files/") -> {
                    val relPath = path.removePrefix("/files/").trimStart('/')
                    val target = File(canonicalFilesRoot, relPath).canonicalFile
                    if (!target.path.startsWith(canonicalFilesRoot.path) || !target.exists()) {
                        return WebResourceResponse("text/plain", "UTF-8", 404, "Not Found", emptyMap(), null)
                    }
                    WebResourceResponse(mimeTypeFor(target.name), null, FileInputStream(target)).apply {
                        responseHeaders = mapOf("Access-Control-Allow-Origin" to "*")
                    }
                }

                else -> null
            }
        } catch (e: Exception) {
            Log.w(TAG, "Asset intercept failed for $path", e)
            null
        }
    }

    private fun mimeTypeFor(path: String): String {
        return when {
            path.endsWith(".html", ignoreCase = true) -> "text/html"
            path.endsWith(".js", ignoreCase = true) || path.endsWith(".mjs", ignoreCase = true) -> "application/javascript"
            path.endsWith(".css", ignoreCase = true) -> "text/css"
            path.endsWith(".json", ignoreCase = true) -> "application/json"
            path.endsWith(".png", ignoreCase = true) -> "image/png"
            path.endsWith(".jpg", ignoreCase = true) || path.endsWith(".jpeg", ignoreCase = true) -> "image/jpeg"
            path.endsWith(".webp", ignoreCase = true) -> "image/webp"
            else -> "application/octet-stream"
        }
    }
}
