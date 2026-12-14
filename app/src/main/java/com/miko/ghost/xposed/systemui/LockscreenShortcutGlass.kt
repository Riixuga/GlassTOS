package com.miko.ghost.xposed.systemui

import android.graphics.Canvas
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.view.View
import androidx.core.graphics.ColorUtils
import com.miko.ghost.data.source.PrefKeys
import com.miko.ghost.xposed.compose.ComposeModifiers
import com.miko.ghost.xposed.compose.ComposeToolkit
import com.miko.ghost.xposed.glass.ComposeLiquidGlass
import com.miko.ghost.xposed.hook.Guard
import com.miko.ghost.xposed.hook.HookEnv
import com.miko.ghost.xposed.hook.call
import com.miko.ghost.xposed.hook.field
import com.miko.ghost.xposed.hook.hookAll
import com.miko.ghost.xposed.hook.hookAllAfter
import com.miko.ghost.xposed.hook.hookMatching
import com.miko.ghost.xposed.hook.proceedWithArgs
import com.miko.ghost.xposed.hook.setField
import java.lang.reflect.Method
import java.util.Collections
import java.util.WeakHashMap
import kotlin.math.roundToInt

object LockscreenShortcutGlass {

    private const val BINDER = "${SystemUiModule.PACKAGE}.keyguard.ui.binder.KeyguardQuickAffordanceViewBinder"
    private const val SHORTCUT_PROVIDER = "${SystemUiModule.PACKAGE}.keyguard.ui.composable.elements.ShortcutElementProvider"
    private const val EXPANDABLE_CONTROLLER_KT = "com.android.compose.animation.ExpandableControllerKt"
    private const val EXPANDABLE_KT = "com.android.compose.animation.ExpandableKt"
    private const val BACKGROUND_KT = "androidx.compose.foundation.BackgroundKt"

    // XOS draws the flashlight / camera shortcuts itself: TrLaunchableImageView paints a flat circle with mCirclePaint
    // (colour mCircleColor, radius mCircleRadius around mCenterX / mCenterY) in onDraw. It has no background drawable,
    // so the view underlay below finds nothing to put glass under.
    private const val XOS_SHORTCUT = "com.transsion.keyguard.quickaffordance.TrLaunchableImageView"
    private const val MIN_RADIUS_PX = 8f
    private const val RADII = 8
    private const val OPAQUE = 255

    private class XosShortcutColor {
        var stock = 0
        var applied = 0
        var has = false
    }

    private val xosShortcuts = WeakHashMap<View, XosShortcutColor>()

    private val shortcutViews = Collections.newSetFromMap(WeakHashMap<View, Boolean>())
    private val shortcutControllers = Collections.newSetFromMap(WeakHashMap<Any, Boolean>())
    private val recomposeScopes = Collections.newSetFromMap(WeakHashMap<Any, Boolean>())
    private val drawNodes = Collections.newSetFromMap(WeakHashMap<Any, Boolean>())
    private val modifierToOriginal = WeakHashMap<Any, Any>()
    private val mainHandler = Handler(Looper.getMainLooper())

    private var shortcutDepth = 0

    fun install(): Int {
        var hooks = 0
        hooks += HookEnv.findClass(BINDER).hookAllAfter("bind") { chain, _ ->
            val view = chain.args.firstOrNull() as? View ?: return@hookAllAfter
            shortcutViews.add(view)
            applyShortcutGlass(view)
        }

        hooks += HookEnv.findClass(SHORTCUT_PROVIDER).hookMatching(Regex("KeyguardShortcut")) { chain ->
            captureRecomposeScope(chain.executable as Method, chain.args)
            shortcutDepth++
            try {
                chain.proceed()
            } finally {
                shortcutDepth--
            }
        }

        hooks += HookEnv.findClass(EXPANDABLE_CONTROLLER_KT).hookMatching(Regex("rememberExpandableController.*")) { chain ->
            if (shortcutDepth <= 0) return@hookMatching chain.proceed()
            val result = chain.proceedWithArgs { args -> applyShortcutColor(chain.executable as Method, args) }
            result?.let { shortcutControllers.add(it) }
            result
        }

        hooks += HookEnv.findClass(EXPANDABLE_KT).hookMatching(Regex("Expandable(-.*)?")) { chain ->
            val isShortcut = shortcutDepth > 0 || chain.args.any { it != null && it in shortcutControllers }
            if (!isShortcut) return@hookMatching chain.proceed()
            chain.proceedWithArgs { args -> applyShortcutColor(chain.executable as Method, args) }
        }

        hooks += HookEnv.findClass(BACKGROUND_KT).hookMatching(Regex("background-.*")) { chain ->
            val args = chain.args
            val circle = ComposeToolkit.circleShape
            if (!GlassConfig.lockscreenShortcutsEnabled || circle == null || args.size < 3 ||
                args[2] !== circle || args[1] !is Long
            ) {
                return@hookMatching chain.proceed()
            }
            if (shortcutDepth <= 0 && !calledFromShortcut()) return@hookMatching chain.proceed()
            chain.proceedWithArgs { values ->
                values[1] = tinted(values[1] as Long)
                values[0]?.let { receiver -> applyComposeGlass(receiver, circle)?.let { values[0] = it } }
            }
        }

        hooks += installXosShortcut()

        DozeTracker.addListener(::refresh)
        return hooks
    }

