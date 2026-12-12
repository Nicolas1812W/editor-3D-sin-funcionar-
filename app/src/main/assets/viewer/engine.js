import {
  mat4Identity,
  mat4Perspective,
  mat4Ortho,
  mat4LookAt,
  mat4Multiply,
  extractFrustumPlanesFlat,
  isAabbInFrustumFlat,
  hexToRgbNormalized,
} from "./math3d.js";
import {
  buildDisplacedReliefPanelGrid,
  buildClosedBoxMesh,
  decimateMeshQEM,
} from "./qem_decimator.js";
import { saveSceneSnapshotToIndexedDB, loadSceneSnapshotFromIndexedDB } from "./indexeddb_cache.js";

/**
 * Hardware-accelerated Volumetric WebGL2 Architectural 3D Engine for Android.
 *
 * Key Architectural Guarantees:
 * - Solid closed volumetric geometry (0.18m thick double-sided walls, floor & ceiling slabs,
 *   recessed 3D doorway/window frames, and volumetric 3D interior objects) with gl.CULL_FACE
 *   and zero overlapping / zero Z-fighting across 360-degree camera rotation.
 * - Multi-photo wall bay mapping with rectified textures + 16x16 monocular depth relief meshes.
 * - Two-pass rendering: Pass 1 opaque solids -> Pass 2 offset wireframe -> Pass 3 Fresnel-lit
 *   translucent "Difuminado" (Ghost) layers for independent Techo / Muros / Suelo / Objetos control.
 * - 3 Camera Modes: ORBIT (Maqueta 3D), PLAN_2D (Orthographic Architectural Blueprint), FPS (Walk).
 * - Precision 30 / 60 / Adaptive FPS governor + real-time Auto-Optimizer.
 */

const canvas = document.getElementById("glCanvas");
const labelsLayer = document.getElementById("labelsLayer");
const gizmoCanvas = document.getElementById("gizmoCanvas");
const gizmoCtx = gizmoCanvas.getContext("2d");
const fpsControlsEl = document.getElementById("fpsControls");
const joystickBase = document.getElementById("joystickBase");
const joystickKnob = document.getElementById("joystickKnob");

const gl = canvas.getContext("webgl2", {
  antialias: true,
  alpha: false,
  powerPreference: "high-performance",
  preserveDrawingBuffer: false,
  desynchronized: true,
});

const VERT_SRC = `#version 300 es
precision highp float;
layout(location = 0) in vec3 aPosition;
layout(location = 1) in vec3 aNormal;
layout(location = 2) in vec2 aUv;

uniform mat4 uViewProj;
uniform mat4 uModel;

out vec3 vNormal;
out vec2 vUv;
out vec3 vWorldPos;

void main() {
  vec4 world = uModel * vec4(aPosition, 1.0);
  vWorldPos = world.xyz;
  vNormal = mat3(uModel) * aNormal;
  vUv = aUv;
  gl_Position = uViewProj * world;
}
`;

const FRAG_SRC = `#version 300 es
precision mediump float;

in vec3 vNormal;
in vec2 vUv;
in vec3 vWorldPos;

uniform sampler2D uTexture;
uniform int uHasTexture;
uniform int uRenderMode; // 0=TEXTURED, 1=SOLID, 2=WIREFRAME_FILL, 3=ZONE_MAP
uniform vec3 uZoneColor;
uniform vec3 uBaseColor;
uniform float uHighlight; // 0..1 amber highlight when inspecting photo segment
uniform float uAlpha;     // 1.0 = solid, ~0.22 = difuminado/ghost
uniform int uGhostMode;   // 0 = opaque, 1 = Fresnel translucent architectural ghost
uniform vec3 uEyePos;

out vec4 outColor;

void main() {
  vec3 N = normalize(vNormal);
  vec3 lightDir1 = vec3(0.439, 0.829, 0.341);
  vec3 lightDir2 = vec3(-0.598, 0.380, -0.706);

  float diff1 = max(dot(N, lightDir1), 0.0);
  float diff2 = max(dot(N, lightDir2), 0.0) * 0.45;
  float hemi = 0.40 + 0.22 * (N.y * 0.5 + 0.5);
  float light = clamp(hemi + diff1 * 0.62 + diff2, 0.24, 1.18);

  vec3 albedo;
  if (uRenderMode == 0) {
    albedo = (uHasTexture == 1) ? texture(uTexture, vUv).rgb : uBaseColor;
  } else if (uRenderMode == 1) {
    albedo = mix(vec3(0.76, 0.78, 0.82), uBaseColor, 0.22);
  } else if (uRenderMode == 2) {
    albedo = vec3(0.08, 0.11, 0.14);
  } else {
    albedo = mix(uZoneColor, uBaseColor, 0.18);
  }

  vec3 color = albedo * light;

  if (uRenderMode == 3) {
    float grid = step(0.96, fract(vWorldPos.x)) + step(0.96, fract(vWorldPos.z));
    color = mix(color, vec3(0.98), clamp(grid * 0.18, 0.0, 0.2));
  }

  if (uHighlight > 0.01) {
    color = mix(color, vec3(0.96, 0.62, 0.04), 0.52 * uHighlight);
  }

  if (uGhostMode == 1) {
    vec3 V = normalize(uEyePos - vWorldPos);
    float fresnel = pow(1.0 - abs(dot(N, V)), 1.9);
    vec3 ghostTint = vec3(0.36, 0.78, 0.92);
    color = mix(color, ghostTint, 0.30 + fresnel * 0.46);
    float alpha = clamp(uAlpha * (0.68 + fresnel * 1.45), 0.10, 0.56);
    outColor = vec4(color, alpha);
    return;
  }

  outColor = vec4(color, 1.0);
}
`;

const LINE_VERT_SRC = `#version 300 es
precision highp float;
layout(location = 0) in vec3 aPosition;
uniform mat4 uViewProj;
void main() {
  gl_Position = uViewProj * vec4(aPosition, 1.0);
}
`;

const LINE_FRAG_SRC = `#version 300 es
precision mediump float;
uniform vec4 uColor;
out vec4 outColor;
void main() {
  outColor = uColor;
}
`;

/** Tells the app the viewer cannot work (no WebGL2, shader failure...), so it can explain why. */
function reportEngineError(code, message) {
  console.warn("[engine] " + code + ": " + message);
  try {
    if (window.AndroidBridge && window.AndroidBridge.onEngineError) {
      window.AndroidBridge.onEngineError(String(code), String(message));
    }
  } catch (_) { /* bridge unavailable */ }
}

function showViewerNotice(text) {
  let el = document.getElementById("viewerNotice");
  if (!el) {
    el = document.createElement("div");
    el.id = "viewerNotice";
    el.style.cssText = "position:fixed;left:24px;right:24px;top:40%;padding:16px 18px;border-radius:14px;" +
      "background:rgba(24,24,27,0.94);border:1px solid #3F3F46;color:#E4E4E7;font-size:14px;line-height:1.4;" +
      "text-align:center;z-index:30;pointer-events:none;";
    document.body.appendChild(el);
  }
  el.textContent = text;
  el.style.display = text ? "block" : "none";
}

function compileShader(type, src) {
  const s = gl.createShader(type);
  if (!s) return null;
  gl.shaderSource(s, src);
  gl.compileShader(s);
  if (!gl.getShaderParameter(s, gl.COMPILE_STATUS) && !gl.isContextLost()) {
    reportEngineError("SHADER", gl.getShaderInfoLog(s) || "compile failed");
    gl.deleteShader(s);
    return null;
  }
  return s;
}

function createProgram(vsSrc, fsSrc) {
  const vs = compileShader(gl.VERTEX_SHADER, vsSrc);
  const fs = compileShader(gl.FRAGMENT_SHADER, fsSrc);
  if (!vs || !fs) return null;
  const prog = gl.createProgram();
  gl.attachShader(prog, vs);
  gl.attachShader(prog, fs);
  gl.linkProgram(prog);
  gl.deleteShader(vs);
  gl.deleteShader(fs);
  if (!gl.getProgramParameter(prog, gl.LINK_STATUS) && !gl.isContextLost()) {
    reportEngineError("SHADER", gl.getProgramInfoLog(prog) || "link failed");
    return null;
  }
  return prog;
}

let meshProgram = null;
let lineProgram = null;
let uMesh = null;
let uLine = null;
/** True between "webglcontextlost" and "webglcontextrestored": every GL object is invalid. */
let contextLost = false;

/** (Re)creates programs and uniform locations: at start-up and after a WebGL context restore. */
function initGlPrograms() {
  meshProgram = createProgram(VERT_SRC, FRAG_SRC);
  lineProgram = createProgram(LINE_VERT_SRC, LINE_FRAG_SRC);
  if (!meshProgram || !lineProgram) return false;
  uMesh = {
    uViewProj: gl.getUniformLocation(meshProgram, "uViewProj"),
    uModel: gl.getUniformLocation(meshProgram, "uModel"),
    uTexture: gl.getUniformLocation(meshProgram, "uTexture"),
    uHasTexture: gl.getUniformLocation(meshProgram, "uHasTexture"),
    uRenderMode: gl.getUniformLocation(meshProgram, "uRenderMode"),
    uZoneColor: gl.getUniformLocation(meshProgram, "uZoneColor"),
    uBaseColor: gl.getUniformLocation(meshProgram, "uBaseColor"),
    uHighlight: gl.getUniformLocation(meshProgram, "uHighlight"),
    uAlpha: gl.getUniformLocation(meshProgram, "uAlpha"),
    uGhostMode: gl.getUniformLocation(meshProgram, "uGhostMode"),
    uEyePos: gl.getUniformLocation(meshProgram, "uEyePos"),
  };
  uLine = {
    uViewProj: gl.getUniformLocation(lineProgram, "uViewProj"),
    uColor: gl.getUniformLocation(lineProgram, "uColor"),
  };
  return true;
}

const glReady = gl ? initGlPrograms() : false;
if (!gl) {
  showViewerNotice("Este dispositivo no admite WebGL2, necesario para el visor 3D. Tus proyectos y fotos siguen guardados; puedes exportarlos a GLB o JSON.");
  reportEngineError("NO_WEBGL2", "WebGL2 no disponible en este WebView");
} else if (!glReady) {
  showViewerNotice("No se pudo iniciar el visor 3D en este dispositivo.");
}

// Ground reference grid VAO (sits below floor slab at y = -0.155 to eliminate Z-fighting)
let gridVao = null;
let gridVbo = null;
let gridVertexCount = 0;

function initGridGeometry() {
  if (!gl || contextLost) return;
  const pts = [];
  const half = 28;
  for (let i = -half; i <= half; i++) {
    pts.push(i, -0.155, -half, i, -0.155, half);
    pts.push(-half, -0.155, i, half, -0.155, i);
  }
  gridVertexCount = pts.length / 3;
  gridVao = gl.createVertexArray();
  gl.bindVertexArray(gridVao);
  gridVbo = gl.createBuffer();
  gl.bindBuffer(gl.ARRAY_BUFFER, gridVbo);
  gl.bufferData(gl.ARRAY_BUFFER, new Float32Array(pts), gl.STATIC_DRAW);
  gl.enableVertexAttribArray(0);
  gl.vertexAttribPointer(0, 3, gl.FLOAT, false, 0, 0);
  gl.bindVertexArray(null);
}
initGridGeometry();

