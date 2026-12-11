package dev.wildware.agents.app.model3d

import kotlin.test.Test
import kotlin.test.assertTrue

/** How long a frame takes while orbiting a 20k-triangle textured model, at drag and at full size. */
class RenderSpeedTest {
    @Test
    fun orbitingTwentyThousandTrianglesIsQuick() {
        val model = TestModels.sphere(20_000)
        println("model: ${model.triangleCount} triangles")
        val scene = Scene(model)
        val renderer = Renderer()
        val camera = OrbitCamera.framing(scene.bounds())
        // While dragging the viewer draws at half size; at rest at full size.
        val sizes = listOf(640 to 400, 1280 to 800)
        val results = sizes.map { (w, h) ->
            repeat(30) { camera.orbit(0.02f, 0f); renderer.render(scene, camera, w, h, 0) }
            val frames = 120
            val start = System.nanoTime()
            repeat(frames) { camera.orbit(0.02f, 0.003f); renderer.render(scene, camera, w, h, 0) }
            val ms = (System.nanoTime() - start) / 1e6 / frames
            println("render ${w}x$h: ${"%.2f".format(ms)} ms per frame")
            ms
        }
        // Loose, so a busy CI machine doesn't fail it: the numbers printed are what matter.
        assertTrue(results[0] < 100.0, "drag frame took ${results[0]} ms")
    }
}
