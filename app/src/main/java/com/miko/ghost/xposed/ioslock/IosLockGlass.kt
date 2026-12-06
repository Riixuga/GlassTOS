package com.miko.ghost.xposed.ioslock

import android.app.Application
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Outline
import android.graphics.RenderEffect
import android.graphics.drawable.GradientDrawable
import android.view.View
import com.miko.ghost.data.source.PrefKeys
import com.miko.ghost.xposed.hook.Guard
import com.miko.ghost.xposed.hook.HookEnv
import com.miko.ghost.xposed.hook.intercept
import com.miko.ghost.xposed.systemui.GlassConfig
import com.miko.ghost.xposed.systemui.ViewGlassUnderlay
import java.lang.ref.WeakReference
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.util.WeakHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

/**
 * Glass Ghost untuk pill "N Notifications" milik IOSLock.
 *
 * Fakta dari classes3.dex IOSLock:
 *  - IOSLock hanya jalan di proses com.android.systemui (MainHook.handleLoadPackage).
 *    Jadi PillView TIDAK pernah ada di proses com.miko.ioslock -> hook ini harus dipasang di SystemUI.
 *  - Kelasnya com.miko.ioslock.MainHook$PillView (bukan ...ui.PillView).
 *  - View dibuat dengan LayoutParams(2, 2) lalu di-resize tiap frame lewat updatePill().
 *  - updatePill() -> ensurePillBlur(): memanggil DepthUtil.enableEffectRowBlur(pill, TranView) (XOS), atau
 *    kalau gagal pakai ViewRootImpl.createBackgroundBlurDrawable() sebagai background pill.
 *  - updatePill() lalu setFallback(radius, alpha): bila useFallback == true, onDraw menggambar fill putih
 *    (alpha = pillTintA) DI ATAS glass kita. Ini yang harus dimatikan.
 */
object IosLockGlass {

    private const val SYSTEMUI = "com.android.systemui"
    private const val IOSLOCK_PKG_PREFIX = "com.miko.ioslock."
    private const val PILL_SIMPLE_NAME = "PillView"
    private const val DEPTH_UTIL = "com.transsion.systemui.blur.DepthUtil"
    private const val XOS_BLUR_FN = "enableEffectRowBlur"
    private const val OWNER = "IosLockGlass"
    private const val HUGE_RADIUS = 10_000f // GradientDrawable otomatis menjepit ke min(w, h) / 2 -> pill penuh

    @Volatile private var pillClass: Class<*>? = null
    @Volatile private var pillRef: WeakReference<View>? = null
    @Volatile private var fillAField: Field? = null
    @Volatile private var suppressed: Suppressed? = null

    private val pillHooked = AtomicBoolean(false)
    private val savedRenderEffects = WeakHashMap<View, RenderEffect?>()

    /** Panggilan XOS enableEffectRowBlur yang kita blok, disimpan supaya bisa diputar ulang saat glass dimatikan. */
    private class Suppressed(
        val method: Method,
        val target: Any?,
        val args: Array<Any?>,
        val view: WeakReference<View>
    )

    // ------------------------------------------------------------------ util

    private fun isPill(any: Any?): Boolean {
        if (any !is View) return false
        val cls = any.javaClass
        if (cls === pillClass) return true
        val name = cls.name
        // Wajib dari package IOSLock; "endsWith(PillView)" saja bisa menangkap pill/island milik SystemUI/plugin lain.
        if (!name.startsWith(IOSLOCK_PKG_PREFIX) || !name.endsWith(PILL_SIMPLE_NAME)) return false
        pillClass = cls
        return true
    }

    private fun renderEffectOf(view: View): RenderEffect? =
        try { view.javaClass.getMethod("getRenderEffect").invoke(view) as? RenderEffect } catch (_: Throwable) { null }

    private fun setRenderEffectOf(view: View, effect: RenderEffect?) {
        try { view.javaClass.getMethod("setRenderEffect", RenderEffect::class.java).invoke(view, effect) } catch (_: Throwable) { }
    }

    private fun processName(): String? =
        try { Application.getProcessName() } catch (_: Throwable) { null }

    private fun defaultValue(type: Class<*>): Any? = when (type) {
        Boolean::class.javaPrimitiveType -> false
        Int::class.javaPrimitiveType -> 0
        Long::class.javaPrimitiveType -> 0L
        Float::class.javaPrimitiveType -> 0f
        Double::class.javaPrimitiveType -> 0.0
        Short::class.javaPrimitiveType -> 0.toShort()
        Byte::class.javaPrimitiveType -> 0.toByte()
        Char::class.javaPrimitiveType -> 0.toChar()
        else -> null
    }

    private fun fillAFieldOf(view: View): Field? {
        fillAField?.let { return it }
        return try {
            view.javaClass.getDeclaredField("fillA").apply { isAccessible = true }.also { fillAField = it }
        } catch (t: Throwable) {
            HookEnv.log("IosLockGlass: field PillView.fillA tidak ditemukan, fill putih IOSLock tidak bisa dimatikan", t)
            null
        }
    }