// Pre-allocated zero-GC math scratch buffers
const MAT_PROJ = new Float32Array(16);
const MAT_VIEW = new Float32Array(16);
const MAT_VIEW_PROJ = new Float32Array(16);
const MAT_IDENTITY = mat4Identity(new Float32Array(16));
const FRUSTUM_PLANES_24 = new Float32Array(24);
const EYE_VEC = [0, 0, 0];
const LOOK_VEC = [0, 0, 0];
const UP_VEC = [0, 1, 0];
const UP_PLAN_2D = [0, 0, -1];
const ORBIT_FOV_Y = 0.84;
const ORBIT_MAX_DISTANCE = 150;
const WIRE_QUEUE = [];
const GHOST_QUEUE = []; // Reused per-frame list of translucent panels [zr, panel, isHighlighted]

// Engine & Performance Optimizer State
const state = {
  projectId: null,
  rawZones: [],
  rawPhotos: [],
  rawNotes: [],
  labelItems: [],
  zoneRenderables: [],
  textureCache: new Map(),
  renderMode: "TEXTURED", // TEXTURED, SOLID, WIREFRAME, ZONE_MAP
  decimationPercent: 100,
  reliefIntensity: 0.72, // 0.0 .. 1.0 (scales max relief displacement up to 0.16m)
  showGrid: true,
  showFloatingLabels: true,
  highlightedSegments: new Set(),
  cameraMode: "ORBIT", // ORBIT | PLAN_2D | FPS
  layerVisibility: {
    ceiling: "GHOST", // SOLID | GHOST | HIDDEN
    walls: "SOLID",
    floor: "SOLID",
    objects: "SOLID",
  },
  pendingThumbnailCapture: false,
  autoCutaway: true, // ORBIT: walls facing the camera are drawn translucent
  orbit: {
    target: [0, 1.3, 0],
    yaw: 0.72,
    pitch: 0.48,
    distance: 11.5,
  },
  plan2d: {
    centerX: 0,
    centerZ: 0,
    zoom: 7.5,
  },
  fps: {
    pos: [0, 1.65, 2.2],
    yaw: 0.0,
    pitch: 0.0,
    moveX: 0,
    moveZ: 0,
  },
  perf: {
    fpsMode: "ADAPTIVE",
    autoOptimizerEnabled: true,
    manualResolutionScale: 1.0,
    dynamicResolutionScale: 1.0,
    idleThrottleEnabled: true,
    paused: false,
    dynamicQemCap: 100,
    lowFpsStreak: 0,
    highHeadroomStreak: 0,
    lastInteractionTime: performance.now(),
    lastOptimizerEvalTime: performance.now(),
    optimizerState: "ESTABLE",
    optimizerActionLabel: "Estable en objetivo",
  },
  metrics: {
    fps: 60,
    targetFps: 60,
    frameTimeMs: 16.6,
    effectiveScalePercent: 100,
    effectiveQemPercent: 100,
    optimizerState: "ESTABLE",
    optimizerActionLabel: "Estable en objetivo",
    vertices: 0,
    triangles: 0,
    originalTriangles: 0,
    drawCalls: 0,
    culledZones: 0,
    gpuMemoryKb: 0,
    orbitTargetX: 0,
    orbitTargetY: 1.6,
    orbitTargetZ: 0,
  },
};

function markUserActivity() {
  state.perf.lastInteractionTime = performance.now();
}

function getEffectiveResolutionScale() {
  if (!state.perf.autoOptimizerEnabled) return state.perf.manualResolutionScale;
  return Math.min(state.perf.manualResolutionScale, state.perf.dynamicResolutionScale);
}

function getEffectiveDecimationPercent() {
  if (!state.perf.autoOptimizerEnabled) return state.decimationPercent;
  return Math.max(15, Math.min(state.decimationPercent, state.perf.dynamicQemCap));
}

function disposePanelBuffers(panel) {
  if (!gl) return;
  if (panel.vao) gl.deleteVertexArray(panel.vao);
  if (panel.posBuf) gl.deleteBuffer(panel.posBuf);
  if (panel.normBuf) gl.deleteBuffer(panel.normBuf);
  if (panel.uvBuf) gl.deleteBuffer(panel.uvBuf);
  if (panel.idxBuf) gl.deleteBuffer(panel.idxBuf);
  if (panel.wireVao) gl.deleteVertexArray(panel.wireVao);
  if (panel.wireBuf) gl.deleteBuffer(panel.wireBuf);
}

function disposeAllGeometry() {
  for (const zr of state.zoneRenderables) {
    for (const p of zr.panels) disposePanelBuffers(p);
  }
  state.zoneRenderables = [];
}

function disposeUnusedTextures(activeUrls) {
  if (!gl) return 0;
  let freed = 0;
  for (const [url, tex] of state.textureCache.entries()) {
    if (!activeUrls.has(url)) {
      gl.deleteTexture(tex);
      state.textureCache.delete(url);
      freed++;
    }
  }
  return freed;
}

function getOrLoadTexture(url) {
  if (!gl || contextLost || !url) return null;
  if (state.textureCache.has(url)) return state.textureCache.get(url);

  const tex = gl.createTexture();
  gl.bindTexture(gl.TEXTURE_2D, tex);
  gl.texImage2D(gl.TEXTURE_2D, 0, gl.RGBA, 1, 1, 0, gl.RGBA, gl.UNSIGNED_BYTE, new Uint8Array([48, 52, 62, 255]));
  state.textureCache.set(url, tex);

  const img = new Image();
  img.crossOrigin = "anonymous";
  img.onload = () => {
    if (contextLost || state.textureCache.get(url) !== tex) return;
    gl.bindTexture(gl.TEXTURE_2D, tex);
    gl.texImage2D(gl.TEXTURE_2D, 0, gl.RGBA, gl.RGBA, gl.UNSIGNED_BYTE, img);
    gl.generateMipmap(gl.TEXTURE_2D);
    gl.texParameteri(gl.TEXTURE_2D, gl.TEXTURE_MIN_FILTER, gl.LINEAR_MIPMAP_LINEAR);
    gl.texParameteri(gl.TEXTURE_2D, gl.TEXTURE_MAG_FILTER, gl.LINEAR);
    gl.texParameteri(gl.TEXTURE_2D, gl.TEXTURE_WRAP_S, gl.CLAMP_TO_EDGE);
    gl.texParameteri(gl.TEXTURE_2D, gl.TEXTURE_WRAP_T, gl.CLAMP_TO_EDGE);
    markUserActivity();
  };
  img.onerror = () => {
    // Missing/corrupt texture: keep the neutral 1x1 placeholder instead of breaking the scene
    console.warn("[engine] texture failed: " + url);
  };
  img.src = url;
  return tex;
}

function uploadPanelToGpu(mesh, textureUrl, segmentIds, baseColor, layer) {
  const vao = gl.createVertexArray();
  gl.bindVertexArray(vao);

  const posBuf = gl.createBuffer();
  gl.bindBuffer(gl.ARRAY_BUFFER, posBuf);
  gl.bufferData(gl.ARRAY_BUFFER, mesh.positions, gl.STATIC_DRAW);
  gl.enableVertexAttribArray(0);
  gl.vertexAttribPointer(0, 3, gl.FLOAT, false, 0, 0);

  const normBuf = gl.createBuffer();
  gl.bindBuffer(gl.ARRAY_BUFFER, normBuf);
  gl.bufferData(gl.ARRAY_BUFFER, mesh.normals, gl.STATIC_DRAW);
  gl.enableVertexAttribArray(1);
  gl.vertexAttribPointer(1, 3, gl.FLOAT, false, 0, 0);

  const uvBuf = gl.createBuffer();
  gl.bindBuffer(gl.ARRAY_BUFFER, uvBuf);
  gl.bufferData(gl.ARRAY_BUFFER, mesh.uvs, gl.STATIC_DRAW);
  gl.enableVertexAttribArray(2);
  gl.vertexAttribPointer(2, 2, gl.FLOAT, false, 0, 0);

  const idxBuf = gl.createBuffer();
  gl.bindBuffer(gl.ELEMENT_ARRAY_BUFFER, idxBuf);
  gl.bufferData(gl.ELEMENT_ARRAY_BUFFER, mesh.indices, gl.STATIC_DRAW);
  gl.bindVertexArray(null);

  const lineCoords = new Float32Array(mesh.indices.length * 6);
  let ptr = 0;
  for (let i = 0; i < mesh.indices.length; i += 3) {
    const ia = mesh.indices[i] * 3;
    const ib = mesh.indices[i + 1] * 3;
    const ic = mesh.indices[i + 2] * 3;
    lineCoords[ptr++] = mesh.positions[ia];     lineCoords[ptr++] = mesh.positions[ia + 1]; lineCoords[ptr++] = mesh.positions[ia + 2];
    lineCoords[ptr++] = mesh.positions[ib];     lineCoords[ptr++] = mesh.positions[ib + 1]; lineCoords[ptr++] = mesh.positions[ib + 2];
    lineCoords[ptr++] = mesh.positions[ib];     lineCoords[ptr++] = mesh.positions[ib + 1]; lineCoords[ptr++] = mesh.positions[ib + 2];
    lineCoords[ptr++] = mesh.positions[ic];     lineCoords[ptr++] = mesh.positions[ic + 1]; lineCoords[ptr++] = mesh.positions[ic + 2];
    lineCoords[ptr++] = mesh.positions[ic];     lineCoords[ptr++] = mesh.positions[ic + 1]; lineCoords[ptr++] = mesh.positions[ic + 2];
    lineCoords[ptr++] = mesh.positions[ia];     lineCoords[ptr++] = mesh.positions[ia + 1]; lineCoords[ptr++] = mesh.positions[ia + 2];
  }

  const wireVao = gl.createVertexArray();
  gl.bindVertexArray(wireVao);
  const wireBuf = gl.createBuffer();
  gl.bindBuffer(gl.ARRAY_BUFFER, wireBuf);
  gl.bufferData(gl.ARRAY_BUFFER, lineCoords, gl.STATIC_DRAW);
  gl.enableVertexAttribArray(0);
  gl.vertexAttribPointer(0, 3, gl.FLOAT, false, 0, 0);
  gl.bindVertexArray(null);

  const gpuBytes =
    mesh.positions.byteLength +
    mesh.normals.byteLength +
    mesh.uvs.byteLength +
    mesh.indices.byteLength +
    lineCoords.byteLength;

  return {
    vao, posBuf, normBuf, uvBuf, idxBuf,
    indexCount: mesh.indices.length,
    wireVao, wireBuf,
    wireVertexCount: lineCoords.length / 3,
    textureUrl,
    texture: textureUrl ? getOrLoadTexture(textureUrl) : null,
    segmentIds,
    baseColor: new Float32Array(baseColor),
    layer, // "floor" | "walls" | "ceiling" | "objects"
    originalTriangles: Number.isFinite(mesh.originalTriangles) ? mesh.originalTriangles : mesh.indices.length / 3,
    reducedTriangles: Number.isFinite(mesh.reducedTriangles) ? mesh.reducedTriangles : mesh.indices.length / 3,
    vertexCount: Number.isFinite(mesh.vertexCount) ? mesh.vertexCount : mesh.positions.length / 3,
    gpuBytes,
    cutaway: null,
  };
}

/**
 * Rebuilds all spatial zones as closed volumetric architectural 3D meshes with:
 * - Solid floor slab & ceiling slab (with rectified floor/ceiling textures)
 * - 4 thick volumetric walls (0.18m thickness, outer architectural shell + top CAD cap)
 * - Multi-photo inner wall bays with rectified textures + 16x16 monocular depth relief
 * - 3D recessed door/window jamb frames & volumetric interior objects (furniture/counters/columns)
 */
