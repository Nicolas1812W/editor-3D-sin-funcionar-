/**
 * Lightweight zero-dependency 3D linear algebra & 6-plane Frustum Culling math module
 * optimized for steady 30/60 FPS mobile WebGL2 execution with zero per-frame GC allocations.
 */

const _tmpMat4 = new Float32Array(16);

export function mat4Identity(out = new Float32Array(16)) {
  out.fill(0);
  out[0] = 1; out[5] = 1; out[10] = 1; out[15] = 1;
  return out;
}

export function mat4Perspective(fovRad, aspect, near, far, out = new Float32Array(16)) {
  const f = 1.0 / Math.tan(fovRad / 2);
  const nf = 1 / (near - far);
  out.fill(0);
  out[0] = f / aspect;
  out[5] = f;
  out[10] = (far + near) * nf;
  out[11] = -1;
  out[14] = 2 * far * near * nf;
  return out;
}

export function mat4Ortho(left, right, bottom, top, near, far, out = new Float32Array(16)) {
  const lr = 1 / (left - right);
  const bt = 1 / (bottom - top);
  const nf = 1 / (near - far);
  out.fill(0);
  out[0] = -2 * lr;
  out[5] = -2 * bt;
  out[10] = 2 * nf;
  out[12] = (left + right) * lr;
  out[13] = (top + bottom) * bt;
  out[14] = (far + near) * nf;
  out[15] = 1;
  return out;
}

export function mat4LookAt(eye, target, up, out = new Float32Array(16)) {
  let zx = eye[0] - target[0];
  let zy = eye[1] - target[1];
  let zz = eye[2] - target[2];
  let len = Math.hypot(zx, zy, zz);
  if (len < 1e-6) { zz = 1; len = 1; }
  zx /= len; zy /= len; zz /= len;

  let xx = up[1] * zz - up[2] * zy;
  let xy = up[2] * zx - up[0] * zz;
  let xz = up[0] * zy - up[1] * zx;
  len = Math.hypot(xx, xy, xz);
  if (len < 1e-6) { xx = 1; xy = 0; xz = 0; } else { xx /= len; xy /= len; xz /= len; }

  const yx = zy * xz - zz * xy;
  const yy = zz * xx - zx * xz;
  const yz = zx * xy - zy * xx;

  out[0] = xx; out[1] = yx; out[2] = zx; out[3] = 0;
  out[4] = xy; out[5] = yy; out[6] = zy; out[7] = 0;
  out[8] = xz; out[9] = yz; out[10] = zz; out[11] = 0;
  out[12] = -(xx * eye[0] + xy * eye[1] + xz * eye[2]);
  out[13] = -(yx * eye[0] + yy * eye[1] + yz * eye[2]);
  out[14] = -(zx * eye[0] + zy * eye[1] + zz * eye[2]);
  out[15] = 1;
  return out;
}

export function mat4Multiply(a, b, out = new Float32Array(16)) {
  for (let c = 0; c < 4; c++) {
    const c4 = c * 4;
    const b0 = b[c4], b1 = b[c4 + 1], b2 = b[c4 + 2], b3 = b[c4 + 3];
    _tmpMat4[c4]     = a[0] * b0 + a[4] * b1 + a[8]  * b2 + a[12] * b3;
    _tmpMat4[c4 + 1] = a[1] * b0 + a[5] * b1 + a[9]  * b2 + a[13] * b3;
    _tmpMat4[c4 + 2] = a[2] * b0 + a[6] * b1 + a[10] * b2 + a[14] * b3;
    _tmpMat4[c4 + 3] = a[3] * b0 + a[7] * b1 + a[11] * b2 + a[15] * b3;
  }
  out.set(_tmpMat4);
  return out;
}

/**
 * Extracts 6 normalized frustum planes (Left, Right, Bottom, Top, Near, Far)
 * into a pre-allocated Float32Array(24) with zero heap allocations.
 */
export function extractFrustumPlanesFlat(vp, out24) {
  const write = (offset, a, b, c, d) => {
    const len = Math.hypot(a, b, c) || 1;
    const inv = 1.0 / len;
    out24[offset]     = a * inv;
    out24[offset + 1] = b * inv;
    out24[offset + 2] = c * inv;
    out24[offset + 3] = d * inv;
  };
  write(0,  vp[3] + vp[0], vp[7] + vp[4], vp[11] + vp[8],  vp[15] + vp[12]); // Left
  write(4,  vp[3] - vp[0], vp[7] - vp[4], vp[11] - vp[8],  vp[15] - vp[12]); // Right
  write(8,  vp[3] + vp[1], vp[7] + vp[5], vp[11] + vp[9],  vp[15] + vp[13]); // Bottom
  write(12, vp[3] - vp[1], vp[7] - vp[5], vp[11] - vp[9],  vp[15] - vp[13]); // Top
  write(16, vp[3] + vp[2], vp[7] + vp[6], vp[11] + vp[10], vp[15] + vp[14]); // Near
  write(20, vp[3] - vp[2], vp[7] - vp[6], vp[11] - vp[10], vp[15] - vp[14]); // Far
  return out24;
}

/**
 * Zero-allocation AABB vs 6-plane frustum test reading from a flat Float32Array(24).
 */
export function isAabbInFrustumFlat(planes24, min, max) {
  for (let o = 0; o < 24; o += 4) {
    const a = planes24[o];
    const b = planes24[o + 1];
    const c = planes24[o + 2];
    const d = planes24[o + 3];
    const px = a >= 0 ? max[0] : min[0];
    const py = b >= 0 ? max[1] : min[1];
    const pz = c >= 0 ? max[2] : min[2];
    if (a * px + b * py + c * pz + d < 0) {
      return false;
    }
  }
  return true;
}

export function hexToRgbNormalized(hex) {
  const clean = (hex || "#06B6D4").replace("#", "");
  const num = parseInt(clean, 16);
  if (Number.isNaN(num)) return new Float32Array([0.02, 0.71, 0.83]);
  return new Float32Array([
    ((num >> 16) & 255) / 255,
    ((num >> 8) & 255) / 255,
    (num & 255) / 255,
  ]);
}
