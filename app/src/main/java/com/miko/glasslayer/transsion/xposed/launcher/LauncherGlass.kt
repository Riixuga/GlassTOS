package com.miko.glasslayer.transsion.xposed.launcher

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.view.View
import com.miko.glasslayer.transsion.data.source.PrefKeys
import com.miko.glasslayer.transsion.xposed.glass.BackdropCapture
import com.miko.glasslayer.transsion.xposed.glass.ComposeLiquidGlass
import com.miko.glasslayer.transsion.xposed.hook.Guard
import com.miko.glasslayer.transsion.xposed.hook.HookEnv
import com.miko.glasslayer.transsion.xposed.hook.call
import com.miko.glasslayer.transsion.xposed.hook.callStatic
import com.miko.glasslayer.transsion.xposed.hook.field
import com.miko.glasslayer.transsion.xposed.hook.findMethod
import com.miko.glasslayer.transsion.xposed.hook.intercept
import com.miko.glasslayer.transsion.xposed.systemui.GlassConfig
import com.miko.glasslayer.transsion.xposed.systemui.ViewGlassUnderlay
import io.github.libxposed.api.XposedInterface.Chain
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.min

// Glass for the parts of the launcher that live outside SystemUI.
//
// The XOS launcher paints its own backdrops inside the draw call of the view that owns them, so hiding a
// background drawable is not enough: the stock shape is painted on the same canvas afterwards and covers the
// glass again. The hook positions below come from the launcher-glass module that was written against this
// ROM by hand, and they work because the stock paint is skipped for the frame instead of being dimmed:
//
//  - Dock: TrHotseat.onDraw calls TrHotseatBackgroundHelper.drawRoundRect (two Paints), and the pill the user
//    actually sees is a second layer, mHotseatBgOverlay (a SmoothRoundWidgetLayout) added under the hotseat.
//    That overlay fills its whole canvas with getColor(mDefaultBgColor) inside its draw, so the glass is drawn
//    from the overlay's own draw hook and the stock draw is skipped for that frame.
//  - Folder icon: FolderIcon.drawBackground draws the PreviewBackground shape. The glass is drawn there and the
//    stock shape is skipped, so the folder tile shows blur instead of the flat preview background.
//  - TrUnionGaussianBlurHelper is asked to switch the launcher's own cross-window blur and render effect off for
//    those views, otherwise the stock blur sits behind the glass and reads as a grey panel.
object LauncherGlass {

    private const val DOCK_HELPER = "com.android.launcher3.TrHotseatBackgroundHelper"
    private const val HOTSEAT = "com.android.launcher3.TrHotseat"
    private const val FOLDER = "com.android.launcher3.folder.Folder"
    private const val FOLDER_ICON = "com.android.launcher3.folder.FolderIcon"
    private const val FOLDER_ICON_XOS = "com.android.launcher3.folder.TrFolderIcon"
    private const val OVERLAY_LAYOUT = "com.transsion.launcher3.widgets.view.SmoothRoundWidgetLayout"
    private const val BLUR_HELPER = "com.transsion.launcher3.gaussian.TrUnionGaussianBlurHelper"
    private const val SURFACE = PrefKeys.NOTIFICATIONS
    private const val CORNER_DP = 26f

