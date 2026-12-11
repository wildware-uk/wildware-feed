package dev.wildware.agents.app.model3d

import kotlin.math.max
import kotlin.math.sqrt

/**
 * A model in one pose: every node's place in the world, and skinned meshes bent to match. Built
 * once per model; [pose] then reuses its arrays, so playing an animation allocates nothing.
 */
internal class Scene(val model: Model) {
    private val n = model.nodes.size
    private val t = FloatArray(n * 3)
    private val r = FloatArray(n * 4)
    private val s = FloatArray(n * 3)
    private val local = FloatArray(n * 16)
    val world = FloatArray(n * 16)

    /** Nodes in parent-before-child order, each with its parent (-1 for a root). Cycles are cut. */
    private val order: IntArray
    private val parentOf: IntArray

    /** One per mesh drawn: which primitive, with which matrix, from which arrays. */
    val items: List<DrawItem>

    private val jointMatrices: List<FloatArray> = model.skins.map { FloatArray(it.joints.size * 16) }
    private val scratch = FloatArray(16)
    private val animatedNodes = BooleanArray(n)

    // Mat4.fromTrs reads three-float and four-float arrays; these views copy into small scratch arrays.
    // (Declared before init, which poses the model once.)
    private val tv = FloatArray(3)
    private val rv = FloatArray(4)
    private val sv = FloatArray(3)

    init {
        val visited = BooleanArray(n)
        val orderList = IntList()
        val parents = IntList()
        val stack = ArrayDeque<Long>()
        for (root in model.roots.reversed()) stack.addLast(pack(root, -1, 0))
        while (stack.isNotEmpty()) {
            val p = stack.removeLast()
            val node = (p ushr 40).toInt()
            val parent = ((p ushr 8) and 0xFFFFFFFFL).toInt().let { if (it == 0xFFFFFFFF.toInt()) -1 else it }
            val depth = (p and 0xFF).toInt()
            if (node !in 0 until n || visited[node]) continue
            visited[node] = true
            orderList.add(node)
            parents.add(parent)
            if (depth >= 250) continue
            val children = model.nodes[node].children
            for (c in children.indices.reversed()) stack.addLast(pack(children[c], node, depth + 1))
        }
        order = orderList.toArray()
        parentOf = parents.toArray()

        val list = ArrayList<DrawItem>()
        for (node in order) {
            val nd = model.nodes[node]
            val mesh = model.meshes.getOrNull(nd.mesh ?: continue) ?: continue
            val skin = nd.skin?.takeIf { it in model.skins.indices }
            for (prim in mesh.primitives) {
                val skinned = skin != null && prim.joints != null && prim.weights != null &&
                    prim.joints.all { it >= 0 && it < model.skins[skin].joints.size }
                list += DrawItem(
                    primitive = prim,
                    node = node,
                    skin = if (skinned) skin else null,
                    positions = if (skinned) FloatArray(prim.positions.size) else prim.positions,
                    normals = if (skinned) FloatArray(prim.normals.size) else prim.normals,
                )
            }
        }
        items = list
        pose(null, 0f)
    }

    private fun pack(node: Int, parent: Int, depth: Int): Long =
        (node.toLong() shl 40) or ((parent.toLong() and 0xFFFFFFFFL) shl 8) or depth.toLong()

    /** Puts every node where [clip] has it at [time] seconds (or at rest, for null). */
    fun pose(clip: AnimationClip?, time: Float) {
        for (i in 0 until n) {
            val nd = model.nodes[i]
            nd.translation.copyInto(t, i * 3)
            nd.rotation.copyInto(r, i * 4)
            nd.scale.copyInto(s, i * 3)
        }
        val animated = animatedNodes
        animated.fill(false)
        if (clip != null) for (ch in clip.channels) {
            if (ch.node !in 0 until n) continue
            animated[ch.node] = true
            val out = when (ch.path) {
                AnimPath.Translation -> t
                AnimPath.Rotation -> r
                AnimPath.Scale -> s
            }
            Sampler.sample(ch, time, out, ch.node * ch.path.width)
        }
        for (i in 0 until n) {
            val m = model.nodes[i].matrix
            if (m != null && !animated[i]) m.copyInto(local, i * 16)
            else Mat4.fromTrs(local, t.sliceView(i * 3), r.sliceView4(i * 4), s.sliceView(i * 3, 1), i * 16)
        }
        for (i in order.indices) {
            val node = order[i]
            val parent = parentOf[i]
            if (parent < 0) local.copyInto(world, node * 16, node * 16, node * 16 + 16)
            else Mat4.mul(world, world, local, node * 16, parent * 16, node * 16)
        }
        for ((k, skin) in model.skins.withIndex()) {
            val jm = jointMatrices[k]
            for (j in skin.joints.indices) Mat4.mul(jm, world, skin.inverseBind, j * 16, skin.joints[j] * 16, j * 16)
        }
        for (item in items) if (item.skin != null) skinItem(item)
    }

    private fun FloatArray.sliceView(at: Int, which: Int = 0): FloatArray {
        val dst = if (which == 0) tv else sv
        dst[0] = this[at]; dst[1] = this[at + 1]; dst[2] = this[at + 2]
        return dst
    }
    private fun FloatArray.sliceView4(at: Int): FloatArray {
        rv[0] = this[at]; rv[1] = this[at + 1]; rv[2] = this[at + 2]; rv[3] = this[at + 3]
        return rv
    }

