package com.miko.ghost.xposed.glass

import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RenderEffect
import android.graphics.RenderNode
import android.graphics.Shader
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Choreographer
import android.view.SurfaceControl
import android.view.View
import android.view.ViewTreeObserver
import android.view.WindowManager
import com.miko.ghost.xposed.compose.ComposeToolkit
import com.miko.ghost.xposed.hook.Guard
import com.miko.ghost.xposed.hook.HookEnv
import com.miko.ghost.xposed.hook.call
import com.miko.ghost.xposed.hook.callStatic
import com.miko.ghost.xposed.hook.field
import java.lang.reflect.Method
import java.lang.ref.WeakReference
import java.util.Collections
import java.util.WeakHashMap
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor

object ComposeLiquidGlass : BackdropClient {

    private const val STALE_MS = 400L
    private const val STALE_FRAMES = 3L
    private const val LAYOUT_NODE = "layoutNode"
    private const val OWNER = "owner"
    private const val SCALE_BLUR_PX = 10f
    private const val OPEN_EDGE_RATIO = 0.5f
    private const val OVER_MARGIN_MAX = 90
    private const val LAYER_REFRESH_MS = 150L
    private const val MAX_BACKDROP_NODES = 8
    private const val MIN_SCREEN_SCALE = 0.01f
    private const val BACKDROP_NODE_NAME = "GlassLayerBackdrop"
    private const val LAYOUT_COORDINATES_CLASS = "androidx.compose.ui.layout.LayoutCoordinates"
    private const val INT_STATE_CLASS = "androidx.compose.runtime.ParcelableSnapshotMutableIntState"
    private const val AMBIENT_REFRESH_RATE = 30f
    private const val FREEZE_INTERVAL_MS = 350L
    private const val PREWARM_MS = 450L
    private const val FRESH_FRAME_MS = 450L

    private val surfaces = WeakHashMap<Any, GlassSurface>()
    private val views = WeakHashMap<View, Long>()
    private val pendingViews = WeakHashMap<View, Boolean>()
    private val viewLocation = IntArray(2)
    private val ghostPlacement = FloatArray(4)
    // Set by the launcher process only. Its WindowManagerGlobal roots are nothing but the launcher's own app
    // windows, which the system-window filter in refreshExcludedLayers skips. Without them in the exclusion list
    // the launcher's icons, folder contents and dock were captured into the glass and blurred behind it.
    @Volatile
    var excludeOwnWindows = false

    private val excluded = ArrayList<ExcludedWindow>()
    private val keepAliveViews = WeakHashMap<View, Boolean>()
    // SurfaceControls of this process's own app windows (the launcher). They are remembered separately from the
    // rolling layer refresh so that a window-list change in the middle of a transition (notification shade opening
    // or closing) cannot expose the launcher's icons to the backdrop capture for a frame.
    private val ownSurfaces = WeakHashMap<View, SurfaceControl>()
    private val frames = WeakHashMap<View, BackdropFrame>()
    private val previousFrames = WeakHashMap<View, BackdropFrame>()
    private val previousFrameFrozenAt = WeakHashMap<View, Long>()
    // Launcher only: keeps the notification shade / quick settings out of the glass backdrop (see the class).
    private val launcherGate = LauncherBackdropGate { source -> frozen(source) }
    private val glassRoots = ArrayList<View>()
    private var topRoot: WeakReference<View>? = null
    private val holders = WeakHashMap<View, Boolean>()
    private val heldRoots = WeakHashMap<View, Boolean>()
    private val releasedRoots = WeakHashMap<View, Long>()

    // Dialog windows that were opened on top of the dimmed shade. The shade window carries the scrim (and the stock
    // blur), so a capture that keeps it in (glass-bearing windows below the top glass root are kept, see
    // excludeLayers) hands the dialog glass a picture that is already as dark as the shade background. For these
    // roots the shade window is left out of the capture, so the dialog glass sees what is behind the shade, the
    // same picture the shade glass itself was drawn from. Touched from the capture thread too.
    private val overShadeRoots: MutableMap<View, Boolean> = Collections.synchronizedMap(WeakHashMap<View, Boolean>())

    // While this is in the future the capture is allowed to run with no glass surface drawn yet (see prewarm).
    @Volatile
    private var prewarmUntil = 0L

    @Volatile
    private var ambientCapture = false

    @Volatile
    private var launcherCovered = false

    @Volatile
    private var pendingRoot: WeakReference<View>? = null

    @Volatile
    private var inFlightRoot: WeakReference<View>? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    @Volatile
    private var excludedAt = 0L
    private var registered = false

    @Volatile
    private var frameInterval = 0L

    private val watchLocation = IntArray(2)
    private val movedViews = ArrayList<View>()
    private val watchedObservers = WeakHashMap<ViewTreeObserver, Boolean>()
    private var framePosted = false

    @Volatile
    private var framesUntil = 0L
    private var lastFrameAt = 0L
    private var frame: BackdropFrame? = null
    private val backdropPaint = Paint(Paint.FILTER_BITMAP_FLAG)

    // paintOver state: the recorded wallpaper + content node per window root, the wallpaper frame shader, the blur.
    private val overNodes = WeakHashMap<View, RenderNode>()
    private val overMatrix = Matrix()
    private val overPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private var overBitmap: Bitmap? = null
    private var overShader: BitmapShader? = null
    private var overBlurRadius = -1f
    private var overBlur: RenderEffect? = null
    private var overFailureLogged = false
    private val rootLocation = IntArray(2)
    private val backdrops = WeakHashMap<Any, HashMap<Float, SharedBackdrop>>()
    private var backdropCount = 0
    private var frameCount = 0

