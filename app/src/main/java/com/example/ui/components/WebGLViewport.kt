package com.example.ui.components

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.webkit.JavascriptInterface
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.annotation.RequiresApi
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream

private const val TAG = "WebGLViewport"
private const val VIRTUAL_HOST = "appassets.androidplatform.net"

/**
 * Drives the WebGL viewer from Compose. Every call that changes viewer state is remembered, so the
 * scene and settings can be replayed when the page (re)loads: on first start, after Android kills
 * the WebView renderer, or when the WebView is recreated.
 */
@Stable
class ViewportBridgeController {
    internal var webView: WebView? = null
    internal var isReady: Boolean = false
    private var lastSceneJson: String? = null
    private var lastPerfConfigJson: String? = null
    /** Latest script for each viewer setting (render mode, camera, layers...), in update order. */
    private val stickySettings = LinkedHashMap<String, String>()
    private val mainHandler = Handler(Looper.getMainLooper())

    internal fun markReady() {
        isReady = true
        lastPerfConfigJson?.let { evalJs(perfScript(it)) }
        lastSceneJson?.let { evalJs(sceneScript(it)) }
        stickySettings.values.forEach { evalJs(it) }
    }

    /** Called when the WebView goes away; state is kept for the next one. */
    internal fun detach(view: WebView) {
        if (webView === view) {
            webView = null
            isReady = false
        }
    }

    fun loadScene(sceneJson: String) {
        lastSceneJson = sceneJson
        if (isReady && webView != null) evalJs(sceneScript(sceneJson))
    }

    fun setPerformanceConfig(configJson: String) {
        lastPerfConfigJson = configJson
        if (isReady && webView != null) evalJs(perfScript(configJson))
    }

    fun setPaused(paused: Boolean) {
        sticky("paused", "window.EditorEngine && window.EditorEngine.setPaused($paused);")
    }

    fun optimizeNow() {
        evalJs("window.EditorEngine && window.EditorEngine.optimizeNow();")
    }

    fun setDecimation(percent: Int) {
        sticky("decimation", "window.EditorEngine && window.EditorEngine.setDecimation($percent);")
    }

    fun setRenderMode(mode: String) {
        val q = JSONObject.quote(mode)
        sticky("renderMode", "window.EditorEngine && window.EditorEngine.setRenderMode($q);")
    }

    fun setShowGrid(show: Boolean) {
        sticky("grid", "window.EditorEngine && window.EditorEngine.setShowGrid($show);")
    }

    fun setShowLabels(show: Boolean) {
        sticky("labels", "window.EditorEngine && window.EditorEngine.setShowLabels($show);")
    }

    fun setLayerVisibility(configJson: String) {
        val quoted = JSONObject.quote(configJson)
        sticky("layers", "window.EditorEngine && window.EditorEngine.setLayerVisibility($quoted);")
    }

    fun setReliefIntensity(intensity: Float) {
        val clamped = intensity.coerceIn(0f, 1f)
        sticky("relief", "window.EditorEngine && window.EditorEngine.setReliefIntensity($clamped);")
    }

