package com.xjyzs.oplusoptimizations.hooks

import android.app.ActivityOptions
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.Point
import android.graphics.Rect
import android.os.Bundle
import android.util.ArrayMap
import android.view.View
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage
import java.util.concurrent.ConcurrentHashMap
import java.util.function.Consumer
import kotlin.math.roundToInt

private const val ZOOM_LAUNCH_FLAG_MINI = 9
private const val ZOOM_LAUNCH_FLAG_MINI_FROM_RECENTS = 2
private const val ZOOM_LAUNCH_FLAG_NOTIFICATION = 5
private const val ZOOM_LAUNCH_FLAG_HANDWRITING = 11
private const val ZOOM_LAUNCH_FLAG_FULL_TO_MINI = 19
private const val ZOOM_STATE_NORMAL = 1
private const val ZOOM_STATE_MINI = 2
private const val FLAG_EDGE_BOTTOM = 8
private const val PINCH_THRESHOLD_SCALE_PAD = 0.74f
private const val DEFAULT_LAUNCH_WIDTH_RATIO = 0.735f
private const val DEFAULT_LAUNCH_HEIGHT_RATIO = 0.735f
private const val SCREEN_ORIENTATION_UNSET = -2

private data class RememberedWindowState(
    val bounds: Rect, val screenWidth: Int, val screenHeight: Int
)

private val sRememberedBounds = ConcurrentHashMap<String, RememberedWindowState>()
private val sMiniLastScreenSize = ConcurrentHashMap<Int, Point>()
private val sInRecentToMiniTransition = ThreadLocal<Boolean>()
private val sCurrentAppIsFixedPortrait = ThreadLocal<Boolean>()
private val sDragZoomScaleOverride = ThreadLocal<Float>()