function rebuildSceneGeometry() {
  if (!gl || !glReady || contextLost) return;
  disposeAllGeometry();

  const effectiveQem = getEffectiveDecimationPercent();
  const maxReliefMeters = 0.14 * Math.max(0.0, Math.min(1.0, state.reliefIntensity));
  const activeTexUrls = new Set();
  const photosByZone = new Map();

  for (const photo of state.rawPhotos) {
    if (!photosByZone.has(photo.zoneId)) photosByZone.set(photo.zoneId, []);
    photosByZone.get(photo.zoneId).push(photo);
    if (photo.textureUrl) activeTexUrls.add(photo.textureUrl);
    if (photo.floorTextureUrl) activeTexUrls.add(photo.floorTextureUrl);
    if (photo.ceilingTextureUrl) activeTexUrls.add(photo.ceilingTextureUrl);
  }
  disposeUnusedTextures(activeTexUrls);

  let totalVerts = 0;
  let totalTris = 0;
  let totalOrigTris = 0;
  let totalGpuBytes = activeTexUrls.size * 512 * 512 * 0.30;

  const WALL_T = 0.18;
  const FLOOR_T = 0.14;
  const CEIL_T = 0.12;
  const CEIL_GAP = 0.008; // Eliminates coplanar Z-fighting with wall top caps

  for (const zone of state.rawZones) {
    const zPhotos = photosByZone.get(zone.id) || [];
    const elements = Array.isArray(zone.elements) ? zone.elements : [];

    const hw = zone.width * 0.5;
    const hl = zone.length * 0.5;
    const h = zone.height;
    const rad = (zone.headingDeg || 0) * Math.PI / 180;
    const c = Math.cos(rad);
    const s = Math.sin(rad);

    const xform = (lx, ly, lz) => [
      zone.originX + lx * c + lz * s,
      zone.originY + ly,
      zone.originZ - lx * s + lz * c,
    ];
    const xformN = (nx, ny, nz) => [
      nx * c + nz * s,
      ny,
      -nx * s + nz * c,
    ];

    const panels = [];
    const pushPanel = (mesh, textureUrl, segIds, baseColor, layer) => {
      const gpuPanel = uploadPanelToGpu(mesh, textureUrl, segIds, baseColor, layer);
      panels.push(gpuPanel);
      totalVerts += gpuPanel.vertexCount;
      totalTris += gpuPanel.reducedTriangles;
      totalOrigTris += gpuPanel.originalTriangles;
      totalGpuBytes += gpuPanel.gpuBytes;
    };

    // Pick best rectified floor & ceiling texture URLs from zone photos
    const floorPhoto = zPhotos.find((p) => p.assignedSide === "SUELO") ||
      zPhotos.find((p) => p.floorTextureUrl) ||
      null;
    const floorTexUrl = floorPhoto ? (floorPhoto.floorTextureUrl || floorPhoto.textureUrl) : null;

    const ceilPhoto = zPhotos.find((p) => p.assignedSide === "TECHO") ||
      zPhotos.find((p) => p.ceilingTextureUrl) ||
      null;
    const ceilTexUrl = ceilPhoto ? (ceilPhoto.ceilingTextureUrl || ceilPhoto.textureUrl) : null;

    // 1. FLOOR LAYER: solid slab below y=0 + rectified floor top surface at y=0
    const floorBaseBox = buildClosedBoxMesh(
      0, -FLOOR_T * 0.5, 0,
      zone.width + WALL_T * 2, FLOOR_T, zone.length + WALL_T * 2,
      xform, xformN,
      1 // Omit top face because we put the textured floor surface right on y=0 (zero overlap!)
    );
    pushPanel(floorBaseBox, null, [`${zone.id}_floor`], [0.16, 0.18, 0.22], "floor");

    const floorTopGrid = buildDisplacedReliefPanelGrid(
      xform(-hw - WALL_T, 0, hl + WALL_T),
      xform(hw + WALL_T, 0, hl + WALL_T),
      xform(hw + WALL_T, 0, -hl - WALL_T),
      xform(-hw - WALL_T, 0, -hl - WALL_T),
      xformN(0, 1, 0),
      Math.max(2, Math.min(6, Math.round(zone.width))),
      Math.max(2, Math.min(6, Math.round(zone.length))),
      null,
      0.0,
      null
    );
    pushPanel(decimateMeshQEM(floorTopGrid, effectiveQem), floorTexUrl, [`${zone.id}_floor`], [0.24, 0.27, 0.32], "floor");

    // 2. WALLS LAYER: 4 thick volumetric walls with multi-photo relief inner bays + solid outer shell & top cap
    const wallSpecs = [
      {
        side: "FRONTAL",
        segName: "wall_front",
        len: zone.width,
        pLeftBot: [-hw, 0, -hl], pRightBot: [hw, 0, -hl], pRightTop: [hw, h, -hl], pLeftTop: [-hw, h, -hl],
        innerNormal: [0, 0, 1],
        // Outer shell box omits inward face (+Z bit = 4) so inner relief bays never Z-fight
        box: [0, h * 0.5, -hl - WALL_T * 0.5, zone.width + WALL_T * 2, h, WALL_T, 4],
      },
      {
        side: "TRASERA",
        segName: "wall_back",
        len: zone.width,
        pLeftBot: [hw, 0, hl], pRightBot: [-hw, 0, hl], pRightTop: [-hw, h, hl], pLeftTop: [hw, h, hl],
        innerNormal: [0, 0, -1],
        // Omit inward face (-Z bit = 8)
        box: [0, h * 0.5, hl + WALL_T * 0.5, zone.width + WALL_T * 2, h, WALL_T, 8],
      },
      {
        side: "IZQUIERDA",
        segName: "wall_left",
        len: zone.length,
        pLeftBot: [-hw, 0, hl], pRightBot: [-hw, 0, -hl], pRightTop: [-hw, h, -hl], pLeftTop: [-hw, h, hl],
        innerNormal: [1, 0, 0],
        // Omit inward face (+X bit = 16)
        box: [-hw - WALL_T * 0.5, h * 0.5, 0, WALL_T, h, zone.length, 16],
      },
      {
        side: "DERECHA",
        segName: "wall_right",
        len: zone.length,
        pLeftBot: [hw, 0, -hl], pRightBot: [hw, 0, hl], pRightTop: [hw, h, hl], pLeftTop: [hw, h, -hl],
        innerNormal: [-1, 0, 0],
        // Omit inward face (-X bit = 32)
        box: [hw + WALL_T * 0.5, h * 0.5, 0, WALL_T, h, zone.length, 32],
      },
    ];

    const lerp3 = (a, b, t) => [
      a[0] + (b[0] - a[0]) * t,
      a[1] + (b[1] - a[1]) * t,
      a[2] + (b[2] - a[2]) * t,
    ];

    for (let wi = 0; wi < wallSpecs.length; wi++) {
      const ws = wallSpecs[wi];
      const sidePhotos = zPhotos.filter((p) => p.assignedSide === ws.side);
      const wallOpenings = elements.filter(
        (el) => (el.kind === "DOOR" || el.kind === "WINDOW") && el.wallSide === ws.side
      );

      // Outer architectural wall shell + thick top cap (clean dark architectural plaster)
      const [bx, by, bz, bw, bh, bd, omitMask] = ws.box;
      const shellMesh = buildClosedBoxMesh(bx, by, bz, bw, bh, bd, xform, xformN, omitMask);
      pushPanel(shellMesh, null, [`${zone.id}_${ws.segName}`], [0.28, 0.31, 0.37], "walls");
      // Outward normal and a point of this wall in world space: ORBIT view ghosts the walls that
      // face the camera so the textured room interior stays visible (doll-house cut-away).
      const outN = xformN(-ws.innerNormal[0], 0, -ws.innerNormal[2]);
      const wallMid = lerp3(ws.pLeftBot, ws.pRightBot, 0.5);
      const wallPt = xform(wallMid[0], 0, wallMid[2]);
      panels[panels.length - 1].cutaway = [outN[0], outN[2], wallPt[0], wallPt[2]];

      // Inner textured surface split into up to 8 seamless consecutive bays (one per photo) — the
      // scan engine places openings with the same bay split (SceneAssembler.MAX_DISPLAYED_BAYS).
      const bayPhotos = sidePhotos.length > 0 ? sidePhotos.slice(0, 8) : [null];
      const bayCount = bayPhotos.length;
      const segU = Math.max(3, Math.min(10, Math.round((ws.len / bayCount) * 2.2)));
      const segV = Math.max(5, Math.min(10, Math.round(h * 2.4)));

      for (let bi = 0; bi < bayCount; bi++) {
        const photo = bayPhotos[bi];
        const t0 = bi / bayCount;
        const t1 = (bi + 1) / bayCount;

        const b0 = lerp3(ws.pLeftBot, ws.pRightBot, t0);
        const b1 = lerp3(ws.pLeftBot, ws.pRightBot, t1);
        const b2 = lerp3(ws.pLeftTop, ws.pRightTop, t1);
        const b3 = lerp3(ws.pLeftTop, ws.pRightTop, t0);

        const rawBay = buildDisplacedReliefPanelGrid(
          xform(...b0), xform(...b1), xform(...b2), xform(...b3),
          xformN(...ws.innerNormal),
          segU,
          segV,
          photo && Array.isArray(photo.depthGrid) ? photo.depthGrid : null,
          photo ? maxReliefMeters : 0.0,
          wallOpenings,
          [t0, t1]
        );
        const decimatedBay = decimateMeshQEM(rawBay, effectiveQem);
        const segIds = [`${zone.id}_${ws.segName}_bay_${bi}`, `${zone.id}_${ws.segName}`];
        const fallbackWallColor = [0.36, 0.39, 0.45];
        pushPanel(
          decimatedBay,
          photo ? photo.textureUrl : null,
          segIds,
          fallbackWallColor,
          "walls"
        );
      }

      // 3D Doorway & Window Jamb Frames on this wall (placed in "objects" layer for crisp CAD depth)
      for (let oi = 0; oi < wallOpenings.length; oi++) {
        const op = wallOpenings[oi];
        const u0 = Math.max(0.06, (op.uCenter || 0.5) - (op.uWidth || 0.22) * 0.5);
        const u1 = Math.min(0.94, (op.uCenter || 0.5) + (op.uWidth || 0.22) * 0.5);
        const v0 = (op.vBottom || 0.0) * h;
        const v1 = Math.min(h - 0.14, v0 + (op.vHeight || 0.72) * h);
        const frameT = 0.065;
        const frameD = 0.10;
        const frameColor = op.kind === "WINDOW" ? [0.22, 0.56, 0.76] : [0.34, 0.26, 0.20];

        const midU = (u0 + u1) * 0.5;
        const spanW = Math.max(0.5, (u1 - u0) * ws.len);
        const spanH = Math.max(0.6, v1 - v0);

        const placeFrameBox = (uCenter, yCenter, alongW, boxH, depthInward, colorRgb) => {
          const offsetAlong = (uCenter - 0.5) * ws.len;
          let fx = 0, fz = 0, fbw = alongW, fbd = depthInward;
          if (ws.side === "FRONTAL") {
            fx = offsetAlong; fz = -hl + depthInward * 0.35;
          } else if (ws.side === "TRASERA") {
            fx = -offsetAlong; fz = hl - depthInward * 0.35;
          } else if (ws.side === "IZQUIERDA") {
            fx = -hw + depthInward * 0.35; fz = -offsetAlong;
            fbw = depthInward; fbd = alongW;
          } else {
            fx = hw - depthInward * 0.35; fz = offsetAlong;
            fbw = depthInward; fbd = alongW;
          }
          const m = buildClosedBoxMesh(fx, yCenter, fz, fbw, boxH, fbd, xform, xformN, 0);
          pushPanel(m, null, [`${zone.id}_${ws.segName}`], colorRgb, "objects");
        };

        // Top lintel + Left jamb + Right jamb (+ bottom sill for windows)
        placeFrameBox(midU, v1 + frameT * 0.5, spanW + frameT * 2, frameT, frameD, frameColor);
        placeFrameBox(u0, v0 + spanH * 0.5, frameT, spanH, frameD, frameColor);
        placeFrameBox(u1, v0 + spanH * 0.5, frameT, spanH, frameD, frameColor);
        if (op.kind === "WINDOW") {
          placeFrameBox(midU, v0, spanW + frameT * 2, frameT, frameD * 1.15, frameColor);
        }
      }
    }

    // 3. CEILING LAYER: Always generated for enclosed rooms so user can switch Solid / Difuminado / Oculto live!
    if (zone.zoneType !== "EXTERIOR" && zone.zoneType !== "PATIO") {
      const ceilYBottom = h + CEIL_GAP;
      const ceilBox = buildClosedBoxMesh(
        0, ceilYBottom + CEIL_T * 0.5, 0,
        zone.width + WALL_T * 2, CEIL_T, zone.length + WALL_T * 2,
        xform, xformN,
        2 // Omit bottom face so textured ceiling interior plane sits cleanly at y = ceilYBottom
      );
      pushPanel(ceilBox, null, [`${zone.id}_ceiling`], [0.24, 0.27, 0.33], "ceiling");

      const ceilInner = buildDisplacedReliefPanelGrid(
        xform(-hw - WALL_T, ceilYBottom, -hl - WALL_T),
        xform(hw + WALL_T, ceilYBottom, -hl - WALL_T),
        xform(hw + WALL_T, ceilYBottom, hl + WALL_T),
        xform(-hw - WALL_T, ceilYBottom, hl + WALL_T),
        xformN(0, -1, 0),
        2, 2, null, 0.0, null
      );
      pushPanel(ceilInner, ceilTexUrl, [`${zone.id}_ceiling`], [0.30, 0.33, 0.39], "ceiling");
    }

    // 4. INTERIOR 3D OBJECTS LAYER (Furniture, Counters, Columns, Shelves)
    for (let ei = 0; ei < elements.length; ei++) {
      const el = elements[ei];
      if (el.kind === "DOOR" || el.kind === "WINDOW") continue;
      const ew = Math.max(0.24, Math.min(zone.width * 0.78, Number(el.w) || 0.8));
      const eh = Math.max(0.24, Math.min(h * 0.96, Number(el.h) || 0.8));
      const ed = Math.max(0.24, Math.min(zone.length * 0.78, Number(el.d) || 0.6));
      const ex = Number(el.x) || 0;
      const ey = Math.max(0.008, Number(el.y) || 0.008);
      const ez = Number(el.z) || 0;
      const objRgb = hexToRgbNormalized(el.colorHex || "#64748B");

      // Main 3D volume
      const bodyMesh = buildClosedBoxMesh(ex, ey + eh * 0.5, ez, ew, eh, ed, xform, xformN, 0);
      pushPanel(bodyMesh, null, [`${zone.id}_objects`], objRgb, "objects");

      // Crisp architectural tabletop / cap detail for counters & furniture (zero Z-fighting at +eh + 0.025)
      if ((el.kind === "COUNTER" || el.kind === "FURNITURE") && eh < h * 0.75) {
        const capH = 0.045;
        const capRgb = [
          Math.min(1.0, objRgb[0] * 1.18 + 0.06),
          Math.min(1.0, objRgb[1] * 1.18 + 0.06),
          Math.min(1.0, objRgb[2] * 1.18 + 0.06),
        ];
        const capMesh = buildClosedBoxMesh(
          ex, ey + eh + capH * 0.5 + 0.002, ez,
          ew + 0.03, capH, ed + 0.03,
          xform, xformN, 0
        );
        pushPanel(capMesh, null, [`${zone.id}_objects`], capRgb, "objects");
      }
    }

    // World AABB including outer walls + slabs
    const ow = hw + WALL_T;
    const ol = hl + WALL_T;
    const corners = [
      xform(-ow, -FLOOR_T, -ol), xform(ow, -FLOOR_T, -ol), xform(-ow, -FLOOR_T, ol), xform(ow, -FLOOR_T, ol),
      xform(-ow, h + CEIL_T + 0.05, -ol), xform(ow, h + CEIL_T + 0.05, -ol), xform(-ow, h + CEIL_T + 0.05, ol), xform(ow, h + CEIL_T + 0.05, ol),
    ];
    const minB = [Infinity, Infinity, Infinity];
    const maxB = [-Infinity, -Infinity, -Infinity];
    for (const pt of corners) {
      for (let k = 0; k < 3; k++) {
        if (pt[k] < minB[k]) minB[k] = pt[k];
        if (pt[k] > maxB[k]) maxB[k] = pt[k];
      }
    }

    state.zoneRenderables.push({
      zone,
      colorRgb: hexToRgbNormalized(zone.colorHex),
      panels,
      aabbMin: minB,
      aabbMax: maxB,
    });
  }

  state.metrics.vertices = totalVerts;
  state.metrics.triangles = totalTris;
  state.metrics.originalTriangles = totalOrigTris;
  state.metrics.effectiveQemPercent = effectiveQem;
  state.metrics.gpuMemoryKb = Math.round(totalGpuBytes / 1024);

  markUserActivity();
  notifyMetricsToAndroid();
}