    private val logged = Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())
    private val overlayOwners = Collections.newSetFromMap(WeakHashMap<View, Boolean>())
    private val overlayViews = Collections.newSetFromMap(WeakHashMap<View, Boolean>())
    private val stockBlurOff = Collections.newSetFromMap(WeakHashMap<View, Boolean>())
    private val cornerCache = WeakHashMap<View, Float>()
    private val tileRect = Rect()
    private val fallbackFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val fallbackRim = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val fallbackRect = RectF()

    fun install(): Int = installOverlay() + installHotseat() + installDock() + installFolderIcon() +
        installUnionBlur() + installFolder()

    // The dock pill surface. Its draw paints the stock fill first, so the glass is drawn here and the stock
    // frame is skipped entirely; the overlay only holds that fill, the icons are drawn by the hotseat.
    private fun installOverlay(): Int {
        val type = HookEnv.findClass(OVERLAY_LAYOUT) ?: return 0
        val draw = type.findMethod("draw") { it.parameterTypes.size == 1 } ?: return 0
        return if (draw.intercept { overlayDraw(it) } != null) 1 else 0
    }

    private fun overlayDraw(chain: Chain): Any? {
        val view = chain.thisObject as? View ?: return chain.proceed()
        // View.draw is inherited, so this hook also runs for every other view in the process.
        if (!view.javaClass.name.contains("SmoothRoundWidgetLayout")) return chain.proceed()
        val canvas = chain.args.firstOrNull() as? Canvas ?: return chain.proceed()
        if (!GlassConfig.glassAvailable || !(view in overlayViews || underHotseat(view))) return chain.proceed()
        val width = view.width
        val height = view.height
        if (width < 8 || height < 8) return chain.proceed()
        val rect = RectF(0f, 0f, width.toFloat(), height.toFloat())
        val radius = cornerRadius(view, rect)
        val drawn = drawGlass(view, canvas, rect, radius, TAG_DOCK)
        if (!drawn) {
            drawFallback(view, canvas, rect, radius)
            note("dock: live backdrop unavailable, dark fallback drawn")
            return null
        }
        disableStockBlur(view)
        note("dock: glass drawn on the hotseat overlay")
        // The stock fill is the only thing this view paints; skipping the frame leaves the glass visible.
        return null
    }

    private fun underHotseat(view: View): Boolean {
        var parent = view.parent
        var depth = 0
        while (parent is View && depth < 4) {
            val name = parent.javaClass.name
            if (name.contains("Hotseat")) return true
            parent = parent.parent
            depth++
        }
        return false
    }

    // The overlay is created lazily by the hotseat, so it is only watched once a hotseat has drawn. Its type is
    // enough for the draw hook above; this only reports which dock path the build uses and keeps the helper from
    // painting the pill a second time underneath the glass.
    private fun installHotseat(): Int {
        val hotseat = HookEnv.findClass(HOTSEAT) ?: return 0
        val draw = hotseat.findMethod("onDraw") ?: return 0
        return if (draw.intercept { chain ->
                val result = chain.proceed()
                val view = chain.thisObject as? View
                // onDraw may resolve to View.onDraw, so only hotseat views are inspected.
                if (view != null && view.javaClass.name.contains("Hotseat")) Guard.run(TAG_OVERLAY, Unit) {
                    val overlay = view.field("mHotseatBgOverlay") as? View
                    if (overlay != null) {
                        overlayOwners.add(view)
                        // The overlay sits under the hotseat in z-order but is not its child, so it is
                        // remembered here and matched by identity in overlayDraw.
                        overlayViews.add(overlay)
                    }
                    note(
                        "dock: supports=${view.field("mIsSuportBackground")} " +
                            "smoothRound=${view.field("mIsSmoothRoundBGSupport")} " +
                            "overlay=${overlay?.javaClass?.name ?: "none"}"
                    )
                }
                result
            } != null) 1 else 0
    }

    // Fallback for builds without the overlay: the helper paints the pill with two Paints, so both are cleared
    // for the call and the glass is drawn over the helper's own rect.
    private fun installDock(): Int {
        val helper = HookEnv.findClass(DOCK_HELPER) ?: return 0
        val draw = helper.findMethod("drawRoundRect") ?: return 0
        return if (draw.intercept { chain -> dock(chain) } != null) 1 else 0
    }

    private fun dock(chain: Chain): Any? {
        val helper = chain.thisObject
        val canvas = chain.args.getOrNull(0) as? Canvas
        val hotseat = helper.field("hotSeat") as? View
        val rect = helper.field("rectF") as? RectF
        val fill = helper.field("fillPaint") as? Paint
        val border = helper.field("borderPaint") as? Paint
        if (canvas == null || hotseat == null || rect == null || rect.isEmpty || !GlassConfig.glassAvailable) {
            return chain.proceed()
        }
        val fillColor = fill?.color
        val borderColor = border?.color
        fill?.color = Color.TRANSPARENT
        border?.color = Color.TRANSPARENT
        try {
            if (hotseat in overlayOwners) {
                // The overlay above this canvas draws the pill with the glass, so nothing is painted here.
                return chain.proceed()
            }
            val result = chain.proceed()
            val half = min(rect.width(), rect.height()) / 2f
            val radius = ((helper.call("getThirdRadius") as? Int)?.toFloat() ?: half)
                .takeIf { it > 0f }
                ?.coerceAtMost(half)
                ?: half
            val drawn = drawGlass(hotseat, canvas, rect, radius, TAG_DOCK)
            note(if (drawn) "dock: glass drawn" else "dock: waiting for the backdrop")
            return result
        } finally {
            if (fill != null && fillColor != null) fill.color = fillColor
            if (border != null && borderColor != null) border.color = borderColor
        }
    }

    // FolderIcon.drawBackground is where the folder tile paints its shape. Drawing the glass first and skipping
    // the stock shape is what makes the tile show the blur instead of the flat preview background.
    private fun installFolderIcon(): Int {
        val type = HookEnv.findClass(FOLDER_ICON, FOLDER_ICON_XOS) ?: return 0
        val draw = type.findMethod("drawBackground") { it.parameterTypes.size == 1 } ?: return 0
        return if (draw.intercept { folderIconDraw(it) } != null) 1 else 0
    }

    private fun folderIconDraw(chain: Chain): Any? {
        val view = chain.thisObject as? View ?: return chain.proceed()
        val canvas = chain.args.firstOrNull() as? Canvas ?: return chain.proceed()
        if (!GlassConfig.glassAvailable) return chain.proceed()
        val rect = tileBounds(view) ?: return chain.proceed()
        val radius = cornerRadius(view, rect)
        val drawn = drawGlass(view, canvas, rect, radius, TAG_FOLDER)
        if (!drawn) {
            drawFallback(view, canvas, rect, radius)
            note("folder: live backdrop unavailable, dark fallback drawn")
            return null
        }
        disableStockBlur(view)
        note("folder: glass drawn on the folder tile")
        return null
    }

    // The preview background knows the tile it paints; fall back to the whole view when it does not.
    private fun tileBounds(view: View): RectF? {
        val width = view.width
        val height = view.height
        if (width < 4 || height < 4) return null
        tileRect.set(0, 0, width, height)
        val background = view.field("mBackground")
        if (background != null) {
            try {
                tileRect.setEmpty()
                background.javaClass.findMethod("getBounds")?.invoke(background, tileRect)
            } catch (_: Throwable) {
                tileRect.setEmpty()
            }
            if (tileRect.width() < 4 || tileRect.height() < 4) tileRect.set(0, 0, width, height)
        }
        return RectF(tileRect)
    }

    // XOS's own union blur is a RenderEffect behind the folder icon and the dock; it is not drawn by the view,
    // so it has to be switched off explicitly for the views the glass replaces.
    private fun disableStockBlur(view: View) {
        if (!stockBlurOff.add(view)) return
        Guard.run(TAG_BLUR, Unit) {
            val helper = HookEnv.findClass(BLUR_HELPER) ?: return@run
            helper.callStatic("disableCrossWindowBlur", view)
            helper.callStatic("disableUnionBlur", view)
            helper.callStatic("clearUnionRenderEffect", view)
            note("dock: stock blur switched off")
        }
    }

    private fun installUnionBlur(): Int {
        val type = HookEnv.findClass(FOLDER_ICON_XOS) ?: return 0
        val union = type.findMethod("isUnionEnable") ?: return 0
        return if (union.intercept { chain ->
                val view = chain.thisObject as? View
                if (view != null && view in stockBlurOff) {
                    note("folder: stock union effect disabled")
                    false
                } else {
                    chain.proceed()
                }
            } != null
        ) 1 else 0
    }

    private fun installFolder(): Int {
        val attached = try {
            View::class.java.getDeclaredMethod("onAttachedToWindow").apply { isAccessible = true }
        } catch (_: Throwable) {
            null
        } ?: return 0
        return if (attached.intercept { chain ->
                val view = chain.thisObject as? View
                if (view != null && view.javaClass.name == FOLDER) attachFolder(view)
                chain.proceed()
            } != null
        ) 1 else 0
    }

    private fun attachFolder(view: View) {
        Guard.run(TAG_FOLDER, Unit) {
            val panel = view.field("mBackground") as? View
            listOfNotNull(view, panel).forEach { target ->
                if (ViewGlassUnderlay.isAttached(target)) return@forEach
                ViewGlassUnderlay.attach(
                    target,
                    SURFACE,
                    { GlassConfig.glassAvailable },
                    { GlassConfig.notificationTint },
                    openEdges = false,
                    tintInGlass = true
                )
                note("folder: glass attached on ${target.javaClass.name}")
            }
        }
    }

    // Used while no live backdrop is available. The launcher process is not allowed to capture the screen (only
    // SystemUI is), so the stock fill is replaced by a dark translucent card with a thin rim. It is not blurred,
    // but it reads as glass instead of the stock light fill. Once a real backdrop arrives, drawGlass takes over.
    private fun drawFallback(view: View, canvas: Canvas, rect: RectF, radius: Float) {
        val density = view.resources.displayMetrics.density
        fallbackFill.color = Color.argb(FALLBACK_FILL_ALPHA, 0, 0, 0)
        canvas.drawRoundRect(rect, radius, radius, fallbackFill)
        fallbackRim.color = Color.argb(FALLBACK_RIM_ALPHA, 255, 255, 255)
        fallbackRim.strokeWidth = density
        val inset = density / 2f
        fallbackRect.set(rect.left + inset, rect.top + inset, rect.right - inset, rect.bottom - inset)
        val rimRadius = (radius - inset).coerceAtLeast(0f)
        canvas.drawRoundRect(fallbackRect, rimRadius, rimRadius, fallbackRim)
    }

    private fun drawGlass(view: View, canvas: Canvas, rect: RectF, radius: Float, key: String): Boolean {
        val drawn = Guard.run("$key.draw", false) {
            val surface = GlassConfig.surface(SURFACE)
            ComposeLiquidGlass.drawView(
                view,
                canvas,
                rect.left,
                rect.top,
                rect.width(),
                rect.height(),
                FloatArray(4) { radius },
                surface.blurRadiusPx,
                Color.TRANSPARENT,
                surface.style,
                key = key.hashCode()
            )
        }
        if (!drawn) {
            note(
                "$key: no glass yet (capture available=${BackdropCapture.isAvailable}, " +
                    "attached=${view.isAttachedToWindow}, glassAvailable=${GlassConfig.glassAvailable})"
            )
        }
        return drawn
    }

    // SmoothRoundWidgetLayout keeps its radius in mCornerRadius; the folder tile has no such field, so the
    // density based default is used there.
    private fun cornerRadius(view: View, rect: RectF): Float {
        val half = min(rect.width(), rect.height()) * 0.5f
        cornerCache[view]?.let { if (it in 0f..half) return it }
        val stock = (view.field("mCornerRadius") as? Number)?.toFloat() ?: 0f
        val radius = if (stock > 0f) min(stock, half) else min(CORNER_DP * view.resources.displayMetrics.density, half)
        if (radius > 0f) cornerCache[view] = radius
        return radius
    }

    private fun note(message: String) {
        if (logged.add(message)) HookEnv.log("LauncherGlass $message")
    }

    private const val TAG_DOCK = "LauncherGlass.dock"
    private const val TAG_FOLDER = "LauncherGlass.folder"
    private const val TAG_OVERLAY = "LauncherGlass.hotseat"
    private const val TAG_BLUR = "LauncherGlass.blur"
    private const val FALLBACK_FILL_ALPHA = 120
    private const val FALLBACK_RIM_ALPHA = 50
}
