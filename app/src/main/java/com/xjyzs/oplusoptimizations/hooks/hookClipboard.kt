package com.xjyzs.oplusoptimizations.hooks

import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage

private val isInsideClipboardListener = object : ThreadLocal<Boolean>() {
    override fun initialValue(): Boolean {
        return false
    }
}

fun hookClipboard(lpparam: XC_LoadPackage.LoadPackageParam){
    // 开启原生剪贴板编辑器
    XposedHelpers.findAndHookMethod(
        "com.android.systemui.clipboardoverlay.ClipboardListener",
        lpparam.classLoader,
        "onPrimaryClipChanged",
        object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                isInsideClipboardListener.set(true)
            }

            override fun afterHookedMethod(param: MethodHookParam) {
                isInsideClipboardListener.set(false)
            }
        }
    )
    XposedHelpers.findAndHookMethod(
        XposedHelpers.findClass(
            "com.oplusos.systemui.common.feature.FeatureOption",
            lpparam.classLoader
        ),
        "isExpRegion",
        object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                if (isInsideClipboardListener.get() == true) {
                    param.result = true
                }
            }
        }
    )
}