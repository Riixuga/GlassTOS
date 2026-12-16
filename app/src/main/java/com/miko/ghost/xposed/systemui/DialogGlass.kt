package com.miko.ghost.xposed.systemui

import android.app.Dialog
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Paint
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.WindowManager
import com.miko.ghost.data.source.PrefKeys
import com.miko.ghost.xposed.glass.ComposeLiquidGlass
import com.miko.ghost.xposed.hook.Guard
import com.miko.ghost.xposed.hook.HookEnv
import com.miko.ghost.xposed.hook.field
import com.miko.ghost.xposed.hook.hookAllAfter
import com.miko.ghost.xposed.hook.hookAllBefore
import com.miko.ghost.xposed.hook.setField
import kotlin.math.roundToInt
import java.util.Collections
import java.util.WeakHashMap

object DialogGlass {

    private const val SYSTEM_UI_DIALOG = "${SystemUiModule.PACKAGE}.statusbar.phone.SystemUIDialog"
    private const val POWER_MENU_PACKAGE = "${SystemUiModule.PACKAGE}.globalactions."
    private const val ANCHOR_DIALOG = "com.transsion.systemui.common.animator.AnchorDialog"
    private const val ANCHOR_BACKGROUND_VIEW = "com.transsion.systemui.common.animator.AnchorBackgroundView"
    private const val PANEL_LAYER = 0.97f
    private const val OPAQUE = 255
    private const val BASE_SLIDER = "com.google.android.material.slider.BaseSlider"
    private const val INACTIVE_TRACK = "trackColorInactive"
    private const val INACTIVE_PAINT = "inactiveTrackPaint"
    private const val TRACK_THICKNESS = "trackThickness"
    private const val THICK_TRACK_DP = 24f

    private val views = Collections.newSetFromMap(WeakHashMap<View, Boolean>())
    private val watchedRoots = Collections.newSetFromMap(WeakHashMap<View, Boolean>())
    private val sliders = WeakHashMap<View, DialogSliderState>()
    // Dialog roots opened from the shade (quick tiles dialogs). Their glass follows the Tiles page.
    private val tileDialogs = Collections.newSetFromMap(WeakHashMap<View, Boolean>())
    private val loggedClasses = Collections.newSetFromMap(java.util.concurrent.ConcurrentHashMap<String, Boolean>())

    fun install(): Int {
        var hooks = HookEnv.findClass(SYSTEM_UI_DIALOG).hookAllAfter("onStart") { chain, _ ->
            val dialog = chain.thisObject as? Dialog ?: return@hookAllAfter
            if (dialog.javaClass.name.startsWith(POWER_MENU_PACKAGE) || VolumePanelGlass.owns(dialog)) return@hookAllAfter
            val root = dialog.window?.decorView ?: return@hookAllAfter
            Guard.run("DialogGlass.start", Unit) {
                stripWindowDim(dialog)
                // A dialog over the dimmed shade must not get the shade (and its scrim) as its glass backdrop: that made
                // the dialog as dark as the shade background. The flag is set again on every start because the same
                // dialog instance can later be shown over something else.
                // AnchorDialog is the XOS dialog a quick tile grows into (media output, Wi-Fi, mobile data). It is
                // always a tile dialog, even if the shade scrim has not reported its dim yet or the Dialogs page
                // is off: its card glass is drawn by TranssionGlassOverlay from the Tiles page.
                val tileDialog = isAnchorDialog(dialog)
                val overShade = tileDialog || (GlassConfig.dialogsActive && ShadeGlass.isDimmingShade())
                ComposeLiquidGlass.setOverShade(root, overShade)
                if (overShade) tileDialogs.add(root) else tileDialogs.remove(root)
                logWindow(dialog)
                watch(root)
                wrapTree(root, root)
            }
        }
        hooks += HookEnv.findClass(BASE_SLIDER).hookAllBefore("onDraw") { chain ->
            val view = chain.thisObject as? View ?: return@hookAllBefore
            val state = sliders[view] ?: return@hookAllBefore
            Guard.run("DialogGlass.slider", Unit) { applySlider(view, state) }
        }
        return hooks
    }

    // A dialog window darkens everything behind it by itself (the XOS quick tiles dialogs set their own dimAmount in
    // setContentView). Behind a quick tiles dialog that is the shade with its glass, so the glass background went
    // dark from nowhere. Dialog dimming belongs to the Quick tiles dim slider, which is already part of the dialog
    // glass, so the window dim is removed before the window is added (Dialog.show runs onStart first).
    private fun stripWindowDim(dialog: Dialog) {
        if (!GlassConfig.dialogsActive) return
        val window = dialog.window ?: return
        val params = window.attributes
        if (params.flags and WindowManager.LayoutParams.FLAG_DIM_BEHIND == 0 && params.dimAmount <= 0f) return
        window.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
        window.setDimAmount(0f)
    }

    // One line per dialog class: the window type and the dim it ended up with, to tell a dim of the dialog window itself
    // from the shade scrim when a dialog is still darker than it should be.
    private fun logWindow(dialog: Dialog) {
        if (!loggedClasses.add(dialog.javaClass.name)) return
        val params = dialog.window?.attributes ?: return
        val dimmed = params.flags and WindowManager.LayoutParams.FLAG_DIM_BEHIND != 0
        HookEnv.log(
            "DialogGlass: ${dialog.javaClass.name} type=${params.type} dimBehind=$dimmed dimAmount=${params.dimAmount} " +
                "overShade=${ShadeGlass.isDimmingShade()}"
        )
    }

