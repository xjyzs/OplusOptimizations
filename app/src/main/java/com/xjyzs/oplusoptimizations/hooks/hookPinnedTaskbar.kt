package com.xjyzs.oplusoptimizations.hooks

import android.app.ActivityOptions
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.LauncherApps
import android.os.Bundle
import android.os.Process
import android.os.UserHandle
import android.provider.Settings
import android.view.View
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XC_MethodReplacement
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage.LoadPackageParam

/** 桌面模式 */
fun hookPinnedTaskbar(lpparam: LoadPackageParam) {
    // 强制启用 Taskbar Pinning 特性
    try {
        XposedHelpers.findAndHookMethod(
            "com.android.launcher3.config.FeatureFlags",
            lpparam.classLoader,
            "enableTaskbarPinning",
            XC_MethodReplacement.returnConstant(true)
        )
    } catch (t: Throwable) {
        XposedBridge.log("PinnedTaskbar: Failed to hook enableTaskbarPinning: $t")
    }

    // 解除平板对常驻任务栏的限制，允许手势导航下启用常驻任务栏
    try {
        val uri = Settings.System.getUriFor("enable_launcher_tools_transient_entry")
        XposedHelpers.findAndHookMethod(
            "com.android.launcher3.taskbar.TaskbarSettingsConfig",
            lpparam.classLoader,
            "isTaskbarTransientState",
            object : XC_MethodReplacement() {
                override fun replaceHookedMethod(param: MethodHookParam): Any {
                    val context =
                        XposedHelpers.getObjectField(param.thisObject, "mContext") as? Context
                    if (context != null) {
                        val prefs = context.getSharedPreferences(
                            "oplus_optimizations_taskbar", Context.MODE_PRIVATE
                        )
                        if (!prefs.getBoolean("pinned_taskbar_init_done", false)) {
                            prefs.edit().putBoolean("pinned_taskbar_init_done", true).apply()
                            try {
                                // 首次运行时自动初始化为常驻任务栏（0 = 常驻, 1 = 浮动）
                                Settings.System.putInt(
                                    context.contentResolver,
                                    "enable_launcher_tools_transient_entry",
                                    0
                                )
                                XposedBridge.log("PinnedTaskbar: Initialized enable_launcher_tools_transient_entry to 0")
                            } catch (t: Throwable) {
                                XposedBridge.log("PinnedTaskbar: Failed to write initial transient setting: $t")
                            }
                        }
                    }

                    val settingsCache =
                        XposedHelpers.getObjectField(param.thisObject, "mSettingsCache")
                    return if (settingsCache != null) {
                        XposedHelpers.callMethod(settingsCache, "getValue", uri, 1) as Boolean
                    } else if (context != null) {
                        Settings.System.getInt(
                            context.contentResolver, "enable_launcher_tools_transient_entry", 1
                        ) == 1
                    } else {
                        false
                    }
                }
            })
    } catch (t: Throwable) {
        XposedBridge.log("PinnedTaskbar: Failed to hook isTaskbarTransientState: $t")
    }

    // 在平板任务栏设置界面显示“任务栏显示方式”偏好项（常驻 / 浮动）
    try {
        XposedHelpers.findAndHookMethod(
            "com.android.launcher.settings.LauncherTaskbarSettingFragment",
            lpparam.classLoader,
            "initPreference",
            object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    try {
                        val transientSwitch = XposedHelpers.getObjectField(
                            param.thisObject, "mTaskbarTransientSwitch"
                        )
                        if (transientSwitch != null) {
                            XposedHelpers.callMethod(transientSwitch, "setVisible", true)
                        }
                    } catch (t: Throwable) {
                        XposedBridge.log("PinnedTaskbar: Failed to set mTaskbarTransientSwitch visible: $t")
                    }
                }
            })
    } catch (t: Throwable) {
        XposedBridge.log("PinnedTaskbar: Failed to hook LauncherTaskbarSettingFragment: $t")
    }

    // 常驻模式下隐藏手势指示条
    try {
        XposedHelpers.findAndHookMethod(
            "com.android.launcher3.taskbar.stashedhandleview.OplusStashedHandleViewController",
            lpparam.classLoader,
            "isStashViewInHiddenState",
            object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val state = XposedHelpers.getIntField(param.thisObject, "mState")
                    // 15 = 1 | 2 | 4 | 8，其中 8 代表 FLAG_HIDE_IN_PINNED_MODE
                    param.result = (state and 15) != 0
                }
            })
    } catch (t: Throwable) {
        XposedBridge.log("PinnedTaskbar: Failed to hook OplusStashedHandleViewController: $t")
    }

    // 消除对小白条的避让偏移，让常驻任务栏整齐停靠在屏幕底部
    try {
        XposedHelpers.findAndHookConstructor(
            "com.android.launcher3.taskbar.TaskbarViewController",
            lpparam.classLoader,
            "com.android.launcher3.taskbar.TaskbarActivityContext",
            "com.android.launcher3.taskbar.TaskbarView",
            object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    try {
                        val animatedFloatClass = XposedHelpers.findClass(
                            "com.android.quickstep.AnimatedFloat", lpparam.classLoader
                        )
                        val dummyAnimatedFloat =
                            animatedFloatClass.getDeclaredConstructor().newInstance()
                        XposedHelpers.setObjectField(
                            param.thisObject,
                            "mTaskbarViewTranslationYForStashHandle",
                            dummyAnimatedFloat
                        )
                    } catch (t: Throwable) {
                        XposedBridge.log("PinnedTaskbar: Failed to reset mTaskbarViewTranslationYForStashHandle: $t")
                    }
                }
            })
    } catch (t: Throwable) {
        XposedBridge.log("PinnedTaskbar: Failed to hook TaskbarViewController constructor: $t")
    }

    // 应用内常驻底栏背景，桌面自动透明
    try {
        XposedHelpers.findAndHookMethod(
            "com.android.launcher3.taskbar.TaskbarDragLayerController",
            lpparam.classLoader,
            "isDefaultShowTaskbarBg",
            XC_MethodReplacement.returnConstant(true)
        )
    } catch (t: Throwable) {
        XposedBridge.log("PinnedTaskbar: Failed to hook isDefaultShowTaskbarBg: $t")
    }

    // 处理底栏最近任务图标 (Task) 点击：已以小窗/全屏打开则最小化，否则以小窗启动
    // 文件夹、应用列表(205)、最近文件(206)、Breeno(204) 及普通应用图标交由原始逻辑处理（普通应用最终会进入 startItemInfoActivity）
    try {
        val taskClass = XposedHelpers.findClassIfExists(
            "com.android.systemui.shared.recents.model.Task", lpparam.classLoader
        )
        XposedHelpers.findAndHookMethod(
            "com.android.launcher3.taskbar.TaskbarActivityContext",
            lpparam.classLoader,
            "onTaskbarIconClicked",
            View::class.java,
            Boolean::class.javaPrimitiveType,
            object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val view = param.args[0] as? View ?: return
                    val tag = view.tag ?: return
                    val isTask = if (taskClass != null) {
                        taskClass.isInstance(tag)
                    } else {
                        val name = tag.javaClass.name
                        name.contains("Task") && !name.contains("ItemInfo")
                    }
                    if (!isTask) return

                    val context = param.thisObject as Context
                    val targetInfo = extractTaskTargetInfo(tag) ?: return
                    val targetPackage = targetInfo.packageName
                    val targetUserId = targetInfo.userId
                    val originalIntent = targetInfo.intent
                    val taskKey = targetInfo.taskKey

                    if (targetPackage.isNotEmpty() && targetPackage != "com.android.launcher") {
                        val displayId = try { context.display.displayId } catch (_: Throwable) { 0 }
                        if (tryMinimizeRunningTask(
                                lpparam.classLoader, targetPackage, targetUserId, displayId
                            )
                        ) {
                            closeTaskbarFloatingViews(context, lpparam.classLoader)
                            param.result = null
                            return
                        }
                    }

                    if (taskKey != null) {
                        try {
                            val options = createFloatingActivityOptions()
                            val amwClass = XposedHelpers.findClass(
                                "com.android.systemui.shared.system.ActivityManagerWrapper",
                                lpparam.classLoader
                            )
                            val amw = XposedHelpers.callStaticMethod(amwClass, "getInstance")
                            XposedHelpers.callMethod(amw, "startActivityFromRecents", taskKey, options)
                            closeTaskbarFloatingViews(context, lpparam.classLoader)
                            param.result = null
                            return
                        } catch (t: Throwable) {
                            XposedBridge.log("PinnedTaskbar: startActivityFromRecents small window error: $t")
                        }
                    }

                    if (originalIntent != null) {
                        try {
                            val newIntent = Intent(originalIntent)
                            newIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            context.startActivity(newIntent, createFloatingActivityOptions().toBundle())
                            closeTaskbarFloatingViews(context, lpparam.classLoader)
                            param.result = null
                            return
                        } catch (t: Throwable) {
                            XposedBridge.log("PinnedTaskbar: startActivity small window error: $t")
                        }
                    }
                }
            }
        )
    } catch (t: Throwable) {
        XposedBridge.log("PinnedTaskbar: Failed to hook onTaskbarIconClicked: $t")
    }

    // 拦截应用图标启动 (WorkspaceItemInfo / AppInfo)：已以小窗或全屏打开则最小化，否则以小窗打开
    try {
        XposedHelpers.findAndHookMethod(
            "com.android.launcher3.taskbar.TaskbarActivityContext",
            lpparam.classLoader,
            "startItemInfoActivity",
            "com.android.launcher3.model.data.ItemInfo",
            object : XC_MethodReplacement() {
                override fun replaceHookedMethod(param: MethodHookParam): Any? {
                    try {
                        val context = param.thisObject as Context
                        val itemInfo = param.args[0] ?: return null
                        val targetInfo = extractItemTargetInfo(itemInfo) ?: return null
                        val targetPackage = targetInfo.packageName
                        val targetUserId = targetInfo.userId
                        val originalIntent = targetInfo.intent

                        if (targetPackage.isNotEmpty() && targetPackage != "com.android.launcher") {
                            val displayId = try { context.display.displayId } catch (_: Throwable) { 0 }
                            if (tryMinimizeRunningTask(
                                    lpparam.classLoader, targetPackage, targetUserId, displayId
                                )
                            ) {
                                return null
                            }
                        }

                        if (originalIntent == null) {
                            XposedBridge.log("TaskbarHook: Intent is null")
                            return null
                        }

                        val newIntent = Intent(originalIntent)
                        newIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        val bundle = createFloatingActivityOptions().toBundle()
                        val userHandle = try {
                            XposedHelpers.getObjectField(itemInfo, "user") as? UserHandle
                        } catch (_: Throwable) { null }
                        if (userHandle == null || userHandle == Process.myUserHandle()) {
                            context.startActivity(newIntent, bundle)
                        } else {
                            val launcherApps = context.getSystemService(LauncherApps::class.java)
                            val targetComponent = try {
                                XposedHelpers.callMethod(itemInfo, "getTargetComponent") as? ComponentName
                            } catch (_: Throwable) { null }
                            val component = newIntent.component ?: targetComponent
                            if (launcherApps != null && component != null) {
                                launcherApps.startMainActivity(component, userHandle, newIntent.sourceBounds, bundle)
                            } else {
                                context.startActivity(newIntent, bundle)
                            }
                        }
                    } catch (t: Throwable) {
                        XposedBridge.log(t)
                    }
                    return null
                }
            })
    } catch (t: Throwable) {
        XposedBridge.log(t)
    }
}

