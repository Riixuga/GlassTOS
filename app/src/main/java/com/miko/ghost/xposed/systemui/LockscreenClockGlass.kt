package com.miko.ghost.xposed.systemui

import android.app.ActivityManager
import android.app.WallpaperManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.Resources
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Matrix
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.os.Handler
import android.os.Looper
import android.view.Display
import android.view.View
import com.miko.ghost.data.source.PrefKeys
import com.miko.ghost.xposed.glass.ClockGlassShader
import com.miko.ghost.xposed.glass.ComposeLiquidGlass
import com.miko.ghost.xposed.hook.Guard
import com.miko.ghost.xposed.hook.HookEnv
import com.miko.ghost.xposed.hook.HostApplication
import com.miko.ghost.xposed.hook.call
import com.miko.ghost.xposed.hook.callStatic
import com.miko.ghost.xposed.hook.field
import com.miko.ghost.xposed.hook.findMethod
import com.miko.ghost.xposed.hook.hookAll
import com.miko.ghost.xposed.hook.hookAllAfter
import com.miko.ghost.xposed.hook.proceedWithArgs
import com.miko.ghost.xposed.hook.hookConstructorsAfter
import java.lang.ref.WeakReference
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.Future
import android.database.ContentObserver
import android.os.SystemClock
import android.provider.Settings

object LockscreenClockGlass {

    private const val CLOCK_BINDER = "${SystemUiModule.PACKAGE}.keyguard.ui.binder.KeyguardClockViewBinder"
    private const val STYLE_SECTION = "${SystemUiModule.PACKAGE}.keyguard.ui.view.layout.sections.KeyguardClockStyleSection"
    private const val CLOCK_STYLE = "${SystemUiModule.PACKAGE}.clocks.ClockStyle"
    private const val CLOCK_EVENTS = "com.android.keyguard.ClockEventController"
    private const val TR_CLOCK_VIEW = "com.transsion.keyguard.clock.ui.KeyguardClockView"
    private const val USER_SWITCHED = "android.intent.action.USER_SWITCHED"
    private const val EXTRA_USER = "android.intent.extra.user_handle"
    private const val MAX_SCALE_RES = "config_wallpaperMaxScale"
    private const val DEFAULT_MAX_ZOOM = 1.1f
    private const val MAX_MASK_FAILURES = 3
    private val FACE_METHODS = listOf("getSmallClock", "getLargeClock")

    private val mainHandler = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private val faces = WeakHashMap<View, ClockFace>()
    private val customClocks = Collections.newSetFromMap(WeakHashMap<Any, Boolean>())
    private val found = ArrayList<View>()
    private val noted: MutableSet<String> = Collections.newSetFromMap(ConcurrentHashMap())

    private var manager: WallpaperManager? = null
    private var wallpaperUser: Int? = null
    private var userActive = false
    private var settings: ClockGlassSettings? = null
    private var requested: ClockWallpaperRequest? = null
    private var wallpaper: Bitmap? = null
    private var task: Future<*>? = null
    private var generation = 0
    private var trackedGeneration = 0

    @Volatile
    private var loggedNoWallpaper = false

    @Volatile
    private var loggedApplied = false

    @Volatile
    private var loggedRunning = false

    private val maxZoom by lazy {
        val system = Resources.getSystem()
        val id = system.getIdentifier(MAX_SCALE_RES, "dimen", "android")
        if (id == 0) DEFAULT_MAX_ZOOM else runCatching { system.getFloat(id) }.getOrNull()?.takeIf { it > 0f } ?: DEFAULT_MAX_ZOOM
    }

