package io.github.soclear.oneuix.hook

import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.content.Intent
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface
import io.github.soclear.oneuix.hook.util.reflect
import io.github.soclear.oneuix.hook.util.xlog

@SuppressLint("PrivateApi")
object Android {
    @SuppressLint("BlockedPrivateApi")
    context(xposedModule: XposedModule)
    fun setBlockableNotificationChannel() {
        try {
            val notificationChannelClass = NotificationChannel::class.java

            notificationChannelClass.declaredConstructors.forEach {
                xposedModule.hook(it).intercept { chain ->
                    val result = chain.proceed()
                    chain.thisObject.reflect["mBlockableSystem"] = true
                    chain.thisObject.reflect["mImportanceLockedByOEM"] = false
                    chain.thisObject.reflect["mImportanceLockedDefaultApp"] = false
                    result
                }
            }

            notificationChannelClass
                .getDeclaredMethod("setBlockable", Boolean::class.javaPrimitiveType)
                .let { xposedModule.hook(it) }
                .intercept { chain ->
                    val newArgs = chain.args.toTypedArray()
                    newArgs[0] = true
                    chain.proceed(newArgs)
                }

            notificationChannelClass
                .getDeclaredMethod("setImportanceLockedByOEM", Boolean::class.javaPrimitiveType)
                .let { xposedModule.hook(it) }
                .intercept { chain ->
                    val newArgs = chain.args.toTypedArray()
                    newArgs[0] = false
                    chain.proceed(newArgs)
                }

            notificationChannelClass
                .getDeclaredMethod("setImportanceLockedByCriticalDeviceFunction", Boolean::class.javaPrimitiveType)
                .let { xposedModule.hook(it) }
                .intercept { chain ->
                    val newArgs = chain.args.toTypedArray()
                    newArgs[0] = false
                    chain.proceed(newArgs)
                }
        } catch (t: Throwable) {
            xlog(t)
        }
    }


    context(xposedModule: XposedModule, param: XposedModuleInterface.SystemServerStartingParam)
    fun setMaxNeverKilledAppNum(num: Int) {
        try {
            param.classLoader.loadClass("com.android.server.am.DynamicHiddenApp").reflect["MAX_NEVERKILLEDAPP_NUM"] =
                num
        } catch (t: Throwable) {
            xlog(t)
        }
    }


    // 解除国行/港版对 GMS（含 FCM 推送）的网络限制
    context(xposedModule: XposedModule, param: XposedModuleInterface.SystemServerStartingParam)
    fun liftFcmNetworkLimit() {
        try {
            param.classLoader
                .loadClass("com.android.server.alarm.GmsAlarmManager")
                .constructors
                .forEach {
                    xposedModule.hook(it).intercept { chain ->
                        val result = chain.proceed()
                        chain.thisObject.reflect["isChinaMode"] = false
                        chain.thisObject.reflect["isHongKongMode"] = false
                        result
                    }
                }
        } catch (t: Throwable) {
            xlog(t)
        }
    }

    // 禁用每 72 小时验证锁屏密码
    context(xposedModule: XposedModule, param: XposedModuleInterface.SystemServerStartingParam)
    fun disablePinVerifyPer72h() {
        try {
            param.classLoader
                .loadClass("com.android.server.locksettings.LockSettingsStrongAuth")
                .declaredMethods
                .filter { it.name == "rescheduleStrongAuthTimeoutAlarm" }
                .forEach {
                    xposedModule.hook(it).intercept { null }
                }
        } catch (t: Throwable) {
            xlog(t)
        }
    }

