/**
 * Architectural Quadric Error Metrics (QEM), Photo-Driven Depth Relief Mesh Builder,
 * and Closed Volumetric Solid Generator.
 *
 * Guarantees:
 * - Watertight corner-locked 3D relief displacement from monocular 16x16 depth grids
 * - Analytical smooth vertex normal recomputation so directional light sculpts 3D relief
 * - Outward-facing CCW closed box solids for thick walls, slabs, door/window frames & furniture
 * - Edge-preserving QEM decimation (100% down to 15%) locking architectural boundaries & openings
 */

function sampleDepthBilinear(depthGrid, u, vImg) {
  if (!depthGrid || depthGrid.length < 256) return 0.5;
  const gx = Math.max(0, Math.min(15, u * 15));
  const gy = Math.max(0, Math.min(15, vImg * 15));
  const x0 = Math.floor(gx);
  const y0 = Math.floor(gy);
  const x1 = Math.min(15, x0 + 1);
  const y1 = Math.min(15, y0 + 1);
  const tx = gx - x0;
  const ty = gy - y0;

  const d00 = depthGrid[y0 * 16 + x0] / 255.0;
  const d10 = depthGrid[y0 * 16 + x1] / 255.0;
  const d01 = depthGrid[y1 * 16 + x0] / 255.0;
  const d11 = depthGrid[y1 * 16 + x1] / 255.0;

  const top = d00 * (1 - tx) + d10 * tx;
  const bot = d01 * (1 - tx) + d11 * tx;
  return top * (1 - ty) + bot * ty;
}

/**
 * Analytically recomputes smooth vertex normals from displaced triangle cross-products
 * so lighting reveals real 3D sculptural relief on textured wall surfaces.
 */
function recomputeSmoothNormals(positions, indices, fallbackNormal) {
  const vCount = positions.length / 3;
  const acc = new Float32Array(vCount * 3);

  for (let i = 0; i < indices.length; i += 3) {
    const i0 = indices[i] * 3;
    const i1 = indices[i + 1] * 3;
    const i2 = indices[i + 2] * 3;

    const ux = positions[i1] - positions[i0];
    const uy = positions[i1 + 1] - positions[i0 + 1];
    const uz = positions[i1 + 2] - positions[i0 + 2];

    const vx = positions[i2] - positions[i0];
    const vy = positions[i2 + 1] - positions[i0 + 1];
    const vz = positions[i2 + 2] - positions[i0 + 2];

    const nx = uy * vz - uz * vy;
    const ny = uz * vx - ux * vz;
    const nz = ux * vy - uy * vx;

    acc[i0] += nx; acc[i0 + 1] += ny; acc[i0 + 2] += nz;
    acc[i1] += nx; acc[i1 + 1] += ny; acc[i1 + 2] += nz;
    acc[i2] += nx; acc[i2 + 1] += ny; acc[i2 + 2] += nz;
  }

  for (let v = 0; v < vCount; v++) {
    const o = v * 3;
    const len = Math.hypot(acc[o], acc[o + 1], acc[o + 2]);
    if (len > 1e-6) {
      acc[o] /= len;
      acc[o + 1] /= len;
      acc[o + 2] /= len;
    } else {
      acc[o] = fallbackNormal[0];
      acc[o + 1] = fallbackNormal[1];
      acc[o + 2] = fallbackNormal[2];
    }
  }
  return acc;
}

/**
 * Builds a subdivided architectural surface mesh displaced along its surface normal
 * using a photo's 16x16 monocular depth relief grid and detected doorway/window recesses.
 * Perimeter vertices remain locked so wall corners and multi-photo bays join watertightly.
 */