    fun install(): Int {
        var hooks = HookEnv.findClass(CLOCK_BINDER).hookAllAfter("addClockViews") { chain, _ ->
            chain.args.firstOrNull()?.let(::watchClock)
        }
        hooks += HookEnv.findClass(CLOCK_EVENTS).hookAllAfter("setClock") { chain, _ ->
            chain.args.firstOrNull()?.let(::watchClock)
        }
        hooks += HookEnv.findClass(STYLE_SECTION).hookAllAfter("addViews") { chain, _ ->
            val clock = chain.thisObject.field("clockStyleView") ?: return@hookAllAfter
            customClocks.add(clock)
            (clock.field("currentClockView") as? View)?.let(::watchCustom)
        }
        // XOS/HiOS draw the lockscreen clock with their own view instead of the AOSP clock faces, so
        // the stock binder hooks above never see it. Watch every instance the moment it is created.
        // The constructors are hooked explicitly: `hookAllAfter("<init>")` walks Class.declaredMethods, which
        // never lists constructors, so the previous hook installed 0 hooks and the clock was never watched.
        // onAttachedToWindow is a second entry point (a view that is already tracked is ignored by watch()).
        val trClock = HookEnv.findClass(TR_CLOCK_VIEW)
        hooks += trClock.hookConstructorsAfter { chain ->
            (chain.thisObject as? View)?.let(::watch)
        }
        hooks += trClock.hookAllAfter("onAttachedToWindow") { chain, _ ->
            (chain.thisObject as? View)?.let(::watch)
        }
        hooks += LockWallpaperTracker.install(::onWallpaperChanged)
        // The clock's own XOS blur (TimeTextView -> TranUnionRenderEffectProxy) is a different pipeline from our
        // render effect; it gets the Glass Layer clock radius instead of the 80f/240f constants.
        hooks += ClockUnionBlur.install()
        hooks += ClockGearSync.install()
        hooks += HookEnv.findClass(CLOCK_STYLE).hookAllAfter("updateClockView") { chain, _ ->
            val clock = chain.thisObject ?: return@hookAllAfter
            if (clock !in customClocks) return@hookAllAfter
            (clock.field("currentClockView") as? View)?.let(::watchCustom)
        }
        return hooks
    }

    fun refresh() {
        mainHandler.post {
            Guard.run(TAG_REFRESH, Unit) {
                val next = readSettings()
                val previous = settings
                settings = next
                if (previous != null && previous.blurPx != next.blurPx) resetWallpaper() else invalidateFaces()
                ClockUnionBlur.refresh()
                ClockDepthGuard.sync()
            }
        }
    }

    /**
     * Re-applies our render effect after XOS wrote its own on a clock view (`TimeTextView.initRenderEffect`). Only
     * the tracked faces are touched, and only while the clock glass is on: the forced apply is what makes the Glass
     * Layer glass win over the XOS union effect on the same view.
     */
    internal fun reapply() {
        if (!GlassConfig.lockscreenClockActive || glassFailed) return
        mainHandler.post {
            Guard.run(TAG_REFRESH, Unit) {
                faces.values.forEach { face -> face.applied = null }
                invalidateFaces()
            }
        }
    }

    /** True once any tracked clock face has given up on the glass mask; XOS blur is then kept as fallback. */
    internal val glassFailed: Boolean
        get() = faces.values.any { it.unsupported }

    /** Logs each distinct message once per process, so the log shows why apply() did or did not run. */
    private fun note(message: String) {
        if (noted.add(message)) HookEnv.log("LockscreenClockGlass: $message")
    }

    private fun onWallpaperChanged() {
        if (LockWallpaperTracker.generation != trackedGeneration) {
            trackedGeneration = LockWallpaperTracker.generation
            resetWallpaper()
        } else {
            invalidateFaces()
        }
    }

    internal fun attach(face: ClockFace, view: View) {
        Guard.run(TAG_ATTACH, Unit) {
            ensureServices(HostApplication.get() ?: return@run)
            if (face.observer?.isAlive == true) return@run
            face.observer = view.viewTreeObserver.also { it.addOnPreDrawListener(face) }
            note("preDraw listener attached on ${view.javaClass.simpleName}")
        }
    }

    internal fun detach(face: ClockFace, view: View) {
        Guard.run(TAG_DETACH, Unit) {
            face.observer?.takeIf { it.isAlive }?.removeOnPreDrawListener(face)
            face.observer = null
            face.clear(view)
            ClockCaptureBackdrop.forget(view)
        }
    }

    internal fun update(face: ClockFace) {
        Guard.run(TAG_UPDATE, Unit) { apply(face) }
    }

