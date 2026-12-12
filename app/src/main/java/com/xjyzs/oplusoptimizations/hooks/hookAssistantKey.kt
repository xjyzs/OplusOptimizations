package com.xjyzs.oplusoptimizations.hooks

import android.os.Handler
import android.os.Message
import android.view.KeyEvent
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage

/** 防止 Super 键呼出小布助手 */
fun hookAssistantKey(lpparam: XC_LoadPackage.LoadPackageParam) {
    val hookedClass = XposedHelpers.findClass(
        "com.android.server.policy.PhoneWindowManager", lpparam.classLoader
    )

    var assistHandlerHooked = false
    XposedHelpers.findAndHookMethod(
        hookedClass,
        "interceptKeyBeforeQueueing",
        KeyEvent::class.java,
        Int::class.javaPrimitiveType,
        object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                var phoneWindowManagerHandler: Handler? = null
                var msgLaunchAssist = -1
                if (!assistHandlerHooked) {
                    try {
                        phoneWindowManagerHandler = XposedHelpers.getObjectField(
                            param.thisObject, "mHandler"
                        ) as Handler
                        msgLaunchAssist = XposedHelpers.getStaticIntField(
                            hookedClass, "MSG_LAUNCH_ASSIST"
                        )
                        XposedHelpers.findAndHookMethod(
                            Message::class.java, "sendToTarget", object : XC_MethodHook() {
                                override fun beforeHookedMethod(param: MethodHookParam) {
                                    val msg = param.thisObject as Message
                                    if (msg.what != msgLaunchAssist) return
                                    if (msg.target !== phoneWindowManagerHandler) return
                                    param.result = null
                                }
                            })
                        assistHandlerHooked = true
                    } catch (t: Throwable) {
                        XposedBridge.log("采集 mHandler/MSG_LAUNCH_ASSIST 失败: $t")
                    }
                }
            }

            override fun afterHookedMethod(param: MethodHookParam) {
                val keyEvent = param.args[0] as KeyEvent
                if (keyEvent.keyCode != 219) return
                param.result = (param.result as Int) or 1  // 强制保留 FLAG_PASS_TO_USER
            }
        })
}