fun hookFreeWindow(lpparam: XC_LoadPackage.LoadPackageParam) {
    val cl = lpparam.classLoader
    val zoomDisplayClass =
        XposedHelpers.findClassIfExists("com.android.server.wm.OplusZoomDisplay", cl)
    val zoomWindowUtilClass =
        XposedHelpers.findClassIfExists("com.android.server.wm.OplusZoomWindowUtil", cl)
    val flexibleWindowUtilsClass =
        XposedHelpers.findClassIfExists("com.android.server.wm.FlexibleWindowUtils", cl)

    try {
        val targetClass = XposedHelpers.findClass(
            "com.android.server.wm.OplusFlexibleTaskLayoutPolicy", cl
        )

        XposedBridge.hookAllMethods(
            targetClass, "getTaskRealSize", object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    if (sCurrentAppIsFixedPortrait.get() != false) return

                    val policy = param.thisObject
                    // 获取当前屏幕真实的宽高
                    val sw = XposedHelpers.getIntField(policy, "mScreenWidth")
                    val sh = XposedHelpers.getIntField(policy, "mScreenHeight")

                    if (sw > 0 && sh > 0) {
                        val isDeviceLandscape = sw > sh
                        // 计算设备物理比例（长边/短边，系统会自动处理 >1 还是 <1）
                        val deviceRatio = sw.coerceAtLeast(sh).toFloat() / sw.coerceAtMost(
                            sh
                        ) + 0.03.toFloat()
                        param.args[0] = isDeviceLandscape
                        param.args[1] = deviceRatio
                    }
                }
            })

        XposedHelpers.findAndHookMethod(
            targetClass,
            "updateLaunchBoundsAndCalScale",
            "com.android.server.wm.Task",
            ArrayMap::class.java,
            Rect::class.java,
            Boolean::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
            Float::class.javaPrimitiveType,
            object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    pushFixedPortraitState(param, resolveIsFixedPortraitFromTask(param.args[0]))
                }

                override fun afterHookedMethod(param: MethodHookParam) {
                    popFixedPortraitState(param)
                }
            })

        // 启动及恢复默认布局时统一扩大默认尺寸并设置 scale = 1.0f
        XposedHelpers.findAndHookMethod(
            targetClass,
            "calcLaunchBounds",
            Rect::class.java,
            ArrayList::class.java,
            Boolean::class.javaPrimitiveType,
            "com.android.server.wm.FlexibleTaskInfo",
            Int::class.javaPrimitiveType,
            object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val flag = param.args[4] as Int
                    if (flag == ZOOM_LAUNCH_FLAG_MINI || flag == ZOOM_LAUNCH_FLAG_MINI_FROM_RECENTS || flag == ZOOM_LAUNCH_FLAG_FULL_TO_MINI || sInRecentToMiniTransition.get() == true) return
                    val taskInfo = param.args[3] ?: return
                    val isFreeRatio =
                        XposedHelpers.callMethod(taskInfo, "isSupportFreeRatio") as? Boolean
                            ?: false
                    val scale = XposedHelpers.callMethod(taskInfo, "getScale") as? Float ?: return
                    val infoBounds = XposedHelpers.callMethod(taskInfo, "getLaunchBounds") as? Rect
                    if (isFreeRatio && infoBounds != null && !infoBounds.isEmpty) {
                        if (scale == 0.8f) {
                            XposedHelpers.callMethod(taskInfo, "setScale", 1.0f)
                        }
                        return
                    }

                    val policy = param.thisObject
                    val screenWidth = XposedHelpers.getIntField(policy, "mScreenWidth")
                    val screenHeight = XposedHelpers.getIntField(policy, "mScreenHeight")
                    if (screenWidth <= 0 || screenHeight <= 0) return

                    val fixedLandscape = param.args[2] as Boolean
                    val ratio = XposedHelpers.callMethod(taskInfo, "getRatio") as? Float ?: return
                    val baseSize = XposedHelpers.callMethod(
                        policy, "getTaskRealSize", fixedLandscape, ratio
                    ) as? Point ?: return
                    if (baseSize.x <= 0 || baseSize.y <= 0) return

                    val aspect = baseSize.x.toFloat() / baseSize.y.toFloat()
                    val marginRight = XposedHelpers.getIntField(policy, "mSecurityMarginRight")
                    val statusBarFrame =
                        XposedHelpers.getObjectField(policy, "mStatusBarFrame") as? Rect
                    val statusBarHeight = statusBarFrame?.height() ?: 0
                    val maxAvailW = (screenWidth - marginRight * 2).coerceAtLeast(300)
                    val maxAvailH = (screenHeight - statusBarHeight).coerceAtLeast(300)

                    val targetMaxW =
                        (screenWidth * DEFAULT_LAUNCH_WIDTH_RATIO).toInt().coerceAtMost(maxAvailW)
                    val targetMaxH =
                        (screenHeight * DEFAULT_LAUNCH_HEIGHT_RATIO).toInt().coerceAtMost(maxAvailH)
                    var targetW = targetMaxW
                    var targetH = (targetW / aspect).roundToInt()
                    if (targetH > targetMaxH) {
                        targetH = targetMaxH
                        targetW = (targetH * aspect).roundToInt()
                    }
                    if (targetW > 0 && targetH > 0) {
                        XposedHelpers.callMethod(taskInfo, "setSupportFreeRatio", true)
                        XposedHelpers.callMethod(
                            taskInfo, "setLaunchBounds", Rect(0, 0, targetW, targetH)
                        )
                        XposedHelpers.callMethod(taskInfo, "setScale", 1.0f)
                    }
                }

                override fun afterHookedMethod(param: MethodHookParam) {
                    val flag = param.args[4] as Int
                    if (flag == ZOOM_LAUNCH_FLAG_MINI || flag == ZOOM_LAUNCH_FLAG_MINI_FROM_RECENTS || flag == ZOOM_LAUNCH_FLAG_FULL_TO_MINI || sInRecentToMiniTransition.get() == true) return
                    val launchBounds = param.args[0] as? Rect ?: return
                    val taskInfo = param.args[3] ?: return
                    val scale = XposedHelpers.callMethod(taskInfo, "getScale") as? Float ?: return
                    if (!launchBounds.isEmpty && scale > 0.0f && scale != 1.0f) {
                        launchBounds.right =
                            launchBounds.left + (launchBounds.width() * scale).roundToInt()
                        launchBounds.bottom =
                            launchBounds.top + (launchBounds.height() * scale).roundToInt()
                        XposedHelpers.callMethod(taskInfo, "setScale", 1.0f)
                    } else if (scale != 1.0f) {
                        XposedHelpers.callMethod(taskInfo, "setScale", 1.0f)
                    }
                }
            })

        // 防止超屏限制回退成矩阵缩放
        XposedHelpers.findAndHookMethod(
            targetClass,
            "calcRealSizeOrScale",
            "com.android.server.wm.Task",
            "com.android.server.wm.FlexibleTaskInfo",
            Point::class.java,
            Point::class.java,
            Float::class.javaPrimitiveType,
            object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val task = param.args[0]
                    if (isTaskMiniState(task)) return
                    val taskInfo = param.args[1]
                    val visibleSize = param.args[2] as? Point ?: return
                    val realSize = param.args[3] as? Point ?: return
                    realSize.x = visibleSize.x
                    realSize.y = visibleSize.y
                    if (taskInfo != null) {
                        XposedHelpers.callMethod(taskInfo, "setScale", 1.0f)
                    }
                    if (task != null) {
                        setTaskExtScale(task, 1.0f)
                    }
                    param.result = 1.0f
                }
            })

        // 屏幕旋转或显示变更时，正常态保持 scale = 1.0f 并将新尺寸限制在屏幕范围内；迷你窗同步映射到新屏幕可视区域
        XposedHelpers.findAndHookMethod(
            targetClass,
            "layoutLaunchBoundsWhenDisplayChanged",
            "com.android.server.wm.Task",
            ArrayMap::class.java,
            Rect::class.java,
            ArrayList::class.java,
            Float::class.javaPrimitiveType,
            Bundle::class.java,
            object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    pushFixedPortraitState(param, resolveIsFixedPortraitFromTask(param.args[0]))
                    val launchBounds = param.args[2] as? Rect
                    if (launchBounds != null) {
                        param.setObjectExtra("oldLaunchBounds", Rect(launchBounds))
                    }
                    val task = param.args[0]
                    val argScale = (param.args[4] as? Float) ?: 1.0f
                    val extScale = if (task != null) getTaskExtScale(task) else argScale
                    param.setObjectExtra("oldScale", if (extScale > 0.0f) extScale else argScale)
                }

                override fun afterHookedMethod(param: MethodHookParam) {
                    try {
                        val task = param.args[0] ?: return
                        val launchBounds = param.args[2] as? Rect ?: return
                        val bundle = param.args[5] as? Bundle
                        val isMiniState = bundle?.getBoolean("is_mini_state", false) ?: false
                        val screenWidth =
                            XposedHelpers.getIntField(param.thisObject, "mScreenWidth")
                        val screenHeight =
                            XposedHelpers.getIntField(param.thisObject, "mScreenHeight")
                        val taskId = try {
                            XposedHelpers.getIntField(task, "mTaskId")
                        } catch (_: Throwable) {
                            -1
                        }

                        if (isMiniState || isTaskMiniState(task)) {
                            if (screenWidth <= 0 || screenHeight <= 0) return
                            val oldBounds = param.getObjectExtra("oldLaunchBounds") as? Rect
                            if ((launchBounds.isEmpty || launchBounds.width() <= 0 || launchBounds.height() <= 0) && oldBounds != null && !oldBounds.isEmpty) {
                                launchBounds.set(oldBounds)
                            }
                            if (launchBounds.isEmpty || launchBounds.width() <= 0 || launchBounds.height() <= 0) return

                            val oldScale = ((param.getObjectExtra("oldScale") as? Float) ?: 0.25f)
                            var curScale = getTaskExtScale(task)
                            if (curScale !in 0.08f..0.75f) {
                                curScale = if (oldScale in 0.08f..0.75f) oldScale else 0.25f
                                setTaskExtScale(task, curScale)
                            }

                            val zoomDisplay = try {
                                if (zoomDisplayClass != null) {
                                    XposedHelpers.callStaticMethod(zoomDisplayClass, "getInstance")
                                } else {
                                    null
                                }
                            } catch (_: Throwable) {
                                null
                            }
                            val leftMargin = (try {
                                if (zoomDisplay != null) XposedHelpers.callMethod(
                                    zoomDisplay, "getLeftRightLimitInMini"
                                ) as? Int else null
                            } catch (_: Throwable) {
                                null
                            }) ?: 24
                            val topMargin = (try {
                                if (zoomDisplay != null) XposedHelpers.callMethod(
                                    zoomDisplay, "getTopBottomLimitInMini"
                                ) as? Int else null
                            } catch (_: Throwable) {
                                null
                            }) ?: 48

                            val visW =
                                (launchBounds.width() * curScale).roundToInt().coerceAtLeast(1)
                            val visH =
                                (launchBounds.height() * curScale).roundToInt().coerceAtLeast(1)
                            val srcBounds =
                                if (oldBounds != null && !oldBounds.isEmpty) oldBounds else launchBounds
                            val oldVisScale = if (oldScale in 0.08f..0.75f) oldScale else curScale
                            val oldVisW =
                                (srcBounds.width() * oldVisScale).roundToInt().coerceAtLeast(1)
                            val oldVisH =
                                (srcBounds.height() * oldVisScale).roundToInt().coerceAtLeast(1)

                            val trackedPrev =
                                if (taskId != -1) sMiniLastScreenSize[taskId] else null
                            val prevW: Int
                            val prevH: Int
                            if (trackedPrev != null && trackedPrev.x > 0 && trackedPrev.y > 0) {
                                prevW = trackedPrev.x
                                prevH = trackedPrev.y
                            } else {
                                val zdLastW = try {
                                    if (zoomDisplay != null) XposedHelpers.callMethod(
                                        zoomDisplay, "getLastScreenWidth"
                                    ) as? Int ?: 0 else 0
                                } catch (_: Throwable) {
                                    0
                                }
                                val zdLastH = try {
                                    if (zoomDisplay != null) XposedHelpers.callMethod(
                                        zoomDisplay, "getLastScreenHeight"
                                    ) as? Int ?: 0 else 0
                                } catch (_: Throwable) {
                                    0
                                }
                                if (zdLastW > 0 && zdLastH > 0 && (zdLastW != screenWidth || zdLastH != screenHeight)) {
                                    prevW = zdLastW
                                    prevH = zdLastH
                                } else if (screenWidth != screenHeight) {
                                    prevW = screenHeight
                                    prevH = screenWidth
                                } else {
                                    prevW = screenWidth
                                    prevH = screenHeight
                                }
                            }

                            val minLeft =
                                leftMargin.coerceAtMost((screenWidth - visW).coerceAtLeast(0))
                            val maxLeft = (screenWidth - leftMargin - visW).coerceAtLeast(minLeft)
                            val minTop =
                                topMargin.coerceAtMost((screenHeight - visH).coerceAtLeast(0))
                            val maxTop = (screenHeight - topMargin - visH).coerceAtLeast(minTop)

                            val newLeft: Int
                            val newTop: Int
                            if (prevW != screenWidth || prevH != screenHeight) {
                                val oldAvailW = (prevW - leftMargin * 2 - oldVisW).coerceAtLeast(1)
                                val oldAvailH = (prevH - topMargin * 2 - oldVisH).coerceAtLeast(1)
                                val relX =
                                    ((srcBounds.left - leftMargin).toFloat() / oldAvailW.toFloat()).coerceIn(
                                        0.0f, 1.0f
                                    )
                                val relY =
                                    ((srcBounds.top - topMargin).toFloat() / oldAvailH.toFloat()).coerceIn(
                                        0.0f, 1.0f
                                    )
                                newLeft =
                                    (minLeft + (relX * (maxLeft - minLeft)).roundToInt()).coerceIn(
                                        minLeft, maxLeft
                                    )
                                newTop =
                                    (minTop + (relY * (maxTop - minTop)).roundToInt()).coerceIn(
                                        minTop, maxTop
                                    )
                            } else {
                                newLeft = launchBounds.left.coerceIn(minLeft, maxLeft)
                                newTop = launchBounds.top.coerceIn(minTop, maxTop)
                            }
                            launchBounds.offsetTo(newLeft, newTop)

                            val boundsMap = param.args[1] as? ArrayMap<Int, Rect>
                            if (boundsMap != null && taskId != -1 && boundsMap.containsKey(taskId)) {
                                boundsMap[taskId] = Rect(launchBounds)
                            }
                            if (taskId != -1) {
                                sMiniLastScreenSize[taskId] = Point(screenWidth, screenHeight)
                            }
                            return
                        }

                        if (taskId != -1) {
                            sMiniLastScreenSize.remove(taskId)
                        }
                        val curScale = getTaskExtScale(task)
                        if (curScale > 0.0f && curScale != 1.0f && !launchBounds.isEmpty) {
                            launchBounds.right =
                                launchBounds.left + (launchBounds.width() * curScale).roundToInt()
                            launchBounds.bottom =
                                launchBounds.top + (launchBounds.height() * curScale).roundToInt()
                        }
                        if (screenWidth > 0 && screenHeight > 0 && !launchBounds.isEmpty) {
                            if (launchBounds.width() > screenWidth) {
                                launchBounds.left = 0
                                launchBounds.right = screenWidth
                            }
                            if (launchBounds.height() > screenHeight) {
                                launchBounds.top = 0
                                launchBounds.bottom = screenHeight
                            }
                        }
                        if (curScale != 1.0f) setTaskExtScale(task, 1.0f)
                    } finally {
                        popFixedPortraitState(param)
                    }
                }
            })
    } catch (e: Throwable) {
        XposedBridge.log("Hook OplusFlexibleTaskLayoutPolicy Error: $e")
    }

    try {
        XposedHelpers.findAndHookMethod(
            "com.android.server.wm.FlexibleWindowManagerService",
            cl,
            "calculateFlexibleWindowBounds",
            Intent::class.java,
            Int::class.java,
            "com.android.server.wm.DisplayContent",
            ActivityInfo::class.java,
            Int::class.java,
            object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val intent = param.args[0] as? Intent
                    if (intent == null || intent.getIntExtra(
                            "androidx.activity.LaunchScenario", -1
                        ) != 1
                    ) {
                        return
                    }
                    val appOrientation = param.args[1] as Int
                    val dc = param.args[2]
                    val activityInfo = param.args[3] as? ActivityInfo
                    val isFixedPortrait = resolveIsFixedPortraitForBoundsQuery(
                        param.thisObject, intent, appOrientation, activityInfo
                    )
                    pushFixedPortraitState(param, isFixedPortrait)
                    if (isDisplayContentLandscape(
                            dc, zoomDisplayClass
                        ) && !isFixedPortrait && !isFixedLandscapeOrientation(appOrientation)
                    ) {
                        param.args[1] = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
                    }
                }

                override fun afterHookedMethod(param: MethodHookParam) {
                    val intent = param.args[0] as? Intent
                    if (intent == null || intent.getIntExtra(
                            "androidx.activity.LaunchScenario", -1
                        ) != 1
                    ) {
                        return
                    }
                    val isFixedPortrait =
                        (param.getObjectExtra("curFixedPortrait") as? Boolean) ?: true
                    popFixedPortraitState(param)

                    val bundle = param.result as? Bundle ?: return
                    val displayContent = param.args[2] ?: return
                    val displayInfo =
                        XposedHelpers.callMethod(displayContent, "getDisplayInfo") ?: return
                    val sw = XposedHelpers.getIntField(displayInfo, "logicalWidth")
                    val sh = XposedHelpers.getIntField(displayInfo, "logicalHeight")
                    if (sw <= 0 || sh <= 0) return

                    val launchBounds =
                        bundle.getParcelable("androidx.flexible.LaunchBounds", Rect::class.java)
                    if (sw > sh && !isFixedPortrait) {
                        if (bundle.getInt(
                                "androidx.flexible.ResizeMode", 0
                            ) != 0 || (launchBounds != null && !launchBounds.isEmpty)
                        ) {
                            bundle.putInt("androidx.flexible.ResizeMode", 1)
                        }
                        bundle.putFloat("androidx.flexible.CompatRatio", 0.5625f)
                    }

                    val zdClass = zoomDisplayClass ?: return
                    val zoomDisplay = XposedHelpers.callStaticMethod(
                        zdClass, "getInstance"
                    ) ?: return
                    val rightLimit = XposedHelpers.callMethod(
                        zoomDisplay, "getLeftRightLimitInMini"
                    ) as? Int ?: 24
                    val topLimit = XposedHelpers.callMethod(
                        zoomDisplay, "getTopBottomLimitInMini"
                    ) as? Int ?: 48

                    if (launchBounds != null && !launchBounds.isEmpty && launchBounds.width() > 0 && launchBounds.height() > 0) {
                        val isLaunchLand = launchBounds.width() > launchBounds.height()
                        val ratios = if (isLaunchLand) 0.5625f else 1.7777778f
                        val miniW = (XposedHelpers.callMethod(
                            zoomDisplay, "getCurrentRatioMiniVisualWidth", ratios
                        ) as? Int ?: 0).toFloat()
                        if (miniW > 0.0f) {
                            val scale = (if (isLaunchLand) {
                                miniW / launchBounds.width().toFloat()
                            } else {
                                (miniW * ratios) / launchBounds.height().toFloat()
                            }).coerceIn(0.08f, 0.75f)
                            val visWidth = (launchBounds.width() * scale).roundToInt()
                            val visHeight = (launchBounds.height() * scale).roundToInt()
                            val right = sw - rightLimit
                            val left = (right - visWidth).coerceAtLeast(0)
                            val miniRect = Rect(left, topLimit, right, topLimit + visHeight)
                            bundle.putParcelable("flexible_window_mini_rect", miniRect)
                        }
                    } else if (sw > sh && !isFixedPortrait) {
                        val miniWidth = XposedHelpers.callMethod(
                            zoomDisplay, "getCurrentRatioMiniVisualWidth", 0.5625f
                        ) as? Int ?: 0
                        if (miniWidth > 0) {
                            val right = sw - rightLimit
                            val left = (right - miniWidth).coerceAtLeast(0)
                            val miniHeight = (miniWidth * 0.5625f).toInt()
                            bundle.putParcelable(
                                "flexible_window_mini_rect",
                                Rect(left, topLimit, right, topLimit + miniHeight)
                            )
                        }
                    }
                }
            })

        // 防止子 Activity 请求固定方向导致自由窗被系统强行旋转
        XposedHelpers.findAndHookMethod(
            "com.android.server.wm.FlexibleWindowManagerService",
            cl,
            "resizeTaskOrientation",
            Int::class.javaPrimitiveType,
            "com.android.server.wm.Task",
            Boolean::class.javaPrimitiveType,
            object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    if (isSplitScreenTask(param.args[1])) return
                    param.result = -2
                }
            })

        // 从最近任务/全屏切换至自由窗时区分普通自由窗与迷你窗
        XposedHelpers.findAndHookMethod(
            "com.android.server.wm.FlexibleWindowManagerService",
            cl,
            "toggleToFlexibleTask",
            "com.android.server.wm.Task",
            "com.android.server.wm.ActivityRecord",
            ActivityOptions::class.java,
            "com.android.server.wm.FlexibleTaskInfo",
            object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val options = param.args[2] as? ActivityOptions
                    val zoomFlag = getZoomLaunchFlag(zoomWindowUtilClass, options)
                    val isMini =
                        zoomFlag == ZOOM_LAUNCH_FLAG_MINI || zoomFlag == ZOOM_LAUNCH_FLAG_FULL_TO_MINI || zoomFlag == ZOOM_LAUNCH_FLAG_MINI_FROM_RECENTS || sInRecentToMiniTransition.get() == true

                    if (isMini) {
                        fixMiniFlexibleTaskInfo(zoomDisplayClass, param.args[3], options)
                        val task = param.args[0]
                        if (task != null) {
                            recordMiniScreenSizeFromZoomDisplay(zoomDisplayClass, task)
                        }
                    } else {
                        normalizeFlexibleTaskInfo(param.args[3])
                        val task = param.args[0]
                        if (task != null) {
                            clearMiniScreenSize(task)
                        }
                    }
                }
            })

        // 四指捏合手势结束进入自由窗时，launchBounds 已在手势侧为真实尺寸，设置 scale = 1.0f 避免二次缩放
        XposedHelpers.findAndHookMethod(
            "com.android.server.wm.FlexibleWindowManagerService",
            cl,
            "finishDragAnimAndStartFlexibleWin",
            Int::class.javaPrimitiveType,
            Rect::class.java,
            Int::class.javaPrimitiveType,
            Float::class.javaPrimitiveType,
            object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val bounds = param.args[1] as? Rect
                    if (bounds != null && !bounds.isEmpty) {
                        param.args[3] = 1.0f
                    }
                }
            })

        // 顶部三点拖拽转浮窗 (type == 3) 时保留传入的 launchScale，防止被 getDefaultFlexibleScale 覆盖导致闪回系统尺寸
        XposedHelpers.findAndHookMethod(
            "com.android.server.wm.FlexibleWindowManagerService",
            cl,
            "finishSplitDragAnimationAndStartFlexible",
            "com.android.server.wm.Task",
            Rect::class.java,
            Float::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
            String::class.java,
            object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val overrideScale = sDragZoomScaleOverride.get()
                    if (overrideScale != null && overrideScale > 0.0f) {
                        param.args[2] = overrideScale
                    }
                }
            })
    } catch (e: Throwable) {
        XposedBridge.log("Hook WMS Error: $e")
    }

    try {
        XposedHelpers.findAndHookMethod(
            "com.android.server.wm.OplusZoomWindowManagerService",
            cl,
            "finishDragAnimationAndStartZoom",
            Int::class.javaPrimitiveType,
            Rect::class.java,
            Int::class.javaPrimitiveType,
            Float::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
            object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    param.setObjectExtra("prevDragZoomScale", sDragZoomScaleOverride.get())
                    val type = param.args[4] as Int
                    val scale = param.args[3] as Float
                    if (type == 3 && scale > 0.0f) {
                        sDragZoomScaleOverride.set(scale)
                    }
                }

                override fun afterHookedMethod(param: MethodHookParam) {
                    val prev = param.getObjectExtra("prevDragZoomScale") as? Float
                    if (prev == null) {
                        sDragZoomScaleOverride.remove()
                    } else {
                        sDragZoomScaleOverride.set(prev)
                    }
                }
            })
    } catch (e: Throwable) {
        XposedBridge.log("Hook OplusZoomWindowManagerService Error: $e")
    }

    try {
        val policyClass =
            "com.android.server.oplus.input.exinputservice.globalgesture.OplusGestureAnimationManagerPolicy"

        // 强制手势动画方向与物理设备方向一致
        fun syncGesturePolicyOrientation(policy: Any) {
            if (XposedHelpers.getBooleanField(policy, "isHorizontalApp")) return
            val sw = XposedHelpers.getIntField(policy, "mScreenWidth")
            val sh = XposedHelpers.getIntField(policy, "mScreenHeight")
            if (sw > sh) {
                val topAppInfo = XposedHelpers.getObjectField(policy, "mTopAppInfo")
                if (topAppInfo != null) {
                    val ori = XposedHelpers.getIntField(topAppInfo, "orientation")
                    if (!isFixedPortraitOrientation(ori)) {
                        XposedHelpers.setBooleanField(policy, "isHorizontalApp", true)
                    }
                }
            }
        }

        // 纠正动画渲染过程与最终缩放判定
        XposedHelpers.findAndHookMethod(
            policyClass,
            cl,
            "updateFourDragAnimSurface",
            android.view.SurfaceControl.Transaction::class.java,
            Float::class.javaPrimitiveType,
            String::class.java,
            object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    syncGesturePolicyOrientation(param.thisObject)
                }
            })

        XposedHelpers.findAndHookMethod(
            policyClass, cl, "getZoomThresholdScale", object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    syncGesturePolicyOrientation(param.thisObject)
                }

                override fun afterHookedMethod(param: MethodHookParam) {
                    val isFlexible =
                        XposedHelpers.getBooleanField(param.thisObject, "mIsFlexibleEnabled")
                    if (isFlexible) {
                        param.result = PINCH_THRESHOLD_SCALE_PAD
                    }
                }
            })

        // 令捏合过程的裁剪框除以缩放阈值，确保松手预览与放大后的目标窗口尺寸一致
        XposedHelpers.findAndHookMethod(
            policyClass, cl, "calculatePinchZoomWindowCropWidth", object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val policy = param.thisObject
                    val isFlexible = XposedHelpers.getBooleanField(policy, "mIsFlexibleEnabled")
                    if (!isFlexible) return
                    val launchBounds =
                        XposedHelpers.getObjectField(policy, "mLaunchBounds") as? Rect ?: return
                    if (launchBounds.isEmpty) return
                    val initW = XposedHelpers.getIntField(policy, "mInitialWidth")
                    val initH = XposedHelpers.getIntField(policy, "mInitialHeight")
                    if (initW <= 0 || initH <= 0) return

                    val threshold =
                        (XposedHelpers.callMethod(policy, "getZoomThresholdScale") as? Float
                            ?: PINCH_THRESHOLD_SCALE_PAD).coerceIn(0.51f, 0.75f)
                    val cropW = (launchBounds.width() / threshold).roundToInt().coerceIn(1, initW)
                    val cropH = (launchBounds.height() / threshold).roundToInt().coerceIn(1, initH)
                    XposedHelpers.setIntField(policy, "mCurrentPinchCropWidth", cropW)
                    XposedHelpers.setIntField(policy, "mCurrentPinchCropHeight", cropH)
                }
            })

        // 自由窗模式下将最终裁剪区域直接设为屏幕居中的目标 mLaunchBounds
        XposedHelpers.findAndHookMethod(
            policyClass, cl, "updateRealCropRect", Rect::class.java, object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val policy = param.thisObject
                    val isFlexible = XposedHelpers.getBooleanField(policy, "mIsFlexibleEnabled")
                    if (!isFlexible) return
                    val launchBounds =
                        XposedHelpers.getObjectField(policy, "mLaunchBounds") as? Rect
                    val finalCrop = param.args[0] as? Rect
                    if (launchBounds != null && !launchBounds.isEmpty && finalCrop != null) {
                        val sw = XposedHelpers.getIntField(policy, "mScreenWidth")
                        val sh = XposedHelpers.getIntField(policy, "mScreenHeight")
                        val w = launchBounds.width()
                            .coerceAtMost(if (sw > 0) sw else launchBounds.width())
                        val h = launchBounds.height()
                            .coerceAtMost(if (sh > 0) sh else launchBounds.height())
                        val left =
                            if (sw > 0) ((sw - w) / 2).coerceAtLeast(0) else launchBounds.left
                        val top = if (sh > 0) ((sh - h) / 2).coerceAtLeast(0) else launchBounds.top
                        finalCrop.set(left, top, left + w, top + h)
                    }
                    param.result = null
                }
            })

    } catch (e: Throwable) {
        XposedBridge.log("Hook Gesture Animation Error: $e")
    }

    // 启用全设备、全应用自由比例与多比例缩放，并在启动参数组装时确保 scale = 1.0f
    try {
        val utilsClass = flexibleWindowUtilsClass
            ?: XposedHelpers.findClass("com.android.server.wm.FlexibleWindowUtils", cl)

        XposedHelpers.findAndHookMethod(
            utilsClass,
            "isFlexibleTaskInSupportFreeRatiosList",
            "com.android.server.wm.Task",
            object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    if (param.args[0] != null) {
                        param.result = true
                    }
                }
            })

        XposedHelpers.findAndHookMethod(
            utilsClass, "isSupportScaleByMultiRatiosWithDevicesType", object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    param.result = true
                }
            })

        XposedHelpers.findAndHookMethod(
            utilsClass,
            "setFlexibleTaskOptions",
            ActivityOptions::class.java,
            "com.android.server.wm.FlexibleTaskInfo",
            object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val options = param.args[0] as? ActivityOptions
                    val zoomFlag = getZoomLaunchFlag(zoomWindowUtilClass, options)
                    val isMini =
                        zoomFlag == ZOOM_LAUNCH_FLAG_MINI || zoomFlag == ZOOM_LAUNCH_FLAG_FULL_TO_MINI || zoomFlag == ZOOM_LAUNCH_FLAG_MINI_FROM_RECENTS || sInRecentToMiniTransition.get() == true

                    if (isMini) {
                        fixMiniFlexibleTaskInfo(zoomDisplayClass, param.args[1], options)
                    } else {
                        normalizeFlexibleTaskInfo(param.args[1])
                    }
                }
            })
    } catch (e: Throwable) {
        XposedBridge.log("Hook FlexibleWindowUtils Error: $e")
    }

    // 放开底部边缘 (flag == 8) 的自由比例拖拽，并在小屏/非全景模式下补全左右边缘触控区
    try {
        XposedHelpers.findAndHookMethod(
            "com.android.server.wm.FlexibleCaptionView",
            cl,
            "scaleFlexibleWithSameRatio",
            Int::class.javaPrimitiveType,
            object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val actionFlag = param.args[0] as Int
                    if (actionFlag == FLAG_EDGE_BOTTOM) {
                        param.result = false
                    }
                }
            })

        XposedHelpers.findAndHookMethod(
            "com.android.server.wm.FlexibleCaptionViewTouchRegionMgr",
            cl,
            "updateTouchRegionInFlexible",
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
            Boolean::class.javaPrimitiveType,
            Float::class.javaPrimitiveType,
            "com.android.server.wm.FlexibleCaptionView",
            Boolean::class.javaPrimitiveType,
            object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val scale = param.args[3] as Float
                    if (scale.isNaN() || scale <= 0.0f) return
                    val leftEdge = XposedHelpers.getObjectField(
                        param.thisObject, "mLeftEdgeScaleBoundRegion"
                    ) as? Rect ?: return
                    val rightEdge = XposedHelpers.getObjectField(
                        param.thisObject, "mRightEdgeScaleBoundRegion"
                    ) as? Rect ?: return
                    if (!leftEdge.isEmpty && !rightEdge.isEmpty) return

                    val context =
                        XposedHelpers.getObjectField(param.thisObject, "mContext") as? Context
                            ?: return
                    val height = param.args[0] as Int
                    val width = param.args[1] as Int
                    val isMiniState = param.args[2] as Boolean
                    val captionView = param.args[4] ?: return

                    val density = context.resources.displayMetrics.density
                    val invScale = 1.0f / scale
                    val dp25 = ((25.0f * density + 0.5f) * invScale).toInt()
                    val dp5 = ((5.0f * density + 0.5f) * invScale).toInt()
                    val toolbarFrame = if (!isMiniState) {
                        XposedHelpers.callMethod(captionView, "getToolbarModeFrame") as? View
                    } else {
                        null
                    }
                    val toolBarHeight = toolbarFrame?.height ?: 0
                    val regionHeight = if (toolBarHeight > 0) {
                        ((height - toolBarHeight) * 0.2f).toInt()
                    } else {
                        (height * 0.2f).toInt()
                    }
                    val top = if (toolBarHeight > 0) toolBarHeight else 0
                    if (leftEdge.isEmpty) {
                        leftEdge.set(-dp25, top, dp5, (height - regionHeight).coerceAtLeast(top))
                    }
                    if (rightEdge.isEmpty) {
                        rightEdge.set(
                            width - dp5,
                            top,
                            width + dp25,
                            (height - regionHeight).coerceAtLeast(top)
                        )
                    }
                }
            })
    } catch (e: Throwable) {
        XposedBridge.log("Hook FlexibleCaptionView Error: $e")
    }

    // 放宽缩放最大比例上限，并修复小屏/任意比例下的最小/最大缩放约束与 scale = 1.0f
    try {
        val zdClass = zoomDisplayClass ?: XposedHelpers.findClass(
            "com.android.server.wm.OplusZoomDisplay",
            cl
        )
        XposedHelpers.findAndHookMethod(
            zdClass, "getFreeRatioSupportMaxWidthProp", object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    param.result = 1.0f
                }
            })
        XposedHelpers.findAndHookMethod(
            zdClass, "getFreeRatioSupportMaxHeightProp", object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    param.result = 1.0f
                }
            })

        // 从底部手势拖入右上角迷你窗时约束迷你窗缩放比例，防止异常大缩放
        XposedHelpers.findAndHookMethod(
            zdClass,
            "getCurrRatioMiniFlexibleScale",
            Float::class.javaPrimitiveType,
            object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    if (sInRecentToMiniTransition.get() != true) return
                    val origScale = param.result as? Float ?: return
                    if (origScale > 0.65f) {
                        param.result = origScale.coerceAtMost(0.45f)
                    }
                }
            })
    } catch (e: Throwable) {
        XposedBridge.log("Hook OplusZoomDisplay Error: $e")
    }

    try {
        val scaleMgrClass =
            XposedHelpers.findClass("com.android.server.wm.FlexibleTaskScaleManager", cl)
        val taskClass = XposedHelpers.findClass("com.android.server.wm.Task", cl)
        val taskScaleInfoClass = XposedHelpers.findClass(
            "com.android.server.wm.FlexibleTaskScaleManager\$TaskScaleInfo", cl
        )

        // 底部边缘 (flag == 8) 仅允许纵向拉伸，锁定横向宽度
        val lockBottomEdgeWidthHook = object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                val flag = param.args[3] as Int
                if (flag == FLAG_EDGE_BOTTOM) {
                    val startPoint = param.args[4] as? Point ?: return
                    param.args[0] = startPoint.x.toFloat()
                }
            }
        }
        val updateFinalPosMethod = scaleMgrClass.declaredMethods.firstOrNull { method ->
            val pts = method.parameterTypes
            pts.size == 5 && pts[0] == Float::class.javaPrimitiveType && pts[1] == Float::class.javaPrimitiveType && pts[2] == taskClass && pts[3] == Int::class.javaPrimitiveType && pts[4] == Point::class.java && !method.isSynthetic
        } ?: scaleMgrClass.declaredMethods.firstOrNull { method ->
            val pts = method.parameterTypes
            pts.size == 5 && pts[0] == Float::class.javaPrimitiveType && pts[1] == Float::class.javaPrimitiveType && pts[2] == taskClass && pts[3] == Int::class.javaPrimitiveType && pts[4] == Point::class.java
        }
        if (updateFinalPosMethod != null) {
            XposedBridge.hookMethod(updateFinalPosMethod, lockBottomEdgeWidthHook)
        } else {
            XposedBridge.log("Hook updateMultiRatioScaleFinalPos not found")
        }

        // 补全 flag == 8 在实时预览框计算中的分支
        XposedHelpers.findAndHookMethod(
            scaleMgrClass,
            "getCurrVisibleBounds",
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
            taskScaleInfoClass,
            object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val flag = param.args[0] as Int
                    if (flag != FLAG_EDGE_BOTTOM) return
                    val startVisibleBounds = XposedHelpers.getObjectField(
                        param.args[3], "mCurrTaskInitVisibleBounds"
                    ) as? Rect ?: return
                    val currWidth = param.args[1] as Int
                    val currHeight = param.args[2] as Int
                    val rect = param.result as? Rect ?: Rect()
                    rect.set(
                        startVisibleBounds.left,
                        startVisibleBounds.top,
                        startVisibleBounds.left + currWidth,
                        startVisibleBounds.top + currHeight
                    )
                    param.result = rect
                }
            })

        // 统一桌面级自由缩放上下限
        XposedHelpers.findAndHookMethod(
            scaleMgrClass,
            "getTaskScaleInfo",
            taskClass,
            Point::class.java,
            object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val info = param.result ?: return
                    val context =
                        XposedHelpers.getObjectField(param.thisObject, "mContext") as? Context
                            ?: return
                    val zdClass = zoomDisplayClass ?: return
                    val zoomDisplay = XposedHelpers.callStaticMethod(
                        zdClass, "getInstance"
                    ) ?: return
                    val displayWidth =
                        XposedHelpers.callMethod(zoomDisplay, "getScreenWidth") as Int
                    val displayHeight =
                        XposedHelpers.callMethod(zoomDisplay, "getScreenHeight") as Int
                    val density = context.resources.displayMetrics.density
                    val minSide = minOf(displayWidth, displayHeight)
                    val minPx =
                        minOf((120.0f * density).toInt(), (minSide * 0.28f).toInt()).coerceAtLeast(
                            150
                        ).toFloat()

                    XposedHelpers.setBooleanField(info, "mSupportAllRatios", true)
                    XposedHelpers.setFloatField(info, "mCurrTaskMinWidth", minPx)
                    XposedHelpers.setFloatField(info, "mCurrTaskMinHeight", minPx)
                    XposedHelpers.setFloatField(info, "mCurrTaskMaxWidth", displayWidth.toFloat())
                    val maxH = XposedHelpers.getFloatField(info, "mCurrTaskMaxHeight")
                    if (maxH <= 0.0f) {
                        XposedHelpers.setFloatField(
                            info, "mCurrTaskMaxHeight", displayHeight.toFloat()
                        )
                    }
                }
            })

        // 拖拽松手后，正常态强制 mTargetScale = 1.0f 以实现真实视口重排；仅迷你窗保留矩阵缩放
        XposedHelpers.findAndHookMethod(
            scaleMgrClass,
            "getTargetRectInfo",
            taskClass,
            Int::class.javaPrimitiveType,
            Rect::class.java,
            taskScaleInfoClass,
            object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val targetRectInfo = param.result ?: return
                    val task = param.args[0]
                    val taskScaleInfo = param.args[3]
                    val endRect = XposedHelpers.getObjectField(
                        param.thisObject, "mEndHandleBottomRect"
                    ) as? Rect
                    val maxW = XposedHelpers.getFloatField(taskScaleInfo, "mCurrTaskMaxWidth")
                    val maxH = XposedHelpers.getFloatField(taskScaleInfo, "mCurrTaskMaxHeight")
                    val minW = XposedHelpers.getFloatField(taskScaleInfo, "mCurrTaskMinWidth")
                    val minH = XposedHelpers.getFloatField(taskScaleInfo, "mCurrTaskMinHeight")
                    val currW =
                        if (endRect != null) minOf(maxW, endRect.width().toFloat()) else maxW
                    val currH =
                        if (endRect != null) minOf(maxH, endRect.height().toFloat()) else maxH

                    if (currW > minW || currH > minH) {
                        XposedHelpers.setFloatField(targetRectInfo, "mTargetScale", 1.0f)
                    } else {
                        val curTargetScale =
                            XposedHelpers.getFloatField(targetRectInfo, "mTargetScale")
                        if (curTargetScale <= 0.0f || curTargetScale > 0.75f) {
                            val ftc = XposedHelpers.getObjectField(
                                param.thisObject, "mFlexibleTaskController"
                            )
                            val finishScale = (XposedHelpers.callMethod(
                                ftc, "getFreeRatiosFinishScale", task
                            ) as Float).coerceIn(0.15f, 0.75f)
                            XposedHelpers.setFloatField(targetRectInfo, "mTargetScale", finishScale)
                        }
                    }
                }
            })

        // 自由比例拖拽缩放动画结束后记录最新位置与尺寸
        XposedHelpers.findAndHookMethod(
            scaleMgrClass,
            "scaleAnimEndAndResetTask",
            taskClass,
            Rect::class.java,
            android.view.SurfaceControl.Transaction::class.java,
            object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val task = param.args[0] ?: return
                    val ftc =
                        XposedHelpers.getObjectField(param.thisObject, "mFlexibleTaskController")
                            ?: return
                    saveTaskRememberedState(ftc, task)
                }
            })
    } catch (e: Throwable) {
        XposedBridge.log("Hook FlexibleTaskScaleManager Error: $e")
    }

    // 修复恢复默认态、迷你窗切换、横竖屏切换回弹、同步应用方向，以及 Dock 最小化/重开的位置尺寸记忆
    try {
        val ftcClass = XposedHelpers.findClass("com.android.server.wm.FlexibleTaskController", cl)

        XposedHelpers.findAndHookMethod(
            ftcClass,
            "getFreeRatiosDefaultStateScale",
            "com.android.server.wm.Task",
            Float::class.javaPrimitiveType,
            object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    param.result = 1.0f
                }
            })

        XposedHelpers.findAndHookMethod(
            ftcClass,
            "calcOrientation",
            "com.android.server.wm.ActivityRecord",
            ActivityInfo::class.java,
            "com.android.server.wm.Task",
            object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val ori = param.result as? Int ?: return
                    if (isFixedPortraitOrientation(ori) || isFixedLandscapeOrientation(ori)) return
                    val task = param.args[2]
                    if (isSplitScreenTask(task)) return
                    val dc = if (task != null) XposedHelpers.callMethod(
                        task, "getDisplayContent"
                    ) else null
                    if (isDisplayContentLandscape(dc, zoomDisplayClass)) {
                        param.result = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
                    }
                }
            })

        XposedHelpers.findAndHookMethod(
            ftcClass,
            "collectFlexibleTaskInfo",
            Intent::class.java,
            Int::class.javaPrimitiveType,
            "com.android.server.wm.DisplayContent",
            ActivityInfo::class.java,
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
            ArrayList::class.java,
            object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val intent = param.args[0] as? Intent
                    val scenario = intent?.getIntExtra("androidx.activity.LaunchScenario", -1) ?: -1
                    if (scenario == 2) return
                    val appOrientation = param.args[1] as Int
                    val dc = param.args[2]
                    val activityInfo = param.args[3] as? ActivityInfo
                    val isFixedPortrait = resolveIsFixedPortraitForBoundsQuery(
                        param.thisObject, intent, appOrientation, activityInfo
                    )
                    pushFixedPortraitState(param, isFixedPortrait)
                    if (isDisplayContentLandscape(
                            dc, zoomDisplayClass
                        ) && !isFixedPortrait && !isFixedLandscapeOrientation(appOrientation)
                    ) {
                        param.args[1] = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
                    }
                }

                override fun afterHookedMethod(param: MethodHookParam) {
                    val intent = param.args[0] as? Intent
                    val scenario = intent?.getIntExtra("androidx.activity.LaunchScenario", -1) ?: -1
                    if (scenario == 2) return
                    popFixedPortraitState(param)
                }
            })

        XposedHelpers.findAndHookMethod(
            ftcClass,
            "collectFlexibleTaskInfo",
            Intent::class.java,
            Int::class.javaPrimitiveType,
            "com.android.server.wm.DisplayContent",
            ActivityInfo::class.java,
            ArrayList::class.java,
            object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val intent = param.args[0] as? Intent
                    val scenario = intent?.getIntExtra("androidx.activity.LaunchScenario", -1) ?: -1
                    if (scenario == 2) return
                    val appOrientation = param.args[1] as Int
                    val dc = param.args[2]
                    val activityInfo = param.args[3] as? ActivityInfo
                    val isFixedPortrait = resolveIsFixedPortraitForBoundsQuery(
                        param.thisObject, intent, appOrientation, activityInfo
                    )
                    pushFixedPortraitState(param, isFixedPortrait)
                    if (isDisplayContentLandscape(
                            dc, zoomDisplayClass
                        ) && !isFixedPortrait && !isFixedLandscapeOrientation(appOrientation)
                    ) {
                        param.args[1] = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
                    }
                }

                override fun afterHookedMethod(param: MethodHookParam) {
                    val intent = param.args[0] as? Intent
                    val scenario = intent?.getIntExtra("androidx.activity.LaunchScenario", -1) ?: -1
                    if (scenario == 2) return
                    popFixedPortraitState(param)
                }
            })

        XposedHelpers.findAndHookMethod(
            ftcClass,
            "collectFlexibleTaskInfoWhenRestoreToDefault",
            "com.android.server.wm.Task",
            Float::class.javaPrimitiveType,
            Rect::class.java,
            object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    pushFixedPortraitState(param, resolveIsFixedPortraitFromTask(param.args[0]))
                }

                override fun afterHookedMethod(param: MethodHookParam) {
                    try {
                        normalizeFlexibleTaskInfo(param.result)
                        val task = param.args[0]
                        if (task != null) {
                            clearMiniScreenSize(task)
                        }
                    } finally {
                        popFixedPortraitState(param)
                    }
                }
            })

        XposedHelpers.findAndHookMethod(
            ftcClass,
            "getDefaultstandRect",
            "com.android.server.wm.Task",
            "com.android.server.wm.DisplayContent",
            Rect::class.java,
            Rect::class.java,
            Boolean::class.javaPrimitiveType,
            Boolean::class.javaPrimitiveType,
            Point::class.java,
            object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    pushFixedPortraitState(param, resolveIsFixedPortraitFromTask(param.args[0]))
                }

                override fun afterHookedMethod(param: MethodHookParam) {
                    popFixedPortraitState(param)
                }
            })

        XposedHelpers.findAndHookMethod(
            ftcClass,
            "collectFlexibleTaskInfo",
            "com.android.server.wm.DisplayContent",
            "com.android.server.wm.ActivityRecord",
            "com.android.server.wm.Task",
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
            object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val startActivity = param.args[1]
                    val reusedTask = param.args[2]
                    val isFixedPortrait = when {
                        startActivity != null -> resolveIsFixedPortraitFromRecord(startActivity)
                        reusedTask != null -> resolveIsFixedPortraitFromTask(reusedTask)
                        else -> false
                    }
                    pushFixedPortraitState(param, isFixedPortrait)
                }

                override fun afterHookedMethod(param: MethodHookParam) {
                    popFixedPortraitState(param)
                }
            })

        // 从全屏底部拖至右上角进入迷你浮窗时，按放大后的 launchBounds 重新计算迷你窗 scale 与右上角定位
        XposedHelpers.findAndHookMethod(
            ftcClass,
            "calcFlexibleInfo",
            "com.android.server.wm.Task",
            "com.android.server.wm.ActivityRecord",
            object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val record = param.args[1]
                    val isFixedPortrait = if (record != null) {
                        resolveIsFixedPortraitFromRecord(record)
                    } else {
                        resolveIsFixedPortraitFromTask(param.args[0])
                    }
                    pushFixedPortraitState(param, isFixedPortrait)
                }

                override fun afterHookedMethod(param: MethodHookParam) {
                    try {
                        val flexibleTaskInfo = param.result ?: return
                        val launchBounds =
                            XposedHelpers.callMethod(flexibleTaskInfo, "getLaunchBounds") as? Rect
                                ?: return
                        if (launchBounds.isEmpty || launchBounds.width() <= 0) return

                        val isLand = launchBounds.width() > launchBounds.height()
                        val ratios = if (isLand) 0.5625f else 1.7777778f
                        val zdClass = zoomDisplayClass ?: return
                        val zoomDisplay = XposedHelpers.callStaticMethod(
                            zdClass, "getInstance"
                        ) ?: return
                        val targetMiniWidth = (XposedHelpers.callMethod(
                            zoomDisplay, "getCurrentRatioMiniVisualWidth", ratios
                        ) as? Int ?: 0).toFloat()
                        if (targetMiniWidth <= 0.0f) return

                        val miniScale = (if (isLand) {
                            targetMiniWidth / launchBounds.width().toFloat()
                        } else {
                            (targetMiniWidth * ratios) / launchBounds.height().toFloat()
                        }).coerceIn(0.08f, 0.75f)
                        XposedHelpers.callMethod(flexibleTaskInfo, "setScale", miniScale)

                        val task = param.args[0]
                        if (task != null) {
                            recordMiniScreenSize(param.thisObject, task)
                        }

                        val isMultiMode = if (flexibleWindowUtilsClass != null) {
                            XposedHelpers.callStaticMethod(
                                flexibleWindowUtilsClass, "isSupportMultiMode"
                            ) as? Boolean ?: false
                        } else {
                            false
                        }
                        val finishRect = if (isMultiMode) {
                            XposedHelpers.callMethod(
                                param.thisObject,
                                "getDefaultMulitMiniRect",
                                param.args[0],
                                launchBounds,
                                miniScale,
                                0
                            ) as? Rect
                        } else {
                            XposedHelpers.callMethod(
                                param.thisObject,
                                "getDefaultMiniRect",
                                param.args[0],
                                launchBounds,
                                miniScale,
                                0,
                                ArrayList<Rect>(),
                                false
                            ) as? Rect
                        }
                        if (finishRect != null) {
                            launchBounds.offsetTo(finishRect.left, finishRect.top)
                            XposedHelpers.callMethod(
                                flexibleTaskInfo, "setLaunchBounds", launchBounds
                            )
                        }
                    } finally {
                        popFixedPortraitState(param)
                    }
                }
            })

        // 记录从底部拖入右上角生成迷你窗的状态
        XposedHelpers.findAndHookMethod(
            ftcClass,
            "recentAnimationFinished",
            "com.android.server.wm.Task",
            Int::class.javaPrimitiveType,
            Rect::class.java,
            Boolean::class.javaPrimitiveType,
            Boolean::class.javaPrimitiveType,
            Bundle::class.java,
            object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    pushRecentTransitionState(param)
                }

                override fun afterHookedMethod(param: MethodHookParam) {
                    popRecentTransitionState(param)
                }
            })

        // 从底部拖入右上角生成迷你窗时同步方向并在结束时清理
        XposedHelpers.findAndHookMethod(
            ftcClass,
            "executeRecentToFlexibleRequestTransition",
            "com.android.server.wm.Task",
            Rect::class.java,
            Int::class.javaPrimitiveType,
            "com.android.server.wm.ActivityRecord",
            Boolean::class.javaPrimitiveType,
            object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    pushRecentTransitionState(param)
                    val record = param.args[3]
                    val isFixedPortrait = if (record != null) {
                        resolveIsFixedPortraitFromRecord(record)
                    } else {
                        resolveIsFixedPortraitFromTask(param.args[0])
                    }
                    pushFixedPortraitState(param, isFixedPortrait)
                }

                override fun afterHookedMethod(param: MethodHookParam) {
                    popFixedPortraitState(param)
                    popRecentTransitionState(param)
                }
            })

        XposedHelpers.findAndHookMethod(
            ftcClass,
            "getFreeRatiosFinishScale",
            "com.android.server.wm.Task",
            object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val task = param.args[0] ?: return
                    val taskBounds = XposedHelpers.callMethod(task, "getBounds") as? Rect ?: return
                    if (taskBounds.isEmpty || taskBounds.width() <= 0 || taskBounds.height() <= 0) return

                    val isLand = taskBounds.width() > taskBounds.height()
                    val ratios = if (isLand) 0.5625f else 1.7777778f
                    val zdClass = zoomDisplayClass ?: return
                    val zoomDisplay = XposedHelpers.callStaticMethod(
                        zdClass, "getInstance"
                    ) ?: return
                    val targetWidth = (XposedHelpers.callMethod(
                        zoomDisplay, "getCurrentRatioMiniVisualWidth", ratios
                    ) as? Int ?: 0).toFloat()
                    if (targetWidth <= 0.0f) return

                    val expectedScale = if (isLand) {
                        targetWidth / taskBounds.width().toFloat()
                    } else {
                        (targetWidth * ratios) / taskBounds.height().toFloat()
                    }
                    if (expectedScale > 0.0f) {
                        param.result = expectedScale.coerceIn(0.08f, 0.75f)
                    }
                }
            })

        XposedHelpers.findAndHookMethod(
            ftcClass,
            "shouldRotateTaskForOrientationChange",
            "com.android.server.wm.Task",
            "com.android.server.wm.ActivityRecord",
            object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    if (isSplitScreenTask(param.args[0])) return
                    param.result = false
                }
            })

        // 最小化前保存当前正常态位置与尺寸
        XposedHelpers.findAndHookMethod(
            ftcClass,
            "exitFlexibleTask",
            "com.android.server.wm.Task",
            Boolean::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
            Boolean::class.javaPrimitiveType,
            Boolean::class.javaPrimitiveType,
            object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val task = param.args[0] ?: return
                    saveTaskRememberedState(param.thisObject, task)
                    clearMiniScreenSize(task)
                }
            })

        // 拖动窗口结束时保存最新位置与尺寸
        XposedHelpers.findAndHookMethod(
            ftcClass,
            "finishMovingFlexibleTask",
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
            "com.android.server.wm.Task",
            Consumer::class.java,
            object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val task = param.args[2] ?: return
                    saveTaskRememberedState(param.thisObject, task)
                    if (isTaskMiniState(task)) {
                        recordMiniScreenSize(param.thisObject, task)
                    } else {
                        clearMiniScreenSize(task)
                    }
                }
            })

        // 无回弹缩放结束时保存最新位置与尺寸
        XposedHelpers.findAndHookMethod(
            ftcClass,
            "startReboundsAnimIfNeed",
            "com.android.server.wm.FlexibleCaptionView",
            Int::class.javaPrimitiveType,
            Rect::class.java,
            "com.android.server.wm.Task",
            Int::class.javaPrimitiveType,
            object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val task = param.args[3] ?: return
                    saveTaskRememberedState(param.thisObject, task)
                    if (isTaskMiniState(task)) {
                        recordMiniScreenSize(param.thisObject, task)
                    } else {
                        clearMiniScreenSize(task)
                    }
                }
            })

        // 从 Dock 重新以自由窗启动时恢复上次保存的位置与尺寸
        XposedHelpers.findAndHookMethod(
            ftcClass,
            "adjustOptionsForFlexibleTask",
            "com.android.server.wm.Task",
            "com.android.server.wm.TaskDisplayArea",
            ActivityOptions::class.java,
            "com.android.server.wm.ActivityRecord",
            "com.android.server.wm.ActivityRecord",
            "com.android.server.wm.Task",
            "com.android.server.wm.ActivityStarter\$Request",
            object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val inOptions = param.args[2] as? ActivityOptions
                    param.setObjectExtra(
                        "zoomFlag", getZoomLaunchFlag(zoomWindowUtilClass, inOptions)
                    )
                }

                override fun afterHookedMethod(param: MethodHookParam) {
                    val resultOptions = param.result as? ActivityOptions ?: return
                    val extraBundle = getExtraBundle(resultOptions) ?: return
                    if (extraBundle.getInt("androidx.activity.LaunchScenario", 0) != 1) return

                    val zoomFlag = (param.getObjectExtra("zoomFlag") as? Int) ?: -1
                    if (zoomFlag == ZOOM_LAUNCH_FLAG_MINI || zoomFlag == ZOOM_LAUNCH_FLAG_MINI_FROM_RECENTS || zoomFlag == ZOOM_LAUNCH_FLAG_NOTIFICATION || zoomFlag == ZOOM_LAUNCH_FLAG_HANDWRITING) {
                        return
                    }
                    if (extraBundle.getInt("androidx.activity.LaunchInsensible", 0) != 0) return

                    val targetTask = param.args[0]
                    if (targetTask != null && isTaskVisible(targetTask) && isTaskInFlexibleScenario(
                            targetTask
                        )
                    ) {
                        return
                    }

                    val startActivity = param.args[3]
                    val pkgName = (if (targetTask != null) {
                        XposedHelpers.callMethod(targetTask, "getBasePackageName") as? String
                    } else {
                        null
                    }) ?: (if (startActivity != null) {
                        XposedHelpers.getObjectField(startActivity, "packageName") as? String
                    } else {
                        null
                    })
                    if (pkgName.isNullOrEmpty()) return

                    val userId = if (targetTask != null) {
                        XposedHelpers.getIntField(targetTask, "mUserId")
                    } else if (startActivity != null) {
                        XposedHelpers.getIntField(startActivity, "mUserId")
                    } else {
                        return
                    }

                    val saved = sRememberedBounds["$userId:$pkgName"] ?: return
                    val displayId = getPreferredDisplayId(
                        param.thisObject,
                        param.args[2] as? ActivityOptions,
                        param.args[1],
                        startActivity,
                        targetTask
                    )
                    val screenSize = getDisplayLogicalSize(param.thisObject, displayId) ?: return
                    if (screenSize.x <= 0 || screenSize.y <= 0) return

                    val wasLandscape = saved.screenWidth > saved.screenHeight
                    val isLandscape = screenSize.x > screenSize.y
                    if (wasLandscape != isLandscape) return

                    val restored = clampBoundsToScreen(saved.bounds, screenSize.x, screenSize.y)
                    resultOptions.launchBounds = restored
                    extraBundle.putFloat("androidx.activity.LaunchScale", 1.0f)
                }
            })
    } catch (e: Throwable) {
        XposedBridge.log("Hook FlexibleTaskController Error: $e")
    }

    // 修复平行视界横屏小窗改变尺寸或全屏时跳过 resizeTaskFragment 导致的留白/裁切
    try {
        val compactWmsClass =
            XposedHelpers.findClass("com.android.server.wm.OplusCompactWindowManagerService", cl)
        XposedHelpers.findAndHookMethod(
            compactWmsClass,
            "isParallelWorldScene",
            Configuration::class.java,
            Rect::class.java,
            "com.android.server.wm.Task",
            object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    if (param.result == true) return
                    val newParentConfig = param.args[0] as? Configuration ?: return
                    val prevBounds = param.args[1] as? Rect ?: return
                    val task = param.args[2] ?: return
                    if (prevBounds.isEmpty) return

                    val oldMode =
                        XposedHelpers.callMethod(task, "getWindowingMode") as? Int ?: return
                    if (oldMode != 120) return
                    val oldConfig =
                        XposedHelpers.callMethod(task, "getConfiguration") as? Configuration
                            ?: return
                    if (oldConfig.orientation != Configuration.ORIENTATION_LANDSCAPE) return

                    val reqConfig = XposedHelpers.callMethod(
                        task, "getRequestedOverrideConfiguration"
                    ) as? Configuration
                    val reqBounds = getConfigBounds(reqConfig)
                    val targetBounds = if (reqBounds != null && !reqBounds.isEmpty) {
                        reqBounds
                    } else {
                        getConfigBounds(newParentConfig)
                    } ?: return
                    if (targetBounds.isEmpty) return

                    if (prevBounds.width() != targetBounds.width() || prevBounds.height() != targetBounds.height()) {
                        param.result = true
                    }
                }
            })
    } catch (e: Throwable) {
        XposedBridge.log("Hook OplusCompactWindowManagerService Error: $e")
    }
}