export function buildDisplacedReliefPanelGrid(
  p0, p1, p2, p3,
  normal,
  segU,
  segV,
  depthGrid = null,
  reliefMeters = 0.0,
  openings = null,
  uvRange = [0, 1]
) {
  const cols = segU + 1;
  const rows = segV + 1;
  const vertCount = cols * rows;
  const positions = new Float32Array(vertCount * 3);
  const normals = new Float32Array(vertCount * 3);
  const uvs = new Float32Array(vertCount * 2);
  const isProtected = new Uint8Array(vertCount);

  const hasDepth = Array.isArray(depthGrid) && depthGrid.length >= 256 && reliefMeters > 0.002;
  const wallOpenings = Array.isArray(openings) ? openings : [];
  const uMin = uvRange[0];
  const uSpan = uvRange[1] - uvRange[0];

  for (let iv = 0; iv < rows; iv++) {
    const v = iv / segV; // 0 = bottom, 1 = top
    const vImg = 1.0 - v; // image row 0 = top, 1 = bottom
    for (let iu = 0; iu < cols; iu++) {
      const u = iu / segU;
      const idx = iv * cols + iu;

      let x = (1 - u) * (1 - v) * p0[0] + u * (1 - v) * p1[0] + u * v * p2[0] + (1 - u) * v * p3[0];
      let y = (1 - u) * (1 - v) * p0[1] + u * (1 - v) * p1[1] + u * v * p2[1] + (1 - u) * v * p3[1];
      let z = (1 - u) * (1 - v) * p0[2] + u * (1 - v) * p1[2] + u * v * p2[2] + (1 - u) * v * p3[2];

      const isBorder = iu === 0 || iu === segU || iv === 0 || iv === segV;
      let disp = 0.0;
      let lockOpeningEdge = false;

      if (!isBorder) {
        // Smooth edge feathering so corners/seams never crack or pull away from adjacent walls
        const edgeFadeU = Math.min(1.0, Math.min(u, 1.0 - u) * 6.5);
        const edgeFadeV = Math.min(1.0, Math.min(v, 1.0 - v) * 6.5);
        const feather = edgeFadeU * edgeFadeV;

        if (hasDepth) {
          const dVal = sampleDepthBilinear(depthGrid, u, vImg); // 0..1
          disp += (dVal - 0.5) * 2.0 * reliefMeters * feather;
        }

        // Architectural doorway / window recesses along wall U coordinate
        const wallU = uMin + u * uSpan;
        for (let oi = 0; oi < wallOpenings.length; oi++) {
          const op = wallOpenings[oi];
          const halfW = (op.uWidth || 0.22) * 0.5;
          const u0 = (op.uCenter || 0.5) - halfW;
          const u1 = (op.uCenter || 0.5) + halfW;
          const v0 = op.vBottom || 0.0;
          const v1 = v0 + (op.vHeight || 0.72);

          if (wallU > u0 && wallU < u1 && v >= v0 && v < v1) {
            disp = -0.11;
          } else if (
            (Math.abs(wallU - u0) < 0.05 || Math.abs(wallU - u1) < 0.05) && v >= v0 - 0.03 && v <= v1 + 0.05 ||
            (Math.abs(v - v1) < 0.05 && wallU >= u0 - 0.03 && wallU <= u1 + 0.03)
          ) {
            lockOpeningEdge = true;
          }
        }
      }

      x += normal[0] * disp;
      y += normal[1] * disp;
      z += normal[2] * disp;

      positions[idx * 3] = x;
      positions[idx * 3 + 1] = y;
      positions[idx * 3 + 2] = z;

      normals[idx * 3] = normal[0];
      normals[idx * 3 + 1] = normal[1];
      normals[idx * 3 + 2] = normal[2];

      uvs[idx * 2] = u;
      uvs[idx * 2 + 1] = vImg;

      if (isBorder || lockOpeningEdge) {
        isProtected[idx] = 1;
      }
    }
  }

  const indices = new Uint32Array(segU * segV * 6);
  let ptr = 0;
  for (let iv = 0; iv < segV; iv++) {
    for (let iu = 0; iu < segU; iu++) {
      const a = iv * cols + iu;
      const b = a + 1;
      const c = a + cols + 1;
      const d = a + cols;
      indices[ptr++] = a;
      indices[ptr++] = b;
      indices[ptr++] = c;
      indices[ptr++] = a;
      indices[ptr++] = c;
      indices[ptr++] = d;
    }
  }

  const finalNormals = (hasDepth || wallOpenings.length > 0)
    ? recomputeSmoothNormals(positions, indices, normal)
    : normals;

  return {
    positions,
    normals: finalNormals,
    uvs,
    indices,
    isProtected,
  };
}

