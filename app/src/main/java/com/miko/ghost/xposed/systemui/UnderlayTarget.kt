package com.miko.ghost.xposed.systemui

import android.graphics.drawable.Drawable
import android.view.View
import com.miko.ghost.xposed.glass.GlassJoin
import com.miko.ghost.xposed.glass.ViewGlassDrawable
import java.lang.ref.WeakReference

internal class UnderlayTarget(
    val surfaceKey: String,
    val active: () -> Boolean,
    val tint: () -> Float,
    var glassEnabled: Boolean,
    var openEdges: Boolean,
    var joinWith: ((View, GlassJoin) -> Boolean)?,
    var clipJoin: Boolean,
    var tintInGlass: Boolean,
    var source: ((View) -> Drawable?)?,
    var behind: ((View) -> Int)?
) {
    // Picks the surface per draw when the same view can sit in more than one place (the media player in the quick
    // settings and on the lockscreen). Null keeps surfaceKey.
    var surfaceKeyOf: ((View) -> String)? = null
    var glass: ViewGlassDrawable? = null
    var glassSource: Drawable? = null
    var tinted: Drawable? = null
    var stockAlpha: Int = OPAQUE
    var appliedAlpha: Int = -1
    val join = GlassJoin()
    var joinActive = false
    var isolate = false
    var scrim: (() -> Int)? = null
    var dim = 0
    var glassDim = 0
    var base: WeakReference<View>? = null
    var baseResolved = false
    var imageContent = false
    var rimOnTop = false
    var segmented = false
    var sheenOnTop = false
    var backdrop: ((View) -> Drawable?)? = null
    var rimExtend: ((View) -> Int)? = null
    var glassFade: (() -> Float)? = null
    // Fixed glass tint colour (e.g. the white tile tint). When set, the stock background is hidden instead of being
    // drawn over the glass, so a dark stock fill cannot darken the glass.
    var tintColor: (() -> Int)? = null

    companion object {
        const val OPAQUE = 255
    }
}
