package dev.wildware.agents.app.feed

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MenuDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.isSecondaryPressed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import dev.wildware.agents.app.design.AgentTheme
import dev.wildware.agents.app.design.Icons
import dev.wildware.agents.app.design.pressable
import dev.wildware.agents.app.model3d.Model
import dev.wildware.agents.app.model3d.ModelCache
import dev.wildware.agents.app.model3d.ModelFormat
import dev.wildware.agents.app.model3d.ModelProblem
import dev.wildware.agents.app.model3d.OrbitCamera
import dev.wildware.agents.app.model3d.PixelImage
import dev.wildware.agents.app.model3d.Renderer
import dev.wildware.agents.app.model3d.Scene
import dev.wildware.agents.app.model3d.problemOf
import io.ktor.client.engine.HttpClientEngine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.PI
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** The app's network engine, for the 3D previews to fetch their files with. */
val LocalHttpEngine = staticCompositionLocalOf<(() -> HttpClientEngine)?> { null }

/** What a model file shows as while it can't be previewed. */
internal fun ModelProblem.note(): String = when (this) {
    ModelProblem.TooBig -> "Too big to preview"
    ModelProblem.NeedsGlb -> "Send it as .glb to preview"
    ModelProblem.Unsupported -> "Can't preview this file"
}

/** Whether [file] is a model this app draws: by its name first, as agents often send octet-stream. */
internal fun FileAttachment.modelFormat(): ModelFormat? = ModelFormat.of(name, mime)

private sealed interface TileState {
    data object Waiting : TileState
    class Ready(val image: androidx.compose.ui.graphics.ImageBitmap) : TileState
    class Failed(val problem: ModelProblem) : TileState
}

/**
 * A 3D model on a card: a still picture of it from three-quarters, with a "3D" badge and its
 * name; tapping it opens the viewer. The work (download, read, draw) waits until the tile is
 * really on screen, runs off the main thread, and its picture is kept in memory. A model that
 * can't be shown is the usual file chip with a line saying why.
 */