function fitCameraToScene() {
  const visible = state.zoneRenderables.filter((z) => z.zone.isVisible);
  if (visible.length === 0) return;

  let minX = Infinity, minY = Infinity, minZ = Infinity;
  let maxX = -Infinity, maxY = -Infinity, maxZ = -Infinity;
  for (const zr of visible) {
    minX = Math.min(minX, zr.aabbMin[0]);
    minY = Math.min(minY, zr.aabbMin[1]);
    minZ = Math.min(minZ, zr.aabbMin[2]);
    maxX = Math.max(maxX, zr.aabbMax[0]);
    maxY = Math.max(maxY, zr.aabbMax[1]);
    maxZ = Math.max(maxZ, zr.aabbMax[2]);
  }
  const cx = (minX + maxX) * 0.5;
  const cy = (minY + maxY) * 0.5;
  const cz = (minZ + maxZ) * 0.5;
  const spanX = Math.max(3.5, maxX - minX);
  const spanZ = Math.max(3.5, maxZ - minZ);
  // Bounding sphere of the scene, framed with the narrowest field of view of the screen
  const radius = Math.max(2.5, Math.hypot(spanX, maxY - minY, spanZ) * 0.5);
  const aspect = Math.max(0.2, (canvas.clientWidth || 1) / Math.max(1, canvas.clientHeight || 1));
  const halfV = ORBIT_FOV_Y * 0.5;
  const halfH = Math.atan(Math.tan(halfV) * aspect);
  const halfFov = Math.min(halfV, halfH);

  state.orbit.target[0] = cx;
  state.orbit.target[1] = cy * 0.72;
  state.orbit.target[2] = cz;
  state.orbit.distance = Math.min(ORBIT_MAX_DISTANCE, Math.max(4.5, (radius / Math.sin(halfFov)) * 1.0));

  state.plan2d.centerX = cx;
  state.plan2d.centerZ = cz;
  // Orthographic half-height that fits both dimensions on screen
  state.plan2d.zoom = Math.max(3.5, Math.max(spanZ * 0.56, (spanX * 0.56) / aspect));

  state.fps.pos[0] = cx;
  state.fps.pos[1] = Math.max(1.65, minY + 1.65);
  state.fps.pos[2] = cz + Math.min(1.6, spanZ * 0.22);
  markUserActivity();
}

// ============================================================================
// Touch Input: Orbit 3D, Orthographic Plan 2D Pan/Zoom, FPS Virtual Joystick
// ============================================================================
const activePointers = new Map();
let lastPinchDist = 0;
let lastMidX = 0;
let lastMidY = 0;

canvas.addEventListener("pointerdown", (e) => {
  markUserActivity();
  canvas.setPointerCapture(e.pointerId);
  activePointers.set(e.pointerId, { x: e.clientX, y: e.clientY });
  if (activePointers.size === 2) {
    const pts = Array.from(activePointers.values());
    lastPinchDist = Math.hypot(pts[0].x - pts[1].x, pts[0].y - pts[1].y);
    lastMidX = (pts[0].x + pts[1].x) * 0.5;
    lastMidY = (pts[0].y + pts[1].y) * 0.5;
  }
});

canvas.addEventListener("pointermove", (e) => {
  if (!activePointers.has(e.pointerId)) return;
  markUserActivity();
  const prev = activePointers.get(e.pointerId);
  const dx = e.clientX - prev.x;
  const dy = e.clientY - prev.y;
  prev.x = e.clientX;
  prev.y = e.clientY;

  if (state.cameraMode === "FPS") {
    state.fps.yaw -= dx * 0.0055;
    state.fps.pitch = Math.max(-1.15, Math.min(1.15, state.fps.pitch - dy * 0.0045));
    return;
  }

  if (state.cameraMode === "PLAN_2D") {
    const cssH = Math.max(1, canvas.clientHeight);
    const unitsPerPx = (state.plan2d.zoom * 2.0) / cssH;
    if (activePointers.size === 1) {
      state.plan2d.centerX -= dx * unitsPerPx;
      state.plan2d.centerZ -= dy * unitsPerPx;
    } else if (activePointers.size === 2) {
      const pts = Array.from(activePointers.values());
      const dist = Math.hypot(pts[0].x - pts[1].x, pts[0].y - pts[1].y);
      const midX = (pts[0].x + pts[1].x) * 0.5;
      const midY = (pts[0].y + pts[1].y) * 0.5;
      if (lastPinchDist > 1) {
        const scale = lastPinchDist / Math.max(1, dist);
        state.plan2d.zoom = Math.max(2.0, Math.min(45.0, state.plan2d.zoom * scale));
      }
      state.plan2d.centerX -= (midX - lastMidX) * unitsPerPx;
      state.plan2d.centerZ -= (midY - lastMidY) * unitsPerPx;
      lastPinchDist = dist;
      lastMidX = midX;
      lastMidY = midY;
    }
    return;
  }

  // ORBIT (Maqueta 3D)
  if (activePointers.size === 1) {
    state.orbit.yaw -= dx * 0.007;
    state.orbit.pitch = Math.max(0.06, Math.min(1.48, state.orbit.pitch + dy * 0.006));
  } else if (activePointers.size === 2) {
    const pts = Array.from(activePointers.values());
    const dist = Math.hypot(pts[0].x - pts[1].x, pts[0].y - pts[1].y);
    const midX = (pts[0].x + pts[1].x) * 0.5;
    const midY = (pts[0].y + pts[1].y) * 0.5;

    if (lastPinchDist > 1) {
      const scale = lastPinchDist / Math.max(1, dist);
      state.orbit.distance = Math.max(2.2, Math.min(ORBIT_MAX_DISTANCE, state.orbit.distance * scale));
    }

    const panScale = state.orbit.distance * 0.0018;
    const panX = -(midX - lastMidX) * panScale;
    const panY = (midY - lastMidY) * panScale;

    const rightX = Math.cos(state.orbit.yaw);
    const rightZ = -Math.sin(state.orbit.yaw);
    state.orbit.target[0] += rightX * panX;
    state.orbit.target[2] += rightZ * panX;
    state.orbit.target[1] = Math.max(0.0, Math.min(16.0, state.orbit.target[1] + panY));

    lastPinchDist = dist;
    lastMidX = midX;
    lastMidY = midY;
  }
});

function removePointer(e) {
  markUserActivity();
  activePointers.delete(e.pointerId);
  if (activePointers.size < 2) lastPinchDist = 0;
}
canvas.addEventListener("pointerup", removePointer);
canvas.addEventListener("pointercancel", removePointer);

