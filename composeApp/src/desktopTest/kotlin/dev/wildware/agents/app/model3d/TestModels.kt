package dev.wildware.agents.app.model3d

import org.jetbrains.skia.EncodedImageFormat
import org.jetbrains.skia.Surface
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.io.encoding.Base64
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/** Models built by hand, byte by byte, for the tests. */
internal object TestModels {
    /** A one-colour PNG, [w] by [h]. */
    fun png(w: Int, h: Int, argb: Int): ByteArray {
        val surface = Surface.makeRasterN32Premul(w, h)
        surface.canvas.clear(argb)
        return surface.makeImageSnapshot().encodeToData(EncodedImageFormat.PNG)!!.bytes
    }

    /** Collects buffer views into one binary buffer, each 4-byte aligned. */
    class Bin {
        private val out = ByteArrayOutputStream()
        val views = ArrayList<String>()

        fun add(bytes: ByteArray): Int {
            while (out.size() % 4 != 0) out.write(0)
            views += """{"buffer":0,"byteOffset":${out.size()},"byteLength":${bytes.size}}"""
            out.write(bytes)
            return views.size - 1
        }

        fun floats(vararg f: Float): Int = add(ByteBuffer.allocate(f.size * 4).order(ByteOrder.LITTLE_ENDIAN).apply { f.forEach { putFloat(it) } }.array())
        fun shorts(vararg s: Int): Int = add(ByteBuffer.allocate(s.size * 2).order(ByteOrder.LITTLE_ENDIAN).apply { s.forEach { putShort(it.toShort()) } }.array())
        fun bytes(vararg b: Int): Int = add(ByteArray(b.size) { b[it].toByte() })

        fun bytes(): ByteArray {
            while (out.size() % 4 != 0) out.write(0)
            return out.toByteArray()
        }
    }

    fun glb(json: String, bin: ByteArray?): ByteArray {
        var jsonBytes = json.encodeToByteArray()
        while (jsonBytes.size % 4 != 0) jsonBytes += ' '.code.toByte()
        val total = 12 + 8 + jsonBytes.size + (if (bin != null) 8 + bin.size else 0)
        val b = ByteBuffer.allocate(total).order(ByteOrder.LITTLE_ENDIAN)
        b.putInt(0x46546C67).putInt(2).putInt(total)
        b.putInt(jsonBytes.size).putInt(0x4E4F534A).put(jsonBytes)
        if (bin != null) b.putInt(bin.size).putInt(0x004E4942).put(bin)
        return b.array()
    }

    /** The cube's corners: the bottom four at y = -1, the top four at y = 1. */
    val cubePositions = floatArrayOf(
        -1f, -1f, -1f, 1f, -1f, -1f, 1f, -1f, 1f, -1f, -1f, 1f,
        -1f, 1f, -1f, 1f, 1f, -1f, 1f, 1f, 1f, -1f, 1f, 1f,
    )

    val cubeIndices = intArrayOf(
        0, 1, 2, 0, 2, 3, // bottom
        4, 6, 5, 4, 7, 6, // top
        0, 4, 5, 0, 5, 1, // back
        3, 2, 6, 3, 6, 7, // front
        0, 3, 7, 0, 7, 4, // left
        1, 5, 6, 1, 6, 2, // right
    )

