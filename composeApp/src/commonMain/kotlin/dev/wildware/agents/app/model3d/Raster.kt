package dev.wildware.agents.app.model3d

import kotlin.math.PI
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan

/** Where the viewer looks from: turned [yaw] round the model, tipped [pitch] above it, [distance] away from [target]. */
class OrbitCamera(
    var yaw: Float,
    var pitch: Float,
    var distance: Float,
    var targetX: Float,
    var targetY: Float,
    var targetZ: Float,
    /** The model's size, which bounds how close and how far the camera may go. */
    val radius: Float,
) {
    fun copy() = OrbitCamera(yaw, pitch, distance, targetX, targetY, targetZ, radius)

    fun orbit(dYaw: Float, dPitch: Float) {
        yaw += dYaw
        pitch = (pitch + dPitch).coerceIn(-MaxPitch, MaxPitch)
    }

    fun zoom(factor: Float) {
        distance = (distance * factor).coerceIn(radius * 0.05f, radius * 50f)
    }

    /** Slides the target so the model follows a drag of [dx], [dy] pixels on a view [viewHeight] pixels tall. */
    fun pan(dx: Float, dy: Float, viewHeight: Float) {
        if (viewHeight <= 0f) return
        val perPixel = 2 * distance * tan(FovY / 2) / viewHeight
        val sy = sin(yaw); val cy = cos(yaw); val sp = sin(pitch); val cp = cos(pitch)
        // Camera right and up, in world space.
        val rx = cy; val rz = -sy
        val ux = -sp * sy; val uy = cp; val uz = -sp * cy
        targetX += (-rx * dx + ux * dy) * perPixel
        targetY += (uy * dy) * perPixel
        targetZ += (-rz * dx + uz * dy) * perPixel
    }

    internal fun eye(out: FloatArray) {
        val cp = cos(pitch)
        out[0] = targetX + distance * cp * sin(yaw)
        out[1] = targetY + distance * sin(pitch)
        out[2] = targetZ + distance * cp * cos(yaw)
    }

    companion object {
        const val FovY = (40 * PI / 180).toFloat()
        private const val MaxPitch = (89 * PI / 180).toFloat()

        /** A three-quarter view that fits the whole of [b] in frame. */
        fun framing(b: Bounds) = OrbitCamera(
            yaw = (35 * PI / 180).toFloat(),
            pitch = (25 * PI / 180).toFloat(),
            distance = b.radius / sin(FovY / 2) * 1.1f,
            targetX = b.x, targetY = b.y, targetZ = b.z,
            radius = b.radius,
        )
    }
}

/**
 * A software renderer: draws a [Scene] into an ARGB pixel array with a depth buffer, Lambert light
 * plus ambient, and nearest-pixel textures. Its buffers only ever grow and its inner loops
 * allocate nothing, so it can draw every frame of a drag.
 */
internal class Renderer {
    var width = 0
        private set
    var height = 0
        private set

    /** ARGB, row by row. */
    var pixels = IntArray(0)
        private set

    /** 1/w of the nearest surface so far; bigger is closer, 0 is empty. */
    private var depth = FloatArray(0)

    private val view = FloatArray(16)
    private val proj = FloatArray(16)
    private val model = FloatArray(16)
    private val mv = FloatArray(16)
    private val mvp = FloatArray(16)
    private val eye = FloatArray(3)

    // Per vertex, for the item being drawn: clip-space position and light for front and back faces.
    private var cx = FloatArray(0)
    private var cy = FloatArray(0)
    private var cz = FloatArray(0)
    private var cw = FloatArray(0)
    private var lf = FloatArray(0)
    private var lb = FloatArray(0)

    // A triangle cut by the near plane has at most four corners: x, y, z, w, u, v, front light, back light.
    private val poly = FloatArray(4 * Attrs)
    private val tri = FloatArray(3 * Attrs)

    // The material being drawn.
    private var tex: IntArray? = null
    private var texW = 0
    private var texH = 0
    private var baseR = 1f
    private var baseG = 1f
    private var baseB = 1f
    private var baseA = 1f
    private var cutoff = -1f