    fun refresh() {
        mainHandler.post {
            xosShortcuts.keys.toList().forEach { it.invalidate() }
            shortcutViews.toList().forEach { applyShortcutGlass(it) }
            recomposeScopes.toList().forEach { it.call("invalidateForResult", null) }
            drawNodes.toList().forEach { node -> Guard.run(REDRAW_TAG, Unit) { ComposeToolkit.invalidateDraw(node) } }
        }
    }

    private fun installXosShortcut(): Int = HookEnv.findClass(XOS_SHORTCUT).hookAll("onDraw") { chain ->
        val view = chain.thisObject as? View
        val canvas = chain.args.firstOrNull() as? Canvas
        if (view != null && canvas != null) Guard.run("LockscreenShortcutGlass.xos", Unit) { prepareXosShortcut(view, canvas) }
        chain.proceed()
    }

    // Runs before the stock onDraw. The glass circle is drawn first, then the stock circle goes on top of it with its
    // colour scaled by the shortcut tint (the same rule the view underlay applies to a background: stock alpha x tint),
    // and the icon goes on top of that. While the glass has no backdrop frame yet the stock colour is left alone, so
    // the button never disappears.
    private fun prepareXosShortcut(view: View, canvas: Canvas) {
        val state = xosShortcuts.getOrPut(view) { XosShortcutColor() }
        val current = view.field(CIRCLE_COLOR) as? Int ?: return
        // XOS rewrites the colour on theme changes; a value we did not write is the new stock colour.
        if (!state.has || current != state.applied) state.stock = current
        state.has = true
        if (!GlassConfig.lockscreenShortcutsActive) {
            if (state.applied != state.stock) view.setField(CIRCLE_COLOR, state.stock)
            state.applied = state.stock
            return
        }
        val radius = (view.field("mCircleRadius") as? Float ?: 0f)
            .coerceIn(0f, view.field("mMaxCircleRadius") as? Float ?: Float.MAX_VALUE)
        val centerX = (view.field("mCenterX") as? Int)?.toFloat() ?: (view.width / 2f)
        val centerY = (view.field("mCenterY") as? Int)?.toFloat() ?: (view.height / 2f)
        val surface = GlassConfig.surface(PrefKeys.LOCKSCREEN_SHORTCUTS)
        val drawn = radius >= MIN_RADIUS_PX && ComposeLiquidGlass.drawView(
            view,
            canvas,
            centerX - radius,
            centerY - radius,
            radius * 2f,
            radius * 2f,
            FloatArray(RADII) { radius },
            surface.blurRadiusPx,
            Color.TRANSPARENT,
            surface.style
        )
        val colour = if (drawn) scaledAlpha(state.stock, GlassConfig.lockscreenShortcutTint) else state.stock
        if (colour != current) view.setField(CIRCLE_COLOR, colour)
        state.applied = colour
    }

    private fun scaledAlpha(color: Int, fraction: Float): Int {
        val alpha = (Color.alpha(color) * fraction).roundToInt().coerceIn(0, OPAQUE)
        return ColorUtils.setAlphaComponent(color, alpha)
    }

    private fun captureRecomposeScope(method: Method, args: List<Any?>) {
        val composerIndex = method.parameterTypes.indexOfFirst { it.name == ComposeToolkit.COMPOSER_CLASS }
        args.getOrNull(composerIndex)?.call("getRecomposeScope")?.let { recomposeScopes.add(it) }
    }

    private fun calledFromShortcut(): Boolean =
        Thread.currentThread().stackTrace.any { it.className.startsWith(SHORTCUT_PROVIDER) }

    private fun tinted(color: Long): Long {
        val argb = ComposeToolkit.toArgb(color) ?: return color
        if (Color.alpha(argb) == 0) return color
        val alpha = (255 * GlassConfig.lockscreenShortcutTint).roundToInt().coerceIn(0, 255)
        return ComposeToolkit.colorOf(ColorUtils.setAlphaComponent(argb, alpha))
    }

    private fun applyShortcutColor(method: Method, args: Array<Any?>) {
        if (method.parameterTypes.firstOrNull() != Long::class.javaPrimitiveType) return
        if (!GlassConfig.lockscreenShortcutsEnabled) return
        val color = args[0] as? Long ?: return
        args[0] = tinted(color)
    }

    private fun applyComposeGlass(receiver: Any, shape: Any): Any? {
        val original = modifierToOriginal[receiver] ?: receiver
        val drawer = ComposeModifiers.proxy("LockscreenShortcutGlass.draw") { drawScope -> drawComposeGlass(drawScope, shape) }
            ?: return null
        return ComposeModifiers.drawBehind(original, drawer)?.also { modifierToOriginal[it] = original }
    }

    private fun drawComposeGlass(drawScope: Any, shape: Any) {
        drawScope.field(DRAW_NODE)?.let { drawNodes.add(it) }
        if (!GlassConfig.lockscreenShortcutsActive) return
        val surface = GlassConfig.surface(PrefKeys.LOCKSCREEN_SHORTCUTS)
        Guard.run("LockscreenShortcutGlass.compose_glass", Unit) {
            ComposeLiquidGlass.draw(drawScope, shape, surface.blurRadiusPx, Color.TRANSPARENT, surface.style)
        }
    }

    private fun applyShortcutGlass(view: View) {
        ViewGlassUnderlay.attach(
            view,
            PrefKeys.LOCKSCREEN_SHORTCUTS,
            { GlassConfig.lockscreenShortcutsActive },
            { GlassConfig.lockscreenShortcutTint }
        )
    }
}

private const val DRAW_NODE = "drawNode"
private const val CIRCLE_COLOR = "mCircleColor"
private const val REDRAW_TAG = "LockscreenShortcutGlass.redraw"
