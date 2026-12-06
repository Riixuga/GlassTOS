package com.miko.glasslayer.transsion.xposed.systemui

import android.annotation.SuppressLint
import android.content.res.ColorStateList
import android.content.res.Resources
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.core.graphics.ColorUtils
import com.miko.glasslayer.transsion.data.source.PrefKeys
import com.miko.glasslayer.transsion.xposed.glass.ComposeLiquidGlass
import com.miko.glasslayer.transsion.xposed.hook.Guard
import com.miko.glasslayer.transsion.xposed.hook.HookEnv
import com.miko.glasslayer.transsion.xposed.hook.HostApplication
import com.miko.glasslayer.transsion.xposed.hook.call
import com.miko.glasslayer.transsion.xposed.hook.extra
import com.miko.glasslayer.transsion.xposed.hook.field
import com.miko.glasslayer.transsion.xposed.hook.hookAllAfter
import com.miko.glasslayer.transsion.xposed.hook.hookAllBefore
import com.miko.glasslayer.transsion.xposed.hook.hookMatching
import com.miko.glasslayer.transsion.xposed.hook.hookMatchingAfter
import com.miko.glasslayer.transsion.xposed.hook.setExtra
import com.miko.glasslayer.transsion.xposed.hook.setField
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.WeakHashMap
import kotlin.math.abs
import kotlin.math.roundToInt

@SuppressLint("DiscouragedApi")
object NotificationGlass {

    private const val BACKGROUND_VIEW = "${SystemUiModule.PACKAGE}.statusbar.notification.row.NotificationBackgroundView"
    private const val TRANSSION_BACKGROUND_VIEW = "${SystemUiModule.PACKAGE}.statusbar.notification.row.TrNotificationBackgroundView"
    // NotificationHeaderView lives in android.widget on the platform. The old android.view name never matched a
    // class, so the group header / expanded notification prompt kept the opaque fill updateHeaderForExpansion sets.
    private const val HEADER_VIEW = "android.widget.NotificationHeaderView"
    private const val HEADER_VIEW_LEGACY = "android.view.NotificationHeaderView"
    private const val EXPAND_BUTTON = "com.android.internal.widget.NotificationExpandButton"
    private const val ROW_SEARCH_DEPTH = 6
    private const val ROW_CLASS_SUFFIX = "ExpandableNotificationRow"
    private const val COLOR_LAYER_ID = "notification_background_color_layer"
    private const val NOTIFICATION_GLASS_FIELD = "glassLayerNotificationGlass"
    private const val NOTIFICATION_COLOR_FIELD = "glassLayerNotificationColor"
    private const val HEADER_ALPHA_FIELD = "glassLayerHeaderAlpha"
    private const val HIDE_STOCK_GLASS_FIELD = "glassLayerHideStockGlass"
    private const val STOCK_GLASS_FIELD = "glassLayerStockGlass"
    private const val CORNER_RADIUS_DIMEN = "notification_corner_radius"
    private const val DEFAULT_CORNER_DP = 28f
    private val FOOTER_VIEW_CLASSES = arrayOf(
        "${SystemUiModule.PACKAGE}.statusbar.notification.footer.ui.view.FooterView",
        "${SystemUiModule.PACKAGE}.statusbar.notification.row.FooterView"
    )
    private val FOOTER_BUTTON_FIELDS = listOf("mClearAllButton", "mHistoryButton", "mSettingsButton")