// Mouse wheel / trackpad zoom (tablets and Chromebooks with a mouse, desktop browsers)
canvas.addEventListener("wheel", (e) => {
  if (state.cameraMode === "FPS") return;
  e.preventDefault();
  markUserActivity();
  const factor = Math.exp(Math.max(-0.4, Math.min(0.4, e.deltaY * 0.0015)));
  if (state.cameraMode === "PLAN_2D") {
    state.plan2d.zoom = Math.max(2.0, Math.min(45.0, state.plan2d.zoom * factor));
  } else {
    state.orbit.distance = Math.max(2.2, Math.min(ORBIT_MAX_DISTANCE, state.orbit.distance * factor));
  }
}, { passive: false });

// Virtual Joystick for First-Person Simulator Mode
let joyPointerId = null;
const JOY_MAX_R = 36;

joystickBase.addEventListener("pointerdown", (e) => {
  e.stopPropagation();
  markUserActivity();
  joystickBase.setPointerCapture(e.pointerId);
  joyPointerId = e.pointerId;
  updateJoystick(e.clientX, e.clientY);
});

joystickBase.addEventListener("pointermove", (e) => {
  if (e.pointerId !== joyPointerId) return;
  e.stopPropagation();
  markUserActivity();
  updateJoystick(e.clientX, e.clientY);
});

function resetJoystick(e) {
  if (e.pointerId !== joyPointerId) return;
  joyPointerId = null;
  state.fps.moveX = 0;
  state.fps.moveZ = 0;
  joystickKnob.style.transform = "translate(0px, 0px)";
  markUserActivity();
}
joystickBase.addEventListener("pointerup", resetJoystick);
joystickBase.addEventListener("pointercancel", resetJoystick);

function updateJoystick(clientX, clientY) {
  const rect = joystickBase.getBoundingClientRect();
  const cx = rect.left + rect.width * 0.5;
  const cy = rect.top + rect.height * 0.5;
  let dx = clientX - cx;
  let dy = clientY - cy;
  const len = Math.hypot(dx, dy);
  if (len > JOY_MAX_R) {
    dx = (dx / len) * JOY_MAX_R;
    dy = (dy / len) * JOY_MAX_R;
  }
  joystickKnob.style.transform = `translate(${dx}px, ${dy}px)`;
  state.fps.moveX = dx / JOY_MAX_R;
  state.fps.moveZ = -dy / JOY_MAX_R;
}

// ============================================================================
// 3D Orientation Axis Gizmo (Dirty-Flag Optimized)
// ============================================================================
let lastGizmoSig = "";
const GIZMO_AXES = [
  { label: "X", vx: 1, vy: 0, vz: 0, color: "#EF4444", x: 0, y: 0, z: 0 },
  { label: "Y", vx: 0, vy: 1, vz: 0, color: "#22C55E", x: 0, y: 0, z: 0 },
  { label: "Z", vx: 0, vy: 0, vz: 1, color: "#3B82F6", x: 0, y: 0, z: 0 },
];

function drawAxisGizmoIfDirty(viewMatrix) {
  const sig = `${Math.round(viewMatrix[0] * 200)}_${Math.round(viewMatrix[1] * 200)}_${Math.round(viewMatrix[4] * 200)}_${Math.round(viewMatrix[5] * 200)}_${Math.round(viewMatrix[8] * 200)}_${Math.round(viewMatrix[9] * 200)}`;
  if (sig === lastGizmoSig) return;
  lastGizmoSig = sig;

  const ctx = gizmoCtx;
  const w = gizmoCanvas.width;
  const h = gizmoCanvas.height;
  ctx.clearRect(0, 0, w, h);

  const cx = w * 0.5;
  const cy = h * 0.5;
  const r = 46;

  ctx.beginPath();
  ctx.arc(cx, cy, 58, 0, Math.PI * 2);
  ctx.fillStyle = "rgba(18, 18, 21, 0.74)";
  ctx.fill();
  ctx.lineWidth = 2;
  ctx.strokeStyle = "#27272A";
  ctx.stroke();

  for (let i = 0; i < 3; i++) {
    const a = GIZMO_AXES[i];
    const px = viewMatrix[0] * a.vx + viewMatrix[4] * a.vy + viewMatrix[8] * a.vz;
    const py = viewMatrix[1] * a.vx + viewMatrix[5] * a.vy + viewMatrix[9] * a.vz;
    const pz = viewMatrix[2] * a.vx + viewMatrix[6] * a.vy + viewMatrix[10] * a.vz;
    a.x = cx + px * r;
    a.y = cy - py * r;
    a.z = pz;
  }

  const order = [GIZMO_AXES[0], GIZMO_AXES[1], GIZMO_AXES[2]];
  if (order[0].z > order[1].z) { const t = order[0]; order[0] = order[1]; order[1] = t; }
  if (order[1].z > order[2].z) { const t = order[1]; order[1] = order[2]; order[2] = t; }
  if (order[0].z > order[1].z) { const t = order[0]; order[0] = order[1]; order[1] = t; }

  ctx.font = "bold 14px monospace";
  ctx.textAlign = "center";
  ctx.textBaseline = "middle";
  ctx.lineWidth = 3.2;

  for (let i = 0; i < 3; i++) {
    const ax = order[i];
    ctx.beginPath();
    ctx.moveTo(cx, cy);
    ctx.lineTo(ax.x, ax.y);
    ctx.strokeStyle = ax.color;
    ctx.stroke();

    ctx.beginPath();
    ctx.arc(ax.x, ax.y, 12, 0, Math.PI * 2);
    ctx.fillStyle = ax.color;
    ctx.fill();

    ctx.fillStyle = "#09090B";
    ctx.fillText(ax.label, ax.x, ax.y + 0.5);
  }
}

// ============================================================================
// Floating 3D Labels (Zones + Spatial Notes)
// ============================================================================
const ZONE_TYPE_SHORT = {
  HABITACION: "HAB", PASILLO: "PAS", BIFURCACION: "BIF", PISO: "PISO",
  EXTERIOR: "EXT", SALA: "SALA", COCINA: "COC", BANO: "BAÑO",
  OFICINA: "OFI", ESCALERA: "ESC", GARAJE: "GAR", PATIO: "PAT", OBJETO: "OBJ",
};

const NOTE_CAT_SHORT = {
  LUGAR: "LUGAR", ACCESO: "ACCESO", MEDIDA: "MEDIDA", OBJETO: "OBJETO", AVISO: "AVISO",
};

