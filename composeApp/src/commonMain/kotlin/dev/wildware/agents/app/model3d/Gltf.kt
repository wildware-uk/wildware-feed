package dev.wildware.agents.app.model3d

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull
import kotlin.io.encoding.Base64

/**
 * Reads glTF 2.0: a .glb, or a .gltf whose buffers and pictures are inside it as `data:` URIs.
 * The file is untrusted: every index, offset and count is checked before it is used, and counts
 * are capped before anything is allocated for them.
 */
internal class GltfReader(private val decodeImage: (ByteArray) -> Texture?) {
    fun read(bytes: ByteArray): Model {
        if (isGlb(bytes)) return readGlb(bytes)
        val text = bytes.decodeToString().trimStart('﻿')
        if (!text.trimStart().startsWith("{")) bad("not glTF")
        return readJson(text, bin = null, external = true)
    }

    private fun readGlb(bytes: ByteArray): Model {
        if (bytes.size < 20) bad("short GLB")
        val version = u32(bytes, 4)
        if (version != 2L) bad("GLB version $version")
        val length = u32(bytes, 8)
        if (length > bytes.size) bad("GLB cut short")
        var at = 12
        var json: String? = null
        var bin: Bin? = null
        while (at + 8 <= length) {
            val chunkLength = u32(bytes, at)
            val type = u32(bytes, at + 4)
            val start = at + 8
            if (chunkLength > length - start) bad("GLB chunk past the end")
            val end = start + chunkLength.toInt()
            when (type) {
                0x4E4F534AL -> if (json == null) json = bytes.decodeToString(start, end)
                0x004E4942L -> if (bin == null) bin = Bin(bytes, start, end - start)
            }
            // Chunks are 4-byte aligned.
            at = end + ((4 - (end and 3)) and 3)
        }
        return readJson(json ?: bad("GLB has no JSON"), bin, external = false)
    }

    /** A slice of a byte array: a buffer. */
    private class Bin(val bytes: ByteArray, val offset: Int, val length: Int)

