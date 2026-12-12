#!/usr/bin/env node
/*
 * Renders the app's WebGL2 viewer (app/src/main/assets/viewer) in headless Chromium with a fake
 * AndroidBridge and a scene produced by the real Android pipeline (ViewerFixtureTest), then checks
 * that it boots, draws geometry and textures, survives a WebGL context loss and handles every camera
 * mode. Screenshots go to app/build/viewer-check/.
 *
 * Usage (from the repository root):
 *   ./gradlew testDebugUnitTest --tests com.example.ViewerFixtureTest
 *   node tools/viewer-check/check-viewer.cjs
 * Needs the `playwright` npm package with a Chromium build.
 */
const fs = require("fs");
const path = require("path");
const { chromium } = require("playwright");

const ROOT = path.resolve(__dirname, "..", "..");
const VIEWER_DIR = path.join(ROOT, "app/src/main/assets/viewer");
const FIXTURE_DIR = path.join(ROOT, "app/build/viewer-fixture");
const OUT_DIR = path.join(ROOT, "app/build/viewer-check");
const HOST = "https://appassets.androidplatform.net";

const MIME = { ".html": "text/html", ".js": "application/javascript", ".jpg": "image/jpeg", ".png": "image/png", ".json": "application/json" };

function fail(msg) {
  console.error("FAIL: " + msg);
  process.exitCode = 1;
}