    private val footerViews = Collections.newSetFromMap(WeakHashMap<Any, Boolean>())
    private val backgroundViews = Collections.newSetFromMap(WeakHashMap<View, Boolean>())
    private val headsUpTextColors = WeakHashMap<TextView, ColorStateList>()
    private val rowColors = WeakHashMap<View, Int>()
    private val drawingBackground = ThreadLocal<View?>()
    private val noBackground = ColorDrawable(Color.TRANSPARENT)
    private val loggedEvents = Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())
    private val mainHandler = Handler(Looper.getMainLooper())
    private var colorLayerId: Int? = null
    private var cachedCornerRadius = -1f

    fun install(): Int {
        var hooks = 0
        hooks += hookBackgroundDraw(HookEnv.findClass(BACKGROUND_VIEW))
        hooks += hookBackgroundDraw(HookEnv.findClass(TRANSSION_BACKGROUND_VIEW))
        DozeTracker.addListener(::redrawRows)

        // A group header gets an opaque fill from NotificationChildrenContainer.updateHeaderForExpansion, and that
        // fill is what still read as a dark bar above a stack. The glass is drawn there instead, so the fill is
        // hidden for this frame and its alpha is put back when the notifications page is off.
        hooks += hookHeaderDraw(HookEnv.findClass(HEADER_VIEW))
        hooks += hookHeaderDraw(HookEnv.findClass(HEADER_VIEW_LEGACY))

        hooks += HookEnv.findClass(EXPAND_BUTTON).hookAllAfter("updateColors") { chain, _ ->
            val pill = chain.thisObject.field("mPillDrawable") as? Drawable ?: return@hookAllAfter
            // The expand pill sits on the notification row, so it follows the page that row is on (a lockscreen
            // row keeps its glass while the keyguard is up).
            val row = (chain.thisObject as? View)?.let { rowOf(it) }
            val active = row?.let { rowActive(it.call("isPinned") == true, it.field("mOnKeyguard") == true) }
                ?: GlassConfig.notificationsActive
            pill.alpha = if (active) {
                (255 * GlassConfig.notificationTint).roundToInt().coerceIn(0, 255)
            } else {
                255
            }
        }

        hooks += HookEnv.findClass(*FOOTER_VIEW_CLASSES).hookMatchingAfter(Regex("updateColors.*")) { chain, _ ->
            footerViews.add(chain.thisObject)
            applyFooterGlass(chain.thisObject)
        }
        return hooks
    }

    private fun hookHeaderDraw(type: Class<*>?): Int = type.hookAllBefore("onDraw") { chain ->
        val header = chain.thisObject
        val background = header.field("mBackground") as? Drawable ?: return@hookAllBefore
        val stockAlpha = header.extra(HEADER_ALPHA_FIELD) as? Int

        if (headerActive(header as View)) {
            if (stockAlpha == null) header.setExtra(HEADER_ALPHA_FIELD, background.alpha)
            if (background.alpha != 0) background.alpha = 0
            val canvas = chain.args.firstOrNull() as? Canvas
            if (canvas != null) drawGroupHeaderGlass(header as View, canvas)
        } else if (stockAlpha != null) {
            background.alpha = stockAlpha
            header.setExtra(HEADER_ALPHA_FIELD, null)
        }
    }

    // XOS ships TrNotificationBackgroundView, which overrides onDraw. Hooking only the AOSP base class
    // would miss it unless the override calls super, so both classes are hooked and a per-thread guard
    // makes sure glass is drawn once even when the override does call super.
    private fun hookBackgroundDraw(type: Class<*>?): Int = type.hookMatching(Regex.fromLiteral("onDraw")) { chain ->
        val view = chain.thisObject as? View
        if (view == null || drawingBackground.get() === view) return@hookMatching chain.proceed()
        note("onDraw reached on ${view.javaClass.simpleName}")
        drawingBackground.set(view)
        view.setExtra(HIDE_STOCK_GLASS_FIELD, null)
        try {
            val canvas = chain.args.firstOrNull() as? Canvas
            if (canvas != null) {
                backgroundViews.add(view)
                drawNotificationGlass(view, canvas)
            }
            if (view.extra(HIDE_STOCK_GLASS_FIELD) == true) hideStockGlass(view)
            chain.proceed()
        } finally {
            view.setExtra(HIDE_STOCK_GLASS_FIELD, null)
            drawingBackground.set(null)
        }
    }

    // XOS draws TrNotificationBackgroundView's own LiquidGlassShadow (glassDrawable) from the view draw, which can
    // run after our onDraw and cover the glass. It is taken out for as long as the page is on (not only for one
    // frame) and put back when that page is switched off, so the draw order no longer matters.
    private fun hideStockGlass(view: View) {
        if (view.extra(STOCK_GLASS_FIELD) != null) return
        val stock = view.field("glassDrawable") ?: view.field("mGlassDrawable") ?: return
        view.setExtra(STOCK_GLASS_FIELD, stock)
        view.setField("glassDrawable", null)
        if (view.field("mGlassDrawable") != null) view.setField("mGlassDrawable", null)
        note("XOS glassDrawable hidden while Glass Layer draws")
    }

    private fun restoreStockGlass(view: View) {
        val stock = view.extra(STOCK_GLASS_FIELD) as? Any ?: return
        if (view.field("glassDrawable") == null) view.setField("glassDrawable", stock)
        view.setExtra(STOCK_GLASS_FIELD, null)
    }

    private fun pageActive(view: View): Boolean {
        val row = view.parent as? View ?: return false
        return rowActive(row.call("isPinned") == true, row.field("mOnKeyguard") == true)
    }

    // A notification row on the keyguard belongs to the lockscreen page, not to the shade page. Since the cover
    // (BlurFocus) suspends the shade page while the keyguard is up, gating a lockscreen row on
    // notificationsActive switched the lockscreen notifications - and their expand pill - off completely. Each row
    // follows the page it is actually on instead.
    private fun rowActive(pinned: Boolean, onKeyguard: Boolean): Boolean = when {
        pinned -> GlassConfig.headsUpActive
        onKeyguard -> GlassConfig.lockscreenNotificationsActive
        else -> GlassConfig.notificationsActive
    }

    private fun headerActive(header: View): Boolean {
        val row = rowOf(header) ?: return GlassConfig.notificationsActive
        return rowActive(row.call("isPinned") == true, row.field("mOnKeyguard") == true)
    }

    // The ExpandableNotificationRow a view belongs to (its parent chain), if any.
    private fun rowOf(view: View): View? {
        var row: View? = view.parent as? View
        var depth = 0
        while (row != null && depth < ROW_SEARCH_DEPTH && !row.javaClass.name.endsWith(ROW_CLASS_SUFFIX)) {
            row = row.parent as? View
            depth++
        }
        return row?.takeIf { it.javaClass.name.endsWith(ROW_CLASS_SUFFIX) }
    }

    // Diagnostics for XOS bring-up: each distinct event is logged once, so the hook report / LSPosed log
    // shows whether the draw hook is reached and, if glass is skipped, exactly why.
    private fun note(event: String) {
        if (loggedEvents.add(event)) HookEnv.log("NotificationGlass: $event")
    }

    fun refresh() {
        refreshFooterGlass()
        redrawRows()
    }

    private fun redrawRows() {
        mainHandler.post {
            backgroundViews.toList().forEach {
                if (!pageActive(it)) restoreStockGlass(it)
                if (it.isAttachedToWindow) it.invalidate()
            }
        }
    }

    private fun rowSurface(pinned: Boolean, onKeyguard: Boolean): String = when {
        pinned -> PrefKeys.HEADS_UP
        onKeyguard -> PrefKeys.LOCKSCREEN_NOTIFICATIONS
        else -> PrefKeys.NOTIFICATIONS
    }

    private fun drawNotificationGlass(view: View, canvas: Canvas) {
        val background = view.field("mBackground") as? Drawable ?: noBackground.also {
            note("mBackground is null on ${view.javaClass.simpleName}, using stand-in (XOS draws via glassDrawable)")
        }
        val drawableAlpha = (view.field("mDrawableAlpha") as? Number)?.toInt() ?: 255
        val row = view.parent as? View
        if (row?.call("isSummaryWithChildren") == true) noteGroupClasses(row)

        val pinned = row?.call("isPinned") == true
        val onKeyguard = row?.field("mOnKeyguard") == true
        val surfaceKey = rowSurface(pinned, onKeyguard)
        val tintLevel = when (surfaceKey) {
            PrefKeys.HEADS_UP -> GlassConfig.headsUpTint
            PrefKeys.LOCKSCREEN_NOTIFICATIONS -> GlassConfig.lockscreenNotificationTint
            else -> GlassConfig.notificationTint
        }
        val surface = GlassConfig.surface(surfaceKey)
        val actualWidth = (view.field("mActualWidth") as? Int)?.takeIf { it >= 0 }?.coerceAtMost(view.width) ?: view.width
        val expandedGroup = row?.call("isSummaryWithChildren") == true &&
                (row.field("mShowNoBackground") as? Boolean ?: (row.call("isGroupExpanded") == true))
        val stockHidden = drawableAlpha == 0 || actualWidth == 0
        // A lockscreen row follows the lockscreen page: notificationsActive is suspended by the cover while the
        // keyguard is up (BlurFocus), so requiring it here switched every lockscreen row off.
        val enabled = rowActive(pinned, onKeyguard) &&
                view.field("mExpandAnimationRunning") != true
        val active = enabled && !stockHidden && !expandedGroup

        val colorLayer = background.notificationColorLayer() as? GradientDrawable

        if (enabled && expandedGroup) {
            row?.let { rowColors.remove(it) }
            if (background.alpha != 0) background.alpha = 0
            view.setExtra(NOTIFICATION_GLASS_FIELD, true)
            // The summary row of a group keeps XOS's own dark glass behind the stack. Flag it so the draw hook
            // drops that glass for this frame; the children draw their own glass cards.
            view.setExtra(HIDE_STOCK_GLASS_FIELD, true)
            applyHeadsUpTextColor(row, false)
            return
        }

        if (!active) {
            note(
                "skip: inactive on $surfaceKey (enabled=$enabled, stockHidden=$stockHidden, " +
                    "expandedGroup=$expandedGroup, module=${GlassConfig.isActive}, " +
                    "notifications=${GlassConfig.notifications}, headsUp=${GlassConfig.headsUp}, " +
                    "keyguard=${GlassConfig.lockscreenNotifications}, onKeyguard=$onKeyguard)"
            )
            recordRowColor(row, view, if (stockHidden) 0 else drawableAlpha, 1f)
            restoreStock(view, background, colorLayer, drawableAlpha)
            applyHeadsUpTextColor(row, false)
            return
        }

        recordRowColor(row, view, drawableAlpha, tintLevel)
        val actualHeight = view.field("mActualHeight") as? Int ?: run {
            note("skip: mActualHeight missing")
            return
        }
        val clipTop = view.field("mClipTopAmount") as? Int ?: 0
        val clipBottom = view.field("mClipBottomAmount") as? Int ?: 0
        if (clipTop + clipBottom >= actualHeight) {
            note("skip: clipped away (clip=${clipTop + clipBottom}, height=$actualHeight)")
            return
        }

        // The glass keeps the full card height even when the row is clipped: the canvas clip below already cuts
        // the row, so shrinking the shape only traded a real rounded corner for a square one.
        val bottom = actualHeight

        // XOS (TrNotificationBackgroundView) keeps mCornerRadii at zero and rounds through its own drawable,
        // so the radius is recovered from the drawable or the row before falling back to the platform value.
        val radii = cornerRadii(view, row, background, bottom) ?: run {
            note("skip: no corner radii")
            return
        }

        val left = if (view.layoutDirection == View.LAYOUT_DIRECTION_RTL) view.width - actualWidth else 0
        val right = left + actualWidth

        val saveCount = canvas.save()
        val drawn = try {
            Guard.run("NotificationGlass.notification_glass", false) {
                canvas.clipRect(left, clipTop, right, actualHeight - clipBottom)
                // The tint belongs inside the glass shader: painting it as an opaque path on top washed the
                // blur out completely on light notification surfaces, which is what made those rows look flat.
                // It carries the row colour where there is one. Rows without a colour layer (system
                // notifications such as the flashlight or the recorder, stacked and expanded rows) only get a very
                // light wash: the old black tint level read as a thick dark card.
                // Only a row that carries its own colour layer gets that colour. On XOS rows without one
                // (flashlight/recorder, system notifications) mNormalColor is a grey fill, which read as a thick tint.
                val layerColor = colorLayer?.color?.defaultColor
                val tintColor = if (layerColor != null && layerColor != Color.TRANSPARENT) {
                    rowTint(view) ?: layerColor
                } else {
                    null
                }
                val tint = if (tintColor == null) {
                    Color.argb(NOTIFICATION_DIM_ALPHA, 0, 0, 0)
                } else {
                    withOpacity(tintColor, tintLevel * drawableAlpha / 255f * blackTintFactor(tintColor))
                }
                ComposeLiquidGlass.drawView(
                    view,
                    canvas,
                    left.toFloat(),
                    0f,
                    actualWidth.toFloat(),
                    bottom.toFloat(),
                    radii,
                    surface.blurRadiusPx,
                    darkenNotificationTint(tint),
                    surface.style,
                    openSmallEdges = true
                )
            }
        } finally {
            canvas.restoreToCount(saveCount)
        }

        if (!drawn) {
            // No backdrop frame at all yet (capture idle). The stock fill is restored so the row stays readable; a
            // per-root miss is already covered by the last-frame fallback in ComposeLiquidGlass.frameFor.
            note("skip: ComposeLiquidGlass.drawView returned false on $surfaceKey")
            recordRowColor(row, view, drawableAlpha, 1f)
            restoreStock(view, background, colorLayer, drawableAlpha)
            return
        }

        if (colorLayer != null) {
            if (view.extra(NOTIFICATION_COLOR_FIELD) == null) {
                view.setExtra(NOTIFICATION_COLOR_FIELD, colorLayer.color)
            }
            if (colorLayer.color?.defaultColor != Color.TRANSPARENT) colorLayer.setColor(Color.TRANSPARENT)
        }
        // The whole stock fill, not only the colour layer, is hidden: keeping the other layers at the drawable
        // alpha left a dark card under the glass, which is the thick tint on system notifications.
        if (background.alpha != 0) background.alpha = 0
        view.setExtra(NOTIFICATION_GLASS_FIELD, true)
        view.setExtra(HIDE_STOCK_GLASS_FIELD, true)
        applyHeadsUpTextColor(row, true)
        note("glass drawn on $surfaceKey")
    }

    private fun applyHeadsUpTextColor(row: View?, active: Boolean) {
        if (row == null || row.call("isPinned") != true) return
        fun walk(view: View) {
            if (view is TextView) {
                if (active) {
                    if (!headsUpTextColors.containsKey(view)) headsUpTextColors[view] = view.textColors
                    view.setTextColor(Color.WHITE)
                } else {
                    headsUpTextColors.remove(view)?.let { view.setTextColor(it) }
                }
            } else if (view is ViewGroup) {
                for (index in 0 until view.childCount) view.getChildAt(index)?.let(::walk)
            }
        }
        walk(row)
    }

    private fun restoreStock(view: View, background: Drawable, colorLayer: GradientDrawable?, drawableAlpha: Int) {
        if (!pageActive(view)) restoreStockGlass(view)
        if (view.extra(NOTIFICATION_GLASS_FIELD) != true) return
        (view.extra(NOTIFICATION_COLOR_FIELD) as? ColorStateList)?.let { colorLayer?.color = it }
        view.setExtra(NOTIFICATION_COLOR_FIELD, null)
        background.alpha = drawableAlpha
        view.setExtra(NOTIFICATION_GLASS_FIELD, false)
    }

    fun colorBehind(view: View): Int {
        var current = view.parent
        while (current is View) {
            rowColors[current]?.let { return it }
            current = current.parent
        }
        return Color.TRANSPARENT
    }

    private fun rowTint(view: View): Int? =
        (view.field("mTintColor") as? Int)?.takeIf { it != 0 } ?: view.field("mNormalColor") as? Int

    // XOS rounds its own background and leaves mCornerRadii unset, so the glass has to recover the radius
    // from the background drawable (or the row) before falling back to the platform notification radius.
    private fun cornerRadii(
        view: View,
        row: View?,
        background: Drawable?,
        height: Int
    ): FloatArray? {
        if (height <= 0) return null
        val stock = view.field("mCornerRadii") as? FloatArray
        val radii = when {
            stock != null && stock.size >= 8 && stock.any { it > 0.5f } -> stock.copyOf(8)
            else -> drawableRadii(background) ?: rowRadii(row) ?: FloatArray(8) { defaultCornerRadius(view.resources) }
        }
        val limit = height / 2f
        for (index in radii.indices) radii[index] = radii[index].coerceIn(0f, limit)
        if (joinsRowBelow(row)) {
            for (index in 4 until 8) radii[index] = 0f
        }
        return radii
    }

    // XOS keeps mBottomIsRounded at its default value, so the platform flag cannot tell whether a row ends
    // a card; trusting it squared the bottom of every notification. The layout is used instead: when the next
    // visible row in the same container starts exactly where this one ends, both rows form one card and the
    // shared edge stays square, while separate cards keep their rounded bottom corners.
    private fun joinsRowBelow(row: View?): Boolean {
        val parent = row?.parent as? ViewGroup ?: return false
        val edge = row.bottom
        if (edge <= row.top) return false
        for (index in 0 until parent.childCount) {
            val child = parent.getChildAt(index)
            if (child === row || child.visibility != View.VISIBLE || child.height <= 0) continue
            if (abs(child.top - edge) <= 2) return true
        }
        return false
    }

    private fun drawableRadii(background: Drawable?): FloatArray? {
        val shape = SolidShapes.of(background) ?: return null
        val radii = shape.cornerRadii
        if (radii != null && radii.size >= 8) return radii.copyOf(8)
        return shape.cornerRadius.takeIf { it > 0f }?.let { radius -> FloatArray(8) { radius } }
    }

    private fun rowRadii(row: View?): FloatArray? {
        val radii = (row?.field("mBackgroundNormal") as? View)?.field("mCornerRadii") as? FloatArray
        if (radii == null || radii.size < 8 || radii.none { it > 0.5f }) return null
        return radii.copyOf(8)
    }

    private fun defaultCornerRadius(resources: Resources): Float {
        if (cachedCornerRadius > 0f) return cachedCornerRadius
        val id = resources.getIdentifier(CORNER_RADIUS_DIMEN, "dimen", SystemUiModule.PACKAGE)
            .takeIf { it != 0 }
            ?: resources.getIdentifier(CORNER_RADIUS_DIMEN, "dimen", "android")
        val resolved = if (id != 0) {
            try {
                resources.getDimension(id)
            } catch (_: Throwable) {
                0f
            }
        } else {
            0f
        }
        cachedCornerRadius = if (resolved > 0f) resolved else DEFAULT_CORNER_DP * resources.displayMetrics.density
        return cachedCornerRadius
    }

    private fun recordRowColor(row: View?, view: View, drawableAlpha: Int, opacity: Float) {
        row ?: return
        val color = rowTint(view)
        if (color == null || drawableAlpha == 0) {
            rowColors.remove(row)
        } else {
            rowColors[row] = withOpacity(color, opacity * drawableAlpha / 255f)
        }
    }

    private fun drawGroupHeaderGlass(header: View, canvas: Canvas) {
        if (header.width <= 0 || header.height <= 0) return

        var row: View? = header.parent as? View
        var depth = 0
        while (row != null && depth < ROW_SEARCH_DEPTH && !row.javaClass.name.endsWith(ROW_CLASS_SUFFIX)) {
            row = row.parent as? View
            depth++
        }
        if (row == null || !row.javaClass.name.endsWith(ROW_CLASS_SUFFIX)) return
        if (row.field("mOnKeyguard") == true && !GlassConfig.lockscreenNotificationsActive) return
        if (row.call("isPinned") == true && !GlassConfig.headsUpActive) return
        val surface = GlassConfig.surface(rowSurface(row.call("isPinned") == true, row.field("mOnKeyguard") == true))

        val background = (row.field("mBackgroundNormal") as? View)?.field("mBackground") as? Drawable
        val radii = cornerRadii(row, row, background, header.height)
            ?: FloatArray(8) { defaultCornerRadius(row.resources) }
        for (index in 4 until 8) radii[index] = 0f

        Guard.run("NotificationGlass.group_header_glass", Unit) {
            ComposeLiquidGlass.drawView(
                header,
                canvas,
                0f,
                0f,
                header.width.toFloat(),
                header.height.toFloat(),
                radii,
                surface.blurRadiusPx,
                Color.TRANSPARENT,
                surface.style
            )
        }
    }

    private fun Drawable.notificationColorLayer(): Drawable? {
        val layers = this as? LayerDrawable ?: return null
        if (colorLayerId == null) {
            colorLayerId = HostApplication.get()?.resources?.getIdentifier(COLOR_LAYER_ID, "id", SystemUiModule.PACKAGE)
        }
        val id = colorLayerId ?: 0
        if (id != 0) layers.findDrawableByLayerId(id)?.let { return it }
        return if (layers.numberOfLayers > 1) layers.getDrawable(0) else null
    }

    private fun withOpacity(color: Int, opacity: Float): Int =
        ColorUtils.setAlphaComponent(color, (255 * opacity).roundToInt().coerceIn(0, 255))

    private fun refreshFooterGlass() {
        mainHandler.post {
            footerViews.toList().forEach { applyFooterGlass(it) }
        }
    }

    private fun applyFooterGlass(footerView: Any) {
        FOOTER_BUTTON_FIELDS.forEach { field ->
            val button = footerView.field(field) as? View ?: return@forEach
            ViewGlassUnderlay.attach(
                button,
                PrefKeys.NOTIFICATIONS,
                { GlassConfig.notificationsActive },
                { GlassConfig.notificationFooterTint }
            )
        }
    }

    // Darkens the notification glass a little, so white text on a light card stays readable. The colour keeps its own
    // alpha and only its RGB is scaled. Without a row colour, a black tint at NOTIFICATION_DIM_ALPHA is used.
    private fun darkenNotificationTint(tint: Int?): Int {
        if (tint == null || Color.alpha(tint) == 0) return Color.argb(NOTIFICATION_DIM_ALPHA, 0, 0, 0)
        val keep = 1f - NOTIFICATION_DIM_STRENGTH
        return Color.argb(
            Color.alpha(tint),
            (Color.red(tint) * keep).toInt(),
            (Color.green(tint) * keep).toInt(),
            (Color.blue(tint) * keep).toInt()
        )
    }

    // Tuning: higher NOTIFICATION_DIM_STRENGTH (0..1) and NOTIFICATION_DIM_ALPHA (0..255) make the cards darker.
    private const val NOTIFICATION_DIM_ALPHA = 24
    private const val NOTIFICATION_DIM_STRENGTH = 0.12f

    // XOS draws the group container and the "Silent" section with classes the AOSP names do not cover. The class
    // names are logged once per view class here, so the next hook can be pointed at the real views instead of guessing.
    private fun noteGroupClasses(row: View) {
        val container = row.field("mChildrenContainer") as? View
        note("group container: ${container?.javaClass?.name ?: "none"}, background: ${container?.background?.javaClass?.name ?: "none"}")
        if (container is ViewGroup) {
            for (index in 0 until container.childCount) {
                val child = container.getChildAt(index) as? View ?: continue
                val background = child.field("mBackgroundNormal") as? View
                note(
                    "group child $index: ${child.javaClass.simpleName}, background view: " +
                        "${background?.javaClass?.simpleName ?: "none"}, drawable: " +
                        "${(background?.field("mBackground") as? Drawable)?.javaClass?.simpleName ?: "none"}"
                )
            }
        }
    }

    // Near-black stock tints (flashlight, screen recording) are kept at BLACK_TINT_OPACITY so they do not stack
    // with the glass. Lighter tints are unchanged.
    private const val BLACK_TINT_OPACITY = 0.3f

    private fun blackTintFactor(color: Int): Float {
        val luminance = (0.299 * Color.red(color) + 0.587 * Color.green(color) + 0.114 * Color.blue(color)) / 255.0
        return if (luminance < 0.2) BLACK_TINT_OPACITY else 1f
    }
}