/**
 * Builds a closed outward-facing CCW 3D box solid transformed by xform(lx,ly,lz) and xformN(nx,ny,nz).
 * Works cleanly with gl.enable(gl.CULL_FACE) for zero overlapping or Z-fighting from any angle.
 */
export function buildClosedBoxMesh(cx, cy, cz, bw, bh, bd, xform, xformN, omitFaceMask = 0) {
  const x0 = cx - bw * 0.5;
  const x1 = cx + bw * 0.5;
  const y0 = cy - bh * 0.5;
  const y1 = cy + bh * 0.5;
  const z0 = cz - bd * 0.5;
  const z1 = cz + bd * 0.5;

  // Bitmask: 1=top(+Y), 2=bottom(-Y), 4=front(+Z), 8=back(-Z), 16=right(+X), 32=left(-X)
  const faces = [
    { bit: 1,  pts: [[x0, y1, z1], [x1, y1, z1], [x1, y1, z0], [x0, y1, z0]], n: [0, 1, 0] },
    { bit: 2,  pts: [[x0, y0, z0], [x1, y0, z0], [x1, y0, z1], [x0, y0, z1]], n: [0, -1, 0] },
    { bit: 4,  pts: [[x0, y0, z1], [x1, y0, z1], [x1, y1, z1], [x0, y1, z1]], n: [0, 0, 1] },
    { bit: 8,  pts: [[x1, y0, z0], [x0, y0, z0], [x0, y1, z0], [x1, y1, z0]], n: [0, 0, -1] },
    { bit: 16, pts: [[x1, y0, z1], [x1, y0, z0], [x1, y1, z0], [x1, y1, z1]], n: [1, 0, 0] },
    { bit: 32, pts: [[x0, y0, z0], [x0, y0, z1], [x0, y1, z1], [x0, y1, z0]], n: [-1, 0, 0] },
  ];

  const pos = [];
  const norm = [];
  const uv = [];
  const idx = [];
  let vBase = 0;

  for (let fi = 0; fi < faces.length; fi++) {
    const f = faces[fi];
    if ((omitFaceMask & f.bit) !== 0) continue;
    const wn = xformN(f.n[0], f.n[1], f.n[2]);
    const faceUvs = [[0, 1], [1, 1], [1, 0], [0, 0]];
    for (let k = 0; k < 4; k++) {
      const p = f.pts[k];
      const wp = xform(p[0], p[1], p[2]);
      pos.push(wp[0], wp[1], wp[2]);
      norm.push(wn[0], wn[1], wn[2]);
      uv.push(faceUvs[k][0], faceUvs[k][1]);
    }
    idx.push(vBase, vBase + 1, vBase + 2, vBase, vBase + 2, vBase + 3);
    vBase += 4;
  }

  return {
    positions: new Float32Array(pos),
    normals: new Float32Array(norm),
    uvs: new Float32Array(uv),
    indices: new Uint32Array(idx),
    originalTriangles: idx.length / 3,
    reducedTriangles: idx.length / 3,
    vertexCount: vBase,
  };
}

// Legacy alias kept for compatibility
export function buildArchitecturalPanelGrid(p0, p1, p2, p3, normal, segU, segV, hasRelief = false) {
  return buildDisplacedReliefPanelGrid(p0, p1, p2, p3, normal, segU, segV, null, hasRelief ? 0.08 : 0.0, null);
}

/**
 * Evaluates a 4x4 symmetric quadric error v^T * Q * v for a candidate position (x,y,z).
 */
function evalQuadric(q, x, y, z) {
  return (
    q[0] * x * x + 2 * q[1] * x * y + 2 * q[2] * x * z + 2 * q[3] * x +
    q[4] * y * y + 2 * q[5] * y * z + 2 * q[6] * y +
    q[7] * z * z + 2 * q[8] * z +
    q[9]
  );
}

