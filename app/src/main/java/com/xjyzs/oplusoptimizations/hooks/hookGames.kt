package com.xjyzs.oplusoptimizations.hooks

import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XC_MethodHook.MethodHookParam
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage

/** 屏蔽游戏启动时的弹窗 */
fun hookGames(lpparam: XC_LoadPackage.LoadPackageParam) {
    try {
        val wmImplClass =
            XposedHelpers.findClass("android.view.WindowManagerImpl", lpparam.classLoader)
        XposedHelpers.findAndHookMethod(
            wmImplClass,
            "addView",
            View::class.java,
            ViewGroup.LayoutParams::class.java,
            object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val layoutParams = param.args[1] as? WindowManager.LayoutParams
                    val windowTitle = layoutParams?.title?.toString() ?: return
                    if (windowTitle.contains("GameSpaceFloatWindow")) {
                        param.result = null
                    }
                }
            })
    } catch (t: Throwable) {
        XposedBridge.log(t)
    }
}