private fun isSplitScreenTask(task: Any?): Boolean {
    if (task == null) return false
    return try {
        val wrapper = XposedHelpers.callMethod(task, "getWrapper") ?: return false
        val ext = XposedHelpers.callMethod(wrapper, "getExtImpl") ?: return false
        val scenario = XposedHelpers.callMethod(ext, "getLaunchScenario") as? Int ?: 0
        val isEmbedded = XposedHelpers.callMethod(ext, "isTaskEmbedded") as? Boolean ?: false
        scenario == 2 || isEmbedded
    } catch (_: Throwable) {
        false
    }
}

private fun getConfigBounds(config: Configuration?): Rect? {
    if (config == null) return null
    return try {
        val winConfig = XposedHelpers.getObjectField(config, "windowConfiguration") ?: return null
        XposedHelpers.callMethod(winConfig, "getBounds") as? Rect
    } catch (_: Throwable) {
        null
    }
}

private fun saveTaskRememberedState(ftc: Any, task: Any) {
    try {
        if (getTaskFlexibleZoomState(task) != ZOOM_STATE_NORMAL) return
        if (isTaskMaximized(task)) return
        val pkgName = XposedHelpers.callMethod(task, "getBasePackageName") as? String ?: return
        if (pkgName.isEmpty()) return
        val userId = XposedHelpers.getIntField(task, "mUserId")
        val visibleBounds =
            XposedHelpers.callMethod(ftc, "getFlexibleTaskVisibleBounds", task) as? Rect ?: return
        if (visibleBounds.isEmpty || visibleBounds.width() <= 0 || visibleBounds.height() <= 0) return
        val displayId =
            (XposedHelpers.callMethod(task, "getDisplayId") as? Int ?: 0).coerceAtLeast(0)
        val screenSize = getDisplayLogicalSize(ftc, displayId) ?: return
        if (screenSize.x <= 0 || screenSize.y <= 0) return

        sRememberedBounds["$userId:$pkgName"] = RememberedWindowState(
            bounds = Rect(visibleBounds), screenWidth = screenSize.x, screenHeight = screenSize.y
        )
    } catch (_: Throwable) {
    }
}