    private fun watchClock(clock: Any) {
        FACE_METHODS.forEach { method ->
            val face = clock.call(method) ?: return@forEach
            (face.call("getView") as? View)?.let(::watch)
            (face.call("getLayout")?.call("getViews") as? Iterable<*>)?.filterIsInstance<View>()?.forEach(::watch)
        }
    }

    private fun watchCustom(root: View) {
        found.clear()
        ClockViews.collect(root, found)
        found.forEach(::watch)
        found.clear()
    }

    private fun watch(view: View) {
        if (faces.containsKey(view)) return
        val face = ClockFace(view)
        faces[view] = face
        view.addOnAttachStateChangeListener(face)
        if (view.isAttachedToWindow) attach(face, view)
        HookEnv.log("LockscreenClockGlass: watch ${view.javaClass.simpleName} (faces=${faces.size})")
    }

    private fun ensureServices(context: Context) {
        if (manager != null) return
        wallpaperUser = context.call("getUserId") as? Int
        userActive = wallpaperUser != null && wallpaperUser == ActivityManager::class.java.callStatic("getCurrentUser") as? Int
        manager = WallpaperManager.getInstance(context).also { wallpapers ->
            wallpapers.addOnColorsChangedListener({ _, _ -> Guard.run(TAG_WALLPAPER, Unit) { resetWallpaper() } }, mainHandler)
        }
        Guard.run(TAG_DEPTH, Unit) { ClockDepthGuard.attach(context) }
        Guard.run(TAG_DEPTH, Unit) { ClockGearSync.attach(context) }
        context.registerReceiver(
            ClockUserReceiver { intent -> Guard.run(TAG_USER, Unit) { onUserSwitched(intent) } },
            IntentFilter(USER_SWITCHED),
            null,
            mainHandler,
            Context.RECEIVER_NOT_EXPORTED
        )
    }

    private fun onUserSwitched(intent: Intent) {
        userActive = wallpaperUser == intent.getIntExtra(EXTRA_USER, -1)
        resetWallpaper()
    }