    private fun readJson(text: String, bin: Bin?, external: Boolean): Model {
        val root = try {
            Json.parseToJsonElement(text) as? JsonObject ?: bad("JSON is not an object")
        } catch (e: ModelException) {
            throw e
        } catch (e: Exception) {
            bad("bad JSON")
        }
        val asset = root.obj("asset")
        val version = asset?.str("version")
        if (version != null && !version.startsWith("2")) bad("glTF version $version")

        val buffers = root.arr("buffers").mapIndexed { i, el ->
            val o = el as? JsonObject ?: bad("buffer $i")
            val uri = o.str("uri")
            when {
                uri == null -> if (i == 0 && bin != null) bin else null
                uri.startsWith("data:") -> dataUri(uri)?.let { Bin(it, 0, it.size) } ?: bad("buffer $i data URI")
                else -> if (external) throw ModelException(ModelProblem.NeedsGlb, "external buffer") else null
            }
        }
        val views = root.arr("bufferViews").map { el ->
            val o = el as? JsonObject ?: bad("bufferView")
            val buffer = buffers.getOrNull(o.int("buffer") ?: -1)
            val offset = o.long("byteOffset") ?: 0
            val length = o.long("byteLength") ?: bad("bufferView length")
            val stride = o.int("byteStride") ?: 0
            if (buffer != null && (offset < 0 || length < 0 || offset + length > buffer.length)) bad("bufferView out of range")
            if (stride != 0 && (stride < 4 || stride > 252)) bad("bufferView stride")
            View(buffer, offset.toInt(), length.toInt(), stride)
        }
        val accessors = root.arr("accessors").map { el ->
            val o = el as? JsonObject ?: bad("accessor")
            val type = when (o.str("type")) {
                "SCALAR" -> 1; "VEC2" -> 2; "VEC3" -> 3; "VEC4" -> 4; "MAT2" -> 4; "MAT3" -> 9; "MAT4" -> 16
                else -> bad("accessor type")
            }
            val component = o.int("componentType") ?: bad("accessor componentType")
            val count = o.long("count") ?: bad("accessor count")
            if (count < 0) bad("accessor count")
            if (count > Int.MAX_VALUE / 16) tooBig("accessor count $count")
            Accessor(o.int("bufferView"), o.long("byteOffset") ?: 0, component, type, count.toInt(), o.bool("normalized") ?: false)
        }

        val images = root.arr("images")
        val textures = root.arr("textures")
        if (external) {
            // A .gltf whose pictures sit beside it can't be shown from one file.
            images.forEach { el -> val uri = (el as? JsonObject)?.str("uri"); if (uri != null && !uri.startsWith("data:")) throw ModelException(ModelProblem.NeedsGlb, "external image") }
        }
        val reader = Reads(views, accessors)
        val decoded = HashMap<Int, Texture?>()
        fun texture(index: Int): Texture? {
            if (decoded.size >= ModelLimits.MaxTextures && index !in decoded) return null
            return decoded.getOrPut(index) {
                val tex = textures.getOrNull(index) as? JsonObject ?: return@getOrPut null
                val source = tex.int("source") ?: return@getOrPut null
                val image = images.getOrNull(source) as? JsonObject ?: return@getOrPut null
                val data = image.str("uri")?.let { if (it.startsWith("data:")) dataUri(it) else null }
                    ?: image.int("bufferView")?.let { reader.viewBytes(it) }
                    ?: return@getOrPut null
                runCatching { decodeImage(data) }.getOrNull()?.let(::shrink)
            }
        }
        val materials = root.arr("materials").map { el ->
            val o = el as? JsonObject ?: return@map Material()
            val pbr = o.obj("pbrMetallicRoughness")
            val factor = pbr?.arr("baseColorFactor")?.mapNotNull { (it as? JsonPrimitive)?.doubleOrNull?.toFloat() }
            val color = if (factor != null && factor.size == 4) FloatArray(4) { factor[it].coerceIn(0f, 1f) } else floatArrayOf(1f, 1f, 1f, 1f)
            val texIndex = pbr?.obj("baseColorTexture")?.int("index")
            val mask = o.str("alphaMode") == "MASK"
            Material(
                baseColor = color,
                texture = texIndex?.let { texture(it) },
                doubleSided = o.bool("doubleSided") ?: false,
                alphaCutoff = if (mask) (o.float("alphaCutoff") ?: 0.5f) else null,
            )
        }
        val defaultMaterial = Material()

        var vertices = 0L
        var triangles = 0L
        val meshes = root.arr("meshes").map { el ->
            val o = el as? JsonObject ?: bad("mesh")
            Mesh(o.arr("primitives").mapNotNull { p ->
                val prim = p as? JsonObject ?: bad("primitive")
                val mode = prim.int("mode") ?: 4
                if (mode !in 4..6) return@mapNotNull null
                val attrs = prim.obj("attributes") ?: bad("primitive attributes")
                val posIndex = attrs.int("POSITION") ?: return@mapNotNull null
                val posAcc = accessors.getOrNull(posIndex) ?: bad("POSITION accessor")
                if (posAcc.width != 3) bad("POSITION type")
                vertices += posAcc.count
                if (vertices > ModelLimits.MaxVertices) tooBig("vertices")
                val positions = reader.floats(posIndex, 3, ModelLimits.MaxVertices)
                val vertexCount = positions.size / 3
                val rawIndices = prim.int("indices")?.let { reader.ints(it, 1, ModelLimits.MaxTriangles * 3) } ?: IntArray(vertexCount) { it }
                val indices = when (mode) {
                    5 -> strip(rawIndices)
                    6 -> fan(rawIndices)
                    else -> rawIndices.copyOf(rawIndices.size - rawIndices.size % 3)
                }
                triangles += indices.size / 3
                if (triangles > ModelLimits.MaxTriangles) tooBig("triangles")
                for (i in indices) if (i < 0 || i >= vertexCount) bad("index out of range")
                val normals = attrs.int("NORMAL")?.let { reader.floats(it, 3, vertexCount) }?.takeIf { it.size == positions.size }
                    ?.also { normalizeAll(it) } ?: computeNormals(positions, indices)
                val uvs = attrs.int("TEXCOORD_0")?.let { reader.floats(it, 2, vertexCount) }?.takeIf { it.size == vertexCount * 2 }
                val joints = attrs.int("JOINTS_0")?.let { reader.ints(it, 4, vertexCount) }?.takeIf { it.size == vertexCount * 4 }
                val weights = attrs.int("WEIGHTS_0")?.let { reader.floats(it, 4, vertexCount) }?.takeIf { it.size == vertexCount * 4 }
                Primitive(
                    positions, normals, uvs, indices,
                    prim.int("material")?.let { materials.getOrNull(it) } ?: defaultMaterial,
                    joints = if (weights != null) joints else null,
                    weights = if (joints != null) weights else null,
                )
            })
        }

        val nodesJson = root.arr("nodes")
        if (nodesJson.size > ModelLimits.MaxNodes) tooBig("nodes")
        val nodes = nodesJson.map { el ->
            val o = el as? JsonObject ?: bad("node")
            val matrix = o.floats("matrix")?.takeIf { it.size == 16 }
            Node(
                name = o.str("name"),
                children = o.arr("children").mapNotNull { (it as? JsonPrimitive)?.longOrNull?.toInt()?.takeIf { c -> c in nodesJson.indices } }.toIntArray(),
                mesh = o.int("mesh")?.takeIf { it in meshes.indices },
                skin = o.int("skin"),
                matrix = matrix,
                translation = o.floats("translation")?.takeIf { it.size == 3 } ?: floatArrayOf(0f, 0f, 0f),
                rotation = o.floats("rotation")?.takeIf { it.size == 4 } ?: floatArrayOf(0f, 0f, 0f, 1f),
                scale = o.floats("scale")?.takeIf { it.size == 3 } ?: floatArrayOf(1f, 1f, 1f),
            )
        }

        val skins = root.arr("skins").map { el ->
            val o = el as? JsonObject ?: bad("skin")
            val joints = o.arr("joints").map { (it as? JsonPrimitive)?.longOrNull?.toInt()?.takeIf { j -> j in nodes.indices } ?: bad("joint") }.toIntArray()
            if (joints.size > ModelLimits.MaxJoints) tooBig("joints")
            val ibm = o.int("inverseBindMatrices")?.let { reader.floats(it, 16, joints.size) }
            val inverseBind = if (ibm != null && ibm.size == joints.size * 16) ibm else FloatArray(joints.size * 16).also { a ->
                for (j in joints.indices) { a[j * 16] = 1f; a[j * 16 + 5] = 1f; a[j * 16 + 10] = 1f; a[j * 16 + 15] = 1f }
            }
            Skin(joints, inverseBind)
        }

        var keyframes = 0L
        val animations = root.arr("animations").mapIndexed { i, el ->
            val o = el as? JsonObject ?: bad("animation")
            val samplers = o.arr("samplers")
            val channels = o.arr("channels").mapNotNull { c ->
                val ch = c as? JsonObject ?: return@mapNotNull null
                val target = ch.obj("target") ?: return@mapNotNull null
                val node = target.int("node")?.takeIf { it in nodes.indices } ?: return@mapNotNull null
                val path = when (target.str("path")) {
                    "translation" -> AnimPath.Translation
                    "rotation" -> AnimPath.Rotation
                    "scale" -> AnimPath.Scale
                    else -> return@mapNotNull null // morph target weights: out of scope
                }
                val sampler = samplers.getOrNull(ch.int("sampler") ?: -1) as? JsonObject ?: return@mapNotNull null
                val interpolation = when (sampler.str("interpolation")) {
                    "STEP" -> Interpolation.Step
                    "CUBICSPLINE" -> Interpolation.CubicSpline
                    else -> Interpolation.Linear
                }
                val times = reader.floats(sampler.int("input") ?: return@mapNotNull null, 1, ModelLimits.MaxKeyframes)
                keyframes += times.size
                if (keyframes > ModelLimits.MaxKeyframes) tooBig("keyframes")
                val per = if (interpolation == Interpolation.CubicSpline) path.width * 3 else path.width
                val values = reader.floats(sampler.int("output") ?: return@mapNotNull null, path.width, times.size * per / path.width)
                if (times.isEmpty() || values.size < times.size * per) return@mapNotNull null
                for (k in 1 until times.size) if (!(times[k] >= times[k - 1])) return@mapNotNull null
                if (times.any { it.isNaN() || it < 0 || it > 1e6f }) return@mapNotNull null
                Channel(node, path, times, values, interpolation)
            }
            AnimationClip(o.str("name")?.takeIf { it.isNotBlank() } ?: "Animation ${i + 1}", channels)
        }.filter { it.channels.isNotEmpty() }

        val sceneIndex = root.int("scene") ?: 0
        val scene = root.arr("scenes").getOrNull(sceneIndex) as? JsonObject
        val roots = scene?.arr("nodes")?.mapNotNull { (it as? JsonPrimitive)?.longOrNull?.toInt()?.takeIf { n -> n in nodes.indices } }?.toIntArray()
            ?: run {
                // No scene: every node nobody lists as a child.
                val child = BooleanArray(nodes.size)
                nodes.forEach { n -> n.children.forEach { child[it] = true } }
                nodes.indices.filter { !child[it] }.toIntArray()
            }
        val model = Model(nodes, meshes, skins, roots, animations)
        if (model.triangleCount > ModelLimits.MaxTriangles) tooBig("triangles drawn")
        if (meshes.all { it.primitives.isEmpty() }) bad("no triangles")
        return model
    }