private fun getDisplayLogicalSize(ftc: Any, displayId: Int): Point? {
    return try {
        val atms = XposedHelpers.getObjectField(ftc, "mAtms") ?: return null
        val rwc = XposedHelpers.getObjectField(atms, "mRootWindowContainer") ?: return null
        val dc = XposedHelpers.callMethod(rwc, "getDisplayContent", displayId.coerceAtLeast(0))
            ?: return null
        val displayInfo = XposedHelpers.callMethod(dc, "getDisplayInfo") ?: return null
        val w = XposedHelpers.getIntField(displayInfo, "logicalWidth")
        val h = XposedHelpers.getIntField(displayInfo, "logicalHeight")
        Point(w, h)
    } catch (_: Throwable) {
        null
    }
}

private fun getPreferredDisplayId(
    ftc: Any, options: ActivityOptions?, preferredTda: Any?, startActivity: Any?, reusedTask: Any?
): Int {
    return try {
        val id = XposedHelpers.callMethod(
            ftc, "getPreferredDisplayId", options, preferredTda, startActivity, reusedTask
        ) as? Int ?: 0
        id.coerceAtLeast(0)
    } catch (_: Throwable) {
        0
    }
}

private fun clampBoundsToScreen(src: Rect, screenW: Int, screenH: Int): Rect {
    val minSize = 200.coerceAtMost(minOf(screenW, screenH))
    val w = src.width().coerceIn(minSize, screenW)
    val h = src.height().coerceIn(minSize, screenH)
    val left = src.left.coerceIn(0, (screenW - w).coerceAtLeast(0))
    val top = src.top.coerceIn(0, (screenH - h).coerceAtLeast(0))
    return Rect(left, top, left + w, top + h)
}

