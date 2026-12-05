package io.github.soclear.oneuix.hook

import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface
import io.github.soclear.oneuix.common.Package
import io.github.soclear.oneuix.hook.util.xlog

object SamsungPushService {
    private const val MAX_CELLULAR_PING_MINUTES = 5

    context(xposedModule: XposedModule, param: XposedModuleInterface.PackageReadyParam)
    fun handleHooks(
        useChinaCmcServer: Boolean = false,
        optimizeCmcPush: Boolean = false
    ) {
        if (param.packageName != Package.SPP) return
        val classLoader = param.classLoader

        if (useChinaCmcServer) {
            runCatching {
                val commonConfigClass = classLoader.loadClass("com.sec.spp.common.CommonConfig")
                val enableEosField = commonConfigClass.getDeclaredField("ENABLE_SPP_EOS").apply { isAccessible = true }
                enableEosField.setBoolean(null, false)
            }.onFailure { xlog(it) }

            runCatching {
                val prefClass = classLoader.loadClass("com.sec.spp.common.pref.CommonPreferences")
                prefClass.declaredMethods.filter { it.name == "getConnectionStopTime" }.forEach {
                    xposedModule.hook(it).intercept { 0L }
                }
                prefClass.declaredMethods.filter { it.name == "setConnectionStopTime" }.forEach {
                    xposedModule.hook(it).intercept { null }
                }
                prefClass.declaredMethods.filter { it.name == "getIsForceStopService" }.forEach {
                    xposedModule.hook(it).intercept { false }
                }
                prefClass.declaredMethods.filter { it.name == "setIsForceStopService" }.forEach {
                    xposedModule.hook(it).intercept { chain ->
                        val arg = chain.args.firstOrNull() as? Boolean ?: false
                        if (arg) null else chain.proceed()
                    }
                }
                prefClass.declaredMethods.filter { it.name == "getProvServerAddress" }.forEach {
                    xposedModule.hook(it).intercept { "china-gld.push.samsungosp.com.cn" }
                }
            }.onFailure { xlog(it) }

            for (propClassName in listOf("android.os.SystemProperties", "android.os.SemSystemProperties")) {
                runCatching {
                    val sysPropClass = classLoader.loadClass(propClassName)
                    sysPropClass.declaredMethods.filter { it.name == "get" }.forEach { method ->
                        xposedModule.hook(method).intercept { chain ->
                            if (chain.args.firstOrNull() == "ro.csc.countryiso_code") {
                                "CN"
                            } else {
                                chain.proceed()
                            }
                        }
                    }
                }.onFailure {
                    if (propClassName == "android.os.SystemProperties") xlog(it)
                }
            }
        }

        // 收敛移动网络下 SPP 20~40 分钟的固定心跳到 5 分钟，避免国内运营商 CGNAT 掐断空闲 TCP :5223 导致验证码/短信推送延迟 15~20 分钟
        if (optimizeCmcPush || useChinaCmcServer) {
            runCatching {
                val prefClass = classLoader.loadClass("com.sec.spp.common.pref.CommonPreferences")
                val intPingGetters = setOf(
                    "getPingFixedInterval",
                    "getPingTempInterval",
                    "getPingMin",
                    "getPingMax",
                )
                prefClass.declaredMethods
                    .filter { it.name in intPingGetters && it.returnType == Int::class.javaPrimitiveType }
                    .forEach { method ->
                        xposedModule.hook(method).intercept { chain ->
                            val orig = chain.proceed() as? Int ?: MAX_CELLULAR_PING_MINUTES
                            if (orig > MAX_CELLULAR_PING_MINUTES) MAX_CELLULAR_PING_MINUTES else orig
                        }
                    }
            }.onFailure { xlog(it) }
        }
    }
}