    private class View(val buffer: Bin?, val offset: Int, val length: Int, val stride: Int)

    private class Accessor(val view: Int?, val offset: Long, val component: Int, val width: Int, val count: Int, val normalized: Boolean)

    /** Reads accessors as floats or ints, checking every byte it touches is inside its view. */
    private class Reads(val views: List<View>, val accessors: List<Accessor>) {
        fun viewBytes(index: Int): ByteArray? {
            val v = views.getOrNull(index) ?: return null
            val b = v.buffer ?: return null
            return b.bytes.copyOfRange(b.offset + v.offset, b.offset + v.offset + v.length)
        }

        private fun size(component: Int) = when (component) {
            5120, 5121 -> 1
            5122, 5123 -> 2
            5125, 5126 -> 4
            else -> bad("componentType $component")
        }

        /** Accessor [index], checked: its width, at most [maxCount] elements, and every byte inside its view. */
        private fun checked(index: Int, width: Int, maxCount: Int): Accessor {
            val a = accessors.getOrNull(index) ?: bad("accessor $index")
            if (a.width != width) bad("accessor $index width ${a.width}")
            if (a.count > maxCount) tooBig("accessor $index count ${a.count}")
            val c = size(a.component)
            if (a.view == null) return a // all zeros (sparse data is not read)
            val v = views.getOrNull(a.view) ?: bad("bufferView ${a.view}")
            if (v.buffer == null) bad("bufferView ${a.view} has no data")
            val stride = if (v.stride != 0) v.stride else c * a.width
            if (a.offset < 0 || a.offset % c != 0L) bad("accessor offset")
            if (a.count > 0 && a.offset + stride.toLong() * (a.count - 1) + c * a.width > v.length) bad("accessor $index past its bufferView")
            return a
        }