@Composable
internal fun ModelFile(file: FileAttachment, format: ModelFormat) {
    val engine = LocalHttpEngine.current ?: return FileChip(file)
    val auth = LocalMediaAuth.current
    val ui = LocalFeedUi.current
    val colors = AgentTheme.colors
    val background = colors.surfaceSunken
    var size by remember { mutableStateOf(IntSize.Zero) }
    var onScreen by remember { mutableStateOf(false) }
    var state by remember(file.url) { mutableStateOf<TileState>(TileState.Waiting) }

    LaunchedEffect(file.url, onScreen, size, background) {
        if (!onScreen || size.width <= 0 || size.height <= 0 || state is TileState.Failed) return@LaunchedEffect
        // Draw at the tile's size, but no bigger than a modest picture: it is a still.
        val scale = min(1f, sqrt(MaxTilePixels / (size.width.toFloat() * size.height)))
        val w = (size.width * scale).roundToInt().coerceAtLeast(1)
        val h = (size.height * scale).roundToInt().coerceAtLeast(1)
        state = try {
            TileState.Ready(ModelCache.preview(file, format, w, h, background.toArgb(), auth, engine))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            TileState.Failed(problemOf(e))
        }
    }

    val failed = state as? TileState.Failed
    if (failed != null) {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(failed.problem.note(), style = AgentTheme.type.meta, color = colors.textMuted)
            FileChip(file)
        }
        return
    }
    val shape = RoundedCornerShape(12.dp)
    Box(
        Modifier
            .widthIn(max = 560.dp)
            .fillMaxWidth()
            .aspectRatio(16f / 10f)
            .onSizeChanged { size = it }
            // Only a tile really on screen does any work: one the list has made ahead is clipped to nothing.
            .onGloballyPositioned { onScreen = it.boundsInWindow().let { b -> b.width > 0f && b.height > 0f } }
            .clip(shape)
            .background(background)
            .then(if (ui != null) Modifier.pressable("Open 3D model ${file.name}", shape) { ui.model = file } else Modifier),
    ) {
        (state as? TileState.Ready)?.let {
            Image(it.image, null, Modifier.fillMaxSize(), contentScale = ContentScale.FillBounds, filterQuality = FilterQuality.Low)
        }
        Row(
            Modifier.align(Alignment.BottomStart).fillMaxWidth().padding(8.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                "3D",
                Modifier.clip(RoundedCornerShape(6.dp)).background(Color.Black.copy(alpha = 0.6f)).padding(horizontal = 6.dp, vertical = 2.dp),
                color = Color.White,
                style = AgentTheme.type.label,
            )
            Text(
                file.name,
                Modifier.clip(RoundedCornerShape(6.dp)).background(Color.Black.copy(alpha = 0.45f)).padding(horizontal = 6.dp, vertical = 2.dp),
                color = Color.White,
                style = AgentTheme.type.meta,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

private const val MaxTilePixels = 640f * 400f

/** Everything the viewer's controls and gestures change; the draw loop watches [changes]. */
private class ViewerState(val model: Model, val scene: Scene) {
    val home: OrbitCamera = OrbitCamera.framing(scene.bounds())
    var camera = home.copy()

    /** Goes up whenever the picture should be drawn again. */
    var changes by mutableIntStateOf(0)
    var held by mutableStateOf(false)
    var wheeling by mutableStateOf(false)
    var clip by mutableIntStateOf(0)
    var playing by mutableStateOf(model.animations.isNotEmpty())
    var loop by mutableStateOf(true)
    var time by mutableFloatStateOf(0f)

    val duration: Float get() = model.animations.getOrNull(clip)?.duration ?: 0f

    fun touched() { changes++ }

    fun reset() { camera = home.copy(); touched() }
}

private sealed interface ViewerLoad {
    data object Loading : ViewerLoad
    class Ready(val state: ViewerState) : ViewerLoad
    class Failed(val problem: ModelProblem) : ViewerLoad
}

/**
 * The 3D viewer, over the whole screen: drag to turn the model, pinch or scroll to zoom, two
 * fingers or the right button to move it, double-tap to put it back. Animations play with a
 * picker, play/pause, a scrub bar and a loop switch. The file's own save and open sit at the bottom.
 */
@Composable
internal fun ModelViewer(ui: FeedUi, file: FileAttachment, safeArea: SafeArea) {
    val engine = LocalHttpEngine.current
    val auth = LocalMediaAuth.current
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }
    var load by remember(file.url) { mutableStateOf<ViewerLoad>(ViewerLoad.Loading) }
    LaunchedEffect(file.url) {
        val format = file.modelFormat()
        load = if (engine == null || format == null) ViewerLoad.Failed(ModelProblem.Unsupported) else try {
            val model = ModelCache.model(file, format, auth, engine)
            ViewerLoad.Ready(withContext(Dispatchers.Default) { ViewerState(model, Scene(model)) })
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            ViewerLoad.Failed(problemOf(e))
        }
    }
    Box(
        Modifier
            .fillMaxSize()
            .background(ViewerBackground)
            // Being hit at all keeps taps from reaching the feed underneath while the model loads.
            .pointerInput(Unit) { awaitPointerEventScope { while (true) awaitPointerEvent() } }
            .semantics { contentDescription = "3D model ${file.name}" }
            .focusRequester(focus)
            .focusable()
            .onKeyEvent { e -> if (e.key == Key.Escape && e.type == KeyEventType.KeyUp) { ui.model = null; true } else false },
    ) {
        when (val l = load) {
            ViewerLoad.Loading -> Text("Loading model…", Modifier.align(Alignment.Center), color = Color.White.copy(alpha = 0.7f), style = AgentTheme.type.label)
            is ViewerLoad.Failed -> Text(l.problem.note(), Modifier.align(Alignment.Center), color = Color.White.copy(alpha = 0.7f), style = AgentTheme.type.label)
            is ViewerLoad.Ready -> ModelStage(l.state, Modifier.fillMaxSize())
        }
        Box(
            Modifier
                .align(Alignment.TopStart)
                .padding(top = safeArea.top + 8.dp, start = 8.dp)
                .clip(CircleShape)
                .background(Color.Black.copy(alpha = 0.5f))
                .pressable("Close 3D model", CircleShape) { ui.model = null },
            contentAlignment = Alignment.Center,
        ) {
            Icon(Icons.Close, null, tint = Color.White, modifier = Modifier.padding(10.dp).size(20.dp))
        }
        Column(
            Modifier.align(Alignment.BottomCenter).fillMaxWidth().padding(bottom = safeArea.bottom + 12.dp, start = 12.dp, end = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            (load as? ViewerLoad.Ready)?.state?.takeIf { it.model.animations.isNotEmpty() }?.let { AnimationBar(it) }
            Box(Modifier.widthIn(max = 560.dp).fillMaxWidth()) { FileChip(file) }
        }
    }
}

private val ViewerBackground = Color(0xFF1E2024)

/** Draws the model and takes the gestures. Redraws only when something changed; low detail while moving. */
@Composable
private fun ModelStage(state: ViewerState, modifier: Modifier) {
    var size by remember { mutableStateOf(IntSize.Zero) }
    var shown by remember { mutableStateOf<PixelImage?>(null) }
    var frame by remember { mutableIntStateOf(0) }
    val density = LocalDensity.current
    val radiansPerPx = with(density) { (0.5f * PI.toFloat() / 180f) / 1.dp.toPx() }
    val scope = rememberCoroutineScope()
    var wheelEnd by remember { mutableStateOf<Job?>(null) }

    LaunchedEffect(state, size) {
        if (size.width <= 0 || size.height <= 0) return@LaunchedEffect
        val renderer = Renderer()
        // Two pictures per size, drawn into in turn: one on screen, one being filled.
        val buffers = HashMap<Long, Array<PixelImage>>()
        var flip = 0
        var drawn = -1
        var drawnFull = false
        var posedClip = -1
        var posedTime = -1f
        var lastFrame = 0L
        val background = ViewerBackground.toArgb()
        while (isActive) {
            val moving = state.playing || state.held || state.wheeling
            if (!moving && drawn == state.changes && drawnFull) {
                // Nothing to do until something changes: no frames, no work.
                snapshotFlow { Triple(state.changes, state.playing, state.held || state.wheeling) }
                    .first { (c, p, h) -> c != drawn || p || h }
                lastFrame = 0L
                continue
            }
            val now = withFrameNanos { it }
            if (state.playing) {
                val dt = if (lastFrame == 0L) 0f else ((now - lastFrame) / 1e9f).coerceIn(0f, 0.1f)
                val d = state.duration
                var t = state.time + dt
                if (d <= 0f) t = 0f else if (t > d) {
                    if (state.loop) t %= d else { t = d; state.playing = false }
                }
                state.time = t
            }
            lastFrame = now
            val low = state.playing || state.held || state.wheeling
            val scale = if (low) 0.5f else min(1f, sqrt(MaxViewerPixels / (size.width.toFloat() * size.height)))
            val w = (size.width * scale).roundToInt().coerceAtLeast(1)
            val h = (size.height * scale).roundToInt().coerceAtLeast(1)
            val key = (w.toLong() shl 32) or h.toLong()
            val pair = buffers.getOrPut(key) { arrayOf(PixelImage(w, h), PixelImage(w, h)) }
            val target = pair[flip]
            val camera = state.camera.copy()
            val clip = state.model.animations.getOrNull(state.clip)
            val time = state.time
            val seen = state.changes
            val pose = clip != null && (state.clip != posedClip || time != posedTime)
            val clipIndex = state.clip
            withContext(Dispatchers.Default) {
                if (pose) state.scene.pose(clip, time)
                target.set(renderer.render(state.scene, camera, w, h, background))
            }
            if (pose) { posedClip = clipIndex; posedTime = time }
            shown = target
            frame++
            flip = 1 - flip
            drawn = seen
            drawnFull = !low
        }
    }

    Canvas(
        modifier
            .onSizeChanged { size = it }
            .pointerInput(state) {
                awaitPointerEventScope {
                    while (true) {
                        val e = awaitPointerEvent()
                        if (e.type == PointerEventType.Scroll) {
                            val dy = e.changes.firstOrNull()?.scrollDelta?.y ?: 0f
                            if (dy != 0f) {
                                state.camera.zoom(1.15f.pow(dy))
                                state.wheeling = true
                                state.touched()
                                wheelEnd?.cancel()
                                wheelEnd = scope.launch { delay(200); state.wheeling = false; state.touched() }
                                e.changes.forEach { it.consume() }
                            }
                        }
                    }
                }
            }
            .pointerInput(state) {
                var lastTapAt = 0L
                var lastTap = Offset.Zero
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    val startAt = down.uptimeMillis
                    val start = down.position
                    var travelled = 0f
                    var multi = false
                    state.held = true
                    var prevCentroid = down.position
                    var prevSpread = 0f
                    var prevCount = 1
                    var upAt = startAt
                    while (true) {
                        val e = awaitPointerEvent()
                        e.changes.firstOrNull()?.let { upAt = it.uptimeMillis }
                        val pressed = e.changes.filter { it.pressed }
                        if (pressed.isEmpty()) break
                        var cx = 0f
                        var cy = 0f
                        for (c in pressed) { cx += c.position.x; cy += c.position.y }
                        val centroid = Offset(cx / pressed.size, cy / pressed.size)
                        var spread = 0f
                        for (c in pressed) spread += (c.position - centroid).getDistance()
                        spread /= pressed.size
                        if (pressed.size != prevCount) {
                            // A finger came or went: start measuring again from here.
                            prevCentroid = centroid
                            prevSpread = spread
                            prevCount = pressed.size
                            if (pressed.size > 1) multi = true
                            continue
                        }
                        val delta = centroid - prevCentroid
                        travelled += delta.getDistance()
                        val mouse = e.changes.first().type == PointerType.Mouse
                        when {
                            pressed.size >= 2 -> {
                                state.camera.pan(delta.x, delta.y, size.height.toFloat())
                                if (prevSpread > 1f && spread > 1f) state.camera.zoom(prevSpread / spread)
                            }
                            mouse && e.buttons.isSecondaryPressed -> state.camera.pan(delta.x, delta.y, size.height.toFloat())
                            else -> state.camera.orbit(-delta.x * radiansPerPx, delta.y * radiansPerPx)
                        }
                        if (delta != Offset.Zero || spread != prevSpread) state.touched()
                        prevCentroid = centroid
                        prevSpread = spread
                        e.changes.forEach { it.consume() }
                    }
                    state.held = false
                    state.touched()
                    // A quick tap with no movement: two of them close together put the view back.
                    if (!multi && travelled < viewConfiguration.touchSlop && upAt - startAt < 300) {
                        if (upAt - lastTapAt < 350 && (start - lastTap).getDistance() < viewConfiguration.touchSlop * 3) {
                            state.reset()
                            lastTapAt = 0L
                        } else {
                            lastTapAt = upAt
                            lastTap = start
                        }
                    }
                }
            },
    ) {
        frame.let { } // read, so each new frame redraws
        val image = shown ?: return@Canvas
        drawImage(
            image.image,
            dstSize = IntSize(this.size.width.roundToInt(), this.size.height.roundToInt()),
            dstOffset = IntOffset.Zero,
            filterQuality = FilterQuality.Low,
        )
    }
}

private const val MaxViewerPixels = 1_500_000f

/** The animation controls: which clip, play or pause, where in it, and whether it loops. */
@Composable
private fun AnimationBar(state: ViewerState) {
    val clips = state.model.animations
    var picking by remember { mutableStateOf(false) }
    Row(
        Modifier
            .widthIn(max = 560.dp)
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(Color.Black.copy(alpha = 0.55f))
            .padding(horizontal = 8.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Box(
            Modifier
                .padding(4.dp)
                .clip(CircleShape)
                .pressable(if (state.playing) "Pause animation" else "Play animation", CircleShape) {
                    if (!state.playing && state.time >= state.duration) state.time = 0f
                    state.playing = !state.playing
                    state.touched()
                },
            contentAlignment = Alignment.Center,
        ) {
            Icon(if (state.playing) Icons.Pause else Icons.Play, null, tint = Color.White, modifier = Modifier.padding(6.dp).size(18.dp))
        }
        Box {
            Text(
                clips.getOrNull(state.clip)?.name ?: "",
                Modifier
                    .widthIn(max = 140.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .pressable("Choose animation", RoundedCornerShape(8.dp), labelIsShown = clips.size > 1) { if (clips.size > 1) picking = true }
                    .padding(horizontal = 6.dp, vertical = 4.dp),
                color = Color.White,
                style = AgentTheme.type.label,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            DropdownMenu(
                expanded = picking,
                onDismissRequest = { picking = false },
                shape = AgentTheme.shapes.medium,
                containerColor = AgentTheme.colors.surfaceRaised,
            ) {
                clips.forEachIndexed { i, clip ->
                    DropdownMenuItem(
                        text = { Text(clip.name, style = AgentTheme.type.label) },
                        onClick = {
                            picking = false
                            state.clip = i
                            state.time = 0f
                            state.playing = true
                            state.touched()
                        },
                        colors = MenuDefaults.itemColors(textColor = AgentTheme.colors.text),
                    )
                }
            }
        }
        ScrubBar(state, Modifier.weight(1f))
        Text("${tenths(state.time)} / ${tenths(state.duration)} s", color = Color.White.copy(alpha = 0.8f), style = AgentTheme.type.meta, maxLines = 1)
        Box(
            Modifier
                .padding(4.dp)
                .clip(CircleShape)
                .background(if (state.loop) Color.White.copy(alpha = 0.22f) else Color.Transparent)
                .pressable(if (state.loop) "Loop is on" else "Loop is off", CircleShape, role = Role.Switch) { state.loop = !state.loop },
            contentAlignment = Alignment.Center,
        ) {
            Icon(Icons.Refresh, null, tint = Color.White.copy(alpha = if (state.loop) 1f else 0.5f), modifier = Modifier.padding(6.dp).size(18.dp))
        }
    }
}

private fun tenths(seconds: Float): String {
    val t = (seconds * 10).roundToInt().coerceAtLeast(0)
    return "${t / 10}.${t % 10}"
}

/** A bar to drag or tap through the animation. Holding it pauses the playhead where the finger is. */
@Composable
private fun ScrubBar(state: ViewerState, modifier: Modifier) {
    var width by remember { mutableIntStateOf(1) }
    fun seek(x: Float) {
        val d = state.duration
        state.time = if (d > 0f) (x / width).coerceIn(0f, 1f) * d else 0f
        state.touched()
    }
    Box(
        modifier
            .height(32.dp)
            .onSizeChanged { width = it.width.coerceAtLeast(1) }
            .semantics { contentDescription = "Animation position" }
            .pointerInput(state) {
                awaitEachGesture {
                    val down = awaitFirstDown()
                    val wasPlaying = state.playing
                    state.playing = false
                    state.held = true
                    seek(down.position.x)
                    down.consume()
                    while (true) {
                        val e = awaitPointerEvent()
                        val c = e.changes.firstOrNull { it.id == down.id } ?: break
                        if (!c.pressed) break
                        seek(c.position.x)
                        c.consume()
                    }
                    state.held = false
                    state.playing = wasPlaying
                    state.touched()
                }
            },
        contentAlignment = Alignment.CenterStart,
    ) {
        val fraction = if (state.duration > 0f) (state.time / state.duration).coerceIn(0f, 1f) else 0f
        Box(Modifier.fillMaxWidth().height(4.dp).clip(CircleShape).background(Color.White.copy(alpha = 0.25f)))
        Box(Modifier.fillMaxWidth(fraction).height(4.dp).clip(CircleShape).background(Color.White))
    }
}