    private fun apply(face: ClockFace) {
        val view = face.view.get() ?: return
        if (face.unsupported) {
            note("apply skipped, ${view.javaClass.simpleName} is marked unsupported")
            return
        }
        val current = settings ?: readSettings().also { settings = it }
        val display = view.display
        val blocked = when {
            !GlassConfig.lockscreenClockActive ->
                "clock glass off (module=${GlassConfig.enabled}, page=${GlassConfig.lockscreenClock}, " +
                    "glass=${ComposeLiquidGlass.isAvailable}, dozing=${DozeTracker.isDozing})"
            !userActive -> "wallpaper user is not the active user"
            display == null -> "view has no display"
            display.state != Display.STATE_ON -> "display state ${display.state}"
            display.displayId != Display.DEFAULT_DISPLAY -> "display id ${display.displayId}"
            !view.isShown -> "view not shown"
            view.width == 0 || view.height == 0 -> "view size ${view.width}x${view.height}"
            !view.isHardwareAccelerated -> "view not hardware accelerated"
            else -> null
        }
        if (blocked != null) {
            note("apply skipped, $blocked")
            // The display is on but the watched clock view is hidden: find out which view draws the digits.
            if (blocked == "view not shown") ClockProbe.dump(view, blocked)
            face.clear(view)
            return
        }
        if (!loggedRunning) {
            loggedRunning = true
            note("apply running on ${view.javaClass.simpleName}")
        }
        val root = view.rootView
        if (root.width <= 0 || root.height <= 0) {
            note("apply skipped, root size ${root.width}x${root.height}")
            return
        }
        requestWallpaper(ClockWallpaperRequest(root.width, root.height, current.blurPx, LockWallpaperTracker.generation))
        // A live wallpaper never reaches ImageWallpaper and ClockWallpaper.load() refuses it, so there is no bitmap to
        // sample. Fall back to a screen capture taken behind the SystemUI windows (ClockCaptureBackdrop).
        val still = wallpaper
        val fromCapture = still == null
        val image = still ?: ClockCaptureBackdrop.imageFor(view, current.blurPx)
        if (still != null) ClockCaptureBackdrop.forget(view)
        if (image == null) {
            if (!loggedNoWallpaper) {
                loggedNoWallpaper = true
                HookEnv.log(
                    "LockscreenClockGlass: no lock wallpaper bitmap yet " +
                        "(source=${LockWallpaperTracker.source != null}, capture=${ClockCaptureBackdrop.status})"
                )
            }
            face.clear(view)
            return
        }

        face.localToScreen.reset()
        view.transformMatrixToGlobal(face.localToScreen)
        if (!face.localToScreen.invert(face.screenToLocal)) return
        if (fromCapture) {
            if (!ClockCaptureBackdrop.map(face, root)) return
        } else {
            mapWallpaper(face, image, root.width.toFloat(), root.height.toFloat())
        }

        val density = view.resources.displayMetrics.density
        // While XOS animates the clock gear the glass has to follow every frame, whichever property the animation
        // changes (text size, font axes, scale), so the mask is rebuilt for the length of the animation.
        val signature = ClockViews.signature(view)
        val content = if (SystemClock.uptimeMillis() < ClockGearSync.animatingUntil) {
            "$signature#${ClockGearSync.nextFrame()}"
        } else {
            signature
        }
        val short = minOf(view.width, view.height).toFloat()
        val edge = ClockGlassShader.edge(short, density)
        val shadowSigma = ClockGlassShader.shadowSigma(current.shadow, density)
        val maskChanged = face.needsMask(view.width, view.height, edge, content, shadowSigma)
        if (!maskChanged && face.image === image && face.applied == current && face.sameMapping(face.wallpaperToView) &&
            face.appliedDensity == density && face.appliedWidth == view.width && face.appliedHeight == view.height
        ) {
            return
        }

        val backdrop = face.backdrop?.takeIf { face.image === image }
            ?: BitmapShader(image, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP).apply { filterMode = BitmapShader.FILTER_MODE_LINEAR }
        backdrop.setLocalMatrix(face.wallpaperToView)
        val mask = try {
            face.ensureMask(view, edge, content, shadowSigma)
        } catch (_: RuntimeException) {
            null
        }
        if (mask == null) {
            if (++face.failures >= MAX_MASK_FAILURES) {
                face.unsupported = true
                HookEnv.log("LockscreenClockGlass: ${view.javaClass.name} cannot be drawn into a mask, left stock")
                // Restore XOS union blur (and its stock radius) now that our glass cannot draw.
                ClockUnionBlur.refresh()
            }
            face.clear(view)
            return
        }
        face.failures = 0
        val firstApply = face.shader == null
        val shader = face.shader ?: RuntimeShader(ClockGlassShader.SOURCE)
        view.setRenderEffect(
            ClockGlassShader.effect(
                shader, backdrop, mask, short, density,
                current.refraction, current.reflection, current.rim, current.tint, current.saturation,
                current.shadow, view.width.toFloat(), view.height.toFloat()
            )
        )
        // The date and the weekday above the clock are drawn plain from now on (ClockUnionBlur.onDraw).
        if (firstApply) ClockUnionBlur.invalidateDates()
        if (!loggedApplied) {
            loggedApplied = true
            HookEnv.log("LockscreenClockGlass: glass applied on ${view.javaClass.name} (${if (fromCapture) "screen capture" else "wallpaper bitmap"})")
        }

        face.shader = shader
        face.backdrop = backdrop
        face.image = image
        face.applied = current
        face.appliedMatrix.set(face.wallpaperToView)
        face.appliedDensity = density
        face.appliedWidth = view.width
        face.appliedHeight = view.height
    }

