package dev.wildware.agents.app.model3d

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

class ModelReadTest {
    private fun problem(bytes: ByteArray, format: ModelFormat): ModelProblem? =
        try {
            parseModel(bytes, format)
            null
        } catch (e: ModelException) {
            e.problem
        }

    @Test
    fun aGlbCubeReadsWithItsTextureSkinAndAnimation() {
        val model = parseModel(TestModels.skinnedCubeGlb(), ModelFormat.Glb)
        assertEquals(12, model.triangleCount)
        val prim = model.meshes.single().primitives.single()
        assertEquals(8, prim.vertexCount)
        val texture = assertNotNull(prim.material.texture)
        assertEquals(2, texture.width)
        assertEquals(0xFFFF0000.toInt(), texture.pixels[0])
        assertNotNull(prim.uvs)
        assertEquals(1, model.skins.size)
        assertEquals("Lift", model.animations.single().name)
        assertEquals(1f, model.animations.single().duration)
    }

    @Test
    fun anEmbeddedGltfReads() {
        val model = parseModel(TestModels.cubeGltf(), ModelFormat.Gltf)
        assertEquals(12, model.triangleCount)
        // No normals in the file: they are worked out, each of unit length.
        val n = model.meshes.single().primitives.single().normals
        for (i in n.indices step 3) assertEquals(1f, n[i] * n[i] + n[i + 1] * n[i + 1] + n[i + 2] * n[i + 2], 1e-3f)
    }

    @Test
    fun aGltfWithItsDataInAnotherFileAsksForAGlb() {
        assertEquals(ModelProblem.NeedsGlb, problem(TestModels.cubeGltf(external = true), ModelFormat.Gltf))
    }

    @Test
    fun anObjReadsQuadsTexturesNormalsAndNegativeIndices() {
        val obj = """
            # a square and a triangle
            v 0 0 0
            v 1 0 0
            v 1 1 0
            v 0 1 0
            vt 0 0
            vt 1 0
            vt 1 1
            vt 0 1
            vn 0 0 1
            f 1/1/1 2/2/1 3/3/1 4/4/1
            v 2 0 0
            v 3 0 0
            v 3 1 0
            f -3//1 -2//1 -1//1
        """.trimIndent().encodeToByteArray()
        val model = parseModel(obj, ModelFormat.Obj)
        assertEquals(3, model.triangleCount)
        val prim = model.meshes.single().primitives.single()
        val uvs = assertNotNull(prim.uvs)
        // The negative indices name the last three corners: x from 2 to 3.
        val last = prim.indices.takeLast(3).map { prim.positions[it * 3] }
        assertEquals(listOf(2f, 3f, 3f), last)
        // v is flipped, as OBJ counts it from the bottom.
        val corner3 = (0 until prim.vertexCount).first { prim.positions[it * 3] == 1f && prim.positions[it * 3 + 1] == 1f }
        assertEquals(0f, uvs[corner3 * 2 + 1])
        assertEquals(1f, prim.normals[corner3 * 3 + 2])
    }

    @Test
    fun anObjFaceOutOfRangeCannotBePreviewed() {
        assertEquals(ModelProblem.Unsupported, problem("v 0 0 0\nv 1 0 0\nf 1 2 9\n".encodeToByteArray(), ModelFormat.Obj))
    }

    @Test
    fun linearAndStepSampling() {
        val times = floatArrayOf(0f, 1f, 3f)
        val values = floatArrayOf(0f, 0f, 0f, 10f, 20f, 30f, 30f, 20f, 10f)
        val out = FloatArray(3)
        val linear = Channel(0, AnimPath.Translation, times, values, Interpolation.Linear)
        Sampler.sample(linear, 0.5f, out, 0)
        assertEquals(listOf(5f, 10f, 15f), out.toList())
        Sampler.sample(linear, 2f, out, 0)
        assertEquals(listOf(20f, 20f, 20f), out.toList())
        Sampler.sample(linear, 9f, out, 0)
        assertEquals(listOf(30f, 20f, 10f), out.toList())
        Sampler.sample(linear, -1f, out, 0)
        assertEquals(listOf(0f, 0f, 0f), out.toList())
        val step = Channel(0, AnimPath.Translation, times, values, Interpolation.Step)
        Sampler.sample(step, 0.99f, out, 0)
        assertEquals(listOf(0f, 0f, 0f), out.toList())
        Sampler.sample(step, 1.5f, out, 0)
        assertEquals(listOf(10f, 20f, 30f), out.toList())
    }

    @Test
    fun rotationsTurnTheShortWayAndStayUnitLength() {
        val s = kotlin.math.sqrt(0.5f)
        // From no turn to a quarter turn about y.
        val ch = Channel(0, AnimPath.Rotation, floatArrayOf(0f, 1f), floatArrayOf(0f, 0f, 0f, 1f, 0f, s, 0f, s), Interpolation.Linear)
        val out = FloatArray(4)
        Sampler.sample(ch, 0.5f, out, 0)
        val len = out.sumOf { (it * it).toDouble() }
        assertEquals(1.0, len, 1e-4)
        // Halfway is an eighth of a turn: sin(22.5°) on y.
        assertEquals(0.38268f, out[1], 1e-3f)
    }

    @Test
    fun skinningMovesTheVertices() {
        val model = parseModel(TestModels.skinnedCubeGlb(), ModelFormat.Glb)
        val scene = Scene(model)
        val item = scene.items.single()
        val clip = model.animations.single()
        fun topY() = (0 until 8).filter { it >= 4 }.map { item.positions[it * 3 + 1] }
        fun bottomY() = (0 until 4).map { item.positions[it * 3 + 1] }
        scene.pose(clip, 0f)
        topY().forEach { assertEquals(1f, it, 1e-4f) }
        scene.pose(clip, 0.5f)
        topY().forEach { assertEquals(2f, it, 1e-4f) }
        scene.pose(clip, 1f)
        topY().forEach { assertEquals(3f, it, 1e-4f) }
        bottomY().forEach { assertEquals(-1f, it, 1e-4f) }
    }