private fun getExtraBundle(options: ActivityOptions): Bundle? {
    return try {
        XposedHelpers.callMethod(options, "getExtraBundle") as? Bundle
    } catch (_: Throwable) {
        null
    }
}

private fun isTaskVisible(task: Any): Boolean {
    return try {
        XposedHelpers.callMethod(task, "isVisible") as? Boolean ?: false
    } catch (_: Throwable) {
        false
    }
}

private fun isTaskInFlexibleScenario(task: Any): Boolean {
    return try {
        val wrapper = XposedHelpers.callMethod(task, "getWrapper") ?: return false
        val ext = XposedHelpers.callMethod(wrapper, "getExtImpl") ?: return false
        XposedHelpers.callMethod(ext, "isFlexibleWindowScenario", IntArray(0)) as? Boolean ?: false
    } catch (_: Throwable) {
        false
    }
}

private fun getTaskFlexibleZoomState(task: Any?): Int {
    if (task == null) return 0
    return try {
        val wrapper = XposedHelpers.callMethod(task, "getWrapper") ?: return 0
        val ext = XposedHelpers.callMethod(wrapper, "getExtImpl") ?: return 0
        XposedHelpers.callMethod(ext, "getFlexibleZoomState") as? Int ?: 0
    } catch (_: Throwable) {
        0
    }
}

