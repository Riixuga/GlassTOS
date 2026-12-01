package com.miko.glasslayer.transsion.xposed.systemui

import android.content.Context
import android.content.res.Configuration
import android.content.res.Resources
import android.graphics.BlendMode
import android.graphics.Color
import android.view.View
import com.miko.glasslayer.transsion.xposed.hook.HookEnv
import com.miko.glasslayer.transsion.xposed.hook.hookAll
import com.miko.glasslayer.transsion.xposed.hook.proceedWithArgs
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap

/**
 * XOS (Transsion) shade tweaks:
 *  - Blur: the panel blur, union (GPU) blur and RenderScript blur are scaled by the "Background blur" slider only
 *    (1.0 = stock XOS). The NotificationShade window blur is scaled by [ShadeGlass] with the same slider, so no path is
 *    reduced twice any more (it used to be cut by 0.4 here and by the slider again, i.e. 0.16 of stock at the default).
 *  - Mirror scale off: the screen no longer shrinks when the blur appears while the shade opens.
 *  - Grey tints off (dark theme): panel blend shader and panel tint colour removed, union tint colours made transparent.
 *
 * Union blend argument order (read from DepthUtil.updateEffectBlurColor / enableDynamicBlendColor in TranSystemUI):
 *  - enableBlendColorDark/Light(mode1, color1, mode2, color2, mode3, color3)  -> colours at 1, 3, 5
 *  - enableDynamicBlendColorDark/Light(mode1, start1, end1, mode2, start2, end2, mode3, start3, end3) -> colours at 1, 2, 4, 5, 7, 8
 * Modes are BlendMode ordinals and are never touched: a layer with a transparent colour is a no-op in the stock code
 * too (it is what the panel passes at fraction 0).
 *
 * Dim is not used. updateBlurRadius and enableEffectBlur are not touched: their float argument is the expansion fraction
 * used for the open animation, so scaling it would break the animation.
 */
object XosShadeTweaks {

    private const val MIN_BLUR_RADIUS = 1f
    private const val RENDERSCRIPT_MAX = 25f

    private const val RENDERSCRIPT_BLUR = "android.renderscript.ScriptIntrinsicBlur"
    private const val STATIC_BLUR_HELPER = "com.transsion.systemui.blur.StaticBlurHelper"
    private const val DEPTH_CONTROLLER = "com.transsion.systemui.blur.TranDepthController"
    private const val PANEL_BLUR_VIEW = "com.transsion.systemui.widget.PanelBlurView"
    private const val UNION_PROXY = "com.transsion.hubsdk.api.view.TranUnionRenderEffectProxy"

    // SysUIBlendColor.MODE_PANEL = LUMINOSITY #616161 @~0.55, SRC_OVER #aaaaaa @0.10, COLOR_BURN #d9d9d9 @0.90.
    // Rows, the keyguard clock and liquid containers use the same proxy calls with other mode sets (and need their
    // colours, the clock text is drawn with them), so only this exact set is neutralised.
    private val MODE_LUMINOSITY = BlendMode.LUMINOSITY.ordinal
    private val MODE_SRC_OVER = BlendMode.SRC_OVER.ordinal
    private val MODE_COLOR_BURN = BlendMode.COLOR_BURN.ordinal