    /** Bends a skinned primitive's vertices by its joints, on the CPU, into its own arrays. */
    private fun skinItem(item: DrawItem) {
        val prim = item.primitive
        val joints = prim.joints!!
        val weights = prim.weights!!
        val jm = jointMatrices[item.skin!!]
        val src = prim.positions
        val srcN = prim.normals
        val dst = item.positions
        val dstN = item.normals
        val m = scratch
        for (v in 0 until prim.vertexCount) {
            for (i in 0 until 16) m[i] = 0f
            var total = 0f
            for (k in 0 until 4) {
                val w = weights[v * 4 + k]
                if (w == 0f) continue
                val base = joints[v * 4 + k] * 16
                for (i in 0 until 16) m[i] += jm[base + i] * w
                total += w
            }
            if (total < 1e-6f) {
                // Unweighted: leave it where it was.
                for (i in 0 until 16) m[i] = 0f
                m[0] = 1f; m[5] = 1f; m[10] = 1f; m[15] = 1f
            } else if (total < 0.999f || total > 1.001f) {
                val k = 1f / total
                for (i in 0 until 16) m[i] *= k
            }
            val p = v * 3
            val x = src[p]; val y = src[p + 1]; val z = src[p + 2]
            dst[p] = m[0] * x + m[4] * y + m[8] * z + m[12]
            dst[p + 1] = m[1] * x + m[5] * y + m[9] * z + m[13]
            dst[p + 2] = m[2] * x + m[6] * y + m[10] * z + m[14]
            val nx = srcN[p]; val ny = srcN[p + 1]; val nz = srcN[p + 2]
            var ox = m[0] * nx + m[4] * ny + m[8] * nz
            var oy = m[1] * nx + m[5] * ny + m[9] * nz
            var oz = m[2] * nx + m[6] * ny + m[10] * nz
            val len = sqrt(ox * ox + oy * oy + oz * oz)
            if (len > 1e-20f) { ox /= len; oy /= len; oz /= len }
            dstN[p] = ox; dstN[p + 1] = oy; dstN[p + 2] = oz
        }
    }

    /** The model matrix an item is drawn with: its node's, or none for a skinned mesh (its joints place it). */
    fun matrixOf(item: DrawItem, out: FloatArray) {
        if (item.skin != null) Mat4.identity(out) else Mat4.copy(out, world, item.node * 16)
    }

    /** The middle and radius of the model as now posed. */
    fun bounds(): Bounds {
        var minX = Float.MAX_VALUE; var minY = Float.MAX_VALUE; var minZ = Float.MAX_VALUE
        var maxX = -Float.MAX_VALUE; var maxY = -Float.MAX_VALUE; var maxZ = -Float.MAX_VALUE
        val m = FloatArray(16)
        for (item in items) {
            matrixOf(item, m)
            val p = item.positions
            var i = 0
            while (i + 2 < p.size) {
                val x = p[i]; val y = p[i + 1]; val z = p[i + 2]
                val wx = m[0] * x + m[4] * y + m[8] * z + m[12]
                val wy = m[1] * x + m[5] * y + m[9] * z + m[13]
                val wz = m[2] * x + m[6] * y + m[10] * z + m[14]
                if (wx < minX) minX = wx; if (wx > maxX) maxX = wx
                if (wy < minY) minY = wy; if (wy > maxY) maxY = wy
                if (wz < minZ) minZ = wz; if (wz > maxZ) maxZ = wz
                i += 3
            }
        }
        if (minX > maxX) return Bounds(0f, 0f, 0f, 1f)
        val dx = maxX - minX; val dy = maxY - minY; val dz = maxZ - minZ
        val radius = max(sqrt(dx * dx + dy * dy + dz * dz) / 2, 1e-4f)
        // Wild numbers in a file (huge or not numbers at all) still frame something.
        if (!radius.isFinite() || !(minX + maxX + minY + maxY + minZ + maxZ).isFinite()) return Bounds(0f, 0f, 0f, 1f)
        return Bounds((minX + maxX) / 2, (minY + maxY) / 2, (minZ + maxZ) / 2, radius)
    }
}

internal class DrawItem(
    val primitive: Primitive,
    val node: Int,
    val skin: Int?,
    /** Where to read vertices from: the primitive's own, or skinned copies [Scene.pose] fills. */
    val positions: FloatArray,
    val normals: FloatArray,
)

class Bounds(val x: Float, val y: Float, val z: Float, val radius: Float)

/** Reads an animation channel at a time. */
internal object Sampler {
    /** Writes [ch]'s value at [time] into [out] from [at]. Times before the first key hold it; after the last, hold the last. */
    fun sample(ch: Channel, time: Float, out: FloatArray, at: Int) {
        val times = ch.times
        val w = ch.path.width
        val cubic = ch.interpolation == Interpolation.CubicSpline
        // For cubic spline each key is in-tangent, value, out-tangent: the value is the middle one.
        val stride = if (cubic) w * 3 else w
        val skip = if (cubic) w else 0
        val values = ch.values
        if (times.size == 1 || time <= times[0]) {
            values.copyInto(out, at, skip, skip + w)
            return
        }
        val last = times.size - 1
        if (time >= times[last]) {
            values.copyInto(out, at, last * stride + skip, last * stride + skip + w)
            return
        }
        // The last key at or before time.
        var lo = 0
        var hi = last
        while (hi - lo > 1) {
            val mid = (lo + hi) ushr 1
            if (times[mid] <= time) lo = mid else hi = mid
        }
        val a = lo * stride + skip
        if (ch.interpolation == Interpolation.Step) {
            values.copyInto(out, at, a, a + w)
            return
        }
        val b = hi * stride + skip
        val span = times[hi] - times[lo]
        val f = if (span > 0f) ((time - times[lo]) / span).coerceIn(0f, 1f) else 0f
        if (ch.path == AnimPath.Rotation) {
            Quat.slerp(out, at, values, a, values, b, f)
        } else {
            for (k in 0 until w) out[at + k] = values[a + k] + (values[b + k] - values[a + k]) * f
        }
    }
}
