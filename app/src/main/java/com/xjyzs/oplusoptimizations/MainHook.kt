package com.xjyzs.oplusoptimizations

import com.xjyzs.oplusoptimizations.hooks.hookAssistantKey
import com.xjyzs.oplusoptimizations.hooks.hookClipboard
import com.xjyzs.oplusoptimizations.hooks.hookFreeWindow
import com.xjyzs.oplusoptimizations.hooks.hookGames
import com.xjyzs.oplusoptimizations.hooks.hookPackageInstaller
import com.xjyzs.oplusoptimizations.hooks.hookPinnedTaskbar
import com.xjyzs.oplusoptimizations.hooks.hookScreenshot
import de.robv.android.xposed.IXposedHookLoadPackage
import de.robv.android.xposed.callbacks.XC_LoadPackage.LoadPackageParam


class MainHook : IXposedHookLoadPackage {
    override fun handleLoadPackage(lpparam: LoadPackageParam) {
        when (lpparam.packageName) {
            "android" -> {
                hookFreeWindow(lpparam)
                hookAssistantKey(lpparam)
            }

            "com.android.systemui" -> {
                hookClipboard(lpparam)
            }

            "com.android.launcher" -> {
                hookPinnedTaskbar(lpparam)
            }

            "com.android.packageinstaller" -> {
                hookPackageInstaller()
            }

            "com.oplus.games" -> {
                hookGames(lpparam)
            }

            "com.oplus.screenshot" -> {
                hookScreenshot(lpparam)
            }
        }
    }
}