    context(xposedModule: XposedModule, param: XposedModuleInterface.SystemServerStartingParam)
    fun disableLowBatteryDimming() {
        for (name in listOf("DisplayPowerController", "DisplayPowerController2")) {
            val controller = runCatching {
                param.classLoader.loadClass("com.android.server.display.$name")
            }.getOrNull() ?: continue
            // Newer One UI already exposes auto_dim_screen in Battery settings.
            if (controller.declaredFields.any { it.name == "mForceDimSettingEnabled" }) continue

            try {
                val method = controller.declaredMethods.first { it.name == "requestPowerState" }
                val requestClass = method.parameterTypes[0]
                val copyConstructor = requestClass.getConstructor(requestClass)
                val critical = requestClass.getField("batteryLevelCritical")
                xposedModule.hook(method).intercept { chain ->
                    val request = chain.args[0]
                    if (critical.getBoolean(request)) {
                        val copy = copyConstructor.newInstance(request)
                        critical.setBoolean(copy, false)
                        val args = chain.args.toTypedArray()
                        args[0] = copy
                        chain.proceed(args)
                    } else {
                        chain.proceed()
                    }
                }
            } catch (t: Throwable) {
                xlog(t)
            }
        }
    }

    // 移除充电器时禁止亮屏
    // PowerManagerService.updateIsPoweredLocked 在插拔充电器时会调用 wakePowerGroupLocked 点亮屏幕，
    // 唤醒理由字符串为 "android.server.power:PLUGGED:" + mIsPowered。
    // 拔出充电器时 mIsPowered 为 false，拦截该次唤醒即可（插入仍正常亮屏）。
    context(xposedModule: XposedModule, param: XposedModuleInterface.SystemServerStartingParam)
    fun disableScreenWakeOnPowerUnplugged() {
        try {
            param.classLoader
                .loadClass("com.android.server.power.PowerManagerService")
                .declaredMethods
                .filter { it.name == "wakePowerGroupLocked" }
                .forEach {
                    xposedModule.hook(it).intercept { chain ->
                        if (chain.args.getOrNull(3) == "android.server.power:PLUGGED:false") {
                            null
                        } else {
                            chain.proceed()
                        }
                    }
                }
        } catch (t: Throwable) {
            xlog(t)
        }
    }

    // 禁用 ASKS 限制
    context(xposedModule: XposedModule, param: XposedModuleInterface.SystemServerStartingParam)
    fun removeAasaInstallRestriction() {
        // Legacy ASKS (One UI 5 / Android 13 及以下)
        runCatching {
            val asksManagerClass = param.classLoader
                .loadClass("com.android.server.asks.ASKSManager")
            val policyClass = param.classLoader
                .loadClass("com.android.server.asks.Policy")
            runCatching { policyClass.reflect["mIsTargetList"] = ArrayList<Any>() }
                .onFailure { xlog(it) }
            runCatching { policyClass.reflect["mTargetList"] = ArrayList<Any>() }
                .onFailure { xlog(it) }
            runCatching { policyClass.reflect["mTargetModelList"] = ArrayList<Any>() }
                .onFailure { xlog(it) }
            runCatching { policyClass.reflect["mTargetModelPolicy"] = ArrayList<Any>() }
                .onFailure { xlog(it) }
            runCatching { policyClass.reflect["mModelCheckList"] = ArrayList<Any>() }
                .onFailure { xlog(it) }

            asksManagerClass.declaredMethods
                .filter { it.name == "isBlockTarget" || it.name == "hasBlockPolicy" }
                .forEach { installAsksBooleanHook(it, false) }
        }.onFailure { xlog(it) }

        // Modern ASKS (One UI 6+ / Android 14, 15, 16)
        runCatching {
            val asksServiceClass = param.classLoader
                .loadClass("com.android.server.asks.ASKSManagerService")
            asksServiceClass.declaredMethods
                .filter {
                    it.name == "isTargetPackage" ||
                        it.name == "isUnknownApps" ||
                        it.name == "isSuspiciousMsgTarget" ||
                        it.name == "isBlockTarget" ||
                        it.name == "hasBlockPolicy"
                }
                .forEach { installAsksBooleanHook(it, false) }

            asksServiceClass.declaredMethods
                .filter { it.name == "checkFollowingLegitimateWay" }
                .forEach { installAsksBooleanHook(it, true) }

            asksServiceClass.declaredMethods
                .filter { it.name == "verifyToken" }
                .forEach { method ->
                    val rt = method.returnType
                    if (rt != Int::class.javaPrimitiveType && rt != Integer::class.java) {
                        xlog("ASKS: skip ${method.name} -> $rt")
                        return@forEach
                    }
                    xposedModule.hook(method).intercept { 0 }
                }

            asksServiceClass.declaredMethods
                .filter { it.name == "checkASKSTarget" }
                .forEach { method ->
                    // 返回类型不符时别硬挂：拦截体返回 String[] 而目标是别的类型，
                    // 会在 ASKS 自己的调用点炸 ClassCastException
                    if (method.returnType != Array<String>::class.java) {
                        xlog("ASKS: skip ${method.name} -> ${method.returnType}")
                        return@forEach
                    }
                    xposedModule.hook(method).intercept { emptyArray<String>() }
                }
        }.onFailure { xlog(it) }
    }

