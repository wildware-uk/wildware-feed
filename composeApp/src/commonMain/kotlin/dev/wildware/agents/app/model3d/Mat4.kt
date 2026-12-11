package dev.wildware.agents.app.model3d

import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan

/**
 * 4x4 matrices as 16 floats, column-major as glTF stores them: element (row r, column c) is at
 * `c * 4 + r`. Every function writes into an array it is given and allocates nothing, so the
 * renderer can call them every frame.
 */
internal object Mat4 {
    fun new(): FloatArray = FloatArray(16).also { identity(it) }

    fun identity(out: FloatArray) {
        for (i in 0 until 16) out[i] = 0f
        out[0] = 1f; out[5] = 1f; out[10] = 1f; out[15] = 1f
    }

    fun copy(out: FloatArray, a: FloatArray, aOff: Int = 0) {
        for (i in 0 until 16) out[i] = a[aOff + i]
    }

    /** out = a * b. [out] may not be [a] or [b]. */
    fun mul(out: FloatArray, a: FloatArray, b: FloatArray, outOff: Int = 0, aOff: Int = 0, bOff: Int = 0) {
        for (c in 0 until 4) {
            val b0 = b[bOff + c * 4]
            val b1 = b[bOff + c * 4 + 1]
            val b2 = b[bOff + c * 4 + 2]
            val b3 = b[bOff + c * 4 + 3]
            for (r in 0 until 4) {
                out[outOff + c * 4 + r] = a[aOff + r] * b0 + a[aOff + 4 + r] * b1 + a[aOff + 8 + r] * b2 + a[aOff + 12 + r] * b3
            }
        }
    }

    /** A translation, rotation (unit quaternion x, y, z, w) and scale, as one matrix: T * R * S. */
    fun fromTrs(out: FloatArray, t: FloatArray, q: FloatArray, s: FloatArray, outOff: Int = 0) {
        val x = q[0]; val y = q[1]; val z = q[2]; val w = q[3]
        val xx = x * x; val yy = y * y; val zz = z * z
        val xy = x * y; val xz = x * z; val yz = y * z
        val wx = w * x; val wy = w * y; val wz = w * z
        out[outOff + 0] = (1 - 2 * (yy + zz)) * s[0]
        out[outOff + 1] = (2 * (xy + wz)) * s[0]
        out[outOff + 2] = (2 * (xz - wy)) * s[0]
        out[outOff + 3] = 0f
        out[outOff + 4] = (2 * (xy - wz)) * s[1]
        out[outOff + 5] = (1 - 2 * (xx + zz)) * s[1]
        out[outOff + 6] = (2 * (yz + wx)) * s[1]
        out[outOff + 7] = 0f
        out[outOff + 8] = (2 * (xz + wy)) * s[2]
        out[outOff + 9] = (2 * (yz - wx)) * s[2]
        out[outOff + 10] = (1 - 2 * (xx + yy)) * s[2]
        out[outOff + 11] = 0f
        out[outOff + 12] = t[0]
        out[outOff + 13] = t[1]
        out[outOff + 14] = t[2]
        out[outOff + 15] = 1f
    }

    /** Inverts a general 4x4 [m] into [out]; false (with [out] the identity) when it has no inverse. */
    fun invert(out: FloatArray, m: FloatArray): Boolean {
        val a00 = m[0]; val a01 = m[1]; val a02 = m[2]; val a03 = m[3]
        val a10 = m[4]; val a11 = m[5]; val a12 = m[6]; val a13 = m[7]
        val a20 = m[8]; val a21 = m[9]; val a22 = m[10]; val a23 = m[11]
        val a30 = m[12]; val a31 = m[13]; val a32 = m[14]; val a33 = m[15]
        val b00 = a00 * a11 - a01 * a10
        val b01 = a00 * a12 - a02 * a10
        val b02 = a00 * a13 - a03 * a10
        val b03 = a01 * a12 - a02 * a11
        val b04 = a01 * a13 - a03 * a11
        val b05 = a02 * a13 - a03 * a12
        val b06 = a20 * a31 - a21 * a30
        val b07 = a20 * a32 - a22 * a30
        val b08 = a20 * a33 - a23 * a30
        val b09 = a21 * a32 - a22 * a31
        val b10 = a21 * a33 - a23 * a31
        val b11 = a22 * a33 - a23 * a32
        val det = b00 * b11 - b01 * b10 + b02 * b09 + b03 * b08 - b04 * b07 + b05 * b06
        if (det == 0f || det.isNaN() || abs(det) < 1e-30f) {
            identity(out)
            return false
        }
        val inv = 1f / det
        out[0] = (a11 * b11 - a12 * b10 + a13 * b09) * inv
        out[1] = (a02 * b10 - a01 * b11 - a03 * b09) * inv
        out[2] = (a31 * b05 - a32 * b04 + a33 * b03) * inv
        out[3] = (a22 * b04 - a21 * b05 - a23 * b03) * inv
        out[4] = (a12 * b08 - a10 * b11 - a13 * b07) * inv
        out[5] = (a00 * b11 - a02 * b08 + a03 * b07) * inv
        out[6] = (a32 * b02 - a30 * b05 - a33 * b01) * inv
        out[7] = (a20 * b05 - a22 * b02 + a23 * b01) * inv
        out[8] = (a10 * b10 - a11 * b08 + a13 * b06) * inv
        out[9] = (a01 * b08 - a00 * b10 - a03 * b06) * inv
        out[10] = (a30 * b04 - a31 * b02 + a33 * b00) * inv
        out[11] = (a21 * b02 - a20 * b04 - a23 * b00) * inv
        out[12] = (a11 * b07 - a10 * b09 - a12 * b06) * inv
        out[13] = (a00 * b09 - a01 * b07 + a02 * b06) * inv
        out[14] = (a31 * b01 - a30 * b03 - a32 * b00) * inv
        out[15] = (a20 * b03 - a21 * b01 + a22 * b00) * inv
        return true
    }

