package com.miko.glasslayer.transsion.xposed.glass

import android.view.SurfaceControl
import android.view.View
import java.lang.ref.WeakReference

// own = the window belongs to this process (launcher). It is excluded from every capture, even under other glass.
internal class ExcludedWindow(
    root: View,
    val surface: SurfaceControl,
    val ambient: Boolean,
    val layer: Int,
    val own: Boolean = false
) {
    val root = WeakReference(root)
}