    private val seen = Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())

    private fun noteOnce(key: String, message: String) {
        if (seen.add(key)) HookEnv.log("XosShadeTweaks: $message")
    }

    // 1.0 = stock XOS blur. The slider is the only multiplier.
    private fun blurScale(): Float = if (GlassConfig.shadeBackgroundActive) GlassConfig.backgroundBlur else 1f

    fun install(): Int {
        var hooks = 0

        // 1. Panel blur radius (non-texture path, radius constant 200f).
        hooks += HookEnv.findClass(STATIC_BLUR_HELPER).hookAll("enableBlur") { chain ->
            if (!GlassConfig.isActive || chain.args.size != 4) return@hookAll chain.proceed()
            chain.proceedWithArgs { args ->
                val radius = args[2] as? Float ?: return@proceedWithArgs
                if (radius > 0f) {
                    args[2] = (radius * blurScale()).coerceAtLeast(MIN_BLUR_RADIUS)
                    noteOnce("panel", "panel blur radius $radius -> ${args[2]}")
                }
            }
        }

        // 2. Union (GPU) blur radius, the value updateBlurRadius computes from lerp(1, 200, fraction).
        hooks += HookEnv.findClass(DEPTH_CONTROLLER).hookAll("updateEffectBlurRadius") { chain ->
            if (!GlassConfig.isActive) return@hookAll chain.proceed()
            chain.proceedWithArgs { args ->
                val radius = args.getOrNull(2) as? Float ?: return@proceedWithArgs
                if (radius > 1f) {
                    args[2] = (radius * blurScale()).coerceAtLeast(MIN_BLUR_RADIUS)
                    noteOnce("union", "union blur radius $radius -> ${args[2]}")
                }
            }
        }

        // 3. RenderScript blur (screenshot blur used for the wallpaper behind the panel).
        hooks += HookEnv.findClass(RENDERSCRIPT_BLUR).hookAll("setRadius") { chain ->
            if (!GlassConfig.isActive) return@hookAll chain.proceed()
            chain.proceedWithArgs { args ->
                val radius = args.getOrNull(0) as? Float ?: return@proceedWithArgs
                if (radius <= 0f) return@proceedWithArgs
                args[0] = (radius * blurScale()).coerceIn(MIN_BLUR_RADIUS, RENDERSCRIPT_MAX)
                noteOnce("renderscript", "renderscript radius $radius -> ${args[0]}")
            }
        }

        // The NotificationShade window blur (BlurUtils.applyBlur) is scaled by ShadeGlass with the same slider.
        // It is not hooked here any more: doing both multiplied the radius twice.

        // 4. Panel blend shader (grey tint on the blurred texture). Removed in dark theme.
        val panel = HookEnv.findClass(PANEL_BLUR_VIEW)
        hooks += panel.hookAll("panelXfermode") { chain ->
            val context = chain.args.getOrNull(0) as? Context
            if (!GlassConfig.isActive || context == null || !isDark(context)) return@hookAll chain.proceed()
            noteOnce("xfermode", "panel blend shader removed (dark theme)")
            null
        }

        // 5. Panel tint colour. Set to transparent in dark theme.
        hooks += panel.hookAll("setBlurColor") { chain ->
            val view = chain.thisObject as? View
            if (!GlassConfig.isActive || view == null || !isDark(view.context)) return@hookAll chain.proceed()
            noteOnce("tint", "panel tint set to transparent")
            chain.proceed(arrayOf<Any?>(Color.TRANSPARENT))
        }

        // 6. Union (GPU) tint colours. Set to transparent in dark theme, static and dynamic, light and dark paths.
        val union = HookEnv.findClass(UNION_PROXY)

        // Static: enableBlendColorDark / Light (mode1, color1, mode2, color2, mode3, color3). Only the shade panel set
        // is touched, and only its colours (1, 3, 5). Making the modes 0 (BlendMode.CLEAR) as an earlier build did
        // left the COLOR_BURN layer alone and cleared the rest, which crushed dark colours to pitch black.
        for (name in arrayOf("enableBlendColorDark", "enableBlendColorLight")) {
            hooks += union.hookAll(name) { chain ->
                if (!GlassConfig.shadeBackgroundActive || !systemIsDark() || chain.args.size != 6) {
                    return@hookAll chain.proceed()
                }
                chain.proceedWithArgs { args ->
                    if (!isPanelBlend(args)) return@proceedWithArgs
                    noteOnce("static-in-$name", "$name in: ${args.joinToString { hexOf(it) }}")
                    for (i in intArrayOf(1, 3, 5)) args[i] = Color.TRANSPARENT
                    noteOnce("static-$name", "$name panel tint set to transparent")
                }
            }
        }

        // Dynamic: enableDynamicBlendColorDark / Light (m1, s1, e1, m2, s2, e2, m3, s3, e3). Colours are args 1, 2, 4, 5, 7, 8.
        for (name in arrayOf("enableDynamicBlendColorDark", "enableDynamicBlendColorLight")) {
            hooks += union.hookAll(name) { chain ->
                if (!GlassConfig.isActive || !systemIsDark() || chain.args.size != 9) return@hookAll chain.proceed()
                chain.proceedWithArgs { args ->
                    noteOnce("dynamic-in-$name", "$name in: ${args.joinToString { hexOf(it) }}")
                    for (i in intArrayOf(1, 2, 4, 5, 7, 8)) args[i] = Color.TRANSPARENT
                    noteOnce("dynamic-$name", "$name union tint set to transparent")
                }
            }
        }

        // 7. Mirror scale: the effect that makes the screen shrink while the blur appears. Switched off by calling
        //    disableMirrorScale on the same proxy.
        hooks += union.hookAll("enableMirrorScale") { chain ->
            if (!GlassConfig.isActive) return@hookAll chain.proceed()
            noteOnce("mirror", "mirror scale suppressed (requested ${chain.args.getOrNull(0)})")
            runCatching { chain.thisObject?.javaClass?.getMethod("disableMirrorScale")?.invoke(chain.thisObject) }
            null
        }

        return hooks
    }

    private fun isPanelBlend(args: Array<Any?>): Boolean =
        args.size == 6 &&
            args[0] == MODE_LUMINOSITY &&
            args[2] == MODE_SRC_OVER &&
            args[4] == MODE_COLOR_BURN

    // Diagnostics: colours and blend modes the union path receives, logged once per path.
    private fun hexOf(value: Any?): String =
        (value as? Int)?.let { "0x" + Integer.toHexString(it) } ?: value.toString()

    private fun systemIsDark(): Boolean =
        (Resources.getSystem().configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES

    private fun isDark(context: Context): Boolean =
        (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
}