    /** A right-handed perspective projection, as OpenGL's: depth from -1 (near) to 1 (far). */
    fun perspective(out: FloatArray, fovY: Float, aspect: Float, near: Float, far: Float) {
        val f = 1f / tan(fovY / 2)
        for (i in 0 until 16) out[i] = 0f
        out[0] = f / aspect
        out[5] = f
        out[10] = (far + near) / (near - far)
        out[11] = -1f
        out[14] = 2 * far * near / (near - far)
    }

    /** A camera at [eye] looking at [target], with +Y up. */
    fun lookAt(out: FloatArray, ex: Float, ey: Float, ez: Float, tx: Float, ty: Float, tz: Float) {
        var fx = tx - ex; var fy = ty - ey; var fz = tz - ez
        var len = sqrt(fx * fx + fy * fy + fz * fz)
        if (len < 1e-12f) { identity(out); return }
        fx /= len; fy /= len; fz /= len
        // side = forward x up(0, 1, 0)
        var sx = -fz; var sy = 0f; var sz = fx
        len = sqrt(sx * sx + sz * sz)
        if (len < 1e-6f) { sx = 1f; sz = 0f } else { sx /= len; sz /= len }
        // up = side x forward
        val ux = sy * fz - sz * fy
        val uy = sz * fx - sx * fz
        val uz = sx * fy - sy * fx
        out[0] = sx; out[4] = sy; out[8] = sz
        out[1] = ux; out[5] = uy; out[9] = uz
        out[2] = -fx; out[6] = -fy; out[10] = -fz
        out[3] = 0f; out[7] = 0f; out[11] = 0f
        out[12] = -(sx * ex + sy * ey + sz * ez)
        out[13] = -(ux * ex + uy * ey + uz * ez)
        out[14] = fx * ex + fy * ey + fz * ez
        out[15] = 1f
    }
}

/** Quaternion helpers, (x, y, z, w) in four floats. */
internal object Quat {
    /** Spherical interpolation from a to b by t into [out] at [outOff]; a and b are read at their offsets. */
    fun slerp(out: FloatArray, outOff: Int, a: FloatArray, aOff: Int, b: FloatArray, bOff: Int, t: Float) {
        val ax = a[aOff]; val ay = a[aOff + 1]; val az = a[aOff + 2]; val aw = a[aOff + 3]
        var bx = b[bOff]; var by = b[bOff + 1]; var bz = b[bOff + 2]; var bw = b[bOff + 3]
        var d = ax * bx + ay * by + az * bz + aw * bw
        if (d < 0) { d = -d; bx = -bx; by = -by; bz = -bz; bw = -bw }
        val k0: Float
        val k1: Float
        if (d > 0.9995f) {
            k0 = 1 - t
            k1 = t
        } else {
            val theta = acos(d.coerceIn(-1f, 1f))
            val st = sin(theta)
            k0 = sin((1 - t) * theta) / st
            k1 = sin(t * theta) / st
        }
        var x = ax * k0 + bx * k1
        var y = ay * k0 + by * k1
        var z = az * k0 + bz * k1
        var w = aw * k0 + bw * k1
        val len = sqrt(x * x + y * y + z * z + w * w)
        if (len > 1e-12f) { x /= len; y /= len; z /= len; w /= len } else { x = 0f; y = 0f; z = 0f; w = 1f }
        out[outOff] = x; out[outOff + 1] = y; out[outOff + 2] = z; out[outOff + 3] = w
    }

    @Suppress("unused")
    fun axisAngle(out: FloatArray, x: Float, y: Float, z: Float, angle: Float) {
        val s = sin(angle / 2)
        out[0] = x * s; out[1] = y * s; out[2] = z * s; out[3] = cos(angle / 2)
    }
}