private fun isTaskMaximized(task: Any?): Boolean {
    if (task == null) return false
    return try {
        val wrapper = XposedHelpers.callMethod(task, "getWrapper") ?: return false
        val ext = XposedHelpers.callMethod(wrapper, "getExtImpl") ?: return false
        XposedHelpers.callMethod(ext, "isFlexibleTaskMaximized") as? Boolean ?: false
    } catch (_: Throwable) {
        false
    }
}

private fun normalizeFlexibleTaskInfo(flexibleTaskInfo: Any?) {
    if (flexibleTaskInfo == null) return
    val scale = XposedHelpers.callMethod(flexibleTaskInfo, "getScale") as? Float ?: return
    val bounds = XposedHelpers.callMethod(flexibleTaskInfo, "getLaunchBounds") as? Rect ?: return
    if (!bounds.isEmpty && scale > 0.0f && scale != 1.0f) {
        bounds.right = bounds.left + Math.round(bounds.width() * scale)
        bounds.bottom = bounds.top + Math.round(bounds.height() * scale)
        XposedHelpers.callMethod(flexibleTaskInfo, "setLaunchBounds", bounds)
    }
    if (scale != 1.0f) {
        XposedHelpers.callMethod(flexibleTaskInfo, "setScale", 1.0f)
    }
}