private data class TargetInfo(
    val packageName: String,
    val userId: Int,
    val intent: Intent?,
    val taskKey: Any?
)

private fun extractTaskTargetInfo(tag: Any): TargetInfo? {
    try {
        val key = XposedHelpers.getObjectField(tag, "key") ?: return null
        val userId = XposedHelpers.getIntField(key, "userId")
        val baseIntent = XposedHelpers.getObjectField(key, "baseIntent") as? Intent
        val targetPkg = baseIntent?.component?.packageName ?: baseIntent?.`package` ?: ""
        return TargetInfo(targetPkg, userId, baseIntent, key)
    } catch (t: Throwable) {
        XposedBridge.log("PinnedTaskbar: extractTaskTargetInfo error: $t")
    }
    return null
}

private fun extractItemTargetInfo(itemInfo: Any): TargetInfo? {
    try {
        val originalIntent = try {
            XposedHelpers.callMethod(itemInfo, "getIntent") as? Intent
        } catch (_: Throwable) { null }
        val targetComponent = try {
            XposedHelpers.callMethod(itemInfo, "getTargetComponent") as? ComponentName
        } catch (_: Throwable) { null }
        val targetPackage = targetComponent?.packageName
            ?: originalIntent?.component?.packageName
            ?: originalIntent?.`package`
            ?: (try { XposedHelpers.callMethod(itemInfo, "getTargetPackage") as? String } catch (_: Throwable) { null })
            ?: ""
        val userHandle = try {
            XposedHelpers.getObjectField(itemInfo, "user") as? UserHandle
        } catch (_: Throwable) { null } ?: Process.myUserHandle()
        val userId = try {
            XposedHelpers.callMethod(userHandle, "getIdentifier") as Int
        } catch (_: Throwable) { -1 }

        return TargetInfo(targetPackage, userId, originalIntent, null)
    } catch (t: Throwable) {
        XposedBridge.log("PinnedTaskbar: extractItemTargetInfo error: $t")
    }
    return null
}