    private fun mapWallpaper(face: ClockFace, image: Bitmap, screenWidth: Float, screenHeight: Float) {
        val placed = LockWallpaperTracker.placement
        if (placed != null && LockWallpaperTracker.source != null) {
            val centerX = screenWidth / 2f
            val centerY = screenHeight / 2f
            val zoom = LockWallpaperTracker.scale
            face.wallpaperSrc.set(0f, 0f, image.width.toFloat(), image.height.toFloat())
            face.wallpaperDst.set(
                centerX + (placed.left - centerX) * zoom,
                centerY + (placed.top - centerY) * zoom,
                centerX + (placed.right - centerX) * zoom,
                centerY + (placed.bottom - centerY) * zoom
            )
            face.wallpaperToScreen.setRectToRect(face.wallpaperSrc, face.wallpaperDst, Matrix.ScaleToFit.FILL)
            face.wallpaperToView.setConcat(face.screenToLocal, face.wallpaperToScreen)
            return
        }
        val scale = maxOf(screenWidth / image.width, screenHeight / image.height)
        val drawnWidth = image.width * scale
        val drawnHeight = image.height * scale
        val left = (screenWidth - drawnWidth) / 2f
        val top = (screenHeight - drawnHeight) / 2f
        val centerX = screenWidth / 2f
        val centerY = screenHeight / 2f
        val zoom = maxZoom
        face.wallpaperSrc.set(0f, 0f, image.width.toFloat(), image.height.toFloat())
        face.wallpaperDst.set(
            centerX + (left - centerX) * zoom,
            centerY + (top - centerY) * zoom,
            centerX + (left + drawnWidth - centerX) * zoom,
            centerY + (top + drawnHeight - centerY) * zoom
        )
        face.wallpaperToScreen.setRectToRect(face.wallpaperSrc, face.wallpaperDst, Matrix.ScaleToFit.FILL)
        face.wallpaperToView.setConcat(face.screenToLocal, face.wallpaperToScreen)
    }

    private fun requestWallpaper(request: ClockWallpaperRequest) {
        if (requested == request) return
        val wallpapers = manager ?: return
        resetWallpaper()
        requested = request
        val current = generation
        task = worker.submit {
            val image = Guard.run(TAG_LOAD, null) { ClockWallpaper.load(wallpapers, request) }
            mainHandler.post {
                Guard.run(TAG_WALLPAPER, Unit) {
                    if (generation != current) return@run
                    wallpaper = image
                    task = null
                    invalidateFaces()
                }
            }
        }
    }

    private fun resetWallpaper() {
        ClockCaptureBackdrop.reset()
        generation++
        task?.cancel(false)
        task = null
        requested = null
        wallpaper = null
        faces.forEach { (view, face) ->
            face.clear(view)
            view.invalidate()
        }
    }

    private fun invalidateFaces() {
        faces.keys.forEach(View::invalidate)
    }

    private fun readSettings(): ClockGlassSettings {
        val surface = GlassConfig.surface(PrefKeys.LOCKSCREEN_CLOCK)
        return ClockGlassSettings(
            blurPx = surface.blurRadiusPx,
            tint = GlassConfig.lockscreenClockTint,
            refraction = surface.style.refraction,
            reflection = surface.style.reflection,
            rim = surface.style.rim,
            saturation = GlassConfig.lockscreenClockSaturation,
            shadow = surface.style.shadow
        )
    }
}

private const val TAG_REFRESH = "LockscreenClockGlass.refresh"
private const val TAG_DEPTH = "LockscreenClockGlass.depth"
private const val TAG_ATTACH = "LockscreenClockGlass.attach"
private const val TAG_DETACH = "LockscreenClockGlass.detach"
private const val TAG_UPDATE = "LockscreenClockGlass.update"
private const val TAG_WALLPAPER = "LockscreenClockGlass.wallpaper"
private const val TAG_LOAD = "LockscreenClockGlass.load"
private const val TAG_USER = "LockscreenClockGlass.user"

/**
 * Keeps XOS in the "SystemUI draws the clock" state while the lockscreen clock glass is on.
 *
 * XOS has two clocks. With `depth_clock_show` = 1 the SystemUI KeyguardClockView is hidden (INVISIBLE) and the live
 * wallpaper draws the depth clock itself, as a texture in its native engine. The glass can only be applied to the
 * SystemUI clock, so it needs `depth_clock_show` = 0 and `key_affect_wallpaper_clock` = 1 (the wallpaper watches that
 * key and stops drawing its clock). The clock editor writes both settings again whenever the style or the size is
 * changed, which silently turned the glass off. This guard writes the two values back and remembers what the user
 * had, so turning the glass off restores it.
 */
internal object ClockDepthGuard {