    fun render(scene: Scene, camera: OrbitCamera, w: Int, h: Int, background: Int): IntArray {
        resize(w, h)
        pixels.fill(background, 0, w * h)
        depth.fill(0f, 0, w * h)
        camera.eye(eye)
        Mat4.lookAt(view, eye[0], eye[1], eye[2], camera.targetX, camera.targetY, camera.targetZ)
        val near = max(camera.distance - camera.radius * 1.5f, camera.distance * 0.01f).coerceAtLeast(1e-5f)
        val far = camera.distance + camera.radius * 4f
        Mat4.perspective(proj, OrbitCamera.FovY, w.toFloat() / h, near, far)
        for (item in scene.items) {
            scene.matrixOf(item, model)
            Mat4.mul(mv, view, model)
            Mat4.mul(mvp, proj, mv)
            drawItem(item)
        }
        return pixels
    }

    private fun resize(w: Int, h: Int) {
        require(w > 0 && h > 0)
        width = w
        height = h
        if (pixels.size < w * h) {
            pixels = IntArray(w * h)
            depth = FloatArray(w * h)
        }
    }

    private fun drawItem(item: DrawItem) {
        val prim = item.primitive
        val count = prim.vertexCount
        if (cx.size < count) {
            val size = max(count, cx.size * 2)
            cx = FloatArray(size); cy = FloatArray(size); cz = FloatArray(size); cw = FloatArray(size)
            lf = FloatArray(size); lb = FloatArray(size)
        }
        val m = mvp
        val n = mv
        val p = item.positions
        val nr = item.normals
        for (v in 0 until count) {
            val i = v * 3
            val x = p[i]; val y = p[i + 1]; val z = p[i + 2]
            cx[v] = m[0] * x + m[4] * y + m[8] * z + m[12]
            cy[v] = m[1] * x + m[5] * y + m[9] * z + m[13]
            cz[v] = m[2] * x + m[6] * y + m[10] * z + m[14]
            cw[v] = m[3] * x + m[7] * y + m[11] * z + m[15]
            val nx = nr[i]; val ny = nr[i + 1]; val nz = nr[i + 2]
            val vx = n[0] * nx + n[4] * ny + n[8] * nz
            val vy = n[1] * nx + n[5] * ny + n[9] * nz
            val vz = n[2] * nx + n[6] * ny + n[10] * nz
            val len = sqrt(vx * vx + vy * vy + vz * vz)
            val d = if (len > 1e-20f) (vx * LightX + vy * LightY + vz * LightZ) / len else 0f
            lf[v] = Ambient + Diffuse * max(d, 0f)
            lb[v] = Ambient + Diffuse * max(-d, 0f)
        }

        val mat = prim.material
        val texture = mat.texture
        tex = if (prim.uvs != null) texture?.pixels else null
        texW = texture?.width ?: 0
        texH = texture?.height ?: 0
        baseR = mat.baseColor[0]; baseG = mat.baseColor[1]; baseB = mat.baseColor[2]; baseA = mat.baseColor[3]
        cutoff = mat.alphaCutoff ?: -1f
        val cull = !mat.doubleSided
        val uv = prim.uvs
        val idx = prim.indices

        var t = 0
        while (t + 2 < idx.size) {
            val a = idx[t]; val b = idx[t + 1]; val c = idx[t + 2]
            t += 3
            val da = cz[a] + cw[a]
            val db = cz[b] + cw[b]
            val dc = cz[c] + cw[c]
            if (da < 0f && db < 0f && dc < 0f) continue
            // Quick reject: wholly off one side of the screen.
            if (cx[a] > cw[a] && cx[b] > cw[b] && cx[c] > cw[c]) continue
            if (cx[a] < -cw[a] && cx[b] < -cw[b] && cx[c] < -cw[c]) continue
            if (cy[a] > cw[a] && cy[b] > cw[b] && cy[c] > cw[c]) continue
            if (cy[a] < -cw[a] && cy[b] < -cw[b] && cy[c] < -cw[c]) continue
            load(tri, 0, a, uv)
            load(tri, 1, b, uv)
            load(tri, 2, c, uv)
            if (da >= 0f && db >= 0f && dc >= 0f) {
                project(tri, 0, 1, 2, cull)
            } else {
                // Cut against the near plane (z = -w) and draw what is left, a triangle or a quad.
                var corners = 0
                for (k in 0 until 3) {
                    val k2 = (k + 1) % 3
                    val d1 = tri[k * Attrs + 2] + tri[k * Attrs + 3]
                    val d2 = tri[k2 * Attrs + 2] + tri[k2 * Attrs + 3]
                    if (d1 >= 0f) {
                        for (q in 0 until Attrs) poly[corners * Attrs + q] = tri[k * Attrs + q]
                        corners++
                    }
                    if ((d1 >= 0f) != (d2 >= 0f)) {
                        val f = d1 / (d1 - d2)
                        for (q in 0 until Attrs) {
                            val x1 = tri[k * Attrs + q]
                            poly[corners * Attrs + q] = x1 + (tri[k2 * Attrs + q] - x1) * f
                        }
                        corners++
                    }
                }
                if (corners >= 3) project(poly, 0, 1, 2, cull)
                if (corners == 4) project(poly, 0, 2, 3, cull)
            }
        }
    }