private fun fixMiniFlexibleTaskInfo(
    zoomDisplayClass: Class<*>?, flexibleTaskInfo: Any?, options: ActivityOptions?
) {
    if (flexibleTaskInfo == null || zoomDisplayClass == null) return
    try {
        val launchBounds =
            XposedHelpers.callMethod(flexibleTaskInfo, "getLaunchBounds") as? Rect ?: return
        if (launchBounds.isEmpty || launchBounds.width() <= 0 || launchBounds.height() <= 0) return

        val zoomDisplay = XposedHelpers.callStaticMethod(zoomDisplayClass, "getInstance") ?: return
        val screenWidth = (XposedHelpers.callMethod(zoomDisplay, "getScreenWidth") as? Int) ?: 0
        val screenHeight = (XposedHelpers.callMethod(zoomDisplay, "getScreenHeight") as? Int) ?: 0
        if (screenWidth <= 0 || screenHeight <= 0) return

        val isLand = launchBounds.width() > launchBounds.height()
        val ratios = if (isLand) 0.5625f else 1.7777778f
        val miniW =
            (XposedHelpers.callMethod(zoomDisplay, "getCurrentRatioMiniVisualWidth", ratios) as? Int
                ?: 0).toFloat()
        val targetWidth = if (miniW > 0.0f) miniW else (screenWidth * 0.18f)

        // 与 getFreeRatiosFinishScale(task) 保持完全一致的标准迷你窗缩放比例计算
        val scale = (if (isLand) {
            targetWidth / launchBounds.width().toFloat()
        } else {
            (targetWidth * ratios) / launchBounds.height().toFloat()
        }).coerceIn(0.08f, 0.75f)

        val limitRight =
            (XposedHelpers.callMethod(zoomDisplay, "getLeftRightLimitInMini") as? Int) ?: 24
        val topLimit =
            (XposedHelpers.callMethod(zoomDisplay, "getTopBottomLimitInMini") as? Int) ?: 48
        val visWidth = (launchBounds.width() * scale).toInt()
        val targetLeft = (screenWidth - limitRight - visWidth).coerceAtLeast(0)
        val targetTop = topLimit

        launchBounds.offsetTo(targetLeft, targetTop)
        XposedHelpers.callMethod(flexibleTaskInfo, "setLaunchBounds", launchBounds)
        XposedHelpers.callMethod(flexibleTaskInfo, "setScale", scale)

        if (options != null) {
            options.launchBounds = launchBounds
            val extraBundle = getExtraBundle(options)
            extraBundle?.putFloat("androidx.activity.LaunchScale", scale)
        }
    } catch (t: Throwable) {
        XposedBridge.log("fixMiniFlexibleTaskInfo error: $t")
    }
}

