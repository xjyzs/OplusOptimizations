package com.xjyzs.oplusoptimizations.hooks

import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage

fun hookScreenshot(lpparam: XC_LoadPackage.LoadPackageParam) {
    // 提高长截图滚动长度限制
    try {
        val configClass = XposedHelpers.findClass("t9.b", lpparam.classLoader)
        // 最大可捕捉页数
        XposedBridge.hookAllMethods(configClass, "x", object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                param.result = 63
            }
        })
        // 最大可捕捉像素
        XposedBridge.hookAllMethods(configClass, "y", object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                param.result = Integer.MAX_VALUE
            }
        })
    } catch (t: Throwable) {
        XposedBridge.log("Failed to hook config limits: " + t.message)
    }

    // 破解长截图拼接最后一步的Fallback限制
    try {
        val stitchLimitUtils = XposedHelpers.findClass("eb.h", lpparam.classLoader)

        XposedBridge.hookAllMethods(stitchLimitUtils, "f", object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                param.result = false
            }
        })
        XposedBridge.hookAllMethods(stitchLimitUtils, "g", object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                param.result = false
            }
        })
        XposedBridge.hookAllMethods(stitchLimitUtils, "h", object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                param.result = -1
            }
        })
    } catch (t: Throwable) {
        XposedBridge.log("Failed to hook fallback stitch limits: " + t.message)
    }

    // 自由裁剪模式的最小面积限制
    try {
        val lassoPathParser = XposedHelpers.findClass("d7.b", lpparam.classLoader)
        // 方法 C 负责校验套索面积，返回 true 则允许通过
        XposedBridge.hookAllMethods(lassoPathParser, "C", object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                param.result = true
            }
        })
    } catch (t: Throwable) {
        XposedBridge.log("Failed to hook Lasso limit: " + t.message)
    }

    // 破解常规矩形裁剪模式的最小面积限制
    try {
        val abstractEditorInfo = XposedHelpers.findClass(
            "f7.c", lpparam.classLoader
        )
        // 方法 J 设置最小矩形限制大小
        XposedBridge.hookAllMethods(abstractEditorInfo, "J", object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                XposedBridge.log("Bypassed Rect crop minimum area!")
                param.args[0] = 42.0f
            }
        })
    } catch (t: Throwable) {
        XposedBridge.log("Failed to hook Rect limit: " + t.message)
    }
}