    private const val DEPTH_KEY = "depth_clock_show"
    private const val AFFECT_KEY = "key_affect_wallpaper_clock"
    private const val FORCED_DEPTH = 0
    private const val FORCED_AFFECT = 1
    private const val PREFS = "glass_clock_depth"
    private const val UNSET = Int.MIN_VALUE
    private const val MAX_WRITES = 6
    private const val WINDOW_MS = 10_000L

    private val mainHandler = Handler(Looper.getMainLooper())
    private var context: Context? = null
    private var observing = false
    private var gaveUp = false
    private var windowStart = 0L
    private var writes = 0

    private val observer = object : ContentObserver(mainHandler) {
        override fun onChange(selfChange: Boolean) {
            Guard.run(TAG_GUARD, Unit) { sync() }
        }
    }

    fun attach(base: Context) {
        if (observing) return
        val app = base.applicationContext ?: base
        context = app
        observing = true
        val resolver = app.contentResolver
        resolver.registerContentObserver(Settings.Secure.getUriFor(DEPTH_KEY), false, observer)
        resolver.registerContentObserver(Settings.Secure.getUriFor(AFFECT_KEY), false, observer)
        sync()
    }

    /** Call when the module settings change and when one of the two XOS settings changes. */
    fun sync() {
        val app = context ?: return
        val resolver = app.contentResolver
        val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val wanted = GlassConfig.isActive && GlassConfig.lockscreenClock
        val depth = Settings.Secure.getInt(resolver, DEPTH_KEY, UNSET)
        val affect = Settings.Secure.getInt(resolver, AFFECT_KEY, UNSET)
        val saved = prefs.getBoolean("saved", false)

        if (wanted) {
            if (gaveUp || (depth == FORCED_DEPTH && affect == FORCED_AFFECT)) return
            // A value that is not ours was written by the user or by the clock editor: remember it for the restore.
            val edit = prefs.edit().putBoolean("saved", true)
            if (!saved || depth != FORCED_DEPTH) edit.putInt("depth", depth)
            if (!saved || affect != FORCED_AFFECT) edit.putInt("affect", affect)
            edit.apply()
            if (!allowWrite()) return
            try {
                if (depth != FORCED_DEPTH) Settings.Secure.putInt(resolver, DEPTH_KEY, FORCED_DEPTH)
                if (affect != FORCED_AFFECT) Settings.Secure.putInt(resolver, AFFECT_KEY, FORCED_AFFECT)
                HookEnv.log("ClockDepthGuard: $DEPTH_KEY $depth -> $FORCED_DEPTH, $AFFECT_KEY $affect -> $FORCED_AFFECT (glass clock needs the SystemUI clock)")
                ClockCaptureBackdrop.refreshSoon()
            } catch (t: Throwable) {
                gaveUp = true
                HookEnv.log("ClockDepthGuard: cannot write secure settings, $t")
            }
        } else if (saved) {
            // Only undo our own values; anything else was chosen by the user after the glass was turned off.
            try {
                if (depth == FORCED_DEPTH) {
                    Settings.Secure.putInt(resolver, DEPTH_KEY, prefs.getInt("depth", UNSET).let { if (it == UNSET) 0 else it })
                }
                if (affect == FORCED_AFFECT) {
                    Settings.Secure.putInt(resolver, AFFECT_KEY, prefs.getInt("affect", UNSET).let { if (it == UNSET) 0 else it })
                }
                HookEnv.log("ClockDepthGuard: clock glass off, restored $DEPTH_KEY and $AFFECT_KEY")
            } catch (t: Throwable) {
                HookEnv.log("ClockDepthGuard: cannot restore secure settings, $t")
            }
            prefs.edit().clear().apply()
            gaveUp = false
        }
    }

    // Something else may rewrite the settings every time we do. Stop instead of looping.
    private fun allowWrite(): Boolean {
        val now = SystemClock.uptimeMillis()
        if (now - windowStart > WINDOW_MS) {
            windowStart = now
            writes = 0
        }
        if (++writes > MAX_WRITES) {
            gaveUp = true
            HookEnv.log("ClockDepthGuard: the settings keep changing, stopped forcing them")
            return false
        }
        return true
    }
}