function computeVertexQuadrics(positions, indices) {
  const vCount = positions.length / 3;
  const quadrics = new Float64Array(vCount * 10);

  for (let i = 0; i < indices.length; i += 3) {
    const i0 = indices[i];
    const i1 = indices[i + 1];
    const i2 = indices[i + 2];

    const ax = positions[i0 * 3], ay = positions[i0 * 3 + 1], az = positions[i0 * 3 + 2];
    const bx = positions[i1 * 3], by = positions[i1 * 3 + 1], bz = positions[i1 * 3 + 2];
    const cx = positions[i2 * 3], cy = positions[i2 * 3 + 1], cz = positions[i2 * 3 + 2];

    const ux = bx - ax, uy = by - ay, uz = bz - az;
    const vx = cx - ax, vy = cy - ay, vz = cz - az;

    let nx = uy * vz - uz * vy;
    let ny = uz * vx - ux * vz;
    let nz = ux * vy - uy * vx;
    const len = Math.hypot(nx, ny, nz);
    if (len < 1e-8) continue;
    nx /= len; ny /= len; nz /= len;
    const d = -(nx * ax + ny * ay + nz * az);

    const k0 = nx * nx, k1 = nx * ny, k2 = nx * nz, k3 = nx * d;
    const k4 = ny * ny, k5 = ny * nz, k6 = ny * d;
    const k7 = nz * nz, k8 = nz * d, k9 = d * d;

    const verts = [i0, i1, i2];
    for (let k = 0; k < 3; k++) {
      const off = verts[k] * 10;
      quadrics[off + 0] += k0; quadrics[off + 1] += k1; quadrics[off + 2] += k2; quadrics[off + 3] += k3;
      quadrics[off + 4] += k4; quadrics[off + 5] += k5; quadrics[off + 6] += k6;
      quadrics[off + 7] += k7; quadrics[off + 8] += k8; quadrics[off + 9] += k9;
    }
  }
  return quadrics;
}

/**
 * Decimates an architectural mesh using Quadric Error Metrics (QEM) with edge preservation.
 */