    @Volatile
    private var display = 0

    @Volatile
    private var scaleHint = 0.5f

    override val preferredScale: Float
        get() = scaleHint

    @Volatile
    private var blurHint = 0f

    override val preferredBlur: Float
        get() = blurHint

    override val wantsFullDisplay: Boolean
        get() = !ambientCapture

    @Volatile
    private var displayRefreshRate = DEFAULT_REFRESH_RATE

    override val refreshRate: Float
        get() {
            if (launcherCovered) return 1f
            val rate = if (ambientCapture) minOf(AMBIENT_REFRESH_RATE, displayRefreshRate) else displayRefreshRate
            // The launcher at rest: each capture invalidates every glass view, so a slower capture is a slower redraw.
            return if (excludeOwnWindows && !GlassActivity.isActive()) minOf(rate, GlassActivity.REST_FPS) else rate
        }

    val isAvailable: Boolean
        get() = BackdropCapture.isAvailable && localToScreen != null

    private val light = FloatArray(2)

    private val localToScreen: Method? by lazy {
        ComposeToolkit.loadClass(LAYOUT_COORDINATES_CLASS)
            ?.methods
            ?.firstOrNull {
                it.name.startsWith("localToScreen") &&
                        it.parameterTypes.size == 1 &&
                        it.parameterTypes[0] == Long::class.javaPrimitiveType
            }
    }

    private val isAttachedMethod: Method? by lazy {
        ComposeToolkit.loadClass(LAYOUT_COORDINATES_CLASS)
            ?.methods
            ?.firstOrNull { it.name.startsWith("isAttached") && it.parameterTypes.isEmpty() }
    }

    private val frameState: Any? by lazy {
        try {
            ComposeToolkit.loadClass(INT_STATE_CLASS)
                ?.getConstructor(Int::class.javaPrimitiveType)
                ?.newInstance(0)
        } catch (_: Throwable) {
            null
        }
    }

    override val displayId: Int
        get() = display

    override val captureToken: Any?
        get() = inFlightRoot

    fun draw(
        drawScope: Any,
        shape: Any,
        blurRadius: Float,
        tint: Int,
        style: LiquidGlassStyle,
        alpha: Float = 1f,
        key: Int = 0
    ): Boolean = render(drawScope, key, blurRadius, tint, style, alpha) { width, height, _ ->
        val outline = ComposeToolkit.outline(shape, drawScope) ?: return@render null
        val path = ComposeToolkit.outlinePath(outline) ?: return@render null
        val radius = ComposeToolkit.outlineCornerRadius(outline) ?: (minOf(width, height) / 2f)
        GlassSegment(0f, 0f, width, height, path, FloatArray(4) { radius })
    }

    fun drawRounded(
        drawScope: Any,
        cornerRadius: Float?,
        blurRadius: Float,
        tint: Int,
        style: LiquidGlassStyle,
        alpha: Float = 1f
    ): Boolean = render(drawScope, 0, blurRadius, tint, style, alpha) { width, height, path ->
        val radius = (cornerRadius ?: (minOf(width, height) / 2f)).coerceAtMost(minOf(width, height) / 2f)
        path.addRoundRect(0f, 0f, width, height, radius, radius, Path.Direction.CW)
        GlassSegment(0f, 0f, width, height, path, FloatArray(4) { radius })
    }

    fun drawSegment(
        drawScope: Any,
        key: Int,
        left: Float,
        top: Float,
        width: Float,
        height: Float,
        radii: FloatArray,
        blurRadius: Float,
        tint: Int,
        style: LiquidGlassStyle,
        alpha: Float = 1f
    ): Boolean = render(drawScope, key, blurRadius, tint, style, alpha, fine = true) { _, _, path ->
        if (width <= 0f || height <= 0f) return@render null
        path.addRoundRect(0f, 0f, width, height, radii, Path.Direction.CW)
        val corners = floatArrayOf(radii[0], radii[2], radii[4], radii[6])
        GlassSegment(left, top, width, height, path, corners)
    }