private const val TAG_GUARD = "ClockDepthGuard.sync"

/**
 * Keeps the SystemUI clock, the one the glass is drawn on, on the same gear as the original clock.
 *
 * The original (wallpaper) clock is sized by `Settings.Secure` `key_switch_gear_to_small`: "1" = normal (small)
 * clock, "0" = tall clock. SystemUI writes it when the notification count changes, and ioslock rewrites it so the
 * clock stays tall until the lockscreen is swiped up. The SystemUI clock has its own call for the same event,
 * `KeyguardClockInteractor.switchClockGear(ClockGear)`, which ioslock does not touch, so without this the glass
 * clock would shrink as soon as there is one notification.
 *
 * - With ioslock installed the setting is the truth: the gear of every switchClockGear call is replaced by the
 *   one the setting names, and a later change of the setting calls switchClockGear itself.
 * - Without ioslock nothing is replaced, the stock call is the truth; only a change of the setting is followed.
 *
 * XOS animates the change itself (an 800 ms animator in FontManager), so this adds no animation of its own.
 */
internal object ClockGearSync {

    private const val GEAR_KEY = "key_switch_gear_to_small"
    private const val INTERACTOR = "com.transsion.keyguard.clock.domain.interactor.KeyguardClockInteractor"
    private const val IOSLOCK = "com.miko.ioslock"
    private const val ANIMATION_MS = 900L
    private const val MAX_LOGS = 40

    private val mainHandler = Handler(Looper.getMainLooper())
    // Every KeyguardClockInteractor that was created or called. XOS can have more than one (a preview, another
    // display) and only one of them drives the clock on screen, so the gear is switched on all of them:
    // switchClockGear does nothing on an interactor that has no clock view.
    private val interactors = WeakHashMap<Any, Boolean>()

    // The arguments of the last real call on each interactor. The method on this firmware takes more than the gear
    // (the log said "expected 3, got 1"), so a call made from here repeats the other arguments of a real one.
    private val lastArgs = WeakHashMap<Any, Array<Any?>>()
    private var context: Context? = null
    private var observing = false
    private var calling = false
    private var lastGear: String? = null
    private var ioslockKnown = false
    private var ioslockInstalled = false
    private var logs = 0
    private var frame = 0

    @Volatile
    var animatingUntil = 0L

    private val observer = object : ContentObserver(mainHandler) {
        override fun onChange(selfChange: Boolean) {
            Guard.run(TAG_GEAR, Unit) { sync() }
        }
    }

    fun nextFrame(): Int = ++frame

    fun install(): Int {
        val type = HookEnv.findClass(INTERACTOR)
        // The interactor is captured when it is created, not only when XOS first calls switchClockGear. With ioslock
        // keeping the clock tall that first call may never come after a restart, and the setting observer would have
        // nothing to call when the lockscreen is swiped up.
        var hooks = type.hookConstructorsAfter { chain ->
            chain.thisObject?.let { remember(it) }
        }
        hooks += type.hookAll("switchClockGear") { chain ->
            val requested = chain.args.firstOrNull()
            chain.thisObject?.let { self ->
                remember(self)
                if (!calling) synchronized(interactors) { lastArgs[self] = chain.args.toList().toTypedArray() }
            }
            val wanted = if (!calling && following() && followsSetting()) gearFor(requested) else requested
            lastGear = (wanted as? Enum<*>)?.name
            animatingUntil = SystemClock.uptimeMillis() + ANIMATION_MS
            log("switchClockGear ${(requested as? Enum<*>)?.name} -> $lastGear (setting=${setting()}, own=$calling)")
            if (wanted == null || wanted === requested) chain.proceed() else chain.proceedWithArgs { it[0] = wanted }
        }
        return hooks
    }

    fun attach(base: Context) {
        if (observing) return
        val app = base.applicationContext ?: base
        context = app
        observing = true
        app.contentResolver.registerContentObserver(Settings.Secure.getUriFor(GEAR_KEY), false, observer)
    }