    private fun load(dst: FloatArray, slot: Int, v: Int, uv: FloatArray?) {
        val o = slot * Attrs
        dst[o] = cx[v]; dst[o + 1] = cy[v]; dst[o + 2] = cz[v]; dst[o + 3] = cw[v]
        if (uv != null) { dst[o + 4] = uv[v * 2]; dst[o + 5] = uv[v * 2 + 1] } else { dst[o + 4] = 0f; dst[o + 5] = 0f }
        dst[o + 6] = lf[v]; dst[o + 7] = lb[v]
    }

    /** Turns three clip-space corners of [src] into screen space and fills the triangle. */
    private fun project(src: FloatArray, i0: Int, i1: Int, i2: Int, cull: Boolean) {
        val w = width.toFloat()
        val h = height.toFloat()
        val o0 = i0 * Attrs; val o1 = i1 * Attrs; val o2 = i2 * Attrs
        val iw0 = 1f / max(src[o0 + 3], 1e-6f)
        val iw1 = 1f / max(src[o1 + 3], 1e-6f)
        val iw2 = 1f / max(src[o2 + 3], 1e-6f)
        val x0 = (src[o0] * iw0 * 0.5f + 0.5f) * w
        val y0 = (0.5f - src[o0 + 1] * iw0 * 0.5f) * h
        val x1 = (src[o1] * iw1 * 0.5f + 0.5f) * w
        val y1 = (0.5f - src[o1 + 1] * iw1 * 0.5f) * h
        val x2 = (src[o2] * iw2 * 0.5f + 0.5f) * w
        val y2 = (0.5f - src[o2 + 1] * iw2 * 0.5f) * h
        val area = (x1 - x0) * (y2 - y0) - (x2 - x0) * (y1 - y0)
        if (area == 0f || area.isNaN()) return
        // Counter-clockwise on screen is clockwise in y-up space: a front face has negative area here.
        val front = area < 0f
        if (!front && cull) return
        val l = if (front) 6 else 7
        if (area > 0f) {
            fill(
                x0, y0, iw0, src[o0 + 4], src[o0 + 5], src[o0 + l],
                x1, y1, iw1, src[o1 + 4], src[o1 + 5], src[o1 + l],
                x2, y2, iw2, src[o2 + 4], src[o2 + 5], src[o2 + l],
                area,
            )
        } else {
            fill(
                x0, y0, iw0, src[o0 + 4], src[o0 + 5], src[o0 + l],
                x2, y2, iw2, src[o2 + 4], src[o2 + 5], src[o2 + l],
                x1, y1, iw1, src[o1 + 4], src[o1 + 5], src[o1 + l],
                -area,
            )
        }
    }