private fun closeTaskbarFloatingViews(context: Context, classLoader: ClassLoader?) {
    try {
        val afvClass = XposedHelpers.findClass("com.android.launcher3.AbstractFloatingView", classLoader)
        XposedHelpers.callStaticMethod(afvClass, "closeAllOpenViews", context)
    } catch (_: Throwable) {}
}

private fun createFloatingActivityOptions(): ActivityOptions {
    val options = ActivityOptions.makeBasic()
    try {
        val method = ActivityOptions::class.java.getMethod(
            "setLaunchWindowingMode", Int::class.javaPrimitiveType
        )
        method.invoke(options, 100)
    } catch (e: Exception) {
        XposedBridge.log("TaskbarHook: Failed to set windowing mode: $e")
    }
    return options
}

private data class RunningTaskMatch(
    val taskId: Int,
    val isFlexible: Boolean
)

private fun tryMinimizeRunningTask(
    classLoader: ClassLoader?, targetPackage: String, targetUserId: Int, displayId: Int
): Boolean {
    val match = findRunningTask(classLoader, targetPackage, targetUserId, displayId) ?: return false
    return if (match.isFlexible) {
        moveFlexibleTaskToBack(classLoader, match.taskId)
    } else {
        moveFullscreenTaskToBack(classLoader, match.taskId)
    }
}