    /** The setting changed: bring the SystemUI clock to the gear it names. */
    fun sync() {
        if (!following() || calling) return
        val value = setting()
        val targets = synchronized(interactors) { interactors.keys.toList() }
        if (targets.isEmpty()) {
            log("setting=$value changed, no clock interactor captured yet")
            return
        }
        val name = nameFor(value)
        if (name == null) {
            log("setting=$value changed, not a gear value")
            return
        }
        if (name == lastGear) {
            log("setting=$value changed, clock is already on $name")
            return
        }
        var switched = 0
        calling = true
        try {
            targets.forEach { target ->
                try {
                    val real = synchronized(interactors) { lastArgs[target] }
                    val methods = target.javaClass.declaredMethods.filter {
                        it.name == "switchClockGear" && !it.isSynthetic && it.parameterTypes.firstOrNull()?.isEnum == true
                    }
                    val method = methods.firstOrNull { real != null && it.parameterTypes.size == real.size }
                        ?: methods.firstOrNull()
                    if (method == null) {
                        log("no switchClockGear(ClockGear, ...) on ${target.javaClass.name}")
                        return@forEach
                    }
                    method.isAccessible = true
                    val types = method.parameterTypes
                    val gear = types[0].enumConstants?.firstOrNull { (it as Enum<*>).name == name }
                    if (gear == null) {
                        log("no ClockGear named $name")
                        return@forEach
                    }
                    val args = arrayOfNulls<Any?>(types.size)
                    for (index in types.indices) {
                        args[index] = when {
                            index == 0 -> gear
                            real != null && index < real.size -> real[index]
                            else -> defaultFor(types[index])
                        }
                    }
                    method.invoke(target, *args)
                    switched++
                } catch (t: Throwable) {
                    log("switchClockGear failed on ${target.javaClass.name}@${System.identityHashCode(target)}: ${t.cause ?: t}")
                }
            }
        } finally {
            calling = false
        }
        lastGear = name
        animatingUntil = SystemClock.uptimeMillis() + ANIMATION_MS
        log("setting=$value changed, switchClockGear $name on $switched of ${targets.size} interactor(s)")
    }

    // A value for a parameter that no real call has been seen to fill.
    private fun defaultFor(type: Class<*>): Any? = when (type) {
        java.lang.Boolean.TYPE -> false
        java.lang.Integer.TYPE -> 0
        java.lang.Long.TYPE -> 0L
        java.lang.Float.TYPE -> 0f
        java.lang.Double.TYPE -> 0.0
        java.lang.Short.TYPE -> 0.toShort()
        java.lang.Byte.TYPE -> 0.toByte()
        java.lang.Character.TYPE -> 0.toChar()
        else -> null
    }

    private fun remember(target: Any) {
        synchronized(interactors) { interactors[target] = true }
    }

    private fun following(): Boolean = GlassConfig.isActive && GlassConfig.lockscreenClock

    private fun followsSetting(): Boolean {
        if (!ioslockKnown) {
            val app = context ?: HostApplication.get() ?: return false
            ioslockInstalled = try {
                app.packageManager.getPackageInfo(IOSLOCK, 0)
                true
            } catch (_: Throwable) {
                false
            }
            ioslockKnown = true
            log("ioslock installed=$ioslockInstalled")
        }
        return ioslockInstalled
    }

    private fun setting(): String? {
        val app = context ?: HostApplication.get() ?: return null
        return try {
            Settings.Secure.getString(app.contentResolver, GEAR_KEY)
        } catch (_: Throwable) {
            null
        }
    }

    private fun nameFor(value: String?): String? = when (value) {
        "1" -> "SMALL"
        "0" -> "LARGE"
        else -> null
    }

    private fun gearFor(requested: Any?): Any? {
        val name = nameFor(setting()) ?: return requested
        val type = requested?.javaClass?.let { if (it.isEnum) it else it.superclass } ?: return requested
        return type.enumConstants?.firstOrNull { (it as Enum<*>).name == name } ?: requested
    }

    private fun log(message: String) {
        if (logs >= MAX_LOGS) return
        logs++
        HookEnv.log("ClockGearSync: $message")
    }
}

private const val TAG_GEAR = "ClockGearSync.sync"