    /** Fills one triangle whose corners wind so [area] is positive. */
    private fun fill(
        x0: Float, y0: Float, iw0: Float, u0: Float, v0: Float, l0: Float,
        x1: Float, y1: Float, iw1: Float, u1: Float, v1: Float, l1: Float,
        x2: Float, y2: Float, iw2: Float, u2: Float, v2: Float, l2: Float,
        area: Float,
    ) {
        val w = width
        val h = height
        val minX = max(0, floor(min(x0, min(x1, x2))).toInt())
        val maxX = min(w - 1, ceil(max(x0, max(x1, x2))).toInt())
        val minY = max(0, floor(min(y0, min(y1, y2))).toInt())
        val maxY = min(h - 1, ceil(max(y0, max(y1, y2))).toInt())
        if (minX > maxX || minY > maxY) return
        val inv = 1f / area
        // Edge functions: e0 is the weight of corner 0 (edge 1 to 2), and so on.
        val a0 = (y1 - y2) * inv; val b0 = (x2 - x1) * inv
        val a1 = (y2 - y0) * inv; val b1 = (x0 - x2) * inv
        val a2 = (y0 - y1) * inv; val b2 = (x1 - x0) * inv
        val px = minX + 0.5f
        var py = minY + 0.5f
        var r0 = ((x2 - x1) * (py - y1) - (y2 - y1) * (px - x1)) * inv
        var r1 = ((x0 - x2) * (py - y2) - (y0 - y2) * (px - x2)) * inv
        var r2 = ((x1 - x0) * (py - y0) - (y1 - y0) * (px - x0)) * inv
        val uw0 = u0 * iw0; val uw1 = u1 * iw1; val uw2 = u2 * iw2
        val vw0 = v0 * iw0; val vw1 = v1 * iw1; val vw2 = v2 * iw2
        val texture = tex
        val tw = texW
        val th = texH
        val px32 = pixels
        val dp = depth
        val solidR = baseR * 255f
        val solidG = baseG * 255f
        val solidB = baseB * 255f
        val cut = cutoff
        for (y in minY..maxY) {
            var e0 = r0; var e1 = r1; var e2 = r2
            var at = y * w + minX
            for (x in minX..maxX) {
                if (e0 >= 0f && e1 >= 0f && e2 >= 0f) {
                    val iw = e0 * iw0 + e1 * iw1 + e2 * iw2
                    if (iw > dp[at]) {
                        val light = e0 * l0 + e1 * l1 + e2 * l2
                        var r: Float
                        var g: Float
                        var b: Float
                        var keep = true
                        if (texture != null) {
                            val iz = 1f / iw
                            val u = (e0 * uw0 + e1 * uw1 + e2 * uw2) * iz
                            val v = (e0 * vw0 + e1 * vw1 + e2 * vw2) * iz
                            var tx = ((u - floor(u)) * tw).toInt()
                            var ty = ((v - floor(v)) * th).toInt()
                            if (tx >= tw) tx = tw - 1; if (tx < 0) tx = 0
                            if (ty >= th) ty = th - 1; if (ty < 0) ty = 0
                            val texel = texture[ty * tw + tx]
                            if (cut >= 0f && ((texel ushr 24) / 255f) * baseA < cut) keep = false
                            r = ((texel shr 16) and 0xFF) * baseR
                            g = ((texel shr 8) and 0xFF) * baseG
                            b = (texel and 0xFF) * baseB
                        } else {
                            if (cut >= 0f && baseA < cut) keep = false
                            r = solidR; g = solidG; b = solidB
                        }
                        if (keep) {
                            r *= light; g *= light; b *= light
                            val ri = if (r >= 255f) 255 else if (r <= 0f) 0 else r.toInt()
                            val gi = if (g >= 255f) 255 else if (g <= 0f) 0 else g.toInt()
                            val bi = if (b >= 255f) 255 else if (b <= 0f) 0 else b.toInt()
                            px32[at] = (0xFF shl 24) or (ri shl 16) or (gi shl 8) or bi
                            dp[at] = iw
                        }
                    }
                }
                e0 += a0; e1 += a1; e2 += a2
                at++
            }
            r0 += b0; r1 += b1; r2 += b2
            py += 1f
        }
    }

    companion object {
        private const val Attrs = 8
        private const val Ambient = 0.38f
        private const val Diffuse = 0.7f

        // A light over the viewer's left shoulder, in view space (the camera looks down -z).
        private val lightLen = sqrt(0.35f * 0.35f + 0.6f * 0.6f + 0.72f * 0.72f)
        private val LightX = -0.35f / lightLen
        private val LightY = 0.6f / lightLen
        private val LightZ = 0.72f / lightLen
    }
}