    @Test
    fun garbageAndCutShortFilesCannotBePreviewed() {
        val random = Random(7)
        for (format in ModelFormat.entries) {
            assertEquals(ModelProblem.Unsupported, problem(ByteArray(0), format))
            assertEquals(ModelProblem.Unsupported, problem(random.nextBytes(4096), format))
        }
        val glb = TestModels.skinnedCubeGlb()
        for (n in 0 until glb.size step 7) {
            val p = problem(glb.copyOf(n), ModelFormat.Glb)
            assertNotNull(p, "cut at $n")
        }
        assertEquals(ModelProblem.Unsupported, problem("{\"asset\":".encodeToByteArray(), ModelFormat.Gltf))
    }

    /** Changed bytes anywhere in a good file: the reader says "can't preview" or reads a model that draws. Nothing else. */
    @Test
    fun damagedFilesNeverThrowAnythingElse() {
        val random = Random(11)
        val obj = "v 0 0 0\nv 1 0 0\nv 1 1 0\nv 0 1 0\nvt 0 0\nvt 1 1\nvn 0 0 1\nf 1/1/1 2/2/1 3/1/1 4/2/1\nf -1 -2 -3\n".encodeToByteArray()
        val sources = listOf(TestModels.skinnedCubeGlb() to ModelFormat.Glb, TestModels.cubeGltf() to ModelFormat.Gltf, obj to ModelFormat.Obj)
        val renderer = Renderer()
        for ((good, format) in sources) repeat(1500) {
            val bytes = good.copyOf()
            repeat(1 + random.nextInt(6)) {
                val at = random.nextInt(bytes.size)
                bytes[at] = if (random.nextBoolean()) random.nextInt(256).toByte() else (bytes[at] + 1).toByte()
            }
            val model = try {
                if (format == ModelFormat.Obj) ObjReader.read(bytes) else GltfReader(::decodeTexture).read(bytes)
            } catch (e: ModelException) {
                return@repeat
            } catch (e: Throwable) {
                fail("damaged file threw ${e::class.simpleName}: ${e.message}")
            }
            try {
                val scene = Scene(model)
                for (clip in model.animations) scene.pose(clip, clip.duration / 2)
                renderer.render(scene, OrbitCamera.framing(scene.bounds()), 64, 40, 0)
            } catch (e: Throwable) {
                fail("damaged model drew with ${e::class.simpleName}: ${e.message}")
            }
        }
    }

    @Test
    fun overTheLimitsIsTooBig() {
        assertEquals(ModelProblem.TooBig, problem(ByteArray(ModelLimits.MaxBytes.toInt() + 1), ModelFormat.Glb))
        // A file claiming more triangles than the limit is stopped before anything that size is made.
        val claim = String(TestModels.cubeGltf()).replace("\"count\": 36", "\"count\": ${ModelLimits.MaxTriangles * 3 + 3}")
        assertEquals(ModelProblem.TooBig, problem(claim.encodeToByteArray(), ModelFormat.Gltf))
        // Real triangles past the limit, in an OBJ.
        val obj = StringBuilder("v 0 0 0\nv 1 0 0\nv 0 1 0\n")
        repeat(ModelLimits.MaxTriangles + 1) { obj.append("f 1 2 3\n") }
        assertEquals(ModelProblem.TooBig, problem(obj.toString().encodeToByteArray(), ModelFormat.Obj))
    }

    @Test
    fun modelFilesAreFoundByNameEvenAsOctetStream() {
        assertEquals(ModelFormat.Glb, ModelFormat.of("Robot.GLB", "application/octet-stream"))
        assertEquals(ModelFormat.Gltf, ModelFormat.of("scene.gltf", "application/octet-stream"))
        assertEquals(ModelFormat.Obj, ModelFormat.of("rock.obj", null))
        assertEquals(ModelFormat.Glb, ModelFormat.of("download", "model/gltf-binary"))
        assertNull(ModelFormat.of("notes.txt", "application/octet-stream"))
        assertNull(ModelFormat.of("archive.obj.zip", "application/zip"))
    }

    @Test
    fun aNearTriangleHidesAFarOne() {
        fun square(z: Float, color: FloatArray) = Primitive(
            positions = floatArrayOf(-1f, -1f, z, 1f, -1f, z, 1f, 1f, z, -1f, 1f, z),
            normals = floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f, 0f, 0f, 1f, 0f, 0f, 1f),
            uvs = null,
            indices = intArrayOf(0, 1, 2, 0, 2, 3),
            material = Material(baseColor = color, doubleSided = true),
        )
        val red = floatArrayOf(1f, 0f, 0f, 1f)
        val blue = floatArrayOf(0f, 0f, 1f, 1f)
        // Drawn in both orders: the near square must win either way.
        for (prims in listOf(listOf(square(0.5f, red), square(-0.5f, blue)), listOf(square(-0.5f, blue), square(0.5f, red)))) {
            val scene = Scene(Model.ofMeshes(listOf(Mesh(prims))))
            val camera = OrbitCamera(0f, 0f, 6f, 0f, 0f, 0f, 1.5f)
            val px = Renderer().render(scene, camera, 40, 40, 0xFF000000.toInt())
            val c = px[20 * 40 + 20]
            val r = (c shr 16) and 0xFF
            val b = c and 0xFF
            assertTrue(r > 0 && b == 0, "centre pixel ${c.toUInt().toString(16)}")
        }
    }
}
