package io.github.soclear.oneuix.hook

import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface
import io.github.soclear.oneuix.common.Package
import io.github.soclear.oneuix.hook.util.xlog

object Email {
    private const val DIAG = false

    context(xposedModule: XposedModule)
    private fun diag(msg: String) {
        if (DIAG) xlog(msg)
    }

    context(xposedModule: XposedModule, param: XposedModuleInterface.PackageReadyParam)
    fun spoofGlobalRegion() {
        if (param.packageName != Package.EMAIL) return
        val classLoader = param.classLoader

        // Hook SystemProperties and SemSystemProperties before CarrierValues.<clinit> runs.
        for (className in listOf("android.os.SystemProperties", "android.os.SemSystemProperties")) {
            try {
                val clazz = classLoader.loadClass(className)
                clazz.declaredMethods.filter { it.name == "get" }.forEach { method ->
                    xposedModule.hook(method).intercept { chain ->
                        val key = chain.args.getOrNull(0) as? String
                        when (key) {
                            "ro.csc.sales_code", "persist.omc.sales_code", "ril.sales_code" -> "XAA"
                            "ro.csc.country_code", "persist.omc.country_code" -> "USA"
                            "ro.csc.countryiso_code", "persist.omc.countryiso_code" -> "US"
                            else -> chain.proceed()
                        }
                    }
                }
            } catch (t: Throwable) {
                xlog(t)
            }
        }

        val telephonyOverrides = mapOf(
            "getSimOperator" to "310030",
            "getSimCountryIso" to "us",
            "getSimOperatorName" to "Centennial",
            "getNetworkOperator" to "310030",
            "getNetworkCountryIso" to "us",
        )
        try {
            val telephonyManager = classLoader.loadClass("android.telephony.TelephonyManager")
            telephonyManager.declaredMethods.filter { method ->
                method.name in telephonyOverrides &&
                    (method.parameterCount == 0 ||
                        (method.parameterCount == 1 && method.parameterTypes[0] == Int::class.javaPrimitiveType))
            }.forEach { method ->
                val value = telephonyOverrides.getValue(method.name)
                xposedModule.hook(method).intercept { value }
            }
        } catch (t: Throwable) {
            xlog(t)
        }

        // Direct defense-in-depth hook in case CarrierValues static fields were already initialized
        // or queried via a cached value.
        try {
            val featureClass = classLoader.loadClass(
                "com.samsung.android.emailcommon.basic.constant.CarrierValueBaseFeature"
            )
            listOf("isChinaModel", "isMainlandChinaModel").forEach { methodName ->
                try {
                    val method = featureClass.getDeclaredMethod(methodName)
                    xposedModule.hook(method).intercept { false }
                    diag("OneUIX: [Email] Hooked CarrierValueBaseFeature.$methodName")
                } catch (_: NoSuchMethodException) {
                    diag("OneUIX: [Email] CarrierValueBaseFeature.$methodName not found")
                }
            }
        } catch (_: ClassNotFoundException) {
            diag("OneUIX: [Email] CarrierValueBaseFeature class not found")
        } catch (t: Throwable) {
            xlog(t)
        }
    }
}