    fun drawView(
        view: View,
        canvas: Canvas,
        left: Float,
        top: Float,
        width: Float,
        height: Float,
        radii: FloatArray,
        blurRadius: Float,
        tint: Int,
        style: LiquidGlassStyle,
        alpha: Float = 1f,
        key: Int = 0,
        openSmallEdges: Boolean = false,
        join: GlassJoin? = null,
        shape: Path? = null,
        // View-local bounds (px) the backdrop capture must cover. A view that paints several tiles through
        // separate calls (the launcher's per-icon glass) passes the union of all of them, otherwise the capture
        // area would shrink to whichever tile was drawn last and the other tiles would sample outside the frame.
        captureBounds: Rect? = null,
        // Records what should sit BEHIND this glass besides the captured wallpaper, in window coordinates (the
        // launcher's own icons and folders, which the capture leaves out). The glass then blurs and refracts
        // wallpaper + that content together. Null = wallpaper only, as before.
        content: ((Canvas) -> Unit)? = null
    ): Boolean {
        if (width <= 0f || height <= 0f || !view.isAttachedToWindow) return false

        val ghostRoot = GhostPlacement.resolve(view, view.width.toFloat(), view.height.toFloat(), ghostPlacement)
        val scaleX: Float
        val scaleY: Float
        val screenLeft: Float
        val screenTop: Float
        if (ghostRoot != null) {
            scaleX = ghostPlacement[2]
            scaleY = ghostPlacement[3]
            screenLeft = ghostPlacement[0] + left * scaleX
            screenTop = ghostPlacement[1] + top * scaleY
        } else {
            view.getLocationOnScreen(viewLocation)
            scaleX = 1f
            scaleY = 1f
            screenLeft = viewLocation[0] + left
            screenTop = viewLocation[1] + top
        }
        val root = ghostRoot ?: view.rootView
        val now = SystemClock.uptimeMillis()

        var created = false
        val surface = synchronized(surfaces) {
            surfaces.getOrPut(view) { created = true; GlassSurface() }.also {
                if (captureBounds != null && ghostRoot == null) {
                    it.rect.set(
                        viewLocation[0] + captureBounds.left,
                        viewLocation[1] + captureBounds.top,
                        viewLocation[0] + captureBounds.right,
                        viewLocation[1] + captureBounds.bottom
                    )
                } else {
                    it.rect.set(
                        floor(screenLeft).toInt(),
                        floor(screenTop).toInt(),
                        ceil(screenLeft + width * scaleX).toInt(),
                        ceil(screenTop + height * scaleY).toInt()
                    )
                }
                it.lastDrawn = now
                it.persistent = keepAliveViews.containsKey(view)
                it.originX = if (ghostRoot != null) floor(ghostPlacement[0]).toInt() else viewLocation[0]
                it.originY = if (ghostRoot != null) floor(ghostPlacement[1]).toInt() else viewLocation[1]
                if (it.root?.get() !== root) {
                    it.root = WeakReference(root)
                    excludedAt = 0L
                }
            }
        }
        views[view] = now
        // A new glass surface has to be drawn promptly, whatever the rest state of the launcher is.
        if (created && excludeOwnWindows) GlassActivity.poke()

        refreshExcludedLayers()
        if (!registered) {
            registered = true
            BackdropCapture.register(this)
        }
        watch(view)

        val current = frameFor(surface) ?: run {
            pendingViews[view] = true
            return false
        }
        val path = surface.path(key)
        // shape: optional custom outline in coordinates local to (left, top), e.g. a squircle icon shape.
        // The shader keeps measuring refraction against the rounded box from radii; the path only clips.
        if (shape != null) path.addPath(shape) else path.addRoundRect(0f, 0f, width, height, radii, Path.Direction.CW)
        val corners = surface.corners
        corners[0] = radii[0]
        corners[1] = radii[2]
        corners[2] = radii[4]
        corners[3] = radii[6]
        var topExtend = 0f
        var bottomExtend = 0f
        if (openSmallEdges) {
            val largest = radii.maxOrNull() ?: 0f
            val threshold = largest * OPEN_EDGE_RATIO
            if (largest > 0f && maxOf(radii[0], radii[2]) < threshold) topExtend = height
            if (largest > 0f && maxOf(radii[4], radii[6]) < threshold) bottomExtend = height
        }

        val renderer = surface.renderer(key)
        GlassLight.forView(view, light)
        renderer.setLight(light[0], light[1])
        canvas.save()
        canvas.translate(left, top)
        val over = content
        // With content the glass samples wallpaper + that content; if that cannot be built (no hardware canvas,
        // the content threw) it falls back to the plain wallpaper backdrop below.
        val drawn = (over != null && ghostRoot == null &&
            paintOver(renderer, canvas, path, current, root, screenLeft, screenTop, width, height, corners, blurRadius, tint, style, alpha, over)) ||
            paint(
                renderer,
                canvas,
                path,
                current,
                surface.root?.get() ?: this,
                screenLeft,
                screenTop,
                width,
                height,
                corners,
                blurRadius,
                tint,
                style,
                alpha,
                topExtend,
                bottomExtend,
                scaleX,
                scaleY,
                join
            )
        canvas.restore()
        return drawn
    }

