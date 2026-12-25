package com.miko.ghost.xposed

import com.miko.ghost.xposed.hook.HookEnv
import com.miko.ghost.xposed.apps.AppModule
import com.miko.ghost.xposed.custompictorial.CustomPictorialModule
import com.miko.ghost.xposed.ioslock.IOSLockModule
import com.miko.ghost.xposed.launcher.LauncherModule
import com.miko.ghost.xposed.systemui.SystemUiModule
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface.ModuleLoadedParam
import io.github.libxposed.api.XposedModuleInterface.PackageReadyParam

class ModuleMain : XposedModule() {

    private var processName: String? = null

    override fun onModuleLoaded(param: ModuleLoadedParam) {
        processName = param.processName
    }

    override fun onPackageReady(param: PackageReadyParam) {
        if (!param.isFirstPackage) return
        when (param.packageName) {
            SystemUiModule.PACKAGE -> {
                if (processName != null && processName != SystemUiModule.PACKAGE) return
                if (!SystemUiModule.claim()) return
                HookEnv.init(this, param.classLoader)
                SystemUiModule.start(param.applicationInfo)
            }

            in AppModule.PACKAGES -> {
                if (processName != null && processName != param.packageName) return
                if (!AppModule.claim()) return
                HookEnv.init(this, param.classLoader)
                AppModule.start(param.applicationInfo)
            }

            in LauncherModule.PACKAGES -> {
                if (processName != null && processName != param.packageName) return
                if (!LauncherModule.claim()) return
                HookEnv.init(this, param.classLoader)
                LauncherModule.start(param.applicationInfo)
            }

            in IOSLockModule.PACKAGES -> {
                if (processName != null && processName != param.packageName) return
                if (!IOSLockModule.claim()) return
                HookEnv.init(this, param.classLoader)
                IOSLockModule.start(param.applicationInfo)
            }

            in CustomPictorialModule.PACKAGES -> {
                // Custom Pictorial runs its provider and live wallpaper service in separate processes
                // (pkg:provider / pkg:service). The provider hook has to be installed in all of them.
                val process = processName
                if (process != null && process != param.packageName && !process.startsWith("${param.packageName}:")) return
                if (!CustomPictorialModule.claim()) return
                HookEnv.init(this, param.classLoader)
                CustomPictorialModule.start(param.applicationInfo)
            }

        }
    }
}