async function main() {
  const payloadPath = path.join(FIXTURE_DIR, "payload.json");
  if (!fs.existsSync(payloadPath)) throw new Error("Run ViewerFixtureTest first: " + payloadPath + " is missing");
  const payload = fs.readFileSync(payloadPath, "utf8");
  fs.mkdirSync(OUT_DIR, { recursive: true });

  const browser = await chromium.launch({ args: ["--enable-unsafe-swiftshader", "--ignore-gpu-blocklist"] });
  const page = await browser.newPage({ viewport: { width: 412, height: 860 }, deviceScaleFactor: 1 });
  const errors = [];
  const missing = [];
  page.on("pageerror", (e) => errors.push("pageerror: " + e.message));
  page.on("console", (m) => { if (m.type() === "error") errors.push("console: " + m.text()); });

  await page.route(HOST + "/**", async (route) => {
    const url = new URL(route.request().url());
    let file = null;
    if (url.pathname.startsWith("/assets/viewer/")) file = path.join(VIEWER_DIR, url.pathname.slice("/assets/viewer/".length));
    else if (url.pathname.startsWith("/files/")) file = path.join(FIXTURE_DIR, "files", decodeURIComponent(url.pathname.slice("/files/".length)));
    if (!file || !fs.existsSync(file)) {
      missing.push(url.pathname);
      return route.fulfill({ status: 404, body: "" });
    }
    route.fulfill({ status: 200, body: fs.readFileSync(file), headers: { "content-type": MIME[path.extname(file)] || "application/octet-stream", "access-control-allow-origin": "*" } });
  });

  // Fake of the @JavascriptInterface object WebGLViewport.kt registers as window.AndroidBridge
  await page.addInitScript(() => {
    window.__bridge = { ready: 0, telemetry: [], errors: [], snapshots: 0, contextLost: 0, contextRestored: 0 };
    window.AndroidBridge = {
      onEngineReady() { window.__bridge.ready++; },
      onTelemetryUpdate(json) { window.__bridge.telemetry.push(JSON.parse(json)); },
      onSaveSnapshot() { window.__bridge.snapshots++; },
      onOptimizeResult() {},
      onZoneLabelClick() {},
      onNotePinClick() {},
      onEngineError(code, message) { window.__bridge.errors.push(code + ": " + message); },
      onContextLost() { window.__bridge.contextLost++; },
      onContextRestored() { window.__bridge.contextRestored++; },
    };
  });

  await page.goto(HOST + "/assets/viewer/index.html");
  await page.waitForFunction(() => window.__bridge.ready > 0 && window.EditorEngine, null, { timeout: 15000 });
  const webgl2 = await page.evaluate(() => !!document.getElementById("glCanvas").getContext("webgl2"));
  if (!webgl2) throw new Error("This Chromium has no WebGL2; cannot check the viewer");

  await page.evaluate((p) => window.EditorEngine.loadScene(p), payload);
  // Let textures stream in
  await page.waitForTimeout(2500);

  const lastTelemetry = () => page.evaluate(() => window.__bridge.telemetry[window.__bridge.telemetry.length - 1] || {});

  // Pixel statistics are taken from the screenshot itself: reading back the WebGL canvas is not
  // reliable (preserveDrawingBuffer is off, as on the device).
  async function pixelStats(pngBuffer) {
    return page.evaluate(async (b64) => {
      const img = new Image();
      img.src = "data:image/png;base64," + b64;
      await img.decode();
      const tmp = document.createElement("canvas");
      tmp.width = 160; tmp.height = Math.round(160 * img.height / img.width);
      const ctx = tmp.getContext("2d");
      ctx.drawImage(img, 0, 0, tmp.width, tmp.height);
      const d = ctx.getImageData(0, 0, tmp.width, tmp.height).data;
      let lit = 0, colourful = 0;
      const grey = new Array(d.length / 4);
      for (let i = 0, k = 0; i < d.length; i += 4, k++) {
        const r = d[i], g = d[i + 1], b = d[i + 2];
        if (Math.abs(r - 9) + Math.abs(g - 9) + Math.abs(b - 11) > 24) lit++;
        if (Math.max(r, g, b) - Math.min(r, g, b) > 28) colourful++;
        grey[k] = (r + g + b) / 3;
      }
      const n = d.length / 4;
      return { lit: lit / n, colourful: colourful / n, grey };
    }, pngBuffer.toString("base64"));
  }

  function difference(a, b) {
    let sum = 0;
    for (let i = 0; i < a.grey.length; i++) sum += Math.abs(a.grey[i] - b.grey[i]);
    return sum / a.grey.length / 255;
  }

  async function shot(name) {
    await page.waitForTimeout(500);
    const file = path.join(OUT_DIR, name + ".png");
    const png = await page.screenshot({ path: file });
    const stats = await pixelStats(png);
    console.log(`${name}: ${(stats.lit * 100).toFixed(1)}% drawn, ${(stats.colourful * 100).toFixed(1)}% coloured -> ${path.relative(ROOT, file)}`);
    return stats;
  }

  const t = await lastTelemetry();
  console.log(`telemetry: triangles=${t.triangles} vertices=${t.vertices} drawCalls=${t.drawCalls} fps=${t.fps}`);
  if (!(t.triangles > 1000)) fail("scene has too few triangles: " + t.triangles);

  const orbit = await shot("1-orbit");
  if (orbit.lit < 0.12) fail("orbit view is almost empty");
  if (orbit.colourful < 0.03) fail("orbit view shows no photo textures");

  for (const mode of ["PLAN_2D", "FPS"]) {
    await page.evaluate((m) => window.EditorEngine.setCameraMode(m), mode);
    const s = await shot("2-" + mode.toLowerCase());
    if (s.lit < 0.12) fail(mode + " view is almost empty");
  }
  await page.evaluate(() => window.EditorEngine.setCameraMode("ORBIT"));

  for (const mode of ["SOLID", "WIREFRAME", "ZONE_MAP", "TEXTURED"]) {
    await page.evaluate((m) => window.EditorEngine.setRenderMode(m), mode);
    await page.waitForTimeout(150);
  }
  await page.evaluate(() => window.EditorEngine.setLayerVisibility(JSON.stringify({ ceiling: "HIDDEN", walls: "GHOST", floor: "SOLID", objects: "SOLID" })));
  await shot("3-ghost-walls");
  await page.evaluate(() => window.EditorEngine.setLayerVisibility(JSON.stringify({ ceiling: "GHOST", walls: "SOLID", floor: "SOLID", objects: "SOLID" })));
  await page.evaluate(() => window.EditorEngine.setDecimation(40));
  await page.evaluate(() => window.EditorEngine.optimizeNow && window.EditorEngine.optimizeNow());
  await page.evaluate(() => window.EditorEngine.setDecimation(100));

  // Reloading the same project (e.g. a note was edited) must not move the camera
  const beforeReload = await shot("4-before-reload");
  const p2 = JSON.parse(payload);
  p2.refitCamera = false;
  await page.evaluate((p) => window.EditorEngine.loadScene(p), JSON.stringify(p2));
  const afterReload = await shot("5-after-reload");
  const reloadDiff = difference(beforeReload, afterReload);
  console.log(`camera stability on reload: ${(reloadDiff * 100).toFixed(2)}% difference`);
  if (reloadDiff > 0.02) fail("reloading the scene moved the camera");

  // WebGL context loss (Android drops it when the app goes to background or the GPU resets)
  const lossSupported = await page.evaluate(() => {
    const gl = document.getElementById("glCanvas").getContext("webgl2");
    const ext = gl.getExtension("WEBGL_lose_context");
    if (!ext) return false;
    window.__loseExt = ext;
    ext.loseContext();
    return true;
  });
  if (lossSupported) {
    await page.waitForTimeout(500);
    const lostCount = await page.evaluate(() => window.__bridge.contextLost);
    if (lostCount !== 1) fail("the engine did not notice the context loss");
    // A scene update while the context is gone must be kept and shown after the restore
    await page.evaluate((p) => window.EditorEngine.loadScene(p), JSON.stringify(p2));
    await page.evaluate(() => window.__loseExt.restoreContext());
    await page.waitForTimeout(3000);
    const restoredCount = await page.evaluate(() => window.__bridge.contextRestored);
    if (restoredCount !== 1) fail("the engine did not rebuild after the context restore");
    const restored = await shot("6-after-context-restore");
    if (restored.lit < 0.12) fail("viewer stays blank after the WebGL context is restored");
    if (restored.colourful < 0.03) fail("textures are missing after the WebGL context is restored");
    const restoreDiff = difference(afterReload, restored);
    console.log(`after restore vs before loss: ${(restoreDiff * 100).toFixed(2)}% difference`);
    if (restoreDiff > 0.03) fail("the restored view differs from the view before the context loss");
  } else {
    console.log("WEBGL_lose_context not available: context-loss check skipped");
  }

  // Landscape: the whole house must still be framed
  await page.setViewportSize({ width: 900, height: 420 });
  const p3 = JSON.parse(payload);
  p3.refitCamera = true;
  await page.evaluate((p) => window.EditorEngine.loadScene(p), JSON.stringify(p3));
  const landscape = await shot("7-landscape");
  if (landscape.lit < 0.12) fail("landscape view is almost empty");

  await page.evaluate(() => window.EditorEngine.disposeAll());
  const bridgeErrors = await page.evaluate(() => window.__bridge.errors);
  if (bridgeErrors.length) fail("engine reported errors: " + bridgeErrors.join("; "));
  const realErrors = errors.filter((e) => !/WEBGL_lose_context|CONTEXT_LOST_WEBGL/i.test(e));
  if (realErrors.length) fail("page errors:\n  " + realErrors.join("\n  "));
  if (missing.length) fail("missing files: " + missing.join(", "));

  // Device without WebGL2: the viewer must explain it and tell the app, not throw
  const page2 = await browser.newPage({ viewport: { width: 412, height: 860 } });
  const errors2 = [];
  page2.on("pageerror", (e) => errors2.push(e.message));
  await page2.route(HOST + "/**", async (route) => {
    const url = new URL(route.request().url());
    const file = url.pathname.startsWith("/assets/viewer/") ? path.join(VIEWER_DIR, url.pathname.slice("/assets/viewer/".length)) : null;
    if (!file || !fs.existsSync(file)) return route.fulfill({ status: 404, body: "" });
    route.fulfill({ status: 200, body: fs.readFileSync(file), headers: { "content-type": MIME[path.extname(file)] || "application/octet-stream" } });
  });
  await page2.addInitScript(() => {
    const original = HTMLCanvasElement.prototype.getContext;
    HTMLCanvasElement.prototype.getContext = function (type, ...rest) {
      return type === "webgl2" ? null : original.call(this, type, ...rest);
    };
    window.__bridge = { ready: 0, errors: [] };
    window.AndroidBridge = {
      onEngineReady() { window.__bridge.ready++; },
      onEngineError(code) { window.__bridge.errors.push(code); },
      onTelemetryUpdate() {}, onSaveSnapshot() {}, onOptimizeResult() {}, onZoneLabelClick() {}, onNotePinClick() {},
    };
  });
  await page2.goto(HOST + "/assets/viewer/index.html");
  await page2.waitForTimeout(1500);
  await page2.evaluate((p) => window.EditorEngine && window.EditorEngine.loadScene(p), payload).catch((e) => errors2.push(String(e)));
  await page2.waitForTimeout(500);
  const noGl = await page2.evaluate(() => ({
    errors: window.__bridge.errors,
    notice: (document.getElementById("viewerNotice") || {}).textContent || "",
  }));
  await page2.screenshot({ path: path.join(OUT_DIR, "8-no-webgl2.png") });
  console.log(`no WebGL2: bridge errors=${JSON.stringify(noGl.errors)} notice="${noGl.notice.slice(0, 60)}..."`);
  if (!noGl.errors.includes("NO_WEBGL2")) fail("missing WebGL2 is not reported to the app");
  if (!noGl.notice) fail("missing WebGL2 is not explained on screen");
  if (errors2.length) fail("page errors without WebGL2:\n  " + errors2.join("\n  "));

  await browser.close();
  if (!process.exitCode) console.log("viewer check passed");
}

main().catch((e) => {
  console.error(e);
  process.exit(1);
});