    // Glass over wallpaper + live view content. The backdrop frame excludes the launcher's own window (so the
    // glass never samples itself), which is why icons and folders were missing from it. Here a RenderNode is
    // recorded around the glass box in window coordinates: the wallpaper frame first, then `content` (the views
    // that sit under the glass, not the glass's own layer), blurred as one picture, and handed to the shader as
    // its source. Must run on the UI thread, inside a draw pass.
    private fun paintOver(
        renderer: LiquidGlassRenderer,
        canvas: Canvas,
        path: Path,
        frame: BackdropFrame,
        root: View,
        screenLeft: Float,
        screenTop: Float,
        width: Float,
        height: Float,
        radii: FloatArray,
        blurRadius: Float,
        tint: Int,
        style: LiquidGlassStyle,
        alpha: Float,
        content: (Canvas) -> Unit
    ): Boolean {
        if (!canvas.isHardwareAccelerated || frame.bitmap.isRecycled) return false
        root.getLocationOnScreen(rootLocation)
        val rootX = rootLocation[0]
        val rootY = rootLocation[1]
        // Glass box in window coordinates.
        val boxLeft = screenLeft - rootX
        val boxTop = screenTop - rootY
        // What the shader can reach: the box plus its refraction pad plus the blur kernel. Kept inside the
        // capture margin so the wallpaper frame still covers it.
        val margin = ceil(blurRadius * 2f + minOf(width, height) * 0.3f).toInt().coerceIn(24, OVER_MARGIN_MAX)
        val regionLeft = floor(boxLeft).toInt() - margin
        val regionTop = floor(boxTop).toInt() - margin
        val regionWidth = ceil(width).toInt() + margin * 2
        val regionHeight = ceil(height).toInt() + margin * 2
        if (regionWidth <= 0 || regionHeight <= 0) return false

        val node = overNodes.getOrPut(root) { RenderNode("GlassLayerOverBackdrop") }
        node.setPosition(0, 0, regionWidth, regionHeight)

        // Wallpaper frame -> window coordinates.
        overMatrix.setScale(1f / frame.scale, 1f / frame.scale)
        overMatrix.postTranslate((frame.screenRect.left - rootX).toFloat(), (frame.screenRect.top - rootY).toFloat())
        if (overBitmap !== frame.bitmap) {
            overBitmap = frame.bitmap
            overShader = BitmapShader(frame.bitmap, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
            overPaint.shader = overShader
        }
        overShader?.setLocalMatrix(overMatrix)

        var recorded = false
        val recording = node.beginRecording(regionWidth, regionHeight)
        try {
            recording.translate(-regionLeft.toFloat(), -regionTop.toFloat())
            recording.drawRect(
                regionLeft.toFloat(),
                regionTop.toFloat(),
                (regionLeft + regionWidth).toFloat(),
                (regionTop + regionHeight).toFloat(),
                overPaint
            )
            content(recording)
            recorded = true
        } catch (throwable: Throwable) {
            if (!overFailureLogged) {
                overFailureLogged = true
                HookEnv.log("ComposeLiquidGlass over-content failed", throwable)
            }
        } finally {
            node.endRecording()
        }
        if (!recorded) return false

        if (overBlurRadius != blurRadius || overBlur == null) {
            overBlurRadius = blurRadius
            overBlur = if (blurRadius > 0f) {
                RenderEffect.createBlurEffect(blurRadius, blurRadius, Shader.TileMode.CLAMP)
            } else {
                null
            }
        }
        node.setRenderEffect(overBlur)
        // Source coordinates are the node's (window minus the region origin); the glass wants them relative to
        // its own box.
        overMatrix.setTranslate(regionLeft - boxLeft, regionTop - boxTop)
        return renderer.drawSource(canvas, path, node, overMatrix, width, height, radii, tint, style, alpha)
    }

    private inline fun render(
        drawScope: Any,
        key: Int,
        blurRadius: Float,
        tint: Int,
        style: LiquidGlassStyle,
        alpha: Float,
        fine: Boolean = false,
        clip: (Float, Float, Path) -> GlassSegment?
    ): Boolean {
        frameState?.call("getIntValue")

        val node = drawScope.field("drawNode") ?: return false
        val coordinator = node.field("coordinator") ?: return false
        if (isAttachedMethod?.invoke(coordinator) == false) return false

        val packedSize = ComposeToolkit.drawSize(drawScope) ?: return false
        val width = Float.fromBits((packedSize ushr 32).toInt())
        val height = Float.fromBits((packedSize and 0xFFFFFFFFL).toInt())
        if (width <= 0f || height <= 0f) return false

        val position = localToScreen?.invoke(coordinator, 0L) as? Long ?: return false
        val left = Float.fromBits((position ushr 32).toInt())
        val top = Float.fromBits((position and 0xFFFFFFFFL).toInt())
        val corner = localToScreen?.invoke(coordinator, packedSize) as? Long
        val scaleX = corner
            ?.let { (Float.fromBits((it ushr 32).toInt()) - left) / width }
            ?.takeIf { it.isFinite() && abs(it) > MIN_SCREEN_SCALE }
            ?: 1f
        val scaleY = corner
            ?.let { (Float.fromBits((it and 0xFFFFFFFFL).toInt()) - top) / height }
            ?.takeIf { it.isFinite() && abs(it) > MIN_SCREEN_SCALE }
            ?: 1f
        val right = left + width * scaleX
        val bottom = top + height * scaleY
        val axisX = localToScreen?.invoke(coordinator, packOffset(width, 0f)) as? Long
        val axisY = localToScreen?.invoke(coordinator, packOffset(0f, height)) as? Long
        if (axisX != null && axisY != null) {
            GlassLight.fromAxes(
                Float.fromBits((axisX ushr 32).toInt()) - left,
                Float.fromBits((axisX and 0xFFFFFFFFL).toInt()) - top,
                Float.fromBits((axisY ushr 32).toInt()) - left,
                Float.fromBits((axisY and 0xFFFFFFFFL).toInt()) - top,
                light
            )
        } else {
            light[0] = GlassLight.defaultX
            light[1] = GlassLight.defaultY
        }

        val surface = synchronized(surfaces) {
            surfaces.getOrPut(node) { GlassSurface() }.also {
                val now = SystemClock.uptimeMillis()
                it.rect.set(
                    floor(minOf(left, right)).toInt(),
                    floor(minOf(top, bottom)).toInt(),
                    ceil(maxOf(left, right)).toInt(),
                    ceil(maxOf(top, bottom)).toInt()
                )
                it.lastDrawn = now
                it.originX = floor(left).toInt()
                it.originY = floor(top).toInt()
                it.coordinator = coordinator
                val owner = composeOwner(coordinator)?.rootView
                if (owner != null && it.root?.get() !== owner) {
                    it.root = WeakReference(owner)
                    excludedAt = 0L
                }
            }
        }

        refreshExcludedLayers()
        if (!registered) {
            registered = true
            BackdropCapture.register(this)
        }
        composeOwner(coordinator)?.let { watch(it) }

        val current = frameFor(surface) ?: return false
        val canvas = ComposeToolkit.nativeCanvas(drawScope) ?: return false
        val segment = clip(width, height, surface.path(key)) ?: return false

        val renderer = surface.renderer(key, fine)
        renderer.setLight(light[0], light[1])
        canvas.save()
        canvas.translate(segment.left, segment.top)
        val drawn = paint(
            renderer,
            canvas,
            segment.path,
            current,
            surface.root?.get() ?: this,
            left + segment.left * scaleX,
            top + segment.top * scaleY,
            segment.width,
            segment.height,
            segment.radii,
            blurRadius,
            tint,
            style,
            alpha,
            screenScaleX = scaleX,
            screenScaleY = scaleY
        )
        canvas.restore()
        return drawn
    }

    private fun packOffset(x: Float, y: Float): Long =
        (x.toRawBits().toLong() shl 32) or (y.toRawBits().toLong() and 0xFFFFFFFFL)

    private fun paint(
        renderer: LiquidGlassRenderer,
        canvas: Canvas,
        path: Path,
        frame: BackdropFrame,
        owner: Any,
        screenLeft: Float,
        screenTop: Float,
        width: Float,
        height: Float,
        radii: FloatArray,
        blurRadius: Float,
        tint: Int,
        style: LiquidGlassStyle,
        alpha: Float,
        topExtend: Float = 0f,
        bottomExtend: Float = 0f,
        screenScaleX: Float = 1f,
        screenScaleY: Float = 1f,
        join: GlassJoin? = null
    ): Boolean {
        blurHint = blurRadius
        scaleHint = (SCALE_BLUR_PX / blurRadius.coerceAtLeast(1f)).coerceIn(0.25f, 0.75f)

        val blurred = frame.blurred
        if (blurred != null && frame.blurRadius == blurRadius) {
            return renderer.drawDirect(
                canvas,
                path,
                frame,
                blurred,
                screenLeft,
                screenTop,
                width,
                height,
                radii,
                tint,
                style,
                alpha,
                topExtend,
                bottomExtend,
                screenScaleX,
                screenScaleY,
                join
            )
        }

        return renderer.drawShared(
            canvas,
            path,
            frame,
            backdropFor(owner, frame, blurRadius),
            screenLeft,
            screenTop,
            width,
            height,
            radii,
            tint,
            style,
            alpha,
            topExtend,
            bottomExtend,
            screenScaleX,
            screenScaleY,
            join
        )
    }

    private fun backdropFor(owner: Any, frame: BackdropFrame, blurRadius: Float): RenderNode {
        if (backdrops[owner]?.containsKey(blurRadius) != true && backdropCount >= MAX_BACKDROP_NODES) releaseBackdrops()
        val backdrop = backdrops.getOrPut(owner) { HashMap() }.getOrPut(blurRadius) {
            backdropCount++
            SharedBackdrop(RenderNode(BACKDROP_NODE_NAME))
        }
        val node = backdrop.node
        if (backdrop.frame === frame) return node

        val bitmap = frame.bitmap
        node.setPosition(0, 0, bitmap.width, bitmap.height)
        val recording = node.beginRecording(bitmap.width, bitmap.height)
        recording.drawBitmap(bitmap, 0f, 0f, backdropPaint)
        node.endRecording()

        if (backdrop.scale != frame.scale) {
            val radius = blurRadius * frame.scale
            node.setRenderEffect(
                if (radius > 0f) {
                    RenderEffect.createBlurEffect(radius, radius, Shader.TileMode.CLAMP)
                } else {
                    null
                }
            )
            backdrop.scale = frame.scale
        }
        backdrop.frame = frame
        return node
    }

    private fun releaseBackdrops() {
        backdrops.values.forEach { cache -> cache.values.forEach { it.node.discardDisplayList() } }
        backdrops.clear()
        backdropCount = 0
    }

    override fun captureRect(out: Rect): Boolean {
        val now = SystemClock.uptimeMillis()
        out.setEmpty()
        synchronized(surfaces) {
            glassRoots.clear()
            surfaces.values.forEach { surface ->
                if (!isLive(surface, now) || surface.rect.isEmpty) return@forEach
                val root = surface.root?.get() ?: return@forEach
                if (glassRoots.none { it === root }) glassRoots.add(root)
            }
            val chosen = glassRoots.maxByOrNull { root -> windowIndex(root) }
            pendingRoot = chosen?.let { WeakReference(it) }
            ambientCapture = chosen != null && isAmbient(chosen)
            surfaces.values.forEach { surface ->
                if (!isLive(surface, now) || surface.rect.isEmpty) return@forEach
                if (chosen != null && glassRoots.size > 1 && surface.root?.get() !== chosen) return@forEach
                if (out.isEmpty) out.set(surface.rect) else out.union(surface.rect)
            }
        }
        if (out.isEmpty && now < prewarmUntil) {
            // The shade is opening and none of its glass has drawn yet, so there is no rect to ask for. The capture is
            // a full display one anyway; any non-empty rect lets it run (see BackdropCapture.captureFor).
            ScreenCaptureBridge.displayBounds(display)?.let { out.set(it) }
        }
        if (out.isEmpty) mainHandler.post { Guard.run("ComposeLiquidGlass.idle", Unit) { stopIfIdle() } }
        return !out.isEmpty
    }

    override fun excludeLayers(out: MutableCollection<SurfaceControl>) {
        val chosen = pendingRoot?.get()
        inFlightRoot = pendingRoot
        val roots = synchronized(surfaces) { glassRoots.toList() }
        val overShade = chosen != null && overShadeRoots.containsKey(chosen)
        synchronized(excluded) {
            val chosenIndex = excluded.indexOfFirst { it.root.get() === chosen }
            excluded.forEachIndexed { index, window ->
                val root = window.root.get()
                // The shade window carries the scrim and the stock blur. It is never part of a backdrop: the shade
                // glass samples what is behind it, and a window above the shade (a tile dialog, the volume panel)
                // must sample the same picture. Keeping it in (glassBelow) handed the tile dialog glass a picture
                // already as dark as the shade background, so the dialog blended into the shade. Left out for
                // every chosen root, not only when overShade was set for it.
                val shade = window.layer == WindowLayers.NOTIFICATION_SHADE_LAYER
                val leftOut = shade && (overShade || index != chosenIndex)
                val glassBelow = !window.own && !leftOut && chosenIndex >= 0 && index < chosenIndex && root != null &&
                    roots.any { it === root }
                if (!window.surface.isValid) excludedAt = 0L
                if (!glassBelow && window.surface.isValid) out.add(window.surface)
            }
        }
        // Own windows stay excluded even when the latest refresh has not enumerated them yet.
        synchronized(ownSurfaces) {
            ownSurfaces.values.forEach { surface ->
                if (surface.isValid && out.none { it === surface }) out.add(surface)
            }
        }
    }

    override fun onBackdrop(frame: BackdropFrame) {
        if (frame.capturedAt < minFrameAt) return
        this.frame = frame
        val root = (frame.token as? WeakReference<*>)?.get() as? View
        val previous = topRoot?.get()
        if (previous != null && root != null && previous !== root && !heldRoots.containsKey(previous) &&
            windowIndex(root) > windowIndex(previous)
        ) {
            HookEnv.log("ComposeLiquidGlass: backdrop root moved up, frame of the window below frozen")
            // The launcher gate keeps an older frame to roll back to. SystemUI has no gate, and there the older frame
            // (up to FREEZE_INTERVAL_MS behind) brought the backdrop of the previous moment back for a few frames when
            // a dialog appeared, so SystemUI freezes the current frame.
            val source = if (excludeOwnWindows) previousFrames[previous] ?: frames[previous] else frames[previous]
            source?.let { frames[previous] = frozen(it) }
        }
        topRoot = root?.let { WeakReference(it) }
        val key = root?.takeUnless { heldRoots.containsKey(it) || settling(it, frame) }
        // A rejected frame means the launcher is covered (notification shade / quick settings): its backdrop is a
        // frozen wallpaper frame and nothing on the launcher needs to redraw against a new capture. Skipping the
        // forced recomposition and the kept-alive invalidation here is what keeps the homescreen from churning
        // every frame while the shade is open.
        var rejected = false
        if (key != null) {
            when (val verdict = admitLauncherFrame(key, frame)) {
                GateVerdict.Reject -> {
                    rejected = true
                    launcherCovered = true
                }
                // The shade just came over the launcher: back to a wallpaper frame from before it, frozen so the
                // blur ring cannot overwrite it with the shade while it is covered.
                is GateVerdict.Cover -> {
                    launcherCovered = true
                    val rollback = verdict.rollback
                    if (rollback != null) {
                        frames[key] = rollback
                    } else {
                        frames.remove(key)
                    }
                }
                GateVerdict.Accept -> {
                    val wasCovered = launcherCovered
                    launcherCovered = false
                    if (wasCovered) {
                        BackdropCapture.captureNow()
                        if (excludeOwnWindows) GlassActivity.poke()
                    }
                    // Freezing the previous frame is what keeps a root transition from sampling a capture buffer that
                    // has since been overwritten, but doing it every frame (a hardware bitmap copy) is expensive. A copy
                    // no older than FREEZE_INTERVAL_MS is safe: the shade can only appear after the launcher loses focus,
                    // which already lags by a few frames, so anything within that window is still wallpaper.
                    val freezeNow = SystemClock.uptimeMillis()
                    val lastFreeze = previousFrameFrozenAt[key] ?: 0L
                    if (excludeOwnWindows && (previousFrames[key] == null || freezeNow - lastFreeze >= FREEZE_INTERVAL_MS)) {
                        previousFrames[key] = (previousFrames[key] ?: frames[key])?.let { frozen(it) }
                        previousFrameFrozenAt[key] = freezeNow
                    }
                    frames[key] = frame
                }
            }
        }
        GlassActivity.covered = launcherCovered
        if (!rejected) {
            frameCount++
            frameState?.call("setIntValue", frameCount)
        }

        val now = SystemClock.uptimeMillis()
        if (lastFrameAt > 0L) frameInterval = now - lastFrameAt
        lastFrameAt = now
        val stale = staleMs()
        // A kept-alive view is only redrawn while its window is the one on screen; behind the notification shade the
        // launcher must not keep repainting, otherwise its surfaces flicker back into the capture while it animates.
        val top = topRoot?.get()
        views.entries.toList().forEach { (view, lastDrawn) ->
            if (rejected) {
                // The backdrop is frozen and nothing on the launcher needs to repaint against it. Only surfaces that have
                // never drawn yet get one pass; everything else waits for the next accepted frame, which avoids invalidating
                // the whole dock/folder/search set every frame while the shade is open.
                if (pendingViews.containsKey(view)) view.invalidate()
            } else {
                val keptAlive = keepAliveViews.containsKey(view) && (top == null || view.rootView === top)
                if (now - lastDrawn <= stale || pendingViews.containsKey(view) || keptAlive) view.invalidate() else views.remove(view)
            }
        }
        pendingViews.clear()
    }

    private fun watch(view: View) {
        val root = view.rootView
        val observer = root.viewTreeObserver
        if (!observer.isAlive || watchedObservers.containsKey(observer)) return
        observer.addOnPreDrawListener(
            ViewTreeObserver.OnPreDrawListener {
                Guard.run("ComposeLiquidGlass.watch", Unit) { checkMoved(root) }
                true
            }
        )
        watchedObservers[observer] = true
    }

    private fun checkMoved(root: View) {
        var composeMoved = false
        synchronized(surfaces) {
            surfaces.forEach { (key, surface) ->
                if (key is View) {
                    if (key.rootView !== root || !key.isAttachedToWindow) return@forEach
                    key.getLocationOnScreen(watchLocation)
                    if (watchLocation[0] != surface.originX || watchLocation[1] != surface.originY) movedViews.add(key)
                } else if (!composeMoved) {
                    val coordinator = surface.coordinator ?: return@forEach
                    if (isAttachedMethod?.invoke(coordinator) == false) return@forEach
                    val position = localToScreen?.invoke(coordinator, 0L) as? Long ?: return@forEach
                    val x = floor(Float.fromBits((position ushr 32).toInt())).toInt()
                    val y = floor(Float.fromBits((position and 0xFFFFFFFFL).toInt())).toInt()
                    if (x != surface.originX || y != surface.originY) composeMoved = true
                }
            }
        }
        if (movedViews.isNotEmpty()) {
            if (excludeOwnWindows) GlassActivity.poke()
            movedViews.forEach { it.invalidate() }
            movedViews.clear()
        }
        if (composeMoved) {
            if (excludeOwnWindows) GlassActivity.poke()
            frameCount++
            frameState?.call("setIntValue", frameCount)
        }
    }

    fun rootHasGlass(root: View?, ignore: (Any) -> Boolean): Boolean {
        root ?: return false
        val now = SystemClock.uptimeMillis()
        val stale = staleMs()
        return synchronized(surfaces) {
            surfaces.any { (key, surface) -> surface.root?.get() === root && now - surface.lastDrawn <= stale && !ignore(key) }
        }
    }

    fun screenPosition(drawScope: Any): Long? {
        val coordinator = drawScope.field("drawNode")?.field("coordinator") ?: return null
        if (isAttachedMethod?.invoke(coordinator) == false) return null
        return localToScreen?.invoke(coordinator, 0L) as? Long
    }

    fun observeFrames() {
        frameState?.call("getIntValue")
    }

    fun keepFrames(durationMs: Long) {
        framesUntil = maxOf(framesUntil, SystemClock.uptimeMillis() + durationMs)
        requestFrame()
    }

    fun requestFrame() {
        if (framePosted) return
        framePosted = true
        Choreographer.getInstance().postFrameCallback {
            framePosted = false
            frameCount++
            frameState?.call("setIntValue", frameCount)
            if (SystemClock.uptimeMillis() < framesUntil) requestFrame()
        }
    }

    private fun composeOwner(coordinator: Any): View? =
        coordinator.field(LAYOUT_NODE)?.field(OWNER) as? View

    // Keeps the view redrawn on every backdrop frame, so its glass does not drop out while the screen is idle.
    fun keepAlive(view: View, on: Boolean) {
        if (on) keepAliveViews[view] = true else keepAliveViews.remove(view)
    }

    @Volatile
    private var lastBackdropReset = 0L

    // Frames captured before this moment belong to what was on screen before the last reset (the app that was open
    // before the shade). A capture that was already in flight when the reset ran still delivers one of them a few
    // frames later, and it used to be accepted again, which brought the old picture straight back.
    @Volatile
    private var minFrameAt = 0L

    // Drops the cached backdrop frames so a stale picture (e.g. the app that was on screen before the shade opened)
    // is not reused. The capture loop is woken up and asked to take a fresh frame right away. Debounced so a burst of
    // open events (several controllers firing at once) does not reset the backdrop several times in one gesture.
    fun resetBackdrop() {
        val now = SystemClock.uptimeMillis()
        if (now - lastBackdropReset < 500L) return
        // A window with its own dim (dialog) is holding the other roots' frames so the dim is not captured into the
        // glass; a reset in the middle of that would throw the held frames away.
        if (holders.isNotEmpty()) return
        lastBackdropReset = now
        // The capture loop keeps running while the quick tiles are kept alive, so the frame it has is usually the
        // screen as it is now and the shade is only opening over it. Throwing that away left the glass without any
        // backdrop (flat fallback) for the first second or two after the shade opened. Only a frame that is clearly
        // old (the capture was idle or stopped) is dropped; a fresh one stays and the capture is only woken.
        val current = frame
        if (current != null && now - current.capturedAt <= FRESH_FRAME_MS) {
            prewarm()
            BackdropCapture.wake()
            BackdropCapture.captureNow()
            return
        }
        minFrameAt = now
        frame = null
        frames.clear()
        previousFrames.clear()
        previousFrameFrozenAt.clear()
        topRoot = null
        heldRoots.clear()
        lastFrameAt = 0L
        frameInterval = 0L
        releaseBackdrops()
        prewarm()
        BackdropCapture.wake()
        BackdropCapture.captureNow()
    }

    // The glass of the shade only starts to draw once the shade is on screen, and only a drawn glass surface gives the
    // capture a rect to work with, so the first picture used to be requested after the shade was already open and the
    // tiles sat without their background for a few frames. The picture behind the shade does not depend on the shade
    // (its own window is never part of its capture), so it is requested as soon as the shade starts to open instead.
    // The result becomes the shared `frame`, which every glass surface falls back to until its own root has one.
    private fun prewarm() {
        if (!isAvailable) return
        prewarmUntil = SystemClock.uptimeMillis() + PREWARM_MS
        HookEnv.log("ComposeLiquidGlass: backdrop prewarm requested")
        refreshExcludedLayers()
        if (!registered) {
            registered = true
            BackdropCapture.register(this)
        }
    }

    /**
     * Marks (or unmarks) a window as opened over the dimmed shade, so its backdrop is taken without the shade window.
     * Called when the dialog starts, which is also when the same dialog instance can be reused somewhere else.
     */
    fun setOverShade(root: View, over: Boolean) {
        val changed = if (over) overShadeRoots.put(root, true) == null else overShadeRoots.remove(root) != null
        if (changed) HookEnv.log("ComposeLiquidGlass: dialog backdrop without the shade window = $over")
    }

    // The launcher process only. SystemUI keeps views alive too (the XOS quick tiles, media card and volume slider
    // call keepAlive), and treating the notification shade as a launcher root put its frames behind the launcher gate:
    // the gate rejects frames while the window has no focus (which is the whole time the shade is opening, and again
    // while a tile dialog is up), drops the capture to 1 fps and keeps a frozen frame from before the cover. That was
    // the glass staying on the previous app for seconds and the tiles going dark after a dialog.
    private fun isLauncherRoot(root: View): Boolean =
        excludeOwnWindows && keepAliveViews.keys.any { it.rootView === root }

    // Launcher glass only accepts frames that hold the wallpaper. While the notification shade / quick settings or
    // another app is up, the screen holds their content, so those frames are skipped and a frozen frame from before
    // the cover (wallpaper behind the launcher) stays in use. Other roots are not gated.
    private fun admitLauncherFrame(root: View, frame: BackdropFrame): GateVerdict =
        if (isLauncherRoot(root)) launcherGate.admit(root, frame, SystemClock.uptimeMillis()) else GateVerdict.Accept

    fun ensureExcluded(root: View) {
        val known = synchronized(excluded) { excluded.any { it.root.get() === root } }
        if (known) return
        excludedAt = 0L
        refreshExcludedLayers()
    }

    private fun windowIndex(root: View): Int = synchronized(excluded) {
        excluded.indexOfFirst { it.root.get() === root }
    }

    private fun isAmbient(root: View): Boolean = synchronized(excluded) {
        excluded.firstOrNull { it.root.get() === root }?.ambient == true
    }

    fun hold(window: View) {
        if (holders.put(window, true) != null) return
        frames.keys.toList().forEach { root ->
            if (root === window || heldRoots.containsKey(root)) return@forEach
            frames[root]?.let { frames[root] = frozen(it) }
            heldRoots[root] = true
        }
    }

    fun release(window: View) {
        if (holders.remove(window) == null) return
        if (holders.isNotEmpty()) return
        val now = SystemClock.uptimeMillis()
        heldRoots.keys.forEach { releasedRoots[it] = now }
        heldRoots.clear()
    }

    private fun settling(root: View, frame: BackdropFrame): Boolean {
        val releasedAt = releasedRoots[root] ?: return false
        if (frame.capturedAt < releasedAt) return true
        releasedRoots.remove(root)
        return false
    }

    private fun frozen(frame: BackdropFrame): BackdropFrame = try {
        frame.copy(blurred = frame.blurred?.takeUnless { it.isRecycled }?.copy(Bitmap.Config.HARDWARE, false))
    } catch (_: Throwable) {
        frame.copy(blurred = null)
    }

    // A row can be drawn before the root it belongs to has produced a frame: the keyguard and the shade hand the top
    // window over while the lockscreen is shown, which the log showed as `drawView returned false` and the stock dark
    // glass coming back. The last accepted frame is used instead of failing the draw.
    private fun frameFor(surface: GlassSurface): BackdropFrame? {
        val root = surface.root?.get()
        val candidate = (if (root != null) frames[root] else null) ?: frame
        // Never a frame from before the last reset (see minFrameAt).
        return candidate?.takeIf { it.capturedAt >= minFrameAt }
    }

    private fun isLive(surface: GlassSurface, now: Long): Boolean =
        surface.persistent || now - surface.lastDrawn <= staleMs()

    private fun staleMs(): Long = maxOf(STALE_MS, frameInterval * STALE_FRAMES)

    private fun stopIfIdle() {
        if (!registered) return
        val now = SystemClock.uptimeMillis()
        val idle = synchronized(surfaces) {
            surfaces.values.none { isLive(it, now) }
        }
        if (!idle) return
        registered = false
        frame = null
        frames.clear()
        previousFrames.clear()
        lastFrameAt = 0L
        frameInterval = 0L
        releaseBackdrops()
        BackdropCapture.unregister(this)
    }

    private fun refreshExcludedLayers() {
        val now = SystemClock.uptimeMillis()
        if (now - excludedAt < LAYER_REFRESH_MS) return
        excludedAt = now

        val roots = try {
            val global = HookEnv.findClass("android.view.WindowManagerGlobal")
                .callStatic("getInstance")
            (global.field("mRoots") as? List<*>)?.toList()
        } catch (_: Throwable) {
            null
        } ?: return

        val layers = ArrayList<ExcludedWindow>()
        roots.forEach { root ->
            val view = root.call("getView") as? View ?: return@forEach
            if (!view.isAttachedToWindow) return@forEach
            val type = (root.field("mWindowAttributes") as? WindowManager.LayoutParams)?.type ?: return@forEach
            val isSystem = type >= WindowManager.LayoutParams.FIRST_SYSTEM_WINDOW
            if (!isSystem && !excludeOwnWindows) return@forEach
            val surface = root.call("getSurfaceControl") as? SurfaceControl
            if (surface != null && surface.isValid) {
                val own = !isSystem
                if (own) synchronized(ownSurfaces) { ownSurfaces[view] = surface }
                layers.add(ExcludedWindow(view, surface, isSystem && type == WindowManager.LayoutParams.TYPE_STATUS_BAR, WindowLayers.of(type), own = own))
            }
            if (view.visibility == View.VISIBLE) {
                view.display?.let {
                    display = it.displayId
                    displayRefreshRate = it.refreshRate
                }
            }
        }

        layers.sortBy { it.layer }
        synchronized(excluded) {
            excluded.clear()
            excluded.addAll(layers)
        }
        // Drop remembered own windows once their view is gone; the SurfaceControl must not outlive the window.
        synchronized(ownSurfaces) { ownSurfaces.keys.removeAll { view -> !view.isAttachedToWindow } }
    }
}