function sanitizeHexColor(hex, fallback) {
  if (typeof hex === "string" && /^#[0-9a-fA-F]{3,8}$/.test(hex.trim())) return hex.trim();
  return fallback;
}

function rebuildFloatingLabelElements() {
  if (!labelsLayer) return;
  labelsLayer.replaceChildren();
  state.labelItems = [];

  const visibleZoneIds = new Set();

  for (const zone of state.rawZones) {
    if (!zone.isVisible) continue;
    visibleZoneIds.add(zone.id);
    const color = sanitizeHexColor(zone.colorHex, "#06B6D4");
    const btn = document.createElement("button");
    btn.type = "button";
    btn.className = "floating-pin pin-zone";
    btn.style.borderColor = `${color}88`;
    btn.style.display = "none";

    const dot = document.createElement("span");
    dot.className = "pin-dot";
    dot.style.backgroundColor = color;

    const title = document.createElement("span");
    title.className = "pin-title";
    title.textContent = zone.name || "Zona";

    const tag = document.createElement("span");
    tag.className = "pin-tag";
    const dimsTxt = `${Number(zone.width || 4).toFixed(1)}×${Number(zone.length || 5).toFixed(1)}m`;
    tag.textContent = `${ZONE_TYPE_SHORT[zone.zoneType] || "ZONA"} ${dimsTxt}`;

    btn.appendChild(dot);
    btn.appendChild(title);
    btn.appendChild(tag);

    btn.addEventListener("pointerdown", (e) => e.stopPropagation());
    btn.addEventListener("click", (e) => {
      e.stopPropagation();
      markUserActivity();
      if (window.AndroidBridge && window.AndroidBridge.onZoneLabelClick) {
        window.AndroidBridge.onZoneLabelClick(String(zone.id));
      }
    });

    labelsLayer.appendChild(btn);
    state.labelItems.push({
      el: btn,
      wx: Number(zone.originX) || 0,
      wy: (Number(zone.originY) || 0) + (Number(zone.height) || 2.8) + 0.38,
      wz: Number(zone.originZ) || 0,
      zoneId: String(zone.id),
      visible: false,
      lastTx: "",
    });
  }

  for (const note of state.rawNotes) {
    if (note.zoneId && !visibleZoneIds.has(note.zoneId)) continue;
    const color = sanitizeHexColor(note.colorHex, "#F59E0B");
    const btn = document.createElement("button");
    btn.type = "button";
    btn.className = "floating-pin pin-note";
    btn.style.borderColor = color;
    btn.style.display = "none";

    const dot = document.createElement("span");
    dot.className = "pin-dot";
    dot.style.backgroundColor = color;

    const title = document.createElement("span");
    title.className = "pin-title";
    title.textContent = note.title || "Nota 3D";

    const tag = document.createElement("span");
    tag.className = "pin-tag";
    tag.style.color = color;
    tag.textContent = NOTE_CAT_SHORT[note.category] || "NOTA";

    btn.appendChild(dot);
    btn.appendChild(title);
    btn.appendChild(tag);

    btn.addEventListener("pointerdown", (e) => e.stopPropagation());
    btn.addEventListener("click", (e) => {
      e.stopPropagation();
      markUserActivity();
      if (window.AndroidBridge && window.AndroidBridge.onNotePinClick) {
        window.AndroidBridge.onNotePinClick(String(note.id));
      }
    });

    labelsLayer.appendChild(btn);
    state.labelItems.push({
      el: btn,
      wx: Number(note.posX) || 0,
      wy: Number(note.posY) || 1.8,
      wz: Number(note.posZ) || 0,
      zoneId: note.zoneId ? String(note.zoneId) : null,
      visible: false,
      lastTx: "",
    });
  }
}

function updateFloatingLabelsProjection() {
  if (!labelsLayer) return;
  if (!state.showFloatingLabels || state.labelItems.length === 0) {
    if (labelsLayer.style.display !== "none") labelsLayer.style.display = "none";
    return;
  }
  if (labelsLayer.style.display !== "block") labelsLayer.style.display = "block";

  const cssW = canvas.clientWidth;
  const cssH = canvas.clientHeight;
  if (cssW <= 0 || cssH <= 0) return;

  // Walking (FPS): labels are not occluded by walls, so only show the room the camera is in and
  // anything close by — otherwise every room of the house floats in front of the current wall.
  const fpsMode = state.cameraMode === "FPS";
  let fpsZoneId = null;
  if (fpsMode) {
    for (const zr of state.zoneRenderables) {
      if (zr.zone.isVisible &&
        EYE_VEC[0] >= zr.aabbMin[0] && EYE_VEC[0] <= zr.aabbMax[0] &&
        EYE_VEC[2] >= zr.aabbMin[2] && EYE_VEC[2] <= zr.aabbMax[2]) {
        fpsZoneId = String(zr.zone.id);
        break;
      }
    }
  }

  const m = MAT_VIEW_PROJ;
  for (let i = 0; i < state.labelItems.length; i++) {
    const item = state.labelItems[i];
    const wx = item.wx;
    const wy = item.wy;
    const wz = item.wz;

    if (fpsMode && item.zoneId !== fpsZoneId && Math.hypot(wx - EYE_VEC[0], wz - EYE_VEC[2]) > 3.0) {
      if (item.visible) { item.el.style.display = "none"; item.visible = false; }
      continue;
    }

    const cx = m[0] * wx + m[4] * wy + m[8] * wz + m[12];
    const cy = m[1] * wx + m[5] * wy + m[9] * wz + m[13];
    const cz = m[2] * wx + m[6] * wy + m[10] * wz + m[14];
    const cw = m[3] * wx + m[7] * wy + m[11] * wz + m[15];

    if (cw <= 0.05) {
      if (item.visible) { item.el.style.display = "none"; item.visible = false; }
      continue;
    }

    const invW = 1.0 / cw;
    const ndcX = cx * invW;
    const ndcY = cy * invW;
    const ndcZ = cz * invW;

    if (ndcZ < -1.0 || ndcZ > 1.0 || ndcX < -1.15 || ndcX > 1.15 || ndcY < -1.15 || ndcY > 1.15) {
      if (item.visible) { item.el.style.display = "none"; item.visible = false; }
      continue;
    }

    const sx = Math.round((ndcX * 0.5 + 0.5) * cssW);
    const sy = Math.round((-ndcY * 0.5 + 0.5) * cssH);
    const tx = `translate3d(${sx}px, ${sy}px, 0) translate(-50%, -100%)`;

    if (!item.visible) {
      item.el.style.display = "inline-flex";
      item.visible = true;
    }
    if (item.lastTx !== tx) {
      item.el.style.transform = tx;
      item.el.style.zIndex = String(Math.max(1, Math.min(999, Math.round((1.0 - ndcZ) * 500))));
      item.lastTx = tx;
    }
  }
}

// ============================================================================
// Frame Pacing Governor (30 / 60 / Adaptive FPS) + Real-Time Auto-Optimizer
// ============================================================================
let lastRenderTime = performance.now();
let fpsFrames = 0;
let fpsAccumSec = 0;
let workAccumMs = 0;
let lastTelemetryTime = 0;
let lastResizeScale = -1;

function computeActiveTargetFps(now) {
  const perf = state.perf;
  const isWalking = state.cameraMode === "FPS" && (Math.abs(state.fps.moveX) > 0.02 || Math.abs(state.fps.moveZ) > 0.02);
  const isTouching = activePointers.size > 0 || joyPointerId !== null || isWalking;
  if (isTouching) perf.lastInteractionTime = now;

  const idleMs = now - perf.lastInteractionTime;

  if (perf.fpsMode === "FPS_30") {
    if (perf.idleThrottleEnabled && idleMs > 2800) return { target: 15, nominal: 30, idleThrottled: true };
    return { target: 30, nominal: 30, idleThrottled: false };
  }
  if (perf.fpsMode === "FPS_60") {
    if (perf.idleThrottleEnabled && idleMs > 3200) return { target: 20, nominal: 60, idleThrottled: true };
    return { target: 60, nominal: 60, idleThrottled: false };
  }
  if (isTouching || idleMs < 1800) return { target: 60, nominal: 60, idleThrottled: false };
  if (perf.idleThrottleEnabled && idleMs > 4000) return { target: 15, nominal: 30, idleThrottled: true };
  return { target: 30, nominal: 30, idleThrottled: false };
}

function evaluateAutoOptimizer(now, measuredFps, avgWorkMs, targetInfo) {
  const perf = state.perf;
  if (targetInfo.idleThrottled) {
    perf.optimizerState = "AHORRO_REPOSO";
    perf.optimizerActionLabel = "Ahorro en reposo (" + targetInfo.target + " FPS)";
    return;
  }
  if (!perf.autoOptimizerEnabled) {
    perf.optimizerState = "ESTABLE";
    perf.optimizerActionLabel = "Control manual (" + Math.round(perf.manualResolutionScale * 100) + "% res)";
    return;
  }
  if (now - perf.lastOptimizerEvalTime < 850) return;
  perf.lastOptimizerEvalTime = now;

  const nominal = targetInfo.nominal;
  const frameBudgetMs = 1000 / nominal;
  const underTarget = measuredFps < nominal * 0.86 || avgWorkMs > frameBudgetMs * 0.88;
  const comfortable = measuredFps >= nominal * 0.95 && avgWorkMs < frameBudgetMs * 0.62;

  if (underTarget && state.zoneRenderables.length > 0) {
    perf.lowFpsStreak++;
    perf.highHeadroomStreak = 0;
    if (perf.lowFpsStreak >= 2) {
      perf.lowFpsStreak = 0;
      if (perf.dynamicResolutionScale > 0.65) {
        perf.dynamicResolutionScale = Math.max(0.65, Number((perf.dynamicResolutionScale - 0.10).toFixed(2)));
        perf.optimizerState = "OPTIMIZANDO";
        perf.optimizerActionLabel = `Resolución al ${Math.round(getEffectiveResolutionScale() * 100)}% para sostener ${nominal} FPS`;
      } else if (state.metrics.triangles > 3800 && perf.dynamicQemCap > 40) {
        perf.dynamicQemCap = Math.max(40, perf.dynamicQemCap - 15);
        perf.optimizerState = "OPTIMIZANDO";
        perf.optimizerActionLabel = `LOD QEM automático al ${getEffectiveDecimationPercent()}%`;
        rebuildSceneGeometry();
      } else {
        perf.optimizerState = "OPTIMIZANDO";
        perf.optimizerActionLabel = `Optimización máxima activa (${Math.round(getEffectiveResolutionScale() * 100)}% res)`;
      }
    }
  } else if (comfortable) {
    perf.lowFpsStreak = 0;
    perf.highHeadroomStreak++;
    if (perf.highHeadroomStreak >= 4) {
      perf.highHeadroomStreak = 0;
      if (perf.dynamicQemCap < 100) {
        perf.dynamicQemCap = Math.min(100, perf.dynamicQemCap + 15);
        rebuildSceneGeometry();
      } else if (perf.dynamicResolutionScale < perf.manualResolutionScale) {
        perf.dynamicResolutionScale = Math.min(
          perf.manualResolutionScale,
          Number((perf.dynamicResolutionScale + 0.05).toFixed(2))
        );
      }
    }
    const isScaledDown = getEffectiveResolutionScale() < perf.manualResolutionScale - 0.01 || perf.dynamicQemCap < 100;
    perf.optimizerState = isScaledDown ? "OPTIMIZANDO" : "ESTABLE";
    perf.optimizerActionLabel = isScaledDown
      ? `Compensando carga (${Math.round(getEffectiveResolutionScale() * 100)}% res)`
      : `Estable en ${nominal} FPS`;
  } else {
    perf.lowFpsStreak = 0;
    const isScaledDown = getEffectiveResolutionScale() < perf.manualResolutionScale - 0.01 || perf.dynamicQemCap < 100;
    perf.optimizerState = isScaledDown ? "OPTIMIZANDO" : "ESTABLE";
    perf.optimizerActionLabel = isScaledDown
      ? `Resolución adaptada al ${Math.round(getEffectiveResolutionScale() * 100)}%`
      : `Estable en ${nominal} FPS`;
  }
}

function resizeIfNeeded() {
  const baseDpr = Math.min(window.devicePixelRatio || 1, 1.5);
  const scale = getEffectiveResolutionScale();
  const effectiveDpr = Math.max(0.65, baseDpr * scale);
  const w = Math.max(2, Math.floor(canvas.clientWidth * effectiveDpr));
  const h = Math.max(2, Math.floor(canvas.clientHeight * effectiveDpr));
  if (canvas.width !== w || canvas.height !== h || lastResizeScale !== scale) {
    canvas.width = w;
    canvas.height = h;
    lastResizeScale = scale;
  }
}

function computeCameraMatrices(dt, aspect) {
  if (state.cameraMode === "PLAN_2D") {
    const halfH = state.plan2d.zoom;
    const halfW = halfH * aspect;
    mat4Ortho(-halfW, halfW, -halfH, halfH, 0.1, 140.0, MAT_PROJ);
    EYE_VEC[0] = state.plan2d.centerX;
    EYE_VEC[1] = 42.0;
    EYE_VEC[2] = state.plan2d.centerZ;
    LOOK_VEC[0] = state.plan2d.centerX;
    LOOK_VEC[1] = 0.0;
    LOOK_VEC[2] = state.plan2d.centerZ;
    return mat4LookAt(EYE_VEC, LOOK_VEC, UP_PLAN_2D, MAT_VIEW);
  }

  mat4Perspective(state.cameraMode === "FPS" ? 1.12 : ORBIT_FOV_Y, aspect, 0.12, 180.0, MAT_PROJ);

  if (state.cameraMode === "FPS") {
    const speed = 3.2 * dt;
    const fwdX = -Math.sin(state.fps.yaw);
    const fwdZ = -Math.cos(state.fps.yaw);
    const rightX = Math.cos(state.fps.yaw);
    const rightZ = -Math.sin(state.fps.yaw);

    state.fps.pos[0] += (fwdX * state.fps.moveZ + rightX * state.fps.moveX) * speed;
    state.fps.pos[2] += (fwdZ * state.fps.moveZ + rightZ * state.fps.moveX) * speed;

    EYE_VEC[0] = state.fps.pos[0];
    EYE_VEC[1] = state.fps.pos[1];
    EYE_VEC[2] = state.fps.pos[2];

    LOOK_VEC[0] = state.fps.pos[0] + fwdX * Math.cos(state.fps.pitch);
    LOOK_VEC[1] = state.fps.pos[1] + Math.sin(state.fps.pitch);
    LOOK_VEC[2] = state.fps.pos[2] + fwdZ * Math.cos(state.fps.pitch);
    return mat4LookAt(EYE_VEC, LOOK_VEC, UP_VEC, MAT_VIEW);
  }

  const cosPitch = Math.cos(state.orbit.pitch);
  EYE_VEC[0] = state.orbit.target[0] + state.orbit.distance * cosPitch * Math.sin(state.orbit.yaw);
  EYE_VEC[1] = state.orbit.target[1] + state.orbit.distance * Math.sin(state.orbit.pitch);
  EYE_VEC[2] = state.orbit.target[2] + state.orbit.distance * cosPitch * Math.cos(state.orbit.yaw);
  return mat4LookAt(EYE_VEC, state.orbit.target, UP_VEC, MAT_VIEW);
}

function getEffectiveLayerState(layer) {
  const configured = state.layerVisibility[layer] || "SOLID";
  // In 2D Blueprint mode, hide opaque ceilings automatically so the floorplan stays crystal-clear
  if (state.cameraMode === "PLAN_2D" && layer === "ceiling" && configured === "SOLID") {
    return "HIDDEN";
  }
  return configured;
}

function flushPendingThumbnailCapture() {
  if (!state.pendingThumbnailCapture) return;
  state.pendingThumbnailCapture = false;
  const camJson = JSON.stringify({ orbit: state.orbit, cameraMode: state.cameraMode });
  try {
    const dataUrl = canvas.toDataURL("image/jpeg", 0.75);
    if (window.AndroidBridge && window.AndroidBridge.onSaveSnapshot) {
      window.AndroidBridge.onSaveSnapshot(camJson, dataUrl);
    }
  } catch (_) {
    if (window.AndroidBridge && window.AndroidBridge.onSaveSnapshot) {
      window.AndroidBridge.onSaveSnapshot(camJson, "");
    }
  }
}

function render(now) {
  requestAnimationFrame(render);
  if (!gl || !glReady || contextLost || state.perf.paused) return;

  const targetInfo = computeActiveTargetFps(now);
  const frameIntervalMs = 1000 / targetInfo.target;
  const elapsedMs = now - lastRenderTime;

  if (!state.pendingThumbnailCapture && elapsedMs < frameIntervalMs * 0.92) {
    return;
  }

  const frameStart = performance.now();
  const dt = Math.min(0.066, Math.max(0.001, elapsedMs * 0.001));
  lastRenderTime = now;

  resizeIfNeeded();
  gl.viewport(0, 0, canvas.width, canvas.height);
  gl.clearColor(0.035, 0.035, 0.043, 1.0); // #09090B
  gl.clear(gl.COLOR_BUFFER_BIT | gl.DEPTH_BUFFER_BIT);
  gl.enable(gl.DEPTH_TEST);
  gl.depthFunc(gl.LEQUAL);
  gl.depthMask(true);
  gl.disable(gl.BLEND);
  gl.enable(gl.CULL_FACE);
  gl.cullFace(gl.BACK);

  const aspect = canvas.width / Math.max(1, canvas.height);
  computeCameraMatrices(dt, aspect);
  mat4Multiply(MAT_PROJ, MAT_VIEW, MAT_VIEW_PROJ);

  drawAxisGizmoIfDirty(MAT_VIEW);
  updateFloatingLabelsProjection();

  let drawCalls = 0;
  let culledZones = 0;

  // Reference ground grid
  if (state.showGrid && gridVao) {
    gl.useProgram(lineProgram);
    gl.uniformMatrix4fv(uLine.uViewProj, false, MAT_VIEW_PROJ);
    gl.uniform4f(uLine.uColor, 0.18, 0.21, 0.26, 1.0);
    gl.bindVertexArray(gridVao);
    gl.drawArrays(gl.LINES, 0, gridVertexCount);
    drawCalls++;
  }

  extractFrustumPlanesFlat(MAT_VIEW_PROJ, FRUSTUM_PLANES_24);
  const modeIndex = state.renderMode === "TEXTURED" ? 0 :
    state.renderMode === "SOLID" ? 1 :
    state.renderMode === "WIREFRAME" ? 2 : 3;

  WIRE_QUEUE.length = 0;
  GHOST_QUEUE.length = 0;

  // PASS 1: Opaque SOLID volumetric layers (back-face culled + depth-tested, zero overlap)
  if (state.zoneRenderables.length > 0) {
    gl.useProgram(meshProgram);
    gl.uniformMatrix4fv(uMesh.uViewProj, false, MAT_VIEW_PROJ);
    gl.uniformMatrix4fv(uMesh.uModel, false, MAT_IDENTITY);
    gl.uniform1i(uMesh.uRenderMode, modeIndex);
    gl.uniform1f(uMesh.uAlpha, 1.0);
    gl.uniform1i(uMesh.uGhostMode, 0);
    gl.uniform3f(uMesh.uEyePos, EYE_VEC[0], EYE_VEC[1], EYE_VEC[2]);
    if (modeIndex === 0) {
      gl.activeTexture(gl.TEXTURE0);
      gl.uniform1i(uMesh.uTexture, 0);
    }

    gl.enable(gl.POLYGON_OFFSET_FILL);
    gl.polygonOffset(1.0, 1.0);

    let lastBoundTex = null;
    const hasAnyHighlights = state.highlightedSegments.size > 0;
    const cutawayActive = state.cameraMode === "ORBIT" && state.autoCutaway;

    for (let zi = 0; zi < state.zoneRenderables.length; zi++) {
      const zr = state.zoneRenderables[zi];
      if (!zr.zone.isVisible) continue;
      if (!isAabbInFrustumFlat(FRUSTUM_PLANES_24, zr.aabbMin, zr.aabbMax)) {
        culledZones++;
        continue;
      }

      gl.uniform3fv(uMesh.uZoneColor, zr.colorRgb);

      const panels = zr.panels;
      for (let pi = 0; pi < panels.length; pi++) {
        const panel = panels[pi];
        const layerState = getEffectiveLayerState(panel.layer);
        if (layerState === "HIDDEN") continue;

        let isHighlighted = false;
        if (hasAnyHighlights) {
          for (let si = 0; si < panel.segmentIds.length; si++) {
            if (state.highlightedSegments.has(panel.segmentIds[si])) {
              isHighlighted = true;
              break;
            }
          }
        }

        if (layerState === "GHOST") {
          GHOST_QUEUE.push(zr, panel, isHighlighted ? 1 : 0);
          continue;
        }
        if (cutawayActive && panel.cutaway) {
          const cw = panel.cutaway;
          if ((EYE_VEC[0] - cw[2]) * cw[0] + (EYE_VEC[2] - cw[3]) * cw[1] > 0.05) {
            GHOST_QUEUE.push(zr, panel, isHighlighted ? 1 : 0);
            continue;
          }
        }

        gl.uniform1f(uMesh.uHighlight, isHighlighted ? 1.0 : 0.0);
        gl.uniform3fv(uMesh.uBaseColor, panel.baseColor);

        if (panel.texture && modeIndex === 0) {
          if (lastBoundTex !== panel.texture) {
            gl.bindTexture(gl.TEXTURE_2D, panel.texture);
            lastBoundTex = panel.texture;
          }
          gl.uniform1i(uMesh.uHasTexture, 1);
        } else {
          gl.uniform1i(uMesh.uHasTexture, 0);
        }

        gl.bindVertexArray(panel.vao);
        gl.drawElements(gl.TRIANGLES, panel.indexCount, gl.UNSIGNED_INT, 0);
        drawCalls++;

        if (modeIndex === 2 || isHighlighted) {
          WIRE_QUEUE.push(panel, isHighlighted ? 1 : 0);
        }
      }
    }

    gl.disable(gl.POLYGON_OFFSET_FILL);
  }

  // PASS 2: Crisp Wireframe Overlay (zero Z-fighting thanks to polygonOffset on Pass 1)
  if (WIRE_QUEUE.length > 0) {
    gl.useProgram(lineProgram);
    gl.uniformMatrix4fv(uLine.uViewProj, false, MAT_VIEW_PROJ);
    let lastColorType = -1;
    for (let wi = 0; wi < WIRE_QUEUE.length; wi += 2) {
      const panel = WIRE_QUEUE[wi];
      const isHi = WIRE_QUEUE[wi + 1];
      if (lastColorType !== isHi) {
        if (isHi === 1) gl.uniform4f(uLine.uColor, 0.96, 0.62, 0.04, 1.0);
        else gl.uniform4f(uLine.uColor, 0.024, 0.714, 0.831, 0.92);
        lastColorType = isHi;
      }
      gl.bindVertexArray(panel.wireVao);
      gl.drawArrays(gl.LINES, 0, panel.wireVertexCount);
      drawCalls++;
    }
  }

  // PASS 3: Difuminado / Ghost Translucent Architectural Layers (Fresnel glass rim, depth-read / no depth-write)
  if (GHOST_QUEUE.length > 0) {
    gl.enable(gl.BLEND);
    gl.blendFunc(gl.SRC_ALPHA, gl.ONE_MINUS_SRC_ALPHA);
    gl.depthMask(false);
    gl.enable(gl.CULL_FACE);
    gl.cullFace(gl.BACK);

    gl.useProgram(meshProgram);
    gl.uniformMatrix4fv(uMesh.uViewProj, false, MAT_VIEW_PROJ);
    gl.uniformMatrix4fv(uMesh.uModel, false, MAT_IDENTITY);
    gl.uniform1i(uMesh.uRenderMode, modeIndex);
    gl.uniform1f(uMesh.uAlpha, 0.24);
    gl.uniform1i(uMesh.uGhostMode, 1);
    gl.uniform3f(uMesh.uEyePos, EYE_VEC[0], EYE_VEC[1], EYE_VEC[2]);

    let lastBoundTex = null;
    for (let gi = 0; gi < GHOST_QUEUE.length; gi += 3) {
      const zr = GHOST_QUEUE[gi];
      const panel = GHOST_QUEUE[gi + 1];
      const isHi = GHOST_QUEUE[gi + 2];

      gl.uniform3fv(uMesh.uZoneColor, zr.colorRgb);
      gl.uniform1f(uMesh.uHighlight, isHi ? 1.0 : 0.0);
      gl.uniform3fv(uMesh.uBaseColor, panel.baseColor);

      if (panel.texture && modeIndex === 0) {
        if (lastBoundTex !== panel.texture) {
          gl.bindTexture(gl.TEXTURE_2D, panel.texture);
          lastBoundTex = panel.texture;
        }
        gl.uniform1i(uMesh.uHasTexture, 1);
      } else {
        gl.uniform1i(uMesh.uHasTexture, 0);
      }

      gl.bindVertexArray(panel.vao);
      gl.drawElements(gl.TRIANGLES, panel.indexCount, gl.UNSIGNED_INT, 0);
      drawCalls++;
    }

    gl.depthMask(true);
    gl.disable(gl.BLEND);
  }

  gl.bindVertexArray(null);

  if (state.pendingThumbnailCapture) {
    flushPendingThumbnailCapture();
  }

  const frameWorkMs = performance.now() - frameStart;
  fpsFrames++;
  fpsAccumSec += dt;
  workAccumMs += frameWorkMs;

  if (fpsAccumSec >= 0.45) {
    const measuredFps = Math.min(60, Math.round(fpsFrames / fpsAccumSec));
    const avgFrameMs = (fpsAccumSec * 1000) / Math.max(1, fpsFrames);
    const avgWorkMs = workAccumMs / Math.max(1, fpsFrames);

    evaluateAutoOptimizer(now, measuredFps, avgWorkMs, targetInfo);

    state.metrics.fps = measuredFps;
    state.metrics.targetFps = targetInfo.target;
    state.metrics.frameTimeMs = Number(avgFrameMs.toFixed(1));
    state.metrics.effectiveScalePercent = Math.round(getEffectiveResolutionScale() * 100);
    state.metrics.effectiveQemPercent = getEffectiveDecimationPercent();
    state.metrics.optimizerState = state.perf.optimizerState;
    state.metrics.optimizerActionLabel = state.perf.optimizerActionLabel;
    state.metrics.drawCalls = drawCalls;
    state.metrics.culledZones = culledZones;

    fpsFrames = 0;
    fpsAccumSec = 0;
    workAccumMs = 0;

    if (now - lastTelemetryTime > 480) {
      lastTelemetryTime = now;
      notifyMetricsToAndroid();
    }
  }
}

function notifyMetricsToAndroid() {
  if (state.cameraMode === "FPS") {
    state.metrics.orbitTargetX = Number(state.fps.pos[0].toFixed(2));
    state.metrics.orbitTargetY = Number(state.fps.pos[1].toFixed(2));
    state.metrics.orbitTargetZ = Number(state.fps.pos[2].toFixed(2));
  } else if (state.cameraMode === "PLAN_2D") {
    state.metrics.orbitTargetX = Number(state.plan2d.centerX.toFixed(2));
    state.metrics.orbitTargetY = 1.6;
    state.metrics.orbitTargetZ = Number(state.plan2d.centerZ.toFixed(2));
  } else {
    state.metrics.orbitTargetX = Number(state.orbit.target[0].toFixed(2));
    state.metrics.orbitTargetY = Number(state.orbit.target[1].toFixed(2));
    state.metrics.orbitTargetZ = Number(state.orbit.target[2].toFixed(2));
  }
  if (window.AndroidBridge && window.AndroidBridge.onTelemetryUpdate) {
    window.AndroidBridge.onTelemetryUpdate(JSON.stringify(state.metrics));
  }
}

// ============================================================================
// Native Android <-> WebGL2 Public Bridge API
// ============================================================================
window.EditorEngine = {
  async loadScene(payloadJson) {
    const payload = typeof payloadJson === "string" ? JSON.parse(payloadJson) : payloadJson;
    const isNewProject = state.projectId !== payload.projectId;
    state.projectId = payload.projectId;
    state.rawZones = payload.zones || [];
    state.rawPhotos = payload.photos || [];
    state.rawNotes = payload.notes || [];
    state.decimationPercent = payload.decimationPercent || 100;
    state.renderMode = payload.renderMode || "TEXTURED";
    state.showGrid = payload.showGrid !== false;
    if (typeof payload.showFloatingLabels === "boolean") {
      state.showFloatingLabels = payload.showFloatingLabels;
    }
    if (payload.layerVisibility) {
      state.layerVisibility = {
        ceiling: payload.layerVisibility.ceiling || state.layerVisibility.ceiling,
        walls: payload.layerVisibility.walls || state.layerVisibility.walls,
        floor: payload.layerVisibility.floor || state.layerVisibility.floor,
        objects: payload.layerVisibility.objects || state.layerVisibility.objects,
      };
    }
    if (typeof payload.reliefIntensity === "number") {
      state.reliefIntensity = Math.max(0.0, Math.min(1.0, payload.reliefIntensity));
    }

    if (isNewProject) {
      state.perf.dynamicQemCap = 100;
      state.perf.dynamicResolutionScale = state.perf.manualResolutionScale;
    }

    rebuildSceneGeometry();
    rebuildFloatingLabelElements();

    if (isNewProject) {
      const cached = await loadSceneSnapshotFromIndexedDB(state.projectId);
      // A saved camera only fits the scene it was saved for
      if (!payload.refitCamera && cached && cached.orbit && cached.zoneCount === state.rawZones.length) {
        state.orbit = cached.orbit;
      } else {
        fitCameraToScene();
      }
    } else if (state.zoneRenderables.length > 0 && payload.refitCamera) {
      fitCameraToScene();
    }

    await saveSceneSnapshotToIndexedDB(state.projectId, {
      decimationPercent: state.decimationPercent,
      renderMode: state.renderMode,
      showGrid: state.showGrid,
      orbit: state.orbit,
      zoneCount: state.rawZones.length,
    });
  },

  setLayerVisibility(configJson) {
    const cfg = typeof configJson === "string" ? JSON.parse(configJson) : configJson;
    if (!cfg) return;
    if (cfg.ceiling) state.layerVisibility.ceiling = cfg.ceiling;
    if (cfg.walls) state.layerVisibility.walls = cfg.walls;
    if (cfg.floor) state.layerVisibility.floor = cfg.floor;
    if (cfg.objects) state.layerVisibility.objects = cfg.objects;
    markUserActivity();
  },

  setReliefIntensity(intensity) {
    const val = Math.max(0.0, Math.min(1.0, Number(intensity)));
    if (Number.isNaN(val)) return;
    if (Math.abs(val - state.reliefIntensity) > 0.01) {
      state.reliefIntensity = val;
      if (state.rawZones.length > 0) rebuildSceneGeometry();
    }
  },

  setPerformanceConfig(configJson) {
    const cfg = typeof configJson === "string" ? JSON.parse(configJson) : configJson;
    if (!cfg) return;
    if (cfg.fpsMode) state.perf.fpsMode = cfg.fpsMode;
    if (typeof cfg.autoOptimizerEnabled === "boolean") {
      state.perf.autoOptimizerEnabled = cfg.autoOptimizerEnabled;
      if (!cfg.autoOptimizerEnabled) {
        const hadDynamicQem = state.perf.dynamicQemCap < 100;
        state.perf.dynamicQemCap = 100;
        state.perf.dynamicResolutionScale = state.perf.manualResolutionScale;
        if (hadDynamicQem && state.rawZones.length > 0) rebuildSceneGeometry();
      }
    }
    if (typeof cfg.resolutionScale === "number") {
      const clamped = Math.max(0.65, Math.min(1.0, cfg.resolutionScale / 100));
      state.perf.manualResolutionScale = clamped;
      if (!state.perf.autoOptimizerEnabled || state.perf.dynamicResolutionScale > clamped) {
        state.perf.dynamicResolutionScale = clamped;
      }
    }
    if (typeof cfg.idleThrottleEnabled === "boolean") {
      state.perf.idleThrottleEnabled = cfg.idleThrottleEnabled;
    }
    state.perf.lowFpsStreak = 0;
    state.perf.highHeadroomStreak = 0;
    markUserActivity();
    resizeIfNeeded();
    notifyMetricsToAndroid();
  },

  setPaused(paused) {
    state.perf.paused = Boolean(paused);
    if (!state.perf.paused) {
      lastRenderTime = performance.now();
      markUserActivity();
    }
  },

  optimizeNow() {
    markUserActivity();
    const beforeTris = state.metrics.triangles;
    const beforeVram = state.metrics.gpuMemoryKb;

    const visibleUrls = new Set();
    const visibleZoneIds = new Set(state.rawZones.filter((z) => z.isVisible).map((z) => z.id));
    for (const p of state.rawPhotos) {
      if (visibleZoneIds.has(p.zoneId)) {
        if (p.textureUrl) visibleUrls.add(p.textureUrl);
        if (p.floorTextureUrl) visibleUrls.add(p.floorTextureUrl);
        if (p.ceilingTextureUrl) visibleUrls.add(p.ceilingTextureUrl);
      }
    }
    const freedTextures = disposeUnusedTextures(visibleUrls);

    let recommendedDecimation = state.decimationPercent;
    if (state.metrics.originalTriangles > 8000 && state.decimationPercent > 55) {
      recommendedDecimation = 55;
    } else if (state.metrics.originalTriangles > 4000 && state.decimationPercent > 70) {
      recommendedDecimation = 70;
    } else if (state.metrics.originalTriangles > 1800 && state.decimationPercent > 80) {
      recommendedDecimation = 80;
    }

    const targetIs60 = state.perf.fpsMode === "FPS_60" || state.perf.fpsMode === "ADAPTIVE";
    if (targetIs60 && state.metrics.fps < 54 && state.perf.dynamicResolutionScale > 0.80) {
      state.perf.dynamicResolutionScale = 0.80;
    } else if (!targetIs60 && state.perf.dynamicResolutionScale > 0.85) {
      state.perf.dynamicResolutionScale = 0.85;
    }

    const changedQem = recommendedDecimation !== state.decimationPercent;
    if (changedQem) {
      state.decimationPercent = recommendedDecimation;
      state.perf.dynamicQemCap = 100;
      rebuildSceneGeometry();
    } else {
      state.metrics.gpuMemoryKb = Math.max(0, Math.round(state.metrics.gpuMemoryKb - freedTextures * 92));
      resizeIfNeeded();
      notifyMetricsToAndroid();
    }

    const report = {
      freedTextures,
      savedTriangles: Math.max(0, beforeTris - state.metrics.triangles),
      savedVramKb: Math.max(0, beforeVram - state.metrics.gpuMemoryKb),
      appliedDecimationPercent: state.decimationPercent,
      effectiveScalePercent: Math.round(getEffectiveResolutionScale() * 100),
      changedQem,
    };
    if (window.AndroidBridge && window.AndroidBridge.onOptimizeResult) {
      window.AndroidBridge.onOptimizeResult(JSON.stringify(report));
    }
  },

  setDecimation(percent) {
    state.decimationPercent = Math.max(15, Math.min(100, Number(percent) || 100));
    state.perf.dynamicQemCap = 100;
    rebuildSceneGeometry();
  },

  setRenderMode(mode) {
    state.renderMode = mode || "TEXTURED";
    markUserActivity();
  },

  setShowGrid(show) {
    state.showGrid = Boolean(show);
    markUserActivity();
  },

  setShowLabels(show) {
    state.showFloatingLabels = Boolean(show);
    markUserActivity();
    updateFloatingLabelsProjection();
  },

  setCameraMode(mode) {
    const normalized = mode === "FPS" ? "FPS" : (mode === "PLAN_2D" ? "PLAN_2D" : "ORBIT");
    state.cameraMode = normalized;
    if (normalized === "FPS") {
      fpsControlsEl.classList.add("active");
      const firstVisible = state.zoneRenderables.find((z) => z.zone.isVisible);
      if (firstVisible) {
        state.fps.pos[0] = firstVisible.zone.originX;
        state.fps.pos[1] = firstVisible.zone.originY + 1.65;
        state.fps.pos[2] = firstVisible.zone.originZ + Math.min(1.5, firstVisible.zone.length * 0.25);
        state.fps.yaw = 0;
        state.fps.pitch = 0;
      }
    } else {
      fpsControlsEl.classList.remove("active");
      state.fps.moveX = 0;
      state.fps.moveZ = 0;
      if (normalized === "PLAN_2D") {
        fitCameraToScene();
      }
    }
    markUserActivity();
  },

  focusZone(zoneId) {
    const zr = state.zoneRenderables.find((z) => z.zone.id === zoneId);
    if (!zr) return;
    const z = zr.zone;
    state.orbit.target[0] = z.originX;
    state.orbit.target[1] = z.originY + z.height * 0.45;
    state.orbit.target[2] = z.originZ;
    state.orbit.distance = Math.max(4.5, Math.hypot(z.width, z.length) * 1.15);
    state.plan2d.centerX = z.originX;
    state.plan2d.centerZ = z.originZ;
    state.plan2d.zoom = Math.max(3.2, Math.max(z.width, z.length) * 0.95);
    if (state.cameraMode === "FPS") {
      state.fps.pos[0] = z.originX;
      state.fps.pos[1] = z.originY + 1.65;
      state.fps.pos[2] = z.originZ + Math.min(1.2, z.length * 0.2);
    }
    markUserActivity();
  },

  highlightPhotoSegments(zoneId, segmentIds) {
    state.highlightedSegments = new Set(segmentIds || []);
    if (zoneId) this.focusZone(zoneId);
    markUserActivity();
  },

  clearHighlight() {
    state.highlightedSegments = new Set();
    markUserActivity();
  },

  async saveAndCaptureThumbnail() {
    if (state.projectId) {
      await saveSceneSnapshotToIndexedDB(state.projectId, {
        decimationPercent: state.decimationPercent,
        renderMode: state.renderMode,
        showGrid: state.showGrid,
        orbit: state.orbit,
        zoneCount: state.rawZones.length,
      });
    }
    markUserActivity();
    if (state.perf.paused) {
      const camJson = JSON.stringify({ orbit: state.orbit, cameraMode: state.cameraMode });
      if (window.AndroidBridge && window.AndroidBridge.onSaveSnapshot) {
        window.AndroidBridge.onSaveSnapshot(camJson, "");
      }
    } else {
      state.pendingThumbnailCapture = true;
    }
  },

  disposeAll() {
    disposeAllGeometry();
    disposeUnusedTextures(new Set());
  },
};

// Android drops the GPU context when the app goes to the background on some devices, when the GPU
// resets or under memory pressure. Keep the scene data and rebuild every GL object on restore.
canvas.addEventListener("webglcontextlost", (e) => {
  e.preventDefault(); // allows the browser to restore the context
  contextLost = true;
  try {
    if (window.AndroidBridge && window.AndroidBridge.onContextLost) window.AndroidBridge.onContextLost();
  } catch (_) { /* ignore */ }
}, false);

canvas.addEventListener("webglcontextrestored", () => {
  contextLost = false;
  // Old GL handles are dead: drop them without deleting
  state.textureCache = new Map();
  state.zoneRenderables = [];
  gridVao = null;
  gridVbo = null;
  if (!initGlPrograms()) return;
  initGridGeometry();
  lastResizeScale = -1;
  rebuildSceneGeometry();
  markUserActivity();
  try {
    if (window.AndroidBridge && window.AndroidBridge.onContextRestored) window.AndroidBridge.onContextRestored();
  } catch (_) { /* ignore */ }
}, false);

requestAnimationFrame(render);

if (window.AndroidBridge && window.AndroidBridge.onEngineReady) {
  window.AndroidBridge.onEngineReady();
}
