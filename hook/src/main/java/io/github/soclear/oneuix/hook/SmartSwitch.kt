package io.github.soclear.oneuix.hook

import android.content.Context
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface
import io.github.soclear.oneuix.common.Package
import io.github.soclear.oneuix.hook.util.HookConfig
import io.github.soclear.oneuix.hook.util.afterAttach
import io.github.soclear.oneuix.hook.util.getHookConfig
import io.github.soclear.oneuix.hook.util.longVersionCode
import io.github.soclear.oneuix.hook.util.xlog
import kotlinx.serialization.Serializable
import org.luckypray.dexkit.DexKitBridge
import org.luckypray.dexkit.wrap.DexMethod
import java.io.File
import java.lang.reflect.Modifier

object SmartSwitch {
    private const val DIAG = false
    private const val CONFIG_FILE = "SmartSwitchHookConfig_v1.json"
    private const val GMS_PACKAGE = "com.google.android.gms"

    context(xposedModule: XposedModule)
    private fun diag(msg: String) {
        if (DIAG) xlog(msg)
    }

    context(xposedModule: XposedModule, param: XposedModuleInterface.PackageReadyParam)
    fun init(
        fixWearableGms: Boolean,
        unlockWatchAutoBackup: Boolean,
    ) {
        if (param.packageName != Package.SMART_SWITCH) return
        if (!fixWearableGms && !unlockWatchAutoBackup) return

        afterAttach {
            val hookConfig = getHookConfig(File(filesDir, CONFIG_FILE)) {
                getHookConfigFromDexKit()
            } ?: return@afterAttach

            if (fixWearableGms) {
                hookWearableGmsCheck(this, classLoader, hookConfig)
            }
            if (unlockWatchAutoBackup) {
                hookWatchAutoBackup(classLoader, hookConfig)
            }
        }
    }

    context(xposedModule: XposedModule)
    private fun hookWearableGmsCheck(
        context: Context,
        classLoader: ClassLoader,
        hookConfig: SmartSwitchHookConfig,
    ) {
        val checkMethodData = hookConfig.checkGmsCoreMethod ?: run {
            diag("OneUIX: [SmartSwitch] checkGmsCoreMethod is null (likely Global APK)")
            return
        }
        try {
            val method = DexMethod(checkMethodData).getMethodInstance(classLoader)
            val returnsBoolean = method.returnType == Boolean::class.javaPrimitiveType ||
                method.returnType == Boolean::class.javaObjectType

            if (returnsBoolean) {
                xposedModule.hook(method).intercept {
                    val enabled = isGmsEnabled(context)
                    diag("OneUIX: [SmartSwitch] checkGmsCore(boolean) -> $enabled")
                    enabled
                }
                return
            }

            val checkerClassName = hookConfig.wearConditionCheckerClass ?: run {
                xlog("OneUIX: [SmartSwitch] wearConditionCheckerClass missing for void checkGmsCore")
                return
            }
            val cachedFlagField = classLoader.loadClass(checkerClassName).declaredFields.singleOrNull {
                Modifier.isStatic(it.modifiers) &&
                    (it.type == Boolean::class.javaObjectType || it.type == Boolean::class.javaPrimitiveType)
            }?.apply { isAccessible = true }

            if (cachedFlagField == null) {
                xlog("OneUIX: [SmartSwitch] static Boolean field not found on $checkerClassName")
                return
            }

            xposedModule.hook(method).intercept {
                val enabled = isGmsEnabled(context)
                cachedFlagField.set(null, enabled)
                diag("OneUIX: [SmartSwitch] checkGmsCore -> $GMS_PACKAGE enabled=$enabled")
                null
            }
        } catch (t: Throwable) {
            xlog(t)
        }
    }

    context(xposedModule: XposedModule)
    private fun hookWatchAutoBackup(
        classLoader: ClassLoader,
        hookConfig: SmartSwitchHookConfig,
    ) {
        val methodData = hookConfig.isSchedulingBackupWatchMethod ?: return
        try {
            val method = DexMethod(methodData).getMethodInstance(classLoader)
            xposedModule.hook(method).intercept {
                diag("OneUIX: [SmartSwitch] isSchedulingBackupWatch -> true")
                true
            }
        } catch (t: Throwable) {
            xlog(t)
        }
    }

    private fun isGmsEnabled(context: Context): Boolean = runCatching {
        context.packageManager.getApplicationInfo(GMS_PACKAGE, 0).enabled
    }.getOrDefault(false)

    @Serializable
    private data class SmartSwitchHookConfig(
        override val versionCode: Long,
        val checkGmsCoreMethod: String? = null,
        val wearConditionCheckerClass: String? = null,
        val isSchedulingBackupWatchMethod: String? = null,
    ) : HookConfig

    private fun Context.getHookConfigFromDexKit(): SmartSwitchHookConfig {
        System.loadLibrary("dexkit")
        DexKitBridge.create(classLoader, true).use { bridge ->
            val checkGmsCoreMethod = bridge.findMethod {
                matcher {
                    modifiers = Modifier.STATIC
                    paramCount = 0
                    usingStrings("checkGmsCore: com.google.android.wearable.app.cn, enabled: ")
                }
            }.singleOrNull()

            val wearConditionCheckerClass = if (checkGmsCoreMethod != null) {
                bridge.findClass {
                    matcher {
                        usingStrings("WearConditionChecker", "not available gms")
                    }
                }.singleOrNull()?.name
            } else {
                null
            }

            val isSchedulingBackupWatchMethod = bridge.findMethod {
                matcher {
                    returnType = "boolean"
                    paramCount = 0
                    usingStrings("isSchedulingBackupWatch ", "WearTestSchedulingBackupWatch")
                }
            }.singleOrNull()

            return SmartSwitchHookConfig(
                versionCode = longVersionCode,
                checkGmsCoreMethod = checkGmsCoreMethod?.toDexMethod()?.serialize(),
                wearConditionCheckerClass = wearConditionCheckerClass,
                isSchedulingBackupWatchMethod = isSchedulingBackupWatchMethod?.toDexMethod()?.serialize(),
            )
        }
    }
}