    // ----------------------------------------------------------------- shape

    /**
     * Bentuk glass = outline asli PillView (radius dibaca dari ViewOutlineProvider milik IOSLock),
     * dihitung ulang tiap draw/getOutline. PillView lahir 2x2 px lalu membesar, jadi bentuk yang
     * dihitung sekali saat attach (kode lama) hasilnya radius ~0.5px.
     */
    private class PillShape(view: View) : GradientDrawable() {
        private val ref = WeakReference(view)
        private val tmp = Outline()

        init {
            shape = GradientDrawable.RECTANGLE
            setColor(Color.TRANSPARENT)
            cornerRadius = HUGE_RADIUS
        }

        private fun syncRadius() {
            val view = ref.get() ?: return
            val r = try {
                tmp.setEmpty()
                view.outlineProvider?.getOutline(view, tmp)
                val radius = tmp.radius
                if (radius >= 0f && view.width >= 4) radius else HUGE_RADIUS
            } catch (_: Throwable) {
                HUGE_RADIUS
            }
            if (abs(r - cornerRadius) > 0.5f) cornerRadius = r
        }

        override fun draw(canvas: Canvas) {
            syncRadius()
            super.draw(canvas)
        }

        override fun getOutline(outline: Outline) {
            syncRadius()
            super.getOutline(outline)
        }
    }

    private fun pillShape(view: View): GradientDrawable = PillShape(view)

    // ----------------------------------------------------------------- glass

    private fun attachGlass(view: View) {
        ViewGlassUnderlay.attach(
            view,
            PrefKeys.LOCKSCREEN_PILL,
            { GlassConfig.lockscreenPillActive },
            { GlassConfig.lockscreenPillTint },
            tintInGlass = true,
            source = { pillShape(it) }
        )
    }

    private fun releaseUnderlay(view: View) {
        if (ViewGlassUnderlay.isAttached(view)) ViewGlassUnderlay.detach(view)
    }

    /** Glass ON: singkirkan semua yang menutupi glass, lalu pasang underlay. */
    private fun applyGlass(view: View) {
        pillRef = WeakReference(view)

        // Jalur cadangan IOSLock: createBackgroundBlurDrawable() dipasang sebagai background pill.
        val bg = view.background
        if (bg != null && bg.javaClass.name.contains("BlurDrawable")) view.background = null

        // Blur XOS (kalau sempat terpasang) disimpan dulu supaya bisa dikembalikan saat glass OFF.
        val effect = renderEffectOf(view)
        if (effect != null) {
            savedRenderEffects[view] = effect
            setRenderEffectOf(view, null)
        }

        // attach() idempotent (kode lama memanggilnya tiap draw); IOSLock bisa saja menimpa background setelahnya.
        attachGlass(view)
    }

    /** Glass OFF: kembalikan tampilan bawaan IOSLock + blur XOS. */
    private fun releaseGlass(view: View) {
        releaseUnderlay(view)

        if (savedRenderEffects.containsKey(view)) {
            val original = savedRenderEffects.remove(view)
            if (original != null && renderEffectOf(view) == null) setRenderEffectOf(view, original)
        }

        val s = suppressed
        if (s != null && s.view.get() === view) {
            suppressed = null
            try {
                s.method.invoke(s.target, *s.args)
            } catch (t: Throwable) {
                HookEnv.log("IosLockGlass: gagal memulihkan blur XOS", t)
            }
        }
    }

    private fun sync(view: View) {
        if (GlassConfig.lockscreenPillActive) applyGlass(view) else releaseGlass(view)
    }

    /** Dipanggil dari listener pref: terapkan ulang ke pill yang sedang hidup tanpa menunggu updatePill(). */
    fun resync() {
        val view = pillRef?.get() ?: return
        view.post { Guard.run("IosLockGlass.resync", Unit) { sync(view) } }
    }

    // ----------------------------------------------------------------- hooks

    private fun onPillAttached(view: View) {
        pillRef = WeakReference(view)
        if (pillHooked.compareAndSet(false, true)) {
            HookEnv.log("IosLockGlass: PillView ditemukan -> ${view.javaClass.name} (loader=${view.javaClass.classLoader})")
            hookPillSetFallback(view.javaClass)
        }
        // post: jangan ubah hierarki/background di tengah dispatchAttachedToWindow.
        view.post { Guard.run("IosLockGlass.attach", Unit) { sync(view) } }
    }

