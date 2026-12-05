package io.github.soclear.oneuix.hook

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface
import io.github.soclear.oneuix.common.Package
import io.github.soclear.oneuix.hook.util.reflect
import io.github.soclear.oneuix.hook.util.xlog

object Messaging {
    context(xposedModule: XposedModule, param: XposedModuleInterface.PackageReadyParam)
    fun unlockRcs() {
        if (param.packageName != Package.MESSAGING) return

        fun hookRcsSupportChecks(className: String, methodNames: Set<String>) {
            runCatching {
                param.classLoader.loadClass(className).declaredMethods.filter { method ->
                    method.name in methodNames &&
                        method.returnType == Boolean::class.javaPrimitiveType &&
                        (method.parameterCount == 0 ||
                            (method.parameterCount == 1 &&
                                method.parameterTypes[0] == Int::class.javaPrimitiveType))
                }.forEach { method ->
                    runCatching {
                        xposedModule.hook(method).intercept { true }
                    }.onFailure { xlog("RCS support hook unavailable: $method", it) }
                }
            }.onFailure { xlog("RCS support class unavailable: $className", it) }
        }

        hookRcsSupportChecks(
            "com.samsung.android.messaging.common.configuration.Feature",
            setOf("isRcsSupported", "getRcsCscEnabled")
        )
        hookRcsSupportChecks(
            "com.samsung.android.messaging.common.configuration.rcs.RcsFeatures",
            setOf("getRcsEnabled", "isDualRcsSupported")
        )

        // Keep the real IMS profile when local service-readiness or dual-SIM checks reject it.
        // Never invent a profile/version or report successful IMS registration.
        runCatching {
            val dataClass = param.classLoader.loadClass(
                $$"com.samsung.android.messaging.common.configuration.rcs.RcsFeatures$RcsEnableData"
            )
            val profileField = dataClass.getDeclaredField("mRcsProfile").apply {
                isAccessible = true
            }
            val isValid = dataClass.getDeclaredMethod("isValid")
            if (profileField.type == String::class.java &&
                isValid.returnType == Boolean::class.javaPrimitiveType
            ) {
                xposedModule.hook(isValid).intercept { chain ->
                    val original = chain.proceed()
                    original == true ||
                        !(profileField.get(chain.thisObject) as? String).isNullOrBlank()
                }
            }
        }.onFailure { xlog("RCS profile eligibility hook unavailable", it) }
    }

    context(xposedModule: XposedModule, param: XposedModuleInterface.PackageReadyParam)
    fun isSupportBlock() {
        if (param.packageName != Package.MESSAGING) return
        val featureClass = runCatching {
            param.classLoader.loadClass("com.samsung.android.messaging.common.configuration.Feature")
        }.getOrNull() ?: return
        listOf(
            "isSupportBlockNumber",
            "isSupportBlockPhrase",
            "isBlockNumberSettingEnable",
            "isSupportPhishingReport",
            "enableAlwaysSendSpamReport",
            "getEnableBotSpamReport",
            "getEnableSpamReport4Kor",
            "isSupportMaliciousMessageDetection",
            "isSupportMaliciousMessageDetectionAndSpamBlocker",
            "isSupportBlockSpamByAi",
            "isSupportMcsAiSpamMessage",
            "isSupportMcsSpamOrMaliciousMessage",
            "isSupportSuggestAiSpamFilter",
            "isSupportSuggestMaliciousSpamFilter",
            "isSupportMcs",
        ).forEach { methodName ->
            try {
                featureClass.declaredMethods.filter { it.name == methodName }.forEach {
                    xposedModule.hook(it).intercept { true }
                }
            } catch (_: Throwable) {
            }
        }
    }

    context(xposedModule: XposedModule, param: XposedModuleInterface.PackageReadyParam)
    fun preventCmcRestart() {
        if (param.packageName != Package.MESSAGING) return
        val classLoader = param.classLoader

        val cmcFeatureLoadUtilsClass = runCatching {
            classLoader.loadClass("com.samsung.android.messaging.common.configuration.cmc.CmcFeatureLoadUtils")
        }.getOrNull()
        if (cmcFeatureLoadUtilsClass != null) {
            cmcFeatureLoadUtilsClass.declaredMethods.filter { it.name == "compareFeatures" }.forEach {
                xposedModule.hook(it).intercept { true }
            }
            cmcFeatureLoadUtilsClass.declaredMethods.filter { it.name == "killOrRestartMessageApp" }.forEach {
                xposedModule.hook(it).intercept { null }
            }
            cmcFeatureLoadUtilsClass.declaredMethods.filter { it.name == "loadFeatures" }.forEach { method ->
                xposedModule.hook(method).intercept { chain ->
                    val context = chain.args.firstOrNull() as? Context
                    if (context != null) {
                        val cmcFeatureClass = runCatching {
                            classLoader.loadClass("com.samsung.android.messaging.common.configuration.cmc.CmcFeature")
                        }.getOrNull()
                        if (cmcFeatureClass != null) {
                            val getCacheMethod = cmcFeatureClass.getDeclaredMethod("getFeaturesCache")
                            val cache = getCacheMethod.invoke(null)
                            if (cache == null) {
                                val loadCacheMethod = cmcFeatureLoadUtilsClass.getDeclaredMethod("loadFeaturesCache", Context::class.java)
                                loadCacheMethod.invoke(null, context)
                            }
                        }
                    }
                    chain.proceed()
                }
            }
        }

        val cmcFeatureClass = runCatching {
            classLoader.loadClass("com.samsung.android.messaging.common.configuration.cmc.CmcFeature")
        }.getOrNull()
        if (cmcFeatureClass != null) {
            cmcFeatureClass.declaredMethods.filter { it.name == "needToKillAndRestartMsgApp" }.forEach {
                xposedModule.hook(it).intercept { false }
            }
        }
    }