    fun setCameraMode(mode: String) {
        val q = JSONObject.quote(mode)
        sticky("camera", "window.EditorEngine && window.EditorEngine.setCameraMode($q);")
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

    private fun sticky(key: String, script: String) {
        stickySettings.remove(key)
        stickySettings[key] = script
        if (isReady && webView != null) evalJs(script)
    }

    private fun sceneScript(json: String) =
        "window.EditorEngine && window.EditorEngine.loadScene(${JSONObject.quote(json)});"

    private fun perfScript(json: String) =
        "window.EditorEngine && window.EditorEngine.setPerformanceConfig(${JSONObject.quote(json)});"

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

/** How many times the viewer is rebuilt after Android kills its renderer before giving up. */
private const val MAX_RENDERER_RECOVERIES = 3

/**
 * Hardware-accelerated WebGL2 Android WebView hosting the modular 3D engine.
 * Serves local assets and private project texture files via a secure virtual HTTPS origin
 * so ES6 modules, IndexedDB, and WebGL textures work 100% offline with zero CORS issues.
 *
 * If the system kills the WebView renderer (low memory, GPU crash) the WebView is recreated and
 * the controller replays the scene; [onEngineError] reports problems the user should know about
 * ("NO_WEBGL2", "SHADER", "RENDER_PROCESS_GONE").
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
    onEngineError: (code: String, message: String) -> Unit = { _, _ -> },
) {
    val mainHandler = remember { Handler(Looper.getMainLooper()) }
    val currentOnTelemetry by rememberUpdatedState(onTelemetry)
    val currentOnSaveSnapshot by rememberUpdatedState(onSaveSnapshot)
    val currentOnOptimizeResult by rememberUpdatedState(onOptimizeResult)
    val currentOnZoneLabelClick by rememberUpdatedState(onZoneLabelClick)
    val currentOnNotePinClick by rememberUpdatedState(onNotePinClick)
    val currentOnEngineError by rememberUpdatedState(onEngineError)

    // Bumped to throw away a WebView whose renderer died and build a fresh one
    var webViewGeneration by remember { mutableIntStateOf(0) }
    var rendererRecoveries by remember { mutableIntStateOf(0) }

    DisposableEffect(controller) {
        onDispose {
            controller.webView?.let { controller.detach(it) }
        }
    }

    key(webViewGeneration) {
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
                    webViewClient = LocalAssetWebViewClient(
                        appContext = context.applicationContext,
                        onRendererGone = { deadView ->
                            mainHandler.post {
                                controller.detach(deadView)
                                if (rendererRecoveries < MAX_RENDERER_RECOVERIES) {
                                    rendererRecoveries++
                                    webViewGeneration++
                                } else {
                                    currentOnEngineError(
                                        "RENDER_PROCESS_GONE",
                                        "El visor 3D se cerró varias veces seguidas"
                                    )
                                }
                            }
                        }
                    )

                    val bridgeView = this
                    addJavascriptInterface(
                        object {
                            @JavascriptInterface
                            fun onEngineReady() {
                                mainHandler.post {
                                    // Ignore a late callback from a WebView that was replaced
                                    if (controller.webView === bridgeView) controller.markReady()
                                }
                            }

                            @JavascriptInterface
                            fun onEngineError(code: String, message: String) {
                                mainHandler.post { currentOnEngineError(code, message) }
                            }

                            @JavascriptInterface
                            fun onContextLost() {
                                Log.w(TAG, "WebGL context lost; waiting for restore")
                            }

                            @JavascriptInterface
                            fun onContextRestored() {
                                Log.i(TAG, "WebGL context restored; scene rebuilt")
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
                    controller.isReady = false
                    loadUrl("https://$VIRTUAL_HOST/assets/viewer/index.html")
                }
            },
            onRelease = { view ->
                controller.detach(view)
                view.evaluateJavascript("window.EditorEngine && window.EditorEngine.disposeAll();", null)
                view.removeJavascriptInterface("AndroidBridge")
                view.stopLoading()
                view.destroy()
            }
        )
    }
}

/**
 * Intercepts virtual origin requests to serve bundled ES6 viewer assets and app-private
 * compressed texture files safely (preventing path traversal outside filesDir).
 */
private class LocalAssetWebViewClient(
    private val appContext: Context,
    private val onRendererGone: (WebView) -> Unit,
) : WebViewClient() {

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

    /**
     * The renderer process died (killed for memory or crashed). Returning true keeps the app alive;
     * the dead WebView must not be used again, so the composable builds a new one.
     */
    @RequiresApi(Build.VERSION_CODES.O)
    override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
        Log.w(TAG, "WebView renderer gone (crash=${detail.didCrash()}); recreating the viewer")
        onRendererGone(view)
        return true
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