export function decimateMeshQEM(mesh, targetPercent) {
  const clampedPct = Math.max(15, Math.min(100, targetPercent));
  const origTriCount = mesh.indices.length / 3;

  if (clampedPct >= 99 || origTriCount <= 4) {
    return {
      positions: mesh.positions,
      normals: mesh.normals,
      uvs: mesh.uvs,
      indices: mesh.indices,
      originalTriangles: origTriCount,
      reducedTriangles: origTriCount,
      vertexCount: mesh.positions.length / 3,
    };
  }

  const vCount = mesh.positions.length / 3;
  const pos = new Float32Array(mesh.positions);
  const norm = new Float32Array(mesh.normals);
  const uv = new Float32Array(mesh.uvs);
  const protectedFlag = mesh.isProtected || new Uint8Array(vCount);
  const quadrics = computeVertexQuadrics(pos, mesh.indices);

  const parent = new Int32Array(vCount);
  for (let i = 0; i < vCount; i++) parent[i] = i;
  const find = (x) => {
    while (parent[x] !== x) {
      parent[x] = parent[parent[x]];
      x = parent[x];
    }
    return x;
  };

  const edgeMap = new Map();
  for (let i = 0; i < mesh.indices.length; i += 3) {
    const tri = [mesh.indices[i], mesh.indices[i + 1], mesh.indices[i + 2]];
    for (let e = 0; e < 3; e++) {
      let a = tri[e];
      let b = tri[(e + 1) % 3];
      if (a > b) { const t = a; a = b; b = t; }
      const key = a * vCount + b;
      if (!edgeMap.has(key)) {
        const pA = protectedFlag[a];
        const pB = protectedFlag[b];
        if (pA && pB) continue;

        const mx = pA ? pos[a * 3] : (pB ? pos[b * 3] : 0.5 * (pos[a * 3] + pos[b * 3]));
        const my = pA ? pos[a * 3 + 1] : (pB ? pos[b * 3 + 1] : 0.5 * (pos[a * 3 + 1] + pos[b * 3 + 1]));
        const mz = pA ? pos[a * 3 + 2] : (pB ? pos[b * 3 + 2] : 0.5 * (pos[a * 3 + 2] + pos[b * 3 + 2]));

        const qSum = new Float64Array(10);
        const offA = a * 10, offB = b * 10;
        for (let k = 0; k < 10; k++) qSum[k] = quadrics[offA + k] + quadrics[offB + k];

        const nDot = norm[a * 3] * norm[b * 3] + norm[a * 3 + 1] * norm[b * 3 + 1] + norm[a * 3 + 2] * norm[b * 3 + 2];
        const creasePenalty = (1.0 - Math.max(-1, Math.min(1, nDot))) * 10.0;
        const boundaryPenalty = (pA || pB) ? 0.35 : 0.0;
        const qemError = Math.max(0, evalQuadric(qSum, mx, my, mz));
        const edgeLen = Math.hypot(
          pos[a * 3] - pos[b * 3],
          pos[a * 3 + 1] - pos[b * 3 + 1],
          pos[a * 3 + 2] - pos[b * 3 + 2]
        );
        const cost = qemError + creasePenalty + boundaryPenalty + edgeLen * 0.01;
        edgeMap.set(key, { a, b, cost });
      }
    }
  }

  const edges = Array.from(edgeMap.values()).sort((e1, e2) => e1.cost - e2.cost);
  const targetTriCount = Math.max(2, Math.floor(origTriCount * (clampedPct / 100.0)));
  const maxRemovableTris = origTriCount - targetTriCount;

  let estimatedRemovedTris = 0;
  for (let i = 0; i < edges.length && estimatedRemovedTris < maxRemovableTris; i++) {
    const edge = edges[i];
    const ra = find(edge.a);
    const rb = find(edge.b);
    if (ra === rb) continue;

    const pA = protectedFlag[ra];
    const pB = protectedFlag[rb];
    if (pA && pB) continue;

    const keep = pA ? ra : (pB ? rb : ra);
    const drop = keep === ra ? rb : ra;

    if (!pA && !pB) {
      pos[keep * 3] = 0.5 * (pos[ra * 3] + pos[rb * 3]);
      pos[keep * 3 + 1] = 0.5 * (pos[ra * 3 + 1] + pos[rb * 3 + 1]);
      pos[keep * 3 + 2] = 0.5 * (pos[ra * 3 + 2] + pos[rb * 3 + 2]);
      uv[keep * 2] = 0.5 * (uv[ra * 2] + uv[rb * 2]);
      uv[keep * 2 + 1] = 0.5 * (uv[ra * 2 + 1] + uv[rb * 2 + 1]);
    }

    const ok = keep * 10, od = drop * 10;
    for (let k = 0; k < 10; k++) quadrics[ok + k] += quadrics[od + k];

    parent[drop] = keep;
    estimatedRemovedTris += 2;
  }

  const remap = new Int32Array(vCount).fill(-1);
  const outPos = [];
  const outNorm = [];
  const outUv = [];
  const outIdx = [];
  let nextVert = 0;

  for (let i = 0; i < mesh.indices.length; i += 3) {
    const a = find(mesh.indices[i]);
    const b = find(mesh.indices[i + 1]);
    const c = find(mesh.indices[i + 2]);
    if (a === b || b === c || a === c) continue;

    const tri = [a, b, c];
    for (let k = 0; k < 3; k++) {
      const v = tri[k];
      if (remap[v] === -1) {
        remap[v] = nextVert++;
        outPos.push(pos[v * 3], pos[v * 3 + 1], pos[v * 3 + 2]);
        outNorm.push(norm[v * 3], norm[v * 3 + 1], norm[v * 3 + 2]);
        outUv.push(uv[v * 2], uv[v * 2 + 1]);
      }
      outIdx.push(remap[v]);
    }
  }

  return {
    positions: new Float32Array(outPos),
    normals: new Float32Array(outNorm),
    uvs: new Float32Array(outUv),
    indices: new Uint32Array(outIdx),
    originalTriangles: origTriCount,
    reducedTriangles: outIdx.length / 3,
    vertexCount: nextVert,
  };
}
