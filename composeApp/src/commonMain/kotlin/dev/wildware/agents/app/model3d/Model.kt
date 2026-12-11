package dev.wildware.agents.app.model3d

/** The 3D files the app previews. */
enum class ModelFormat(val extension: String, val mime: String) {
    Glb("glb", "model/gltf-binary"),
    Gltf("gltf", "model/gltf+json"),
    Obj("obj", "model/obj"),
    ;

    companion object {
        /**
         * What kind of model a file called [name] of type [mime] is, or null when it isn't one. The
         * name's extension wins: agents and pickers often send `application/octet-stream`, or
         * `text/plain` for an .obj.
         */
        fun of(name: String?, mime: String?): ModelFormat? {
            val ext = name?.trim()?.substringAfterLast('.', "")?.lowercase().orEmpty()
            entries.firstOrNull { it.extension == ext }?.let { return it }
            val type = mime?.substringBefore(';')?.trim()?.lowercase() ?: return null
            return when (type) {
                Glb.mime -> Glb
                Gltf.mime -> Gltf
                Obj.mime, "text/x-obj", "application/x-tgif" -> Obj
                else -> null
            }
        }
    }
}

/** How much the app will preview. Past these a model shows as a plain file, "Too big to preview". */
object ModelLimits {
    const val MaxBytes: Long = 50L * 1024 * 1024
    const val MaxTriangles = 300_000

    /** Vertices across the whole model, before anything is allocated for them. */
    const val MaxVertices = 1_000_000

    /** The longest side a texture is kept at; bigger ones are shrunk. */
    const val MaxTextureSide = 2048
    const val MaxNodes = 10_000
    const val MaxJoints = 1024
    const val MaxKeyframes = 2_000_000
    const val MaxTextures = 64
}

/** Why a model can't be shown. */
enum class ModelProblem {
    /** Over [ModelLimits]. */
    TooBig,

    /** A .gltf whose data or pictures sit in other files. */
    NeedsGlb,

    /** Broken, or something this viewer doesn't read. */
    Unsupported,
}

/** Thrown by the parsers; the loader turns it (and anything else) into a [ModelProblem]. */
internal class ModelException(val problem: ModelProblem, message: String) : Exception(message)

internal fun bad(message: String): Nothing = throw ModelException(ModelProblem.Unsupported, message)
internal fun tooBig(message: String): Nothing = throw ModelException(ModelProblem.TooBig, message)

/** A picture on a model, as ARGB pixels. */
class Texture(val width: Int, val height: Int, val pixels: IntArray)

class Material(
    /** RGBA, 0..1. */
    val baseColor: FloatArray = floatArrayOf(1f, 1f, 1f, 1f),
    val texture: Texture? = null,
    val doubleSided: Boolean = false,
    /** Pixels whose alpha is under this are left out (alphaMode MASK); null draws every pixel. */
    val alphaCutoff: Float? = null,
)

/** One drawable piece: triangles sharing a material. */
class Primitive(
    /** x, y, z per vertex. */
    val positions: FloatArray,
    /** x, y, z per vertex, unit length. */
    val normals: FloatArray,
    /** u, v per vertex, or null when untextured. */
    val uvs: FloatArray?,
    /** Three vertex numbers per triangle, each checked to be in range. */
    val indices: IntArray,
    val material: Material,
    /** Four joint numbers per vertex (into the skin's joints), or null. */
    val joints: IntArray? = null,
    /** Four weights per vertex, or null. */
    val weights: FloatArray? = null,
) {
    val vertexCount: Int get() = positions.size / 3
    val triangleCount: Int get() = indices.size / 3
}

class Mesh(val primitives: List<Primitive>)

class Skin(
    /** Node numbers. */
    val joints: IntArray,
    /** 16 floats per joint. */
    val inverseBind: FloatArray,
)

class Node(
    val name: String?,
    val children: IntArray,
    val mesh: Int?,
    val skin: Int?,
    /** A fixed local matrix, when the file gave one instead of TRS. */
    val matrix: FloatArray?,
    val translation: FloatArray,
    val rotation: FloatArray,
    val scale: FloatArray,
)

enum class Interpolation { Linear, Step, CubicSpline }

enum class AnimPath(val width: Int) { Translation(3), Rotation(4), Scale(3) }

class Channel(
    val node: Int,
    val path: AnimPath,
    val times: FloatArray,
    /** [AnimPath.width] floats per key (three times that for cubic spline: in-tangent, value, out-tangent). */
    val values: FloatArray,
    val interpolation: Interpolation,
)

class AnimationClip(val name: String, val channels: List<Channel>) {
    val duration: Float = channels.maxOfOrNull { it.times.lastOrNull() ?: 0f } ?: 0f
}

/** A whole model, ready to pose and draw. */
class Model(
    val nodes: List<Node>,
    val meshes: List<Mesh>,
    val skins: List<Skin>,
    /** The nodes at the top of the scene shown. */
    val roots: IntArray,
    val animations: List<AnimationClip>,
) {
    val triangleCount: Int = run {
        var total = 0
        // A mesh used by several nodes is drawn several times.
        for (node in nodes) node.mesh?.let { m -> meshes.getOrNull(m)?.primitives?.forEach { total += it.triangleCount } }
        total
    }

    companion object {
        /** A model of loose meshes with no nodes of their own: an OBJ. */
        fun ofMeshes(meshes: List<Mesh>): Model {
            val nodes = meshes.indices.map {
                Node(null, IntArray(0), it, null, null, floatArrayOf(0f, 0f, 0f), floatArrayOf(0f, 0f, 0f, 1f), floatArrayOf(1f, 1f, 1f))
            }
            return Model(nodes, meshes, emptyList(), IntArray(nodes.size) { it }, emptyList())
        }
    }
}

/** Fills in smooth normals for a primitive that came without: each vertex the average of its triangles' faces. */
internal fun computeNormals(positions: FloatArray, indices: IntArray): FloatArray {
    val normals = FloatArray(positions.size)
    var i = 0
    while (i + 2 < indices.size) {
        val a = indices[i] * 3
        val b = indices[i + 1] * 3
        val c = indices[i + 2] * 3
        val e1x = positions[b] - positions[a]; val e1y = positions[b + 1] - positions[a + 1]; val e1z = positions[b + 2] - positions[a + 2]
        val e2x = positions[c] - positions[a]; val e2y = positions[c + 1] - positions[a + 1]; val e2z = positions[c + 2] - positions[a + 2]
        val nx = e1y * e2z - e1z * e2y
        val ny = e1z * e2x - e1x * e2z
        val nz = e1x * e2y - e1y * e2x
        for (v in intArrayOf(a, b, c)) {
            normals[v] += nx; normals[v + 1] += ny; normals[v + 2] += nz
        }
        i += 3
    }
    normalizeAll(normals)
    return normals
}

internal fun normalizeAll(normals: FloatArray) {
    var v = 0
    while (v + 2 < normals.size) {
        val x = normals[v]; val y = normals[v + 1]; val z = normals[v + 2]
        val len = kotlin.math.sqrt(x * x + y * y + z * z)
        if (len > 1e-20f && !len.isNaN()) {
            normals[v] = x / len; normals[v + 1] = y / len; normals[v + 2] = z / len
        } else {
            normals[v] = 0f; normals[v + 1] = 1f; normals[v + 2] = 0f
        }
        v += 3
    }
}