    // 只按方法名过滤会把签名变了的版本一起挂上；拦截体返回 Boolean 而目标不是 boolean
    // 时，异常会抛在 ASKS 的调用点而不是这里，所以先校验再挂。
    context(xposedModule: XposedModule)
    private fun installAsksBooleanHook(method: java.lang.reflect.Method, result: Boolean) {
        val returnType = method.returnType
        if (returnType != Boolean::class.javaPrimitiveType && returnType != java.lang.Boolean::class.java) {
            xlog("ASKS: skip ${method.name} -> $returnType")
            return
        }
        xposedModule.hook(method).intercept { result }
    }

    // FCM 强制唤醒
    context(xposedModule: XposedModule, param: XposedModuleInterface.SystemServerStartingParam)
    fun fcmFix() {
        fun hookBroadcast(clazz: Class<*>) {
            clazz.declaredMethods
                .filter { it.name == "broadcastIntentLocked" || it.name == "broadcastIntentLockedTraced" }
                .forEach { method ->
                    xposedModule.hook(method).intercept { chain ->
                        for (arg in chain.args) {
                            if (arg is Intent) {
                                val action = arg.action
                                if (action != null && (
                                    action == "com.google.firebase.INSTANCE_ID_EVENT" ||
                                    action == "com.google.firebase.MESSAGING_EVENT" ||
                                    action.endsWith(".android.c2dm.intent.RECEIVE")
                                )) {
                                    arg.addFlags(
                                        Intent.FLAG_RECEIVER_FOREGROUND or
                                        Intent.FLAG_INCLUDE_STOPPED_PACKAGES
                                    )
                                }
                                break
                            }
                        }
                        chain.proceed()
                    }
                }
        }

        try {
            hookBroadcast(param.classLoader.loadClass("com.android.server.am.ActivityManagerService"))
        } catch (t: Throwable) {
            xlog(t)
        }

        try {
            hookBroadcast(param.classLoader.loadClass("com.android.server.am.BroadcastController"))
        } catch (_: Throwable) {}
    }

    // 修复 Android 15 / Android 16 QPR0 (BP2A) 在虚拟 deviceId != 0 下检查无权限字符串 AppOp (如 OP_WRITE_SMS) 时的 Set12.contains(null) 空指针崩溃
    context(xposedModule: XposedModule)
    fun fixPermissionManagerNullPermissionNpe() {
        if (android.os.Build.VERSION.SDK_INT < 34) return
        runCatching {
            val pmClass = Class.forName("android.permission.PermissionManager")
            val method = pmClass.getDeclaredMethod(
                "resolveDeviceIdForPermissionCheck",
                android.content.Context::class.java,
                Int::class.javaPrimitiveType,
                String::class.java
            )
            xposedModule.hook(method).intercept { chain ->
                val deviceId = chain.args[1] as? Int ?: 0
                val permission = chain.args[2]
                if (deviceId == 0 || permission == null) {
                    0
                } else {
                    chain.proceed()
                }
            }
        }.onFailure { xlog(it) }
    }
}
