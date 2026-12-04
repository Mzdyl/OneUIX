package io.github.soclear.oneuix.hook

import android.content.Context
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface
import io.github.soclear.oneuix.common.Package
import io.github.soclear.oneuix.common.Preference
import io.github.soclear.oneuix.hook.util.afterAttachTry
import io.github.soclear.oneuix.hook.util.longVersionCode
import io.github.soclear.oneuix.hook.util.xlog
import java.io.File
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.luckypray.dexkit.DexKitBridge
import org.luckypray.dexkit.wrap.DexMethod

object ReminderWear {
    private const val DIAG = false
    private const val CN_COMPANION = "com.google.android.wearable.app.cn"
    private const val CACHE_FILE = "OneUIXReminderWear.json"
    private const val SCHEMA_VERSION = 1

    @Serializable
    private data class GateCache(
        val versionCode: Long,
        val schemaVersion: Int = SCHEMA_VERSION,
        val methods: List<String> = emptyList(),
    )

    private val json = Json { ignoreUnknownKeys = true }

    context(xposedModule: XposedModule)
    private fun diag(msg: String) {
        if (DIAG) xlog(msg)
    }

    context(xposedModule: XposedModule, param: XposedModuleInterface.PackageReadyParam)
    fun init(pref: Preference.Other) {
        if (param.packageName != Package.SREMINDER) return
        if (!pref.bypassReminderWearableCnCheck) return
        diag("OneUIX: ReminderWear init")
        openWearMessageGate()
    }

    context(xposedModule: XposedModule)
    private fun openWearMessageGate() = afterAttachTry {
        val cacheFile = File(filesDir, CACHE_FILE)
        val version = longVersionCode
        val methods = loadCachedMethods(cacheFile, version) ?: discoverGateMethods().also { discovered ->
            runCatching {
                cacheFile.writeText(
                    json.encodeToString(GateCache(versionCode = version, schemaVersion = SCHEMA_VERSION, methods = discovered))
                )
            }
        }
        if (methods.isEmpty()) {
            diag("OneUIX: [ReminderWear] no gate method found")
            return@afterAttachTry
        }
        var hooked = 0
        methods.forEach { serialized ->
            runCatching {
                val method = DexMethod(serialized).getMethodInstance(classLoader)
                xposedModule.hook(method).intercept { false }
                hooked++
                diag("OneUIX: [ReminderWear] hooked $serialized -> false")
            }.onFailure { xlog(it) }
        }
        diag("OneUIX: [ReminderWear] $hooked/${methods.size} gate method(s) hooked")
    }

    private fun loadCachedMethods(file: File, versionCode: Long): List<String>? {
        val cached = runCatching { json.decodeFromString<GateCache>(file.readText()) }.getOrNull() ?: return null
        return if (cached.versionCode == versionCode && cached.schemaVersion == SCHEMA_VERSION) cached.methods else null
    }

    private fun Context.discoverGateMethods(): List<String> {
        System.loadLibrary("dexkit")
        return DexKitBridge.create(classLoader, true).use { bridge ->
            bridge.findMethod {
                matcher {
                    returnType = "boolean"
                    paramCount = 0
                    usingStrings(CN_COMPANION)
                }
            }.map { it.toDexMethod().serialize() }
        }
    }
}
