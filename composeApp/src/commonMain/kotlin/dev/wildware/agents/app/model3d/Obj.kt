package dev.wildware.agents.app.model3d

/**
 * Reads the shape out of a Wavefront .obj: `v`, `vt`, `vn` and `f` lines. Faces with more than
 * three corners become fans of triangles, and negative numbers count back from the latest
 * vertex, as the format says. Materials (.mtl) are not read: the model gets one plain material.
 */
internal object ObjReader {
    private val plain = Material(baseColor = floatArrayOf(0.78f, 0.78f, 0.8f, 1f), doubleSided = true)

    fun read(bytes: ByteArray): Model {
        // A binary file is not an OBJ: give up before reading 50 MB of noise as text.
        val probe = minOf(bytes.size, 4096)
        for (i in 0 until probe) if (bytes[i].toInt() == 0) bad("binary data")
        val text = bytes.decodeToString()

        val v = FloatList()
        val vt = FloatList()
        val vn = FloatList()
        val positions = FloatList()
        val normals = FloatList()
        val uvs = FloatList()
        val indices = IntList()
        val seen = HashMap<Long, Int>()
        var anyNormal = false
        var anyUv = false
        val corner = IntArray(64)
        var cornerCount: Int

        fun vertex(spec: String): Int {
            val parts = spec.split('/')
            fun at(i: Int, count: Int): Int {
                val s = parts.getOrNull(i)?.takeIf { it.isNotEmpty() } ?: return 0
                val n = s.toIntOrNull() ?: bad("face index '$s'")
                val index = if (n < 0) count + n + 1 else n
                if (index < 1 || index > count) bad("face index $n out of range")
                return index
            }
            val p = at(0, v.size / 3)
            if (p == 0) bad("face without a position")
            val t = at(1, vt.size / 2)
            val n = at(2, vn.size / 3)
            val key = (p.toLong() shl 42) or (t.toLong() shl 21) or n.toLong()
            seen[key]?.let { return it }
            val id = positions.size / 3
            if (id >= ModelLimits.MaxVertices) tooBig("vertices")
            positions.add(v[(p - 1) * 3], v[(p - 1) * 3 + 1], v[(p - 1) * 3 + 2])
            if (t > 0) { anyUv = true; uvs.add(vt[(t - 1) * 2], 1f - vt[(t - 1) * 2 + 1]) } else uvs.add(0f, 0f)
            if (n > 0) { anyNormal = true; normals.add(vn[(n - 1) * 3], vn[(n - 1) * 3 + 1], vn[(n - 1) * 3 + 2]) } else normals.add(0f, 0f, 0f)
            seen[key] = id
            return id
        }

        for (raw in text.lineSequence()) {
            val line = raw.trim()
            if (line.isEmpty() || line[0] == '#') continue
            val words = line.split(' ', '\t').filter { it.isNotEmpty() }
            when (words[0]) {
                "v" -> {
                    if (v.size / 3 >= ModelLimits.MaxVertices) tooBig("vertices")
                    v.add(num(words, 1), num(words, 2), num(words, 3))
                }
                "vt" -> {
                    if (vt.size / 2 >= ModelLimits.MaxVertices) tooBig("uvs")
                    vt.add(num(words, 1), words.getOrNull(2)?.toFloatOrNull() ?: 0f)
                }
                "vn" -> {
                    if (vn.size / 3 >= ModelLimits.MaxVertices) tooBig("normals")
                    vn.add(num(words, 1), num(words, 2), num(words, 3))
                }
                "f" -> {
                    cornerCount = 0
                    for (k in 1 until words.size) {
                        if (cornerCount == corner.size) bad("face with too many corners")
                        corner[cornerCount++] = vertex(words[k])
                    }
                    if (cornerCount < 3) continue
                    for (k in 1 until cornerCount - 1) {
                        if (indices.size / 3 >= ModelLimits.MaxTriangles) tooBig("triangles")
                        indices.add(corner[0]); indices.add(corner[k]); indices.add(corner[k + 1])
                    }
                }
            }
        }
        if (indices.size == 0) bad("no faces")
        val pos = positions.toArray()
        val idx = indices.toArray()
        val norm = if (anyNormal) normals.toArray().also { normalizeAll(it) } else computeNormals(pos, idx)
        val primitive = Primitive(pos, norm, if (anyUv) uvs.toArray() else null, idx, plain)
        return Model.ofMeshes(listOf(Mesh(listOf(primitive))))
    }

    private fun num(words: List<String>, i: Int): Float {
        val f = words.getOrNull(i)?.toFloatOrNull() ?: bad("number")
        return if (f.isNaN() || f.isInfinite()) 0f else f
    }
}

/** A growable FloatArray without boxing. */
internal class FloatList {
    private var data = FloatArray(1024)
    var size = 0
        private set

    operator fun get(i: Int) = data[i]

    private fun room(n: Int) {
        if (size + n > data.size) data = data.copyOf(maxOf(data.size * 2, size + n))
    }

    fun add(a: Float, b: Float) { room(2); data[size++] = a; data[size++] = b }
    fun add(a: Float, b: Float, c: Float) { room(3); data[size++] = a; data[size++] = b; data[size++] = c }
    fun toArray(): FloatArray = data.copyOf(size)
}

internal class IntList {
    private var data = IntArray(1024)
    var size = 0
        private set

    fun add(a: Int) {
        if (size == data.size) data = data.copyOf(data.size * 2)
        data[size++] = a
    }

    fun toArray(): IntArray = data.copyOf(size)
}
