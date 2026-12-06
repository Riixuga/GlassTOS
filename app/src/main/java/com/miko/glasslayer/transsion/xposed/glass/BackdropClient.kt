package com.miko.glasslayer.transsion.xposed.glass

import android.graphics.Rect
import android.view.SurfaceControl

interface BackdropClient {

    val displayId: Int

    val preferredScale: Float
        get() = 0.5f

    val preferredBlur: Float
        get() = 0f

    val wantsFullDisplay: Boolean
        get() = false

    val wantsDisplayCapture: Boolean
        get() = false

    val refreshRate: Float
        get() = DEFAULT_REFRESH_RATE

    val captureToken: Any?
        get() = null

    // True when this client can be served from the previous capture while the screen behind it is not changing
    // (BackdropCapture then slows its polling down and skips the blur). Off by default: the launcher gate watches
    // consecutive captures to notice the shade covering the launcher, so it must keep seeing every one.
    val allowsIdleBackoff: Boolean
        get() = false

    fun captureRect(out: Rect): Boolean

    fun excludeLayers(out: MutableCollection<SurfaceControl>)

    fun onBackdrop(frame: BackdropFrame)
}

const val DEFAULT_REFRESH_RATE = 60f