private fun getZoomLaunchFlag(zoomWindowUtilClass: Class<*>?, options: ActivityOptions?): Int {
    if (options == null || zoomWindowUtilClass == null) return -1
    return try {
        XposedHelpers.callStaticMethod(
            zoomWindowUtilClass, "getZoomLaunchFlag", options
        ) as? Int ?: -1
    } catch (_: Throwable) {
        -1
    }
}

private fun isTaskMiniState(task: Any?): Boolean {
    return getTaskFlexibleZoomState(task) == ZOOM_STATE_MINI
}

private fun getTaskExtScale(task: Any): Float {
    return try {
        val wrapper = XposedHelpers.callMethod(task, "getWrapper") ?: return 1.0f
        val ext = XposedHelpers.callMethod(wrapper, "getExtImpl") ?: return 1.0f
        XposedHelpers.callMethod(ext, "getScale") as? Float ?: 1.0f
    } catch (_: Throwable) {
        1.0f
    }
}

private fun setTaskExtScale(task: Any, scale: Float) {
    try {
        val wrapper = XposedHelpers.callMethod(task, "getWrapper") ?: return
        val ext = XposedHelpers.callMethod(wrapper, "getExtImpl") ?: return
        XposedHelpers.callMethod(ext, "setScale", scale)
    } catch (_: Throwable) {
    }
}

private fun recordMiniScreenSize(ftc: Any, task: Any) {
    try {
        val taskId = XposedHelpers.getIntField(task, "mTaskId")
        val displayId =
            (XposedHelpers.callMethod(task, "getDisplayId") as? Int ?: 0).coerceAtLeast(0)
        val screenSize = getDisplayLogicalSize(ftc, displayId) ?: return
        if (taskId != -1 && screenSize.x > 0 && screenSize.y > 0) {
            sMiniLastScreenSize[taskId] = Point(screenSize.x, screenSize.y)
        }
    } catch (_: Throwable) {
    }
}

private fun recordMiniScreenSizeFromZoomDisplay(zoomDisplayClass: Class<*>?, task: Any) {
    if (zoomDisplayClass == null) return
    try {
        val taskId = XposedHelpers.getIntField(task, "mTaskId")
        val zoomDisplay = XposedHelpers.callStaticMethod(
            zoomDisplayClass, "getInstance"
        ) ?: return
        val sw = XposedHelpers.callMethod(zoomDisplay, "getScreenWidth") as? Int ?: 0
        val sh = XposedHelpers.callMethod(zoomDisplay, "getScreenHeight") as? Int ?: 0
        if (taskId != -1 && sw > 0 && sh > 0) {
            sMiniLastScreenSize[taskId] = Point(sw, sh)
        }
    } catch (_: Throwable) {
    }
}

private fun clearMiniScreenSize(task: Any) {
    try {
        val taskId = XposedHelpers.getIntField(task, "mTaskId")
        if (taskId != -1) {
            sMiniLastScreenSize.remove(taskId)
        }
    } catch (_: Throwable) {
    }
}

private fun pushFixedPortraitState(param: XC_MethodHook.MethodHookParam, isFixedPortrait: Boolean) {
    param.setObjectExtra("prevFixedPortrait", sCurrentAppIsFixedPortrait.get())
    param.setObjectExtra("curFixedPortrait", isFixedPortrait)
    sCurrentAppIsFixedPortrait.set(isFixedPortrait)
}

private fun popFixedPortraitState(param: XC_MethodHook.MethodHookParam) {
    val prev = param.getObjectExtra("prevFixedPortrait") as? Boolean
    if (prev == null) {
        sCurrentAppIsFixedPortrait.remove()
    } else {
        sCurrentAppIsFixedPortrait.set(prev)
    }
}

private fun pushRecentTransitionState(param: XC_MethodHook.MethodHookParam) {
    param.setObjectExtra("prevRecentTransition", sInRecentToMiniTransition.get())
    sInRecentToMiniTransition.set(true)
}

private fun popRecentTransitionState(param: XC_MethodHook.MethodHookParam) {
    val prev = param.getObjectExtra("prevRecentTransition") as? Boolean
    if (prev == null) {
        sInRecentToMiniTransition.remove()
    } else {
        sInRecentToMiniTransition.set(prev)
    }
}

private fun isDisplayContentLandscape(dc: Any?, zoomDisplayClass: Class<*>?): Boolean {
    try {
        if (dc != null) {
            val displayInfo = XposedHelpers.callMethod(dc, "getDisplayInfo")
            if (displayInfo != null) {
                val sw = XposedHelpers.getIntField(displayInfo, "logicalWidth")
                val sh = XposedHelpers.getIntField(displayInfo, "logicalHeight")
                if (sw > 0 && sh > 0) return sw > sh
            }
        }
    } catch (_: Throwable) {
    }
    if (zoomDisplayClass == null) return false
    return try {
        val zoomDisplay = XposedHelpers.callStaticMethod(
            zoomDisplayClass, "getInstance"
        ) ?: return false
        val sw = XposedHelpers.callMethod(zoomDisplay, "getScreenWidth") as? Int ?: 0
        val sh = XposedHelpers.callMethod(zoomDisplay, "getScreenHeight") as? Int ?: 0
        sw > 0 && sh > 0 && sw > sh
    } catch (_: Throwable) {
        false
    }
}

private fun resolveIsFixedPortraitFromRecord(record: Any?): Boolean {
    if (record == null) return false
    val ori = try {
        XposedHelpers.callMethod(record, "getOrientation") as? Int
    } catch (_: Throwable) {
        null
    }
    if (ori != null) {
        if (isFixedPortraitOrientation(ori)) return true
        if (isFixedLandscapeOrientation(ori)) return false
    }
    val reqOri = try {
        XposedHelpers.callMethod(record, "getRequestedOrientation") as? Int
    } catch (_: Throwable) {
        null
    }
    if (reqOri != null && reqOri != SCREEN_ORIENTATION_UNSET) {
        return isFixedPortraitOrientation(reqOri)
    }
    val info = try {
        XposedHelpers.getObjectField(record, "info") as? ActivityInfo
    } catch (_: Throwable) {
        null
    }
    return info != null && isFixedPortraitOrientation(info.screenOrientation)
}

private fun resolveIsFixedPortraitFromTask(task: Any?): Boolean {
    if (task == null) return false
    try {
        val top = XposedHelpers.callMethod(task, "getTopNonFinishingActivity")
        if (top != null) {
            return resolveIsFixedPortraitFromRecord(top)
        }
        val taskInfo = XposedHelpers.callMethod(task, "getTaskInfo")
        val topInfo = if (taskInfo != null) {
            XposedHelpers.getObjectField(taskInfo, "topActivityInfo") as? ActivityInfo
        } else {
            null
        }
        if (topInfo != null) {
            return isFixedPortraitOrientation(topInfo.screenOrientation)
        }
    } catch (_: Throwable) {
    }
    return false
}

private fun resolveIsFixedPortraitForBoundsQuery(
    owner: Any, intent: Intent?, appOrientation: Int, activityInfo: ActivityInfo?
): Boolean {
    if (intent != null) {
        var taskId = intent.getIntExtra("androidx.activity.LaunchEmbeddedTaskId", -1)
        if (taskId == -1) {
            taskId = intent.getIntExtra("androidx.activity.LaunchFlexibleTaskId", -1)
        }
        if (taskId != -1) {
            try {
                val atms = XposedHelpers.getObjectField(owner, "mAtms")
                val globalLock =
                    if (atms != null) XposedHelpers.getObjectField(atms, "mGlobalLock") else null
                val rwc = if (atms != null) XposedHelpers.getObjectField(
                    atms, "mRootWindowContainer"
                ) else null
                if (rwc != null) {
                    val task = if (globalLock != null) {
                        synchronized(globalLock) {
                            XposedHelpers.callMethod(rwc, "anyTaskForId", taskId, 0)
                        }
                    } else {
                        XposedHelpers.callMethod(rwc, "anyTaskForId", taskId, 0)
                    }
                    if (task != null) {
                        return resolveIsFixedPortraitFromTask(task)
                    }
                }
            } catch (_: Throwable) {
            }
        }
    }
    if (isFixedPortraitOrientation(appOrientation)) return true
    if (isFixedLandscapeOrientation(appOrientation)) return false
    return activityInfo != null && isFixedPortraitOrientation(activityInfo.screenOrientation)
}

private fun isFixedPortraitOrientation(orientation: Int): Boolean {
    return orientation == ActivityInfo.SCREEN_ORIENTATION_PORTRAIT || orientation == ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT || orientation == ActivityInfo.SCREEN_ORIENTATION_REVERSE_PORTRAIT || orientation == ActivityInfo.SCREEN_ORIENTATION_USER_PORTRAIT
}

private fun isFixedLandscapeOrientation(orientation: Int): Boolean {
    return orientation == ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE || orientation == ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE || orientation == ActivityInfo.SCREEN_ORIENTATION_REVERSE_LANDSCAPE || orientation == ActivityInfo.SCREEN_ORIENTATION_USER_LANDSCAPE
}