private fun getVisibleTaskIds(classLoader: ClassLoader?, displayId: Int): Set<Int>? {
    return try {
        val oatmsClass = XposedHelpers.findClass(
            "android.app.OplusActivityTaskManager", classLoader
        )
        val oatm = XposedHelpers.callStaticMethod(oatmsClass, "getInstance")
        val tasks = XposedHelpers.callMethod(oatm, "getVisibleTasks", displayId) as? List<*>
            ?: return null
        val ids = HashSet<Int>(tasks.size)
        for (task in tasks) {
            if (task == null) continue
            val taskId = XposedHelpers.getIntField(task, "taskId")
            if (taskId > 0) ids.add(taskId)
        }
        ids
    } catch (_: Throwable) {
        null
    }
}

private fun findRunningTask(
    classLoader: ClassLoader?, targetPackage: String, targetUserId: Int, displayId: Int
): RunningTaskMatch? {
    val visibleTaskIds = getVisibleTaskIds(classLoader, displayId)
    var fullscreenMatch: RunningTaskMatch? = null

    try {
        val oamClass = XposedHelpers.findClass("android.app.OplusActivityManager", classLoader)
        val oam = XposedHelpers.newInstance(oamClass)
        val topAppInfos =
            XposedHelpers.callMethod(oam, "getAllTopAppInfos") as? List<*>
        if (topAppInfos != null) {
            for (appInfo in topAppInfos) {
                if (appInfo == null) continue
                val windowingMode = XposedHelpers.getIntField(appInfo, "windowingMode")
                val activityType = XposedHelpers.getIntField(appInfo, "activityType")
                val isFlexible = windowingMode == 100
                val isFullscreen = windowingMode == 1 && activityType == 1
                if (!isFlexible && !isFullscreen) continue

                val appDisplayId = XposedHelpers.getIntField(appInfo, "displayId")
                if (appDisplayId != displayId) continue
                val taskId = XposedHelpers.getIntField(appInfo, "taskId")
                if (taskId <= 0) continue
                if (visibleTaskIds != null && !visibleTaskIds.contains(taskId)) continue
                val appUserId = XposedHelpers.getIntField(appInfo, "userId")
                if (targetUserId != -1 && appUserId != targetUserId) continue

                val extension = XposedHelpers.getObjectField(appInfo, "extension") as? Bundle
                val originPkg = try {
                    extension?.getParcelable("getOriginActivity", ComponentName::class.java)?.packageName
                } catch (_: Throwable) {
                    @Suppress("DEPRECATION")
                    extension?.getParcelable<ComponentName>("getOriginActivity")?.packageName
                }
                val rootPkg = try {
                    extension?.getParcelable("getRootActivity", ComponentName::class.java)?.packageName
                } catch (_: Throwable) {
                    @Suppress("DEPRECATION")
                    extension?.getParcelable<ComponentName>("getRootActivity")?.packageName
                }
                val appInfoPkg = (XposedHelpers.getObjectField(
                    appInfo, "appInfo"
                ) as? ApplicationInfo)?.packageName
                val topActivityPkg = (XposedHelpers.getObjectField(
                    appInfo, "topActivity"
                ) as? ComponentName)?.packageName
                val pkg = originPkg ?: rootPkg ?: appInfoPkg ?: topActivityPkg

                if (pkg == targetPackage) {
                    if (isFlexible) {
                        return RunningTaskMatch(taskId, isFlexible = true)
                    } else if (fullscreenMatch == null) {
                        fullscreenMatch = RunningTaskMatch(taskId, isFlexible = false)
                    }
                }
            }
        }
    } catch (t: Throwable) {
        XposedBridge.log("TaskbarHook: findRunningTask error: $t")
    }

    if (fullscreenMatch != null) return fullscreenMatch

    // 备用机制：从 ActivityManagerWrapper.getRunningTasks 检索可见小窗/全屏任务
    try {
        val amwClass = XposedHelpers.findClass(
            "com.android.systemui.shared.system.ActivityManagerWrapper", classLoader
        )
        val amw = XposedHelpers.callStaticMethod(amwClass, "getInstance")
        val tasks = XposedHelpers.callMethod(amw, "getRunningTasks", false, 15) as? Array<*>
        if (tasks != null) {
            for (task in tasks) {
                if (task == null) continue
                val taskId = XposedHelpers.getIntField(task, "taskId")
                if (taskId <= 0) continue
                if (visibleTaskIds != null && !visibleTaskIds.contains(taskId)) continue
                val isVisible = try {
                    XposedHelpers.getBooleanField(task, "isVisible")
                } catch (_: Throwable) {
                    visibleTaskIds != null
                }
                if (!isVisible) continue

                val winConfig = try {
                    XposedHelpers.getObjectField(
                        XposedHelpers.getObjectField(task, "configuration"), "windowConfiguration"
                    )
                } catch (_: Throwable) { null }
                val winMode = try {
                    if (winConfig != null) XposedHelpers.callMethod(winConfig, "getWindowingMode") as Int
                    else XposedHelpers.getIntField(task, "windowingMode")
                } catch (_: Throwable) { 0 }
                val actType = try {
                    if (winConfig != null) XposedHelpers.callMethod(winConfig, "getActivityType") as Int
                    else XposedHelpers.getIntField(task, "activityType")
                } catch (_: Throwable) { 1 }
                val isFlexible = winMode == 100
                val isFullscreen = winMode == 1 && actType == 1
                if (!isFlexible && !isFullscreen) continue

                val baseActivity = XposedHelpers.getObjectField(task, "baseActivity") as? ComponentName
                val topActivity = XposedHelpers.getObjectField(task, "topActivity") as? ComponentName
                val taskUserId = XposedHelpers.getIntField(task, "userId")
                if (targetUserId != -1 && taskUserId != targetUserId) continue
                if (baseActivity?.packageName == targetPackage || topActivity?.packageName == targetPackage) {
                    if (isFlexible) {
                        return RunningTaskMatch(taskId, isFlexible = true)
                    } else if (fullscreenMatch == null) {
                        fullscreenMatch = RunningTaskMatch(taskId, isFlexible = false)
                    }
                }
            }
        }
    } catch (_: Throwable) {}

    return fullscreenMatch
}

