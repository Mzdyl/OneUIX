package io.github.soclear.oneuix.hook

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.os.Bundle
import android.webkit.WebView
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface
import io.github.soclear.oneuix.common.Package
import io.github.soclear.oneuix.hook.util.xlog

object StorageAgent {
    context(xposedModule: XposedModule, param: XposedModuleInterface.PackageReadyParam)
    fun bypassCountryCheck() {
        if (param.packageName != Package.STORAGE_AGENT) return
        val classLoader = param.classLoader

        // 1. Spoof system app flags to satisfy Google MediaSync check ((flags & 129) != 0)
        try {
            val appPkgMgrClass = classLoader.loadClass("android.app.ApplicationPackageManager")
            appPkgMgrClass.declaredMethods.filter { it.name == "getApplicationInfo" }.forEach { method ->
                xposedModule.hook(method).intercept { chain ->
                    val appInfo = chain.proceed() as? ApplicationInfo
                    if (appInfo?.packageName == Package.STORAGE_AGENT) {
                        appInfo.flags = appInfo.flags or ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP
                    }
                    appInfo
                }
            }

            appPkgMgrClass.declaredMethods.filter { it.name == "getPackageInfo" }.forEach { method ->
                xposedModule.hook(method).intercept { chain ->
                    val pkgInfo = chain.proceed() as? PackageInfo
                    if (pkgInfo?.packageName == Package.STORAGE_AGENT) {
                        pkgInfo.applicationInfo?.let {
                            it.flags = it.flags or ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP
                        }
                    }
                    pkgInfo
                }
            }

            val contextWrapperClass = classLoader.loadClass("android.content.ContextWrapper")
            val getAppInfoMethod = contextWrapperClass.getDeclaredMethod("getApplicationInfo")
            xposedModule.hook(getAppInfoMethod).intercept { chain ->
                val appInfo = chain.proceed() as? ApplicationInfo
                if (appInfo?.packageName == Package.STORAGE_AGENT) {
                    appInfo.flags = appInfo.flags or ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP
                }
                appInfo
            }
        } catch (t: Throwable) {
            xlog(t)
        }

        // 2. Hook SystemProperties to enable GSDK useragent spoofing and logcat debug dynamically
        try {
            val sysPropClass = classLoader.loadClass("android.os.SystemProperties")
            sysPropClass.declaredMethods.filter { it.name == "get" }.forEach { method ->
                xposedModule.hook(method).intercept { chain ->
                    val key = chain.args.firstOrNull() as? String
                    when (key) {
                        "gsdktest.spoofuseragent" -> "true"
                        "gsdk.log_to_logcat" -> "true"
                        else -> chain.proceed()
                    }
                }
            }
        } catch (t: Throwable) {
            xlog(t)
        }


        // 3. Bypass country check (1.6.11+ GooglePhotosCountrySupport, fallback to legacy GCloudSDKBaseAsync)
        try {
            val countrySupportClass = runCatching {
                classLoader.loadClass("com.samsung.android.agent.storage.cloudui.data.googlephotos.GooglePhotosCountrySupport")
            }.getOrNull()
            if (countrySupportClass != null) {
                val isSupportedMethod = countrySupportClass.getDeclaredMethod("isSupportedCountry")
                xposedModule.hook(isSupportedMethod).intercept { true }
            } else {
                val asyncClass = classLoader.loadClass("com.samsung.android.agent.storage.ui.sdk.GCloudSDKBaseAsync")
                val getCountryMethod = asyncClass.getDeclaredMethod("getCountryCodeByDevice")
                xposedModule.hook(getCountryMethod).intercept { "US" }
            }
        } catch (t: Throwable) {
            xlog(t)
        }

        // 4. Hook IsSupportedCountryHandler to always return supported = true
        try {
            val handlerClass = classLoader.loadClass("com.samsung.android.agent.storage.ui.provider.handler.IsSupportedCountryHandler")
            val handleMethod = handlerClass.getDeclaredMethod("handle", Bundle::class.java)
            xposedModule.hook(handleMethod).intercept {
                Bundle().apply { putBoolean("supported", true) }
            }
        } catch (t: Throwable) {
            xlog(t)
        }

        // 5. Prevent forced app update popup from Galaxy Store
        try {
            val updateManagerClass = classLoader.loadClass("com.samsung.android.agent.storage.ui.update.ForceAppUpdateManager")
            val checkUpdateMethod = updateManagerClass.getDeclaredMethod("checkUpdate", Context::class.java, Boolean::class.javaPrimitiveType)
            xposedModule.hook(checkUpdateMethod).intercept { false }
        } catch (t: Throwable) {
            xlog(t)
        }

        // 6. User-Agent Spoofing to prevent Google OAuth from blocking embedded WebView
        try {
            val controllerClass = classLoader.loadClass(
                "com.samsung.android.agent.storage.ui.onboarding.controller.OAuthWebViewController"
            )
            val applyMethod = controllerClass.getDeclaredMethod("applyInlineUserAgent")
            xposedModule.hook(applyMethod).intercept { chain ->
                val controller = chain.thisObject
                val webViewField = controllerClass.getDeclaredField("mWebView").apply { isAccessible = true }
                val webView = webViewField.get(controller) as? WebView
                if (webView != null) {
                    val settings = webView.settings
                    val ua = settings.userAgentString
                    val cleanUa = ua.replace("; wv", "")
                        .replace(Regex("Version/\\d+\\.\\d+\\s?"), "")
                        .replace(" WebViewInline", "")
                    settings.userAgentString = cleanUa
                    try {
                        WebView.setWebContentsDebuggingEnabled(true)
                    } catch (_: Throwable) {}
                }
                null
            }
        } catch (t: Throwable) {
            xlog(t)
        }


        // 7. Force unhide auth WebView when page finishes loading & log auth events
        try {
            val authListenerClass = classLoader.loadClass(
                "com.samsung.android.agent.storage.ui.onboarding.controller.OAuthWebViewController\$AuthEventListener"
            )
            authListenerClass.declaredMethods.filter { it.name == "onPageFinished" }.forEach { method ->
                xposedModule.hook(method).intercept { chain ->
                    val result = chain.proceed()
                    val url = chain.args.firstOrNull() as? String ?: ""
                    if (url.isNotEmpty() && url != "about:blank") {
                        runCatching {
                            chain.thisObject.javaClass.getDeclaredMethod("onAuthPageRendered").invoke(chain.thisObject)
                        }.onFailure { xlog(it) }
                    }
                    result
                }
            }

            authListenerClass.declaredMethods.filter { it.name == "onAuthFailure" }.forEach { method ->
                xposedModule.hook(method).intercept { chain ->
                    val th = chain.args.firstOrNull() as? Throwable
                    xlog(th ?: Exception("onAuthFailure"))
                    chain.proceed()
                }
            }
        } catch (t: Throwable) {
            xlog(t)
        }

        // 8. Plaintext logging for Samsung GCS debug
        try {
            val logClass = classLoader.loadClass("com.samsung.android.agent.storage.ui.utils.Log")
            val getEncodedMethod = logClass.getDeclaredMethod("getEncodedString", String::class.java)
            xposedModule.hook(getEncodedMethod).intercept { chain ->
                chain.args.firstOrNull() as? String ?: ""
            }
        } catch (t: Throwable) {
            xlog(t)
        }

        // 9. Bypass Samsung Account link server call (returns 500 in China region) and retain Google Photos sync
        try {
            val samsungAccountLinkClass = classLoader.loadClass(
                "com.samsung.android.agent.storage.ui.account.SamsungAccountLink"
            )
            val (linkResultClass, linkStatusClass) = runCatching {
                classLoader.loadClass("com.samsung.android.agent.storage.cloudui.domain.model.AccountLinkResult") to
                    classLoader.loadClass("com.samsung.android.agent.storage.cloudui.domain.model.AccountLinkStatus")
            }.getOrElse {
                classLoader.loadClass("com.samsung.android.agent.storage.ui.account.SamsungAccountLink\$LinkResult") to
                    classLoader.loadClass("com.samsung.android.agent.storage.ui.account.SamsungAccountLinkStatus")
            }
            val successLink = linkStatusClass.getDeclaredField("SUCCESS_LINK").get(null)
            val successWithLink = linkStatusClass.getDeclaredField("SUCCESS_WITH_LINK").get(null)
            val linkResultConstructor = linkResultClass.getDeclaredConstructor(linkStatusClass, String::class.java, String::class.java).apply {
                isAccessible = true
            }

            samsungAccountLinkClass.declaredMethods.filter { it.name == "linkAccount" }.forEach { method ->
                xposedModule.hook(method).intercept { chain ->
                    @Suppress("UNCHECKED_CAST")
                    val consumer = chain.args.getOrNull(4) as? java.util.function.Consumer<Any>
                    val accountName = chain.args.getOrNull(3) as? String ?: "dummy@gmail.com"
                    val successResult = linkResultConstructor.newInstance(successLink, "dummy_link_id", accountName)
                    consumer?.accept(successResult)
                    null
                }
            }

            samsungAccountLinkClass.declaredMethods.filter { it.name == "getLinkList" }.forEach { method ->
                xposedModule.hook(method).intercept { chain ->
                    val context = chain.args[0] as Context
                    @Suppress("UNCHECKED_CAST")
                    val consumer = chain.args.getOrNull(1) as? java.util.function.Consumer<Any>
                    val savedAccount = try {
                        context.getSharedPreferences("google_cloud_setting", Context.MODE_PRIVATE)
                            .getString("saved_account_name", null)
                    } catch (_: Throwable) {
                        null
                    } ?: "dummy@gmail.com"
                    val successResult = linkResultConstructor.newInstance(successWithLink, "dummy_link_id", savedAccount)
                    consumer?.accept(successResult)
                    null
                }
            }
        } catch (t: Throwable) {
            xlog(t)
        }

        // Defensive guard: CN One UI 8.5 MediaProvider does not expose content://secmedia/raw_query/cloud
        try {
            val crClass = android.content.ContentResolver::class.java
            crClass.declaredMethods
                .filter { it.name == "query" && it.parameterTypes.isNotEmpty() && it.parameterTypes[0] == android.net.Uri::class.java }
                .forEach { method ->
                    xposedModule.hook(method).intercept { chain ->
                        val uri = chain.args.firstOrNull() as? android.net.Uri
                        if (uri != null && uri.toString().startsWith("content://secmedia/raw_query/cloud")) {
                            try {
                                chain.proceed()
                            } catch (_: UnsupportedOperationException) {
                                val projection = chain.args.getOrNull(1) as? Array<*>
                                val cols = projection?.filterIsInstance<String>()?.toTypedArray() ?: emptyArray()
                                android.database.MatrixCursor(cols)
                            }
                        } else {
                            chain.proceed()
                        }
                    }
                }
        } catch (t: Throwable) {
            xlog(t)
        }

        // Suppress MediaSync SDK falsely reporting coroutine CancellationException as system_app_crash
        try {
            val dropBoxClass = android.os.DropBoxManager::class.java
            val addTextMethod = dropBoxClass.getDeclaredMethod("addText", String::class.java, String::class.java)
            xposedModule.hook(addTextMethod).intercept { chain ->
                val tag = chain.args.getOrNull(0) as? String
                val data = chain.args.getOrNull(1) as? String
                if (tag == "system_app_crash" && data != null &&
                    (data.contains("was cancelled; job=") || data.contains("CancellationException"))
                ) {
                    null
                } else {
                    chain.proceed()
                }
            }
        } catch (t: Throwable) {
            xlog(t)
        }
    }
}