    /**
     * PillView.setFallback(radius, alpha) dipanggil di ujung SETIAP updatePill(), sesudah ensurePillBlur().
     * Di sini kita (1) pastikan glass menempel lagi bila IOSLock menimpa background, dan
     * (2) membuang fill putih IOSLock supaya tidak menutupi glass.
     */
    private fun hookPillSetFallback(cls: Class<*>) {
        val previousOwner = HookEnv.owner
        HookEnv.owner = OWNER
        try {
            val method = cls.declaredMethods.firstOrNull { it.name == "setFallback" && it.parameterTypes.size == 2 }
            if (method == null) {
                HookEnv.log("IosLockGlass: PillView.setFallback tidak ditemukan")
                return
            }
            method.isAccessible = true
            method.intercept { chain ->
                val view = chain.thisObject as? View
                if (view != null && GlassConfig.lockscreenPillActive) {
                    val field = fillAFieldOf(view)
                    val result: Any?
                    if (field != null) {
                        // Samakan fillA lama dengan alpha baru agar setFallback tidak invalidate() tiap frame,
                        // lalu nolkan setelahnya -> onDraw tidak menggambar fill putih.
                        val incoming = (chain.args.getOrNull(1) as? Int) ?: 0
                        try { field.setInt(view, incoming) } catch (_: Throwable) { }
                        result = chain.proceed()
                        try { field.setInt(view, 0) } catch (_: Throwable) { }
                    } else {
                        result = chain.proceed()
                    }
                    Guard.run("IosLockGlass.pill", Unit) { applyGlass(view) }
                    result
                } else {
                    chain.proceed()
                }
            }
            HookEnv.log("IosLockGlass: hook PillView.setFallback terpasang")
        } catch (t: Throwable) {
            HookEnv.log("IosLockGlass: hook PillView.setFallback gagal", t)
        } finally {
            HookEnv.owner = previousOwner
        }
    }

    /**
     * Matikan blur XOS khusus untuk pill IOSLock saat glass aktif.
     * Hook TIDAK lagi memakai getDeclaredMethod(name, View, View): IOSLock memanggilnya dengan argumen kedua
     * com.transsion.hubsdk.api.view.TranView (dibuat dengan konstruktor tanpa Context, jadi bukan View),
     * sehingga signature lama NoSuchMethodException dan hook tidak pernah terpasang.
     */
    private fun installXosBlurGuard(): Int {
        val depthUtil = HookEnv.findClass(DEPTH_UTIL)
        if (depthUtil == null) {
            HookEnv.log("IosLockGlass: $DEPTH_UTIL tidak ada (bukan XOS?), lewati")
            return 0
        }
        var count = 0
        for (method in depthUtil.declaredMethods) {
            if (method.name != XOS_BLUR_FN) continue
            try {
                method.isAccessible = true
                method.intercept { chain ->
                    val pill = chain.args.firstOrNull { isPill(it) } as? View
                    if (pill != null && GlassConfig.lockscreenPillActive) {
                        suppressed = Suppressed(
                            method,
                            chain.thisObject,
                            Array(chain.args.size) { chain.args[it] },
                            WeakReference(pill)
                        )
                        // Tanpa exception -> IOSLock mengira blur XOS aktif dan berhenti mencoba (pillXosBlur == pv).
                        defaultValue(method.returnType)
                    } else {
                        chain.proceed()
                    }
                }
                count++
                HookEnv.log("IosLockGlass: hook $XOS_BLUR_FN(${method.parameterTypes.joinToString { it.simpleName }})")
            } catch (t: Throwable) {
                HookEnv.log("IosLockGlass: hook $XOS_BLUR_FN gagal", t)
            }
        }
        if (count == 0) HookEnv.log("IosLockGlass: $XOS_BLUR_FN tidak ditemukan di $DEPTH_UTIL")
        return count
    }

    fun install(): Int {
        val process = processName()
        HookEnv.log("IosLockGlass.install di proses: $process")
        if (process != null && process != SYSTEMUI) {
            HookEnv.log("IosLockGlass dilewati: PillView IOSLock hanya ada di $SYSTEMUI, bukan di $process")
            return 0
        }

        var hooks = 0

        try {
            hooks += installXosBlurGuard()
        } catch (t: Throwable) {
            HookEnv.log("IosLockGlass: installXosBlurGuard gagal", t)
        }

        // Pill terdeteksi saat attach; setFallback di-hook lazy (kelas IOSLock tidak bisa di-load dari classloader SystemUI).
        try {
            val attached = View::class.java.getDeclaredMethod("onAttachedToWindow").apply { isAccessible = true }
            attached.intercept { chain ->
                val result = chain.proceed()
                val view = chain.thisObject as? View
                if (view != null && isPill(view)) Guard.run("IosLockGlass.attach", Unit) { onPillAttached(view) }
                result
            }
            hooks++
        } catch (t: Throwable) {
            HookEnv.log("IosLockGlass: hook onAttachedToWindow gagal", t)
        }

        // Pill lama dibuang saat IOSLock membuat ulang (ensureLabels): lepas underlay supaya tidak yatim.
        try {
            val detached = View::class.java.getDeclaredMethod("onDetachedFromWindow").apply { isAccessible = true }
            detached.intercept { chain ->
                val view = chain.thisObject as? View
                if (view != null && isPill(view)) Guard.run("IosLockGlass.detach", Unit) { releaseUnderlay(view) }
                chain.proceed()
            }
            hooks++
        } catch (t: Throwable) {
            HookEnv.log("IosLockGlass: hook onDetachedFromWindow gagal", t)
        }

        return hooks
    }
}