private fun moveFullscreenTaskToBack(classLoader: ClassLoader?, taskId: Int): Boolean {
    return try {
        val oatmsClass = XposedHelpers.findClass(
            "android.app.OplusActivityTaskManager", classLoader
        )
        val oatm = XposedHelpers.callStaticMethod(oatmsClass, "getInstance")
        XposedHelpers.callMethod(oatm, "moveTaskToBack", taskId, false)
        true
    } catch (t: Throwable) {
        XposedBridge.log("TaskbarHook: moveFullscreenTaskToBack error: $t")
        false
    }
}

private fun moveFlexibleTaskToBack(classLoader: ClassLoader?, taskId: Int): Boolean {
    return try {
        val fwmClass = XposedHelpers.findClass(
            "com.oplus.flexiblewindow.FlexibleWindowManager", classLoader
        )
        val fwm = XposedHelpers.callStaticMethod(fwmClass, "getInstance")
        val method = XposedHelpers.findMethodExact(
            fwmClass,
            "notifyFlexibleTaskEvent",
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
            Bundle::class.java
        )
        method.invoke(fwm, taskId, 2003, null)
        true
    } catch (t: Throwable) {
        XposedBridge.log("TaskbarHook: moveFlexibleTaskToBack error: $t")
        false
    }
}