    private fun applySlider(view: View, state: DialogSliderState) {
        val current = view.field(INACTIVE_TRACK) as? ColorStateList ?: return
        if (current !== state.applied) state.stock = current
        val stock = state.stock ?: return
        val target = if (GlassConfig.dialogsActive) {
            val alpha = (Color.alpha(stock.defaultColor) * GlassConfig.dialogButtonTint).roundToInt().coerceIn(0, OPAQUE)
            state.applied?.takeIf { current === it && Color.alpha(it.defaultColor) == alpha } ?: stock.withAlpha(alpha)
        } else {
            stock
        }
        if (target !== current) view.setField(INACTIVE_TRACK, target)
        state.applied = target.takeIf { it !== stock }
        (view.field(INACTIVE_PAINT) as? Paint)?.color = target.getColorForState(view.drawableState, target.defaultColor)
    }

    private fun trackSlider(view: View) {
        if (sliders.containsKey(view) || HookEnv.findClass(BASE_SLIDER)?.isInstance(view) != true) return
        val thickness = (view.field(TRACK_THICKNESS) as? Number)?.toFloat() ?: return
        if (thickness <= THICK_TRACK_DP * view.resources.displayMetrics.density) return
        sliders[view] = DialogSliderState()
        view.invalidate()
    }

    private fun watch(root: View) {
        if (!watchedRoots.add(root)) return
        root.viewTreeObserver.addOnGlobalLayoutListener(
            ViewTreeObserver.OnGlobalLayoutListener {
                Guard.run("DialogGlass.layout", Unit) { wrapTree(root, root) }
            }
        )
    }

    private fun coversAncestor(view: View, root: View): Boolean {
        var parent = view.parent
        while (parent is View) {
            if (parent in views) {
                val glassWidth = SolidShapes.of(parent.background)?.bounds?.width()?.takeIf { it > 0 } ?: parent.width
                return glassWidth > 0 && view.width >= glassWidth * PANEL_LAYER
            }
            if (parent === root) return false
            parent = parent.parent
        }
        return false
    }

    // Blur, refraction, reflection, rim, shadow and dim of a quick tiles dialog come from the Tiles page, like the tile
    // it grew out of. Any other dialog keeps the Dialogs page. Resolved on every draw, so it follows the page live.
    private fun surfaceKeyOf(root: View): String = if (root in tileDialogs) PrefKeys.TILES else PrefKeys.DIALOGS

    private fun panelTint(root: View): Float = if (root in tileDialogs) GlassConfig.tileTint else GlassConfig.dialogTint

    // The white tint the tiles use (TranssionGlassOverlay.tintFor). A tile dialog card takes the same tint in the glass
    // shader instead of scaling its dark stock background, which made the dialog as dark as the shade background.
    private fun tileGlassTint(): Int {
        val alpha = (GlassConfig.tileTint * OPAQUE).toInt().coerceIn(0, OPAQUE)
        return Color.argb(alpha, OPAQUE, OPAQUE, OPAQUE)
    }

    private fun isDialogCard(view: View): Boolean = view.javaClass.name == ANCHOR_BACKGROUND_VIEW

    private fun isAnchorDialog(dialog: Dialog): Boolean {
        var type: Class<*>? = dialog.javaClass
        while (type != null && type != Dialog::class.java) {
            if (type.name == ANCHOR_DIALOG) return true
            type = type.superclass
        }
        return false
    }

    private fun wrapTree(view: View, root: View) {
        trackSlider(view)
        val taken = ButtonGlass.owns(view)
        if (view.width > 0 && view !in views && (taken || !ViewGlassUnderlay.isAttached(view)) && SolidShapes.of(view.background) != null) run {
            if (taken) {
                ButtonGlass.release(view)
                ViewGlassUnderlay.detach(view)
            }
            views.add(view)
            val panel = view === root
            val group = view is ViewGroup
            val card = panel || isDialogCard(view)
            val accent = !card && AccentColors.isAccent(view)
            if (!panel && group && !accent && coversAncestor(view, root)) {
                ViewGlassUnderlay.attach(view, PrefKeys.DIALOGS, { GlassConfig.dialogsActive }, { 0f }, glass = false)
                ViewGlassUnderlay.setSurfaceKeyOf(view) { surfaceKeyOf(root) }
                return@run
            }
            val tileTint = if (root in tileDialogs && (card || (group && !accent))) ({ tileGlassTint() }) else null
            ViewGlassUnderlay.attach(
                view,
                PrefKeys.DIALOGS,
                { GlassConfig.dialogsActive },
                {
                    when {
                        card -> panelTint(root)
                        accent -> if (group) GlassConfig.dialogActiveTint else GlassConfig.dialogAccentTint
                        group -> panelTint(root)
                        else -> GlassConfig.dialogButtonTint
                    }
                },
                rimOnTop = !panel,
                tintColor = tileTint
            )
            ViewGlassUnderlay.setSurfaceKeyOf(view) { surfaceKeyOf(root) }
        }
        if (view is ViewGroup) {
            for (index in 0 until view.childCount) wrapTree(view.getChildAt(index), root)
        }
    }
}
