package com.xjyzs.oplusoptimizations.hooks

import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import java.io.File

/** 安装完成后不删除 apk */
fun hookPackageInstaller(){
    try {
        XposedHelpers.findAndHookMethod(
            File::class.java, "delete", object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val file = param.thisObject as File
                    val path = file.absolutePath
                    if (path.endsWith(".apk", ignoreCase = true)) {
                        val stackTrace = Exception().stackTrace
                        val isFromInstaller = stackTrace.any {
                            it.className.contains("InstallAppProgress")
                        }
                        if (isFromInstaller) {
                            param.result = false
                        }
                    }
                }
            })
    } catch (t: Throwable) {
        XposedBridge.log(t)
    }
}