        fun floats(index: Int, width: Int, maxCount: Int): FloatArray {
            val a = checked(index, width, maxCount)
            val out = FloatArray(a.count * width)
            val v = views.getOrNull(a.view ?: return out)!!
            val b = v.buffer!!
            val c = size(a.component)
            val stride = if (v.stride != 0) v.stride else c * width
            val bytes = b.bytes
            val start = b.offset + v.offset + a.offset.toInt()
            var o = 0
            for (i in 0 until a.count) {
                val base = start + i * stride
                for (k in 0 until width) {
                    val at = base + k * c
                    val f = when (a.component) {
                        5126 -> Float.fromBits(i32(bytes, at))
                        5121 -> (bytes[at].toInt() and 0xFF).let { if (a.normalized) it / 255f else it.toFloat() }
                        5120 -> bytes[at].toInt().let { if (a.normalized) maxOf(it / 127f, -1f) else it.toFloat() }
                        5123 -> u16(bytes, at).let { if (a.normalized) it / 65535f else it.toFloat() }
                        5122 -> u16(bytes, at).toShort().toInt().let { if (a.normalized) maxOf(it / 32767f, -1f) else it.toFloat() }
                        else -> (i32(bytes, at).toLong() and 0xFFFFFFFFL).toFloat()
                    }
                    out[o++] = if (f.isNaN() || f.isInfinite()) 0f else f
                }
            }
            return out
        }