    /**
     * A textured cube skinned to two bones: the bottom half to the root bone, the top half to a
     * child bone one unit up, which the "Lift" animation moves from y = 1 to y = 3 over a second.
     */
    fun skinnedCubeGlb(): ByteArray {
        val bin = Bin()
        val pos = bin.floats(*cubePositions)
        val uv = bin.floats(*FloatArray(16) { if (it % 2 == 0) (it / 2 % 2).toFloat() else (it / 4 % 2).toFloat() })
        val idx = bin.shorts(*cubeIndices)
        val joints = bin.bytes(*IntArray(32) { if (it % 4 == 0 && it / 4 >= 4) 1 else 0 })
        val weights = bin.floats(*FloatArray(32) { if (it % 4 == 0) 1f else 0f })
        // Inverse bind matrices: identity for the root, a move down by one for the child at y = 1.
        val ibm = bin.floats(
            1f, 0f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 0f, 1f,
            1f, 0f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 0f, 1f, 0f, 0f, -1f, 0f, 1f,
        )
        val times = bin.floats(0f, 1f)
        val values = bin.floats(0f, 1f, 0f, 0f, 3f, 0f)
        val image = bin.add(png(2, 2, 0xFFFF0000.toInt()))
        val json = """
        {
          "asset": {"version": "2.0"},
          "scene": 0,
          "scenes": [{"nodes": [0, 1]}],
          "nodes": [
            {"name": "cube", "mesh": 0, "skin": 0},
            {"name": "root", "children": [2]},
            {"name": "tip", "translation": [0, 1, 0]}
          ],
          "meshes": [{"primitives": [{
            "attributes": {"POSITION": 0, "TEXCOORD_0": 1, "JOINTS_0": 3, "WEIGHTS_0": 4},
            "indices": 2, "material": 0
          }]}],
          "materials": [{"pbrMetallicRoughness": {"baseColorTexture": {"index": 0}, "baseColorFactor": [1, 1, 1, 1]}}],
          "textures": [{"source": 0}],
          "images": [{"bufferView": $image, "mimeType": "image/png"}],
          "skins": [{"joints": [1, 2], "inverseBindMatrices": 5}],
          "animations": [{"name": "Lift", "samplers": [{"input": 6, "output": 7, "interpolation": "LINEAR"}],
            "channels": [{"sampler": 0, "target": {"node": 2, "path": "translation"}}]}],
          "accessors": [
            {"bufferView": $pos, "componentType": 5126, "count": 8, "type": "VEC3"},
            {"bufferView": $uv, "componentType": 5126, "count": 8, "type": "VEC2"},
            {"bufferView": $idx, "componentType": 5123, "count": 36, "type": "SCALAR"},
            {"bufferView": $joints, "componentType": 5121, "count": 8, "type": "VEC4"},
            {"bufferView": $weights, "componentType": 5126, "count": 8, "type": "VEC4"},
            {"bufferView": $ibm, "componentType": 5126, "count": 2, "type": "MAT4"},
            {"bufferView": $times, "componentType": 5126, "count": 2, "type": "SCALAR"},
            {"bufferView": $values, "componentType": 5126, "count": 2, "type": "VEC3"}
          ],
          "bufferViews": [${bin.views.joinToString(",")}],
          "buffers": [{"byteLength": ${bin.bytes().size}}]
        }
        """.trimIndent()
        return glb(json, bin.bytes())
    }

    /** A plain cube as a .gltf, its buffer inside it as a data URI (or, with [external], beside it in a file). */
    fun cubeGltf(external: Boolean = false): ByteArray {
        val bin = Bin()
        val pos = bin.floats(*cubePositions)
        val idx = bin.shorts(*cubeIndices)
        val data = bin.bytes()
        val uri = if (external) "cube.bin" else "data:application/octet-stream;base64," + Base64.encode(data)
        return """
        {
          "asset": {"version": "2.0"},
          "scenes": [{"nodes": [0]}],
          "nodes": [{"mesh": 0}],
          "meshes": [{"primitives": [{"attributes": {"POSITION": 0}, "indices": 1}]}],
          "accessors": [
            {"bufferView": $pos, "componentType": 5126, "count": 8, "type": "VEC3"},
            {"bufferView": $idx, "componentType": 5123, "count": 36, "type": "SCALAR"}
          ],
          "bufferViews": [${bin.views.joinToString(",")}],
          "buffers": [{"byteLength": ${data.size}, "uri": "$uri"}]
        }
        """.trimIndent().encodeToByteArray()
    }

    /** A UV sphere with about [triangles] triangles and a checker texture: the timing test's model. */
    fun sphere(triangles: Int): Model {
        val rings = kotlin.math.sqrt(triangles / 2.0).toInt().coerceAtLeast(3)
        val segments = rings
        val positions = ArrayList<Float>()
        val uvs = ArrayList<Float>()
        for (r in 0..rings) {
            val phi = PI * r / rings
            for (s in 0..segments) {
                val theta = 2 * PI * s / segments
                positions += (sin(phi) * cos(theta)).toFloat(); positions += cos(phi).toFloat(); positions += (sin(phi) * sin(theta)).toFloat()
                uvs += s.toFloat() / segments; uvs += r.toFloat() / rings
            }
        }
        val indices = ArrayList<Int>()
        for (r in 0 until rings) for (s in 0 until segments) {
            val a = r * (segments + 1) + s
            val b = a + segments + 1
            indices += listOf(a, a + 1, b, a + 1, b + 1, b)
        }
        val pos = positions.toFloatArray()
        val idx = indices.toIntArray()
        val checker = IntArray(256 * 256) { i -> if (((i % 256) / 32 + (i / 256) / 32) % 2 == 0) 0xFFE0E0E0.toInt() else 0xFF3060A0.toInt() }
        val material = Material(texture = Texture(256, 256, checker))
        return Model.ofMeshes(listOf(Mesh(listOf(Primitive(pos, computeNormals(pos, idx), uvs.toFloatArray(), idx, material)))))
    }
}
