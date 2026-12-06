package com.miko.ghost

import android.app.Application
import com.miko.ghost.data.source.PrefsChangeNotifier
import com.miko.ghost.data.source.PrefsStorage
import com.miko.ghost.data.source.XposedServiceSource
import com.miko.ghost.di.AppContainer

class GlassLayerApp : Application() {

    @Volatile
    private var current: AppContainer? = null
    private var prefsNotifier: PrefsChangeNotifier? = null

    val container: AppContainer
        get() = current ?: prepare()

    override fun onCreate() {
        super.onCreate()
        XposedServiceSource.init()
        if (PrefsStorage.isUnlocked(this)) prepare()
    }

    @Synchronized
    private fun prepare(): AppContainer = current ?: AppContainer(this).also { created ->
        prefsNotifier = PrefsChangeNotifier(this).also { it.start() }
        current = created
    }
}