    private val historicalImsiBackfilled = AtomicBoolean(false)

    context(xposedModule: XposedModule, param: XposedModuleInterface.PackageReadyParam)
    fun showCmcMessageIndicator() {
        if (param.packageName != Package.MESSAGING) return
        val classLoader = param.classLoader

        val cmcOpenUtilsClass = runCatching {
            classLoader.loadClass("com.samsung.android.messaging.common.cmc.CmcOpenUtils")
        }.getOrNull()
        if (cmcOpenUtilsClass != null) {
            runCatching {
                val isCmcOpenMessageForViewMethod = cmcOpenUtilsClass.getDeclaredMethod("isCmcOpenMessageForView", String::class.java)
                val isCmcOpenMessageMethod = cmcOpenUtilsClass.getDeclaredMethod("isCmcOpenMessage", String::class.java)
                xposedModule.hook(isCmcOpenMessageForViewMethod).intercept { chain ->
                    val str = chain.args[0] as? String ?: return@intercept false
                    isCmcOpenMessageMethod.invoke(null, str) as? Boolean ?: false
                }
            }.onFailure { xlog(it) }

            cmcOpenUtilsClass.declaredMethods.filter { it.name == "isCmcSwitcherSupportState" }.forEach {
                xposedModule.hook(it).intercept { true }
            }
        }

        val cmcPdMultiSimClass = runCatching {
            classLoader.loadClass("com.samsung.android.messaging.common.util.CmcPdMultiSimManager")
        }.getOrNull()
        val getImsiBySimSlotMethod = runCatching {
            cmcPdMultiSimClass?.getDeclaredMethod("getImsiBySimSlot", Int::class.javaPrimitiveType)
        }.getOrNull()
        val isDualSimActivatedMethod = runCatching {
            cmcPdMultiSimClass?.getDeclaredMethod("isDualSimActivated")
        }.getOrNull()

        fun resolvePdImsi(slot: Int): String? {
            if (slot !in 0..1 || getImsiBySimSlotMethod == null) return null
            return runCatching {
                (getImsiBySimSlotMethod.invoke(null, slot) as? String)?.takeIf { it.isNotBlank() }
            }.getOrNull()
        }

        fun scheduleHistoricalImsiBackfill(context: Context?) {
            val ctx = context ?: runCatching {
                classLoader.loadClass("com.samsung.android.messaging.common.util.appcontext.AppContext")
                    .getDeclaredMethod("getContext").invoke(null) as? Context
            }.getOrNull() ?: return
            val imsi0 = resolvePdImsi(0)
            val imsi1 = resolvePdImsi(1)
            if (imsi0 == null && imsi1 == null) return
            if (!historicalImsiBackfilled.compareAndSet(false, true)) return
            Thread({
                runCatching {
                    val cr = ctx.contentResolver
                    val smsUri = Uri.parse("content://sms")
                    val mmsUri = Uri.parse("content://mms")
                    for ((slot, imsi) in listOf(0 to imsi0, 1 to imsi1)) {
                        if (imsi.isNullOrBlank()) continue
                        val cv = ContentValues().apply { put("sim_imsi", imsi) }
                        val sel = "cmc_prop IS NOT NULL AND cmc_prop != '' AND (sim_imsi IS NULL OR sim_imsi = '') AND sim_slot = ?"
                        val args = arrayOf(slot.toString())
                        runCatching { cr.update(smsUri, cv, sel, args) }
                        runCatching { cr.update(mmsUri, cv, sel, args) }
                    }
                }.onFailure { xlog(it) }
            }, "OneUIX-CmcSmsImsiBackfill").start()
        }

        // 1. SqliteWrapper.insert：
        //    (a) 主设备在虚拟 deviceId != 0 下归一化到 DEVICE_ID_DEFAULT (0)，彻底避免 BP2A/Android 15 写短信 NPE 导致卡「发送中」4 分钟
        //    (b) 副设备写入跨设备短信时按 sim_slot 回填主设备 sim_imsi，让原生气泡正确显示 [1][📱]/[2][📱] 并自动匹配回复卡槽
        runCatching {
            val sqliteWrapperClass = classLoader.loadClass("com.samsung.android.messaging.common.wrapper.SqliteWrapper")
            val insertMethod = sqliteWrapperClass.getDeclaredMethod(
                "insert",
                Context::class.java,
                Uri::class.java,
                ContentValues::class.java
            )
            xposedModule.hook(insertMethod).intercept { chain ->
                val origCtx = chain.args[0] as? Context
                val cv = chain.args[2] as? ContentValues
                var newArgs: Array<Any?>? = null

                if (Build.VERSION.SDK_INT >= 34 && origCtx != null && origCtx.deviceId != Context.DEVICE_ID_DEFAULT) {
                    runCatching {
                        val defaultCtx = origCtx.createDeviceContext(Context.DEVICE_ID_DEFAULT)
                        newArgs = chain.args.toTypedArray().also { it[0] = defaultCtx }
                    }
                }

                if (cv != null) {
                    val cmcProp = cv.getAsString("cmc_prop")
                    if (!cmcProp.isNullOrEmpty() && cv.getAsString("sim_imsi").isNullOrEmpty()) {
                        val slot = cv.getAsInteger("sim_slot") ?: -1
                        val pdImsi = resolvePdImsi(slot)
                        if (!pdImsi.isNullOrEmpty()) {
                            cv.put("sim_imsi", pdImsi)
                        }
                    }
                }

                if (newArgs != null) chain.proceed(newArgs!!) else chain.proceed()
            }
        }.onFailure { xlog(it) }

        // 2. MultiSimManagerWrapper.getSimSlotByImsi：同步短信缺少 sim_imsi 时回退使用 sim_slot，解决回复主机卡 2 短信总跳回卡 1
        runCatching {
            val wrapperClass = classLoader.loadClass("com.samsung.android.messaging.common.util.MultiSimManagerWrapper")
            wrapperClass.declaredMethods
                .filter { it.name == "getSimSlotByImsi" && it.parameterTypes.size == 3 }
                .forEach { method ->
                    xposedModule.hook(method).intercept { chain ->
                        val simSlot = chain.args[0] as? Int ?: -1
                        val imsi = chain.args[1] as? String
                        val isCmc = chain.args[2] as? Boolean ?: false
                        val orig = chain.proceed() as? Int ?: -1
                        if (orig == -1 && isCmc && imsi.isNullOrEmpty() && simSlot in 0..1) {
                            simSlot
                        } else {
                            orig
                        }
                    }
                }
        }.onFailure { xlog(it) }

        // 3. 在主设备 SIM 信息同步完成后一次性回填历史同步短信的 sim_imsi，让旧会话也能显示原生 [1][📱]/[2][📱] 图标
        if (cmcPdMultiSimClass != null) {
            runCatching {
                cmcPdMultiSimClass.declaredMethods
                    .filter { it.name == "fromBundle" || it.name == "updatePdSimInfo" || it.name == "updateImsiBySlot" }
                    .forEach { method ->
                        xposedModule.hook(method).intercept { chain ->
                            val result = chain.proceed()
                            scheduleHistoricalImsiBackfill(null)
                            result
                        }
                    }
            }.onFailure { xlog(it) }
        }

        // 4. 修复 PD 选卡弹窗空指针与名称区分，并放开非国行 CSC 下的 PD 双卡选择器
        runCatching {
            val cmcFeatureClass = classLoader.loadClass("com.samsung.android.messaging.common.configuration.cmc.CmcFeature")
            cmcFeatureClass.declaredMethods
                .filter { it.name == "getSimCarrierOnPd" && it.parameterTypes.size == 1 }
                .forEach { method ->
                    xposedModule.hook(method).intercept { chain ->
                        (chain.proceed() as? String) ?: ""
                    }
                }

            cmcFeatureClass.declaredMethods
                .filter { it.name == "getSimNameOnPd" && it.parameterTypes.size == 1 }
                .forEach { method ->
                    xposedModule.hook(method).intercept { chain ->
                        val orig = (chain.proceed() as? String)?.trim().orEmpty()
                        val slot = (chain.args[0] as? Int ?: 0) + 1
                        val base = orig.ifEmpty { "SIM $slot" }
                        val isZh = Locale.getDefault().language.startsWith("zh")
                        val prefix = if (isZh) "远程 " else "Remote "
                        if (base.startsWith("远程") || base.startsWith("Remote", ignoreCase = true)) {
                            base
                        } else {
                            prefix + base
                        }
                    }
                }
        }.onFailure { xlog(it) }

        runCatching {
            val featureClass = classLoader.loadClass("com.samsung.android.messaging.common.configuration.Feature")
            featureClass.declaredMethods
                .filter { it.name == "isEnableNewUsim" && it.parameterTypes.isEmpty() }
                .forEach { method ->
                    xposedModule.hook(method).intercept { chain ->
                        val orig = chain.proceed() as? Boolean ?: false
                        if (orig) {
                            true
                        } else {
                            runCatching { isDualSimActivatedMethod?.invoke(null) as? Boolean ?: false }.getOrDefault(false)
                        }
                    }
                }
        }.onFailure { xlog(it) }
    }
}