        fun ints(index: Int, width: Int, maxCount: Int): IntArray {
            val a = checked(index, width, maxCount)
            if (a.component == 5126) bad("float indices")
            val out = IntArray(a.count * width)
            val v = views.getOrNull(a.view ?: return out)!!
            val b = v.buffer!!
            val c = size(a.component)
            val stride = if (v.stride != 0) v.stride else c * width
            val bytes = b.bytes
            val start = b.offset + v.offset + a.offset.toInt()
            var o = 0
            for (i in 0 until a.count) {
                val base = start + i * stride
                for (k in 0 until width) {
                    val at = base + k * c
                    out[o++] = when (a.component) {
                        5121, 5120 -> bytes[at].toInt() and 0xFF
                        5123, 5122 -> u16(bytes, at)
                        else -> i32(bytes, at).let { if (it < 0) Int.MAX_VALUE else it }
                    }
                }
            }
            return out
        }
    }

    companion object {
        fun isGlb(bytes: ByteArray) = bytes.size >= 4 && bytes[0] == 'g'.code.toByte() && bytes[1] == 'l'.code.toByte() &&
            bytes[2] == 'T'.code.toByte() && bytes[3] == 'F'.code.toByte()

        private fun u32(b: ByteArray, at: Int): Long = i32(b, at).toLong() and 0xFFFFFFFFL

        private fun i32(b: ByteArray, at: Int): Int =
            (b[at].toInt() and 0xFF) or ((b[at + 1].toInt() and 0xFF) shl 8) or ((b[at + 2].toInt() and 0xFF) shl 16) or ((b[at + 3].toInt() and 0xFF) shl 24)

        private fun u16(b: ByteArray, at: Int): Int = (b[at].toInt() and 0xFF) or ((b[at + 1].toInt() and 0xFF) shl 8)

        /** The bytes of a base64 `data:` URI, or null when it isn't one. */
        fun dataUri(uri: String): ByteArray? {
            val comma = uri.indexOf(',')
            if (comma < 0 || !uri.substring(0, comma).endsWith(";base64")) return null
            return runCatching { Base64.decode(uri, comma + 1, uri.length) }.getOrNull()
        }

        private fun strip(i: IntArray): IntArray {
            if (i.size < 3) return IntArray(0)
            val out = IntArray((i.size - 2) * 3)
            for (k in 0 until i.size - 2) {
                if (k % 2 == 0) { out[k * 3] = i[k]; out[k * 3 + 1] = i[k + 1] } else { out[k * 3] = i[k + 1]; out[k * 3 + 1] = i[k] }
                out[k * 3 + 2] = i[k + 2]
            }
            return out
        }

        private fun fan(i: IntArray): IntArray {
            if (i.size < 3) return IntArray(0)
            val out = IntArray((i.size - 2) * 3)
            for (k in 0 until i.size - 2) { out[k * 3] = i[0]; out[k * 3 + 1] = i[k + 1]; out[k * 3 + 2] = i[k + 2] }
            return out
        }

        /** A texture no bigger than [ModelLimits.MaxTextureSide] on its longer side. */
        fun shrink(t: Texture): Texture {
            val long = maxOf(t.width, t.height)
            if (long <= ModelLimits.MaxTextureSide) return t
            var step = 1
            while (long / step > ModelLimits.MaxTextureSide) step *= 2
            val w = maxOf(1, t.width / step)
            val h = maxOf(1, t.height / step)
            val px = IntArray(w * h)
            for (y in 0 until h) for (x in 0 until w) px[y * w + x] = t.pixels[(y * step) * t.width + x * step]
            return Texture(w, h, px)
        }
    }
}

private fun JsonObject.obj(key: String) = this[key] as? JsonObject
private fun JsonObject.arr(key: String): List<JsonElement> = (this[key] as? JsonArray) ?: emptyList()
private fun JsonObject.str(key: String) = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
private fun JsonObject.long(key: String) = (this[key] as? JsonPrimitive)?.takeIf { !it.isString }?.let { it.longOrNull ?: it.doubleOrNull?.takeIf { d -> d % 1.0 == 0.0 }?.toLong() }
private fun JsonObject.int(key: String) = long(key)?.takeIf { it in 0..Int.MAX_VALUE }?.toInt()
private fun JsonObject.float(key: String) = (this[key] as? JsonPrimitive)?.takeIf { !it.isString }?.doubleOrNull?.toFloat()
private fun JsonObject.bool(key: String) = (this[key] as? JsonPrimitive)?.booleanOrNull
private fun JsonObject.floats(key: String) = (this[key] as? JsonArray)?.map { (it as? JsonPrimitive)?.doubleOrNull?.toFloat()?.takeIf { f -> !f.isNaN() && !f.isInfinite() } ?: bad("number in $key") }?.toFloatArray()
