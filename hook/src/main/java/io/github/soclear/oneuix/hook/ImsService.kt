package io.github.soclear.oneuix.hook

import android.content.Context
import android.os.Bundle
import android.os.Message
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface
import io.github.soclear.oneuix.common.Package
import io.github.soclear.oneuix.hook.cmc.CmcSipRelay
import io.github.soclear.oneuix.hook.cmc.PeerAddressCache
import io.github.soclear.oneuix.hook.util.reflect
import io.github.soclear.oneuix.hook.util.xlog
import java.io.File
import java.lang.ref.WeakReference
import java.net.Inet4Address
import java.net.NetworkInterface

object ImsService {
    private const val DIAG = false
    private val peerAddresses = PeerAddressCache()

    context(xposedModule: XposedModule)
    private fun diag(msg: String) {
        if (DIAG) xlog(msg)
    }
    @Volatile private var latestKeepaliveAlarmId: Int? = null
    @Volatile private var resipMiscHandlerRef: WeakReference<Any>? = null
    @Volatile private var isSipRelayingOverVirtualLan: Boolean = false
    @Volatile private var configuredVirtualLanPeerIp: String = ""
    @Volatile private var relaySwitchTrigger: ((String) -> Unit)? = null

    context(xposedModule: XposedModule, param: XposedModuleInterface.PackageReadyParam)
    fun handleHooks(
        enableVirtualLanP2p: Boolean = false,
        virtualLanPeerIp: String = "",
        relayCmcSipViaPd: Boolean = true,
        useChinaCmcServer: Boolean = false,
        bypassSameWifiRestriction: Boolean = false,
        unlockMobileNetwork: Boolean = false,
        mdecDeviceType: Int = 0
    ) {
        if (param.packageName != Package.IMS_SERVICE) return
        val proc = runCatching { android.app.Application.getProcessName() }.getOrNull()
        if (proc != null && proc != Package.IMS_SERVICE) return
        val classLoader = param.classLoader
        imsClassLoader = classLoader
        configuredVirtualLanPeerIp = virtualLanPeerIp

        val isChina = useChinaCmcServer || try {
            val sysProp = Class.forName("android.os.SystemProperties")
            val getMethod = sysProp.getMethod("get", String::class.java, String::class.java)
            (getMethod.invoke(null, "ro.csc.countryiso_code", "") as? String)?.equals("CN", ignoreCase = true) == true
        } catch (_: Throwable) {
            false
        }

        // 1. 国行服务器中继协议声明：单独 Hook getCmcRelayType 返回 "priv-p2p"，不污染 isSupportSameWiFiOnly
        if (isChina) {
            runCatching {
                val clazz = classLoader.loadClass("com.sec.internal.ims.core.cmc.CmcAccountManager")
                clazz.declaredMethods.filter { it.name == "getCmcRelayType" }.forEach { method ->
                    xposedModule.hook(method).intercept { "priv-p2p" }
                }
            }.onFailure { xlog(it) }

            runCatching {
                val clazz = classLoader.loadClass("com.sec.internal.ims.core.handler.secims.CmcProfile")
                clazz.declaredMethods.filter { it.name == "getCmcRelayType" }.forEach { method ->
                    xposedModule.hook(method).intercept { "priv-p2p" }
                }
            }.onFailure { xlog(it) }

            runCatching {
                val clazz = classLoader.loadClass("com.sec.internal.ims.core.cmc.CmcAccessTokenStorage")
                clazz.declaredMethods.filter { it.name == "getServerUrl" }.forEach { method ->
                    xposedModule.hook(method).intercept { chain ->
                        val orig = chain.proceed() as? String
                        if (orig.isNullOrEmpty() || !orig.contains(".cn")) {
                            "cn-auth2.samsungosp.com.cn"
                        } else {
                            orig
                        }
                    }
                }
                val tokenClass = classLoader.loadClass("com.sec.internal.ims.core.cmc.CmcAccessTokenStorage\$CmcAccessToken")
                val tokenCtor = tokenClass.getConstructor(String::class.java, String::class.java)
                val getTokenMethod = tokenClass.getDeclaredMethod("getToken")
                val getUrlMethod = tokenClass.getDeclaredMethod("getUrl")
                clazz.declaredMethods.filter { it.name == "update" && it.parameterTypes.size == 1 }.forEach { method ->
                    xposedModule.hook(method).intercept { chain ->
                        val tokenObj = chain.args[0]
                        if (tokenObj != null) {
                            val url = getUrlMethod.invoke(tokenObj) as? String
                            if (url.isNullOrEmpty() || !url.contains(".cn")) {
                                val token = getTokenMethod.invoke(tokenObj) as? String ?: ""
                                val newArgs = chain.args.toTypedArray()
                                newArgs[0] = tokenCtor.newInstance(token, "cn-auth2.samsungosp.com.cn")
                                return@intercept chain.proceed(newArgs)
                            }
                        }
                        chain.proceed()
                    }
                }
                clazz.declaredMethods.filter { it.name == "initFromPref" }.forEach { method ->
                    xposedModule.hook(method).intercept { chain ->
                        chain.proceed()
                        try {
                            val storage = chain.thisObject
                            val currentTokenObj = storage?.reflect?.get("mCmcAccessToken")
                            val token = currentTokenObj?.reflect?.call("getToken") as? String ?: ""
                            val url = currentTokenObj?.reflect?.call("getUrl") as? String ?: ""
                            if (!url.contains(".cn")) {
                                val newToken = tokenCtor.newInstance(token, "cn-auth2.samsungosp.com.cn")
                                storage?.reflect?.set("mCmcAccessToken", newToken)
                                storage?.reflect?.call("updatePref")
                                xlog("OneUIX: CmcAccessTokenStorage corrected SA URL to cn-auth2.samsungosp.com.cn in pref")
                            }
                        } catch (t: Throwable) {
                            xlog(t)
                        }
                        null
                    }
                }
            }.onFailure { xlog(it) }

            runCatching {
                val clazz = classLoader.loadClass("com.sec.internal.ims.core.cmc.CmcSAServiceImpl")
                clazz.declaredMethods.filter { it.name == "handleAccessTokenSuccess" }.forEach { method ->
                    xposedModule.hook(method).intercept { chain ->
                        val bundle = chain.args.getOrNull(1) as? Bundle
                        if (bundle != null) {
                            bundle.putString("api_server_url", "cn-auth2.samsungosp.com.cn")
                            bundle.putString("auth_server_url", "cn-auth2.samsungosp.com.cn")
                        }
                        chain.proceed()
                    }
                }
            }.onFailure { xlog(it) }

            runCatching {
                val clazz = classLoader.loadClass("com.sec.internal.ims.core.cmc.CmcAccountManager")
                clazz.declaredMethods.filter { it.name == "getCmcRegiConfigForUserAgent" }.forEach { method ->
                    xposedModule.hook(method).intercept { chain ->
                        val bundle = chain.proceed() as? Bundle
                        bundle?.putString("SA_SERVER_URL", "cn-auth2.samsungosp.com.cn")
                        bundle
                    }
                }
            }.onFailure { xlog(it) }
        }

        // 2. 解除同一 Wi-Fi 限制
        if (bypassSameWifiRestriction || enableVirtualLanP2p) {
            runCatching {
                val clazz = classLoader.loadClass("com.sec.internal.ims.core.cmc.CmcAccountManager")
                val method = clazz.getDeclaredMethod("isSupportSameWiFiOnly")
                xposedModule.hook(method).intercept { false }
            }.onFailure { xlog(it) }

            // 统一主副设备 CMC PANI（i-wlan-node-id / BSSID）：
            // 国行 TAS 服务器强制要求主副设备处于“同一 Wi-Fi”才允许 CMC 呼叫，其服务端判定依据即为 SIP 头域中的 P-Access-Network-Info (PANI)。
            // 若副设备走 5G 蜂窝数据（或两端处于不同 Wi-Fi），副设备上报 3GPP-NR-TDD 或不同 BSSID，TAS 会直接返回 403 Forbidden [Server relay is restricted]。
            // 拦截 PaniGenerator.generate，当 profile 为 CMC（cmcType != 0）时，统一返回基于主设备 ID 生成的一致虚拟 WLAN PANI。
            runCatching {
                val clazz = classLoader.loadClass("com.sec.internal.ims.core.handler.secims.PaniGenerator")
                val method = clazz.declaredMethods.firstOrNull {
                    it.name == "generate" && it.parameterTypes.size == 4 && it.parameterTypes[3].name.endsWith("ImsProfile")
                }
                if (method != null) {
                    xposedModule.hook(method).intercept { chain ->
                        val profile = chain.args[3]
                        val cmcType = profile?.reflect?.call("getCmcType") as? Int ?: 0
                        val name = profile?.reflect?.call("getName") as? String ?: ""
                        if (cmcType != 0 || name.startsWith("SamsungCMC", ignoreCase = true)) {
                            val virtualBssid = getVirtualWlanBssid(classLoader)
                            val pani = "IEEE-802.11;i-wlan-node-id=$virtualBssid"
                            xlog("OneUIX: Overriding CMC PANI ($name, type=$cmcType): $pani")
                            pani
                        } else {
                            chain.proceed()
                        }
                    }
                }
            }.onFailure { xlog(it) }

            // 呼叫路由保障：当副设备发起呼叫时，确保主设备 (PD) 的 SIP URI 必然存在于 p2p 目标列表中
            runCatching {
                val clazz = classLoader.loadClass("com.sec.internal.ims.servicemodules.volte2.CmcServiceHelper")
                val regClass = classLoader.loadClass("com.sec.ims.ImsRegistration")
                val profileClass = classLoader.loadClass("com.sec.ims.volte2.data.CallProfile")
                val method = clazz.getDeclaredMethod("updateCmcP2pList", regClass, profileClass)
                xposedModule.hook(method).intercept { chain ->
                    chain.proceed()
                    try {
                        val profile = chain.args[1]
                        val reg = chain.args[0]
                        val imsProfile = reg?.reflect?.call("getImsProfile")
                        val cmcType = imsProfile?.reflect?.call("getCmcType") as? Int ?: 0
                        if (cmcType == 2 || cmcType == 4 || cmcType == 8) {
                            @Suppress("UNCHECKED_CAST")
                            val p2pList = (profile?.reflect?.call("getP2p") as? List<String>)?.toMutableList() ?: mutableListOf()
                            val imsRegistryClass = classLoader.loadClass("com.sec.internal.ims.registry.ImsRegistry")
                            val accountMgr = imsRegistryClass.getDeclaredMethod("getCmcAccountManager").invoke(null)
                            val cmcInfo = accountMgr?.reflect?.get("mCmcInfo")
                            val lineId = cmcInfo?.reflect?.get("mLineId") as? String
                            val ownerDevId = (cmcInfo?.reflect?.get("mLineOwnerDeviceId") as? String)
                                ?: (accountMgr?.reflect?.call("getCurrentLineOwnerDeviceId") as? String)
                            if (!lineId.isNullOrEmpty() && !ownerDevId.isNullOrEmpty()) {
                                val gr = if (ownerDevId.startsWith("urn:duid:")) ownerDevId else "urn:duid:$ownerDevId"
                                val pdUri = "sip:$lineId@samsungims.com;gr=$gr"
                                if (!p2pList.contains(pdUri)) {
                                    p2pList.add(0, pdUri)
                                    profile?.reflect?.call("setP2p", p2pList)
                                    xlog("OneUIX: Ensured PD URI in CallProfile p2p list: $p2pList")
                                }
                            }
                        }
                    } catch (t: Throwable) {
                        xlog(t)
                    }
                }
            }.onFailure { xlog(it) }
        }

        // 2.5 副设备双卡 CMC 放行：防止 cmc_selected_sims_on_pd 瞬态为 -1 时 CmcImsServiceUtil 丢弃 CMC_EXTERNAL_CALL_SLOT
        if (mdecDeviceType == 2) {
            runCatching {
                val clazz = classLoader.loadClass("com.sec.internal.ims.core.cmc.CmcAccountManager")
                clazz.declaredMethods.filter { it.name == "isSupportDualSimCMC" }.forEach { method ->
                    xposedModule.hook(method).intercept { chain ->
                        val orig = chain.proceed() as? Boolean ?: false
                        if (orig) return@intercept true
                        val cr = currentContext(chain.thisObject)?.contentResolver
                        if (cr != null) {
                            val selected = runCatching {
                                android.provider.Settings.Global.getInt(cr, "cmc_selected_sims_on_pd", -1)
                            }.getOrDefault(-1)
                            val dualSupported = runCatching {
                                android.provider.Settings.Global.getInt(cr, "cmc_is_dual_sim_supported_on_pd", 0)
                            }.getOrDefault(0)
                            selected == 2 || dualSupported == 1
                        } else {
                            false
                        }
                    }
                }
            }.onFailure { xlog(it) }
        }

        // 3. 解除移动网络限制（蜂窝数据 5G/4G 下注册与呼叫）
        if (unlockMobileNetwork || enableVirtualLanP2p) {
            // 解除 Wi-Fi Only 设置（国行 ROM 默认隐藏该开关且为 true）
            runCatching {
                val clazz = classLoader.loadClass("com.sec.internal.ims.core.cmc.CmcAccountManager")
                val method = clazz.getDeclaredMethod("isWifiOnly")
                xposedModule.hook(method).intercept { false }
            }.onFailure { xlog(it) }

            // 允许在蜂窝网络（5G/LTE，RAT != 18）下注册 CMC
            runCatching {
                val clazz = classLoader.loadClass("com.sec.internal.ims.core.RegistrationGovernorCmc")
                clazz.declaredMethods.filter { it.name == "isReadyToRegisterOnMobileNetwork" }.forEach { method ->
                    xposedModule.hook(method).intercept { chain ->
                        val rat = chain.args[0] as? Int ?: 0
                        if (rat == 18) {
                            chain.proceed()
                        } else {
                            true
                        }
                    }
                }
            }.onFailure { xlog(it) }

            // 确保 CMC 配置文件在 LTE (13) 和 NR (20) 下均开启 mmtel 语音服务集
            runCatching {
                val clazz = classLoader.loadClass("com.sec.internal.ims.core.cmc.CmcProfileManager")
                clazz.declaredMethods.filter { it.name == "updateProfile" || it.name == "makeProfileMap" }.forEach { method ->
                    xposedModule.hook(method).intercept { chain ->
                        val result = chain.proceed()
                        try {
                            val map = chain.thisObject?.reflect?.get("mProfileMap") as? Map<*, *>
                            map?.values?.forEach { profile ->
                                for (rat in listOf(13, 18, 20)) {
                                    profile?.reflect?.call("setServiceSet", rat, setOf("mmtel"))
                                    profile?.reflect?.call("setNetworkEnabled", rat, true)
                                }
                            }
                        } catch (t: Throwable) {
                            xlog(t)
                        }
                        result
                    }
                }
            }.onFailure { xlog(it) }
        }

        // 3. 虚拟局域网（ZeroTier / WireGuard / VPN）P2P 跨公网呼叫支持
        if (enableVirtualLanP2p) {
            // 放行底层 Wi-Fi Direct 特性开关（三星硬编码返回 false）
            runCatching {
                val clazz = classLoader.loadClass("com.sec.internal.imsphone.cmc.CmcP2pController")
                val method = clazz.getDeclaredMethod("isEnabledWifiDirectFeature")
                xposedModule.hook(method).intercept { chain ->
                    if (hasVirtualLanInterface()) true else (chain.proceed() as? Boolean ?: false)
                }
            }.onFailure { xlog(it) }

            // 放行 Wi-Fi 连通性判断：当虚拟网卡存在时，即使断开物理 Wi-Fi 也认为网络可用
            runCatching {
                val clazz = classLoader.loadClass("com.samsung.android.cmcp2phelper.utils.P2pUtils")
                val method = clazz.getDeclaredMethod("isWifiConnected", Context::class.java)
                xposedModule.hook(method).intercept { chain ->
                    val result = chain.proceed() as? Boolean ?: false
                    if (result) true else hasVirtualLanInterface()
                }
            }.onFailure { xlog(it) }

            // 监听套接字通配绑定 (0.0.0.0) 与本地虚拟 IP 广播
            runCatching {
                val clazz = classLoader.loadClass("com.samsung.android.cmcp2phelper.utils.P2pUtils")
                clazz.declaredMethods.filter { it.name == "getIpAddress" || it.name == "getIPv4Address" }.forEach { method ->
                    xposedModule.hook(method).intercept { chain ->
                        val arg0 = chain.args.firstOrNull() as? String
                        if (arg0 == "wlan" || arg0 == "swlan") {
                            val stackTrace = Thread.currentThread().stackTrace
                            val isSocketBinding = stackTrace.any { element ->
                                element.className.contains("CphUnicastWifiReceiver") ||
                                element.className.contains("CphUnicastWifiSender")
                            }
                            if (isSocketBinding) {
                                "0.0.0.0"
                            } else {
                                getVirtualLanIp() ?: chain.proceed()
                            }
                        } else {
                            chain.proceed()
                        }
                    }
                }
            }.onFailure { xlog(it) }

            // 监听对端发来的握手包并自学习对端 IP（双向自愈），避免因 ARP 缓存过期导致丢失
            runCatching {
                val receiverClass = classLoader.loadClass("com.samsung.android.cmcp2phelper.transport.internal.CphReceiver")
                val msgClass = classLoader.loadClass("com.samsung.android.cmcp2phelper.data.CphMessage")
                val method = receiverClass.getDeclaredMethod("handleReceivedMessage", msgClass)
                xposedModule.hook(method).intercept { chain ->
                    try {
                        val msg = chain.args[0]
                        val ip = msg?.reflect?.call("getResponderIP") as? String
                        if (!ip.isNullOrBlank() && ip != getVirtualLanIp()) {
                            val deviceId = runCatching { msg.reflect.call("getDeviceId") as? String }.getOrNull()
                            peerAddresses.remember(deviceId, ip)
                        }
                        // 无论消息类型（Discovery 探测或 Command 呼叫命令），强制将发送方加入 CphDeviceManager 的 cacheMap，确保主副设备对等互通
                        val devMgrClass = classLoader.loadClass("com.samsung.android.cmcp2phelper.data.CphDeviceManager")
                        devMgrClass.getDeclaredMethod("addToCache", msgClass).invoke(null, msg)
                    } catch (_: Throwable) {}
                    chain.proceed()
                }
            }.onFailure { xlog(it) }

            // 监听 P2P 呼叫命令（event: 101, method: INVITE 等），输出即时链路状态日志并主动唤醒 SIP KeepAlive 栈
            runCatching {
                val clazz = classLoader.loadClass("com.sec.internal.ims.servicemodules.volte2.CmcP2pHelperManager\$p2pCommandListener")
                val method = clazz.getDeclaredMethod("onReceiveCommand", String::class.java, String::class.java)
                xposedModule.hook(method).intercept { chain ->
                    val devId = chain.args.getOrNull(0) as? String
                    val msg = chain.args.getOrNull(1) as? String
                    xlog("OneUIX: P2P Command received from $devId: $msg")
                    if (msg?.contains("\"event\":101") == true && msg.contains("\"INVITE\"")) {
                        wakeUpKeepAliveStack()
                    }
                    chain.proceed()
                }
            }.onFailure { xlog(it) }

            // 确保对端 IP 查询永不返回空，即使 cacheMap 尚未构建也能直接命中虚拟 LAN IP
            runCatching {
                val devMgrClass = classLoader.loadClass("com.samsung.android.cmcp2phelper.data.CphDeviceManager")
                val method = devMgrClass.getDeclaredMethod("getTargetIpAddress", String::class.java)
                xposedModule.hook(method).intercept { chain ->
                    val result = chain.proceed() as? String
                    if (result.isNullOrEmpty() || virtualLanPeerIp.isNotBlank()) {
                        val fallbackIp = peerAddresses.resolve(
                            manualAddress = virtualLanPeerIp,
                            deviceId = chain.args.firstOrNull() as? String,
                            localAddress = getVirtualLanIp()
                        ) ?: return@intercept result
                        if (fallbackIp.isNotEmpty()) {
                            xlog("OneUIX: Fallback getTargetIpAddress for ${chain.args[0]} -> $fallbackIp")
                        }
                        fallbackIp
                    } else {
                        result
                    }
                }
            }.onFailure { xlog(it) }

            // 确保主设备 (PD) 发送 P2P Command 时 supportDevices 不为空（否则官方代码直接 return 丢弃指令）
            runCatching {
                val devMgrClass = classLoader.loadClass("com.samsung.android.cmcp2phelper.data.CphDeviceManager")
                val method = devMgrClass.getDeclaredMethod("getDeviceList", String::class.java)
                xposedModule.hook(method).intercept { chain ->
                    @Suppress("UNCHECKED_CAST")
                    val result = chain.proceed() as? Collection<Any>
                    if (result.isNullOrEmpty()) {
                        val localIp = getVirtualLanIp()
                        if (peerAddresses.resolve(virtualLanPeerIp, localAddress = localIp) != null ||
                            peerAddresses.addresses(localIp).isNotEmpty()
                        ) {
                            try {
                                val infoClass = classLoader.loadClass("com.samsung.android.cmcp2phelper.DiscoveredDeviceInfo")
                                val imsRegistryClass = classLoader.loadClass("com.sec.internal.ims.registry.ImsRegistry")
                                val accountMgr = imsRegistryClass.getDeclaredMethod("getCmcAccountManager").invoke(null)
                                val cmcInfo = accountMgr?.reflect?.get("mCmcInfo")
                                val lineId = (cmcInfo?.reflect?.get("mLineId") as? String) ?: (chain.args[0] as? String) ?: ""
                                val cmcSettingMgr = accountMgr?.reflect?.get("mCmcSetting")
                                @Suppress("UNCHECKED_CAST")
                                val devIdList = (cmcSettingMgr?.reflect?.call("getDeviceIdList") as? List<String>) ?: emptyList()
                                val ownDevId = (cmcInfo?.reflect?.get("mDeviceId") as? String) ?: ""
                                val targetDevIds = devIdList.filter { it != ownDevId }.ifEmpty {
                                    listOf((cmcInfo?.reflect?.get("mLineOwnerDeviceId") as? String) ?: "")
                                }
                                val constructor = infoClass.getConstructor(String::class.java, String::class.java, Boolean::class.javaPrimitiveType)
                                val candidates = targetDevIds.filter { it.isNotBlank() }.distinct()
                                val fallbackList = candidates.filter { deviceId ->
                                    peerAddresses.resolve(
                                        manualAddress = if (candidates.size == 1) virtualLanPeerIp else "",
                                        deviceId = deviceId,
                                        localAddress = localIp
                                    ) != null
                                }.map { constructor.newInstance(lineId, it, true) }
                                if (fallbackList.isNotEmpty()) {
                                    xlog("OneUIX: Fallback getDeviceList provided simulated peers: $targetDevIds for line $lineId")
                                    fallbackList
                                } else {
                                    result ?: emptyList<Any>()
                                }
                            } catch (_: Throwable) {
                                result ?: emptyList<Any>()
                            }
                        } else {
                            result ?: emptyList<Any>()
                        }
                    } else {
                        result
                    }
                }
            }.onFailure { xlog(it) }

            // 对等发现列表注入：将 ZeroTier 对端 IP 注入 P2P Discovery 列表
            runCatching {
                val clazz = classLoader.loadClass("com.sec.internal.ims.servicemodules.volte2.CmcP2pHelperManager")
                clazz.declaredMethods.filter { it.name == "startDiscovery" && it.parameterTypes.size == 2 }.forEach { method ->
                    xposedModule.hook(method).intercept { chain ->
                        @Suppress("UNCHECKED_CAST")
                        val originalList = chain.args[0] as? List<String> ?: emptyList()
                        val localIp = getVirtualLanIp()
                        val extraIps = linkedSetOf<String>()
                        PeerAddressCache.validAddress(virtualLanPeerIp)?.takeUnless { it == localIp }?.let(extraIps::add)
                        extraIps.addAll(peerAddresses.addresses(localIp))
                        extraIps.addAll(getZeroTierArpIps().filterNot { it == localIp })

                        val combinedList = ArrayList(originalList)
                        for (ip in extraIps) {
                            if (!combinedList.contains(ip)) {
                                combinedList.add(ip)
                            }
                        }
                        xlog("OneUIX: Augmented P2P discovery host list: $combinedList")
                        val newArgs = chain.args.toTypedArray()
                        newArgs[0] = combinedList
                        chain.proceed(newArgs)
                    }
                }
            }.onFailure { xlog(it) }

            // 放行 isInP2pArea：允许在蜂窝数据 (RAT != 18) 下维持 P2P 会话
            runCatching {
                val clazz = classLoader.loadClass("com.sec.internal.ims.servicemodules.volte2.CmcServiceHelper")
                val regClass = classLoader.loadClass("com.sec.ims.ImsRegistration")
                val method = clazz.getDeclaredMethod("isInP2pArea", regClass)
                xposedModule.hook(method).intercept { true }
            }.onFailure { xlog(it) }

            // 放行 isP2pDiscoveryDone：避免休眠唤醒后来电通知因等待周期探测完成而被延迟或取消
            runCatching {
                val clazz = classLoader.loadClass("com.sec.internal.ims.servicemodules.volte2.CmcServiceHelper")
                val method = clazz.getDeclaredMethod("isP2pDiscoveryDone")
                xposedModule.hook(method).intercept { true }
            }.onFailure { xlog(it) }

            // 保持主设备 mP2pRegiInfo 初始化
            runCatching {
                val clazz = classLoader.loadClass("com.sec.internal.ims.servicemodules.volte2.CmcServiceHelper")
                val regClass = classLoader.loadClass("com.sec.ims.ImsRegistration")
                val method = clazz.getDeclaredMethod("onRegistered", regClass)
                xposedModule.hook(method).intercept { chain ->
                    val result = chain.proceed()
                    try {
                        val helper = chain.thisObject
                        val regInfo = chain.args[0]
                        val profile = regInfo?.reflect?.call("getImsProfile")
                        val cmcType = profile?.reflect?.call("getCmcType") as? Int ?: 0
                        if (cmcType == 1) {
                            val currentP2pInfo = helper.reflect["mP2pRegiInfo"]
                            if (currentP2pInfo == null) {
                                helper.reflect["mP2pRegiInfo"] = regInfo
                                xlog("OneUIX: Initialized mP2pRegiInfo for Virtual LAN P2P")
                            }
                        }
                    } catch (t: Throwable) {
                        xlog(t)
                    }
                    result
                }
            }.onFailure { xlog(it) }

            // 7. P2P 虚拟局域网音频流（RTP）穿透自愈与接口解绑
            val cmcStreamChannels = java.util.concurrent.ConcurrentHashMap.newKeySet<Int>()

            // 副设备端 (S24U/SD)：拦截 ResipMediaHandler.saeCreateChannel 与 saeUpdateChannel
            runCatching {
                val mediaHandlerClass = classLoader.loadClass("com.sec.internal.ims.core.handler.secims.ResipMediaHandler")
                val mediaCandidates = mediaHandlerClass.declaredMethods.filter {
                    it.name == "saeCreateChannel" || it.name == "saeUpdateChannel"
                }
                diag("OneUIX: media hook probe -> ResipMediaHandler methods=" +
                    mediaHandlerClass.declaredMethods.count() + ", matched=" + mediaCandidates.size)
                mediaCandidates.forEach { method ->
                    xposedModule.hook(method).intercept { chain ->
                        val origLocalIp = chain.args[2] as? String
                        val origRemoteIp = chain.args[4] as? String
                        val peerIp = getPeerVirtualLanIp(virtualLanPeerIp, origRemoteIp)
                        val localVlanIp = getVirtualLanIp()
                        if (peerIp.isNullOrEmpty() || localVlanIp.isNullOrEmpty()) {
                            return@intercept chain.proceed()
                        }
                        if (origLocalIp == localVlanIp && origRemoteIp == peerIp) {
                            return@intercept chain.proceed()
                        }
                        val localPort = chain.args.getOrNull(3)
                        val remotePort = chain.args.getOrNull(5)
                        xlog("OneUIX: ${method.name} before: localIp=$origLocalIp:$localPort, remoteIp=$origRemoteIp:$remotePort, peerIp=$peerIp, localVlanIp=$localVlanIp, argc=${chain.args.size}")
                        val newArgs = chain.args.toTypedArray()
                        if (!peerIp.isNullOrEmpty()) {
                            newArgs[4] = peerIp
                        }
                        if (!localVlanIp.isNullOrEmpty()) {
                            newArgs[2] = localVlanIp
                        }
                        xlog("OneUIX: ${method.name} after: localIp=${newArgs[2]}, remoteIp=${newArgs[4]}")
                        chain.proceed(newArgs)
                    }
                }

                // 媒体 socket 绑定到虚拟局域网（ZeroTier）网络，保证 RTP 收发走同一个网卡。
                // 置 null 会退回默认网络（Wi-Fi），导致 zt* 接口回来的包进不了 socket：TX 有、RX 恒为 0。
                mediaHandlerClass.declaredMethods.filter { it.name == "bindToNetwork" }.forEach { method ->
                    xposedModule.hook(method).intercept { chain ->
                        val origNet = chain.args.getOrNull(0) as? android.net.Network
                        val ctx = currentContext(chain.thisObject)
                        val isSd = runCatching {
                            classLoader.loadClass("com.sec.internal.ims.registry.ImsRegistry")
                                .getDeclaredMethod("getCmcAccountManager").invoke(null)
                                ?.reflect?.call("isSecondaryDevice") as? Boolean ?: false
                        }.getOrDefault(false)

                        // 跨网时主设备这边默认网络是蜂窝，媒体 socket 绑在蜂窝上就发不到 zt* 接口，
                        // 副设备 RX 恒为 0；只要虚拟局域网接口在，就一并走解绑逻辑。
                        val needVlanRouting = isSd || isWifiNetwork(ctx, origNet) || hasVirtualLanInterface()
                        val vlanNetwork = if (needVlanRouting) {
                            virtualLanNetwork(ctx)
                        } else {
                            null
                        }
                        if (vlanNetwork != null) {
                            // 系统认识虚拟网卡时直接绑过去
                            xlog("OneUIX: bindToNetwork $origNet -> virtual LAN network $vlanNetwork")
                            val newArgs = chain.args.toTypedArray()
                            newArgs[0] = vlanNetwork
                            return@intercept chain.proceed(newArgs)
                        }
                        if (needVlanRouting) {
                            // 系统不认识虚拟网卡（ZeroTier 是 root 直管接口）：
                            // 解除绑定，socket 才能收到从 zt* 接口进来的 RTP。
                            // 同网段场景下地址不会被改写，默认网络仍是 Wi-Fi，同样能收。
                            xlog("OneUIX: bindToNetwork $origNet -> null (virtual LAN not in ConnectivityManager)")
                            val newArgs = chain.args.toTypedArray()
                            newArgs[0] = null
                            return@intercept chain.proceed(newArgs)
                        }
                        chain.proceed()
                    }
                }

                // 跨网时副设备只有蜂窝可用，PdnController.getDefaultNetworkBearer() 会报 CELLULAR，
                // native 的 SelectAudioInterface() 只有 pdn 为 wifi 时才立刻 saeInitialize；
                // 否则要等约 20 秒（通话十秒就挂断了），表现为接通但全程无声。
                // 只要虚拟局域网接口在，就把默认承载报成 WIFI，让音频引擎马上初始化。
                runCatching {
                    val pdnControllerClass = classLoader.loadClass("com.sec.internal.ims.core.PdnController")
                    val method = pdnControllerClass.getDeclaredMethod("getDefaultNetworkBearer")
                    xposedModule.hook(method).intercept { chain ->
                        if (mdecDeviceType == 2 && hasVirtualLanInterface()) {
                            diag("OneUIX: getDefaultNetworkBearer -> WIFI (CMC SD over virtual LAN)")
                            return@intercept 1
                        }
                        chain.proceed()
                    }
                }.onFailure { xlog(it) }

            }.onFailure { xlog(it) }

            // 主设备端 (S21+/PD)：拦截 ResipCmcHandler.sreCreateStream 与 sreSetNetId
            runCatching {
                val cmcHandlerClass = classLoader.loadClass("com.sec.internal.ims.core.handler.secims.ResipCmcHandler")
                cmcHandlerClass.declaredMethods.filter { it.name == "sreCreateStream" }.forEach { method ->
                    xposedModule.hook(method).intercept { chain ->
                        // args: (int i, int i2, int i3, String localIp, int localPort, String remoteIp, int remotePort, ...)
                        val streamType = chain.args[2] as? Int ?: 0
                        val origLocalIp = chain.args[3] as? String
                        val origRemoteIp = chain.args[5] as? String
                        val peerIp = getPeerVirtualLanIp(virtualLanPeerIp, origRemoteIp)
                            ?: return@intercept chain.proceed()
                        val localVlanIp = getVirtualLanIp()
                            ?: return@intercept chain.proceed()
                        xlog("OneUIX: sreCreateStream before: streamType=$streamType, localIp=$origLocalIp, remoteIp=$origRemoteIp, peerIp=$peerIp, localVlanIp=$localVlanIp")
                        // 严禁篡改运营商 VoLTE 流（IPv6 240e:...），仅对 CMC 流（IPv4 地址）替换虚拟局域网 IP
                        val isCmcStream = (origLocalIp != null && !origLocalIp.contains(":") && origRemoteIp != null && !origRemoteIp.contains(":"))
                        val result = if (isCmcStream) {
                            val newArgs = chain.args.toTypedArray()
                            if (!peerIp.isNullOrEmpty()) {
                                newArgs[5] = peerIp
                            }
                            if (!localVlanIp.isNullOrEmpty()) {
                                newArgs[3] = localVlanIp
                            }
                            xlog("OneUIX: sreCreateStream after (CMC Stream): localIp=${newArgs[3]}, remoteIp=${newArgs[5]}")
                            chain.proceed(newArgs)
                        } else {
                            chain.proceed()
                        }
                        if (isCmcStream && result is Int) {
                            cmcStreamChannels.add(result)
                            xlog("OneUIX: Tracked CMC stream channel: $result")
                        }
                        result
                    }
                }

                cmcHandlerClass.declaredMethods.filter { it.name == "sreDeleteStream" }.forEach { method ->
                    xposedModule.hook(method).intercept { chain ->
                        val ch = chain.args[0] as? Int ?: 0
                        cmcStreamChannels.remove(ch)
                        chain.proceed()
                    }
                }

                // 解除主设备 CMC 流对特定 Wi-Fi 网络句柄（NetId）的强制绑定，放行由内核路由到 ZeroTier
                cmcHandlerClass.declaredMethods.filter { it.name == "sreSetNetId" }.forEach { method ->
                    xposedModule.hook(method).intercept { chain ->
                        val ch = chain.args[0] as? Int ?: 0
                        val origNetId = chain.args[1] as? Long ?: 0L
                        if (cmcStreamChannels.contains(ch)) {
                            xlog("OneUIX: sreSetNetId intercepted for CMC stream: ch=$ch, origNetId=$origNetId -> setting 0L for ZeroTier routing")
                            val newArgs = chain.args.toTypedArray()
                            newArgs[1] = 0L
                            chain.proceed(newArgs)
                        } else {
                            chain.proceed()
                        }
                    }
                }
            }.onFailure { xlog(it) }

            // 拦截 UserAgent.updateRouteTable 避免蜂窝接口添加不可达的局域网路由导致抛错或破坏内核路由
            runCatching {
                val uaClass = classLoader.loadClass("com.sec.internal.ims.core.handler.secims.UserAgent")
                uaClass.declaredMethods.filter { it.name == "updateRouteTable" }.forEach { method ->
                    xposedModule.hook(method).intercept { chain ->
                        val addr = chain.args[1] as? String
                        diag("OneUIX: UserAgent.updateRouteTable intercepted: addr=$addr")
                        val peerIp = getPeerVirtualLanIp(virtualLanPeerIp)
                        val localIp = getVirtualLanIp()
                        if (addr == peerIp || addr == localIp || (addr != null && (addr.startsWith("10.0.0.") || addr.startsWith("192.168.")))) {
                            diag("OneUIX: UserAgent.updateRouteTable bypassed for: $addr")
                            return@intercept null
                        }
                        chain.proceed()
                    }
                }
            }.onFailure { xlog(it) }

            // 8. 主设备锚定 ZeroTier SIP-TLS 信令出口中继（端口偏移 +10000 避开主设备 reSIProcate 本地 ANY:8000 冲突）
            if (relayCmcSipViaPd) {
                if (mdecDeviceType == 1) {
                    CmcSipRelay.startOnPrimaryDevice(
                        portMap = mapOf(18000 to 8000, 15061 to 5061),
                        allowedManualPeerIp = virtualLanPeerIp,
                        localVlanIpProvider = { getVirtualLanIp() },
                        contextProvider = { currentContext() },
                        fallbackHostProvider = { upstreamPort ->
                            getCurrentCmcPcscfHostname(classLoader)
                                ?: if (upstreamPort == 8000) "pcscf1-c0-cn1.mdc-prd.cn" else "cn-centralsbc.samsungims.com"
                        },
                        onPeerConnected = { clientIp ->
                            peerAddresses.remember(null, clientIp)
                        },
                        log = { msg -> xlog(msg) },
                    )
                } else if (mdecDeviceType == 2) {
                    // 进程初始化时异步探测主设备 SIP 中继（18000/15061），预热可达性缓存
                    getPeerVirtualLanIp(virtualLanPeerIp)?.let { peerIp ->
                        CmcSipRelay.probeAsync(peerIp, 18000)
                        CmcSipRelay.probeAsync(peerIp, 15061)
                    }

                    // 冷启动 / ZeroTier 网卡就绪后快速切入主设备 SIP-TLS 中继（不打断进行中的通话）
                    runCatching {
                        val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())
                        val registryClass = classLoader.loadClass("com.sec.internal.ims.registry.ImsRegistry")
                        val slotBasedConfigClass = classLoader.loadClass("com.sec.internal.ims.core.SlotBasedConfig")
                        val getInstance = slotBasedConfigClass.getDeclaredMethod("getInstance", Int::class.javaPrimitiveType)
                        var pendingVpnCheck: Runnable? = null

                        fun maybeSwitchCmcSdToRelay(reason: String) {
                            if (isSipRelayingOverVirtualLan) return
                            if (!hasVirtualLanInterface()) return
                            val peerIp = getPeerVirtualLanIp(virtualLanPeerIp) ?: return
                            CmcSipRelay.probeAsync(peerIp, 18000) { reachable ->
                                if (!reachable) return@probeAsync
                                mainHandler.post {
                                    if (isSipRelayingOverVirtualLan) return@post
                                    runCatching {
                                        val smm = runCatching {
                                            registryClass.getDeclaredMethod("getServiceModuleManager").invoke(null)
                                        }.getOrNull()
                                        val vsm = runCatching { smm?.reflect?.call("getVolteServiceModule") }.getOrNull()
                                        val activeSessions = runCatching {
                                            vsm?.reflect?.call("getSessionCount") as? Int
                                        }.getOrNull() ?: 0
                                        if (activeSessions > 0) return@post

                                        val slot = getInstance.invoke(null, 0)
                                        @Suppress("UNCHECKED_CAST")
                                        val tasks = slot?.reflect?.call("getRegistrationTasks") as? List<Any> ?: return@runCatching
                                        val sdTasks = tasks.filter { task ->
                                            val profile = runCatching { task.reflect.call("getProfile") }.getOrNull()
                                            val cmcType = runCatching { profile?.reflect?.call("getCmcType") as? Int }.getOrNull() ?: 0
                                            cmcType == 2
                                        }
                                        val regMgr = getRegistrationManagerSafe(registryClass) ?: return@runCatching
                                        for (task in sdTasks) {
                                            val stateStr = runCatching { task.reflect.call("getState")?.toString() }.getOrNull() ?: ""
                                            if (stateStr != "REGISTERED") {
                                                regMgr.reflect.call("requestTryRegister", 0)
                                                xlog("OneUIX: ZeroTier relay $peerIp:18000 ready ($reason), requesting SamsungCMC_SD register")
                                            } else if (!isSipRelayingOverVirtualLan) {
                                                xlog("OneUIX: ZeroTier relay $peerIp:18000 ready ($reason), switching SamsungCMC_SD onto PD relay")
                                                runCatching {
                                                    regMgr.reflect.call("deregister", task, false, true, "ZeroTier relay ready")
                                                }
                                                mainHandler.postDelayed({
                                                    runCatching { regMgr.reflect.call("requestTryRegister", 0) }
                                                }, 800L)
                                            }
                                        }
                                    }.onFailure { xlog(it) }
                                }
                            }
                        }

                        // 开机后 ZeroTier 通常比 imsservice 晚 15-35s 就绪，分阶段主动检测切换
                        for (delayMs in longArrayOf(12_000L, 25_000L, 45_000L)) {
                            mainHandler.postDelayed({ maybeSwitchCmcSdToRelay("boot+${delayMs / 1000}s") }, delayMs)
                        }

                        // 监听 VPN / ZeroTier 虚拟网卡就绪事件（1.5s 防抖）
                        val ctx = currentContext()
                        val cm = ctx?.getSystemService(Context.CONNECTIVITY_SERVICE) as? android.net.ConnectivityManager
                        if (cm != null) {
                            val vpnRequest = android.net.NetworkRequest.Builder()
                                .addTransportType(android.net.NetworkCapabilities.TRANSPORT_VPN)
                                .removeCapability(android.net.NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                                .build()
                            cm.registerNetworkCallback(vpnRequest, object : android.net.ConnectivityManager.NetworkCallback() {
                                override fun onAvailable(network: android.net.Network) {
                                    pendingVpnCheck?.let { mainHandler.removeCallbacks(it) }
                                    val r = Runnable { maybeSwitchCmcSdToRelay("vpn-available") }
                                    pendingVpnCheck = r
                                    mainHandler.postDelayed(r, 1_500L)
                                }
                            })
                        }

                        // 暴露给 120s 守护巡检在非中继状态下自动补切
                        relaySwitchTrigger = { reason -> maybeSwitchCmcSdToRelay(reason) }
                    }.onFailure { xlog(it) }

                    // 8.1 在 RegistrationGovernorCmc 更新 P-CSCF IP 列表时将主设备 ZeroTier IP 置顶（保留真实 SBC IP 兜底）
                    runCatching {
                        val govBaseClass = classLoader.loadClass("com.sec.internal.ims.core.RegistrationGovernorBase")
                        govBaseClass.declaredMethods
                            .filter { it.name == "updatePcscfIpList" && it.parameterTypes.size == 2 }
                            .forEach { method ->
                                xposedModule.hook(method).intercept { chain ->
                                    if (!chain.thisObject.javaClass.name.endsWith("RegistrationGovernorCmc")) {
                                        return@intercept chain.proceed()
                                    }
                                    val task = runCatching { chain.thisObject.reflect["mTask"] }.getOrNull()
                                    val profile = runCatching { task?.reflect?.call("getProfile") }.getOrNull()
                                    val cmcType = runCatching { profile?.reflect?.call("getCmcType") as? Int }.getOrNull() ?: 0
                                    if (cmcType == 2) {
                                        val sipPort = (runCatching { profile?.reflect?.call("getSipPort") as? Int }.getOrNull())
                                            ?.takeIf { it > 0 } ?: 8000
                                        val relayPort = CmcSipRelay.relayPortFor(sipPort)
                                        val peerIp = getPeerVirtualLanIp(virtualLanPeerIp)
                                        if (peerIp != null && hasVirtualLanInterface() && CmcSipRelay.isPeerRelayReachable(peerIp, relayPort)) {
                                            @Suppress("UNCHECKED_CAST")
                                            val origList = (chain.args[0] as? List<String>) ?: emptyList()
                                            val merged = ArrayList<String>(origList.size + 1).apply {
                                                add(peerIp)
                                                addAll(origList.filterNot { it == peerIp })
                                            }
                                            val newArgs = chain.args.toTypedArray()
                                            newArgs[0] = merged
                                            xlog("OneUIX: CMC SD P-CSCF prepended PD ZeroTier relay $peerIp:$relayPort")
                                            return@intercept chain.proceed(newArgs)
                                        }
                                    }
                                    chain.proceed()
                                }
                            }
                    }.onFailure { xlog(it) }

                    // 8.2 在 ResipRegistrationManager.registerInternal / createUserAgent 中切换至虚拟局域网接口、主设备 IP 与中继端口，并解绑 netId
                    runCatching {
                        val resipRegClass = classLoader.loadClass("com.sec.internal.ims.core.handler.secims.ResipRegistrationManager")
                        resipRegClass.declaredMethods
                            .filter { (it.name == "registerInternal" || it.name == "createUserAgent") && it.parameterTypes.size >= 3 }
                            .forEach { method ->
                                xposedModule.hook(method).intercept { chain ->
                                    val task = chain.args.getOrNull(0)
                                    val profile = runCatching { task?.reflect?.call("getProfile") }.getOrNull()
                                    val cmcType = runCatching { profile?.reflect?.call("getCmcType") as? Int }.getOrNull() ?: 0
                                    if (cmcType == 2) {
                                        val sipPort = (runCatching { profile?.reflect?.call("getSipPort") as? Int }.getOrNull())
                                            ?.takeIf { it > 0 } ?: 8000
                                        val relayPort = CmcSipRelay.relayPortFor(sipPort)
                                        val peerIp = getPeerVirtualLanIp(virtualLanPeerIp)
                                        val vlanIface = getVirtualLanInterfaceName()
                                        val currentPcscf = chain.args.getOrNull(2) as? String
                                        if (peerIp != null && vlanIface != null &&
                                            (currentPcscf == peerIp || CmcSipRelay.isPeerRelayReachable(peerIp, relayPort))
                                        ) {
                                            isSipRelayingOverVirtualLan = true
                                            val newArgs = chain.args.toTypedArray()
                                            newArgs[1] = vlanIface
                                            newArgs[2] = peerIp
                                            xlog("OneUIX: ${method.name} routing SamsungCMC_SD via PD relay $peerIp:$relayPort on $vlanIface")
                                            val result = chain.proceed(newArgs)
                                            if (method.name == "createUserAgent" && result != null) {
                                                runCatching {
                                                    val uaProfile = result.reflect.call("getUaProfile")
                                                    uaProfile?.reflect?.set("netId", 0L)
                                                    uaProfile?.reflect?.set("pcscfPort", relayPort)
                                                }.onFailure { xlog(it) }
                                            }
                                            return@intercept result
                                        } else {
                                            isSipRelayingOverVirtualLan = false
                                        }
                                    }
                                    chain.proceed()
                                }
                            }
                    }.onFailure { xlog(it) }

                    // 8.3 在 StackIF.register 中确保发往主设备中继 IP 的初注册与续期重注册端口均为偏移端口 (18000/15061)
                    runCatching {
                        val stackIfClass = classLoader.loadClass("com.sec.internal.ims.core.handler.secims.StackIF")
                        stackIfClass.declaredMethods
                            .filter {
                                it.name == "register" &&
                                    it.parameterTypes.size >= 3 &&
                                    it.parameterTypes[1] == String::class.java &&
                                    it.parameterTypes[2] == Int::class.javaPrimitiveType
                            }
                            .forEach { method ->
                                xposedModule.hook(method).intercept { chain ->
                                    val pcscfAddr = chain.args[1] as? String
                                    val port = chain.args[2] as? Int ?: 0
                                    val peerIp = getPeerVirtualLanIp(virtualLanPeerIp)
                                    if (peerIp != null && pcscfAddr == peerIp && port in 1..9999) {
                                        val newArgs = chain.args.toTypedArray()
                                        newArgs[2] = CmcSipRelay.relayPortFor(port)
                                        return@intercept chain.proceed(newArgs)
                                    }
                                    chain.proceed()
                                }
                            }
                    }.onFailure { xlog(it) }
                }
            }
        }

        // 记录短间隔 KeepAlive 闹钟引用，严禁钳制 480,000ms SIP REGISTER/SUBSCRIBE 续期定时器（避免每 8 分钟 reason=41 被服务器踢下线）
        runCatching {
            val clazz = classLoader.loadClass("com.sec.internal.ims.core.handler.secims.ResipMiscHandler")
            val method = clazz.getDeclaredMethod(
                "onAlarmRequested",
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
                Boolean::class.javaPrimitiveType
            )
            xposedModule.hook(method).intercept { chain ->
                val id = chain.args[0] as? Int ?: 0
                val delay = chain.args[1] as? Int ?: 0
                val isKeepAlive = chain.args[2] as? Boolean ?: false
                if (isKeepAlive && delay in 1..360_000) {
                    latestKeepaliveAlarmId = id
                    resipMiscHandlerRef = WeakReference(chain.thisObject)
                }
                chain.proceed()
            }
        }.onFailure { xlog(it) }

        // 监听非主动 CMC 注销（如 reason=41 瞬断），1.5 秒内快速触发重注册而不是干等看门狗
        runCatching {
            val regBaseClass = classLoader.loadClass("com.sec.internal.ims.core.RegistrationManagerBase")
            val registryClass = classLoader.loadClass("com.sec.internal.ims.registry.ImsRegistry")
            val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())
            var pendingRetry: Runnable? = null
            regBaseClass.declaredMethods.filter { it.name == "onDeregistered" }.forEach { method ->
                xposedModule.hook(method).intercept { chain ->
                    val result = chain.proceed()
                    runCatching {
                        val task = chain.args.firstOrNull { arg ->
                            arg != null && arg.javaClass.name.contains("RegisterTask")
                        }
                        val profile = task?.reflect?.call("getProfile")
                        val cmcType = profile?.reflect?.call("getCmcType") as? Int ?: 0
                        val profileName = profile?.reflect?.call("getName") as? String ?: ""
                        if (cmcType == 2) {
                            isSipRelayingOverVirtualLan = false
                        }
                        val isRequested = chain.args.firstOrNull { it is Boolean } as? Boolean ?: false
                        if ((cmcType != 0 || profileName.contains("CMC")) && !isRequested) {
                            val phoneId = runCatching { task?.reflect?.call("getPhoneId") as? Int }.getOrNull() ?: 0
                            pendingRetry?.let { mainHandler.removeCallbacks(it) }
                            val retry = Runnable {
                                runCatching {
                                    val regMgr = getRegistrationManagerSafe(registryClass)
                                    regMgr?.reflect?.call("requestTryRegister", phoneId)
                                    diag("OneUIX: fast-recovered CMC registration after unsolicited deregister (slot=$phoneId)")
                                }.onFailure { xlog(it) }
                            }
                            pendingRetry = retry
                            mainHandler.postDelayed(retry, 1_500L)
                        }
                    }.onFailure { xlog(it) }
                    result
                }
            }
        }.onFailure { xlog(it) }

        // 状态感知的 Wi-Fi 切换监听器（独立于 enableVirtualLanP2p，取消 5 分钟死节流）
        runCatching {
            val ctx = currentContext()
            val cm = ctx?.getSystemService(Context.CONNECTIVITY_SERVICE) as? android.net.ConnectivityManager
            if (cm != null) {
                val handler = android.os.Handler(android.os.Looper.getMainLooper())
                val registryClass = classLoader.loadClass("com.sec.internal.ims.registry.ImsRegistry")
                val slotBasedConfigClass = classLoader.loadClass("com.sec.internal.ims.core.SlotBasedConfig")
                val getInstance = slotBasedConfigClass.getDeclaredMethod("getInstance", Int::class.javaPrimitiveType)
                var pendingCheck: Runnable? = null

                fun scheduleCmcCheck() {
                    pendingCheck?.let { handler.removeCallbacks(it) }
                    val r = Runnable {
                        runCatching {
                            val slot = getInstance.invoke(null, 0)
                            @Suppress("UNCHECKED_CAST")
                            val tasks = slot?.reflect?.call("getRegistrationTasks") as? List<Any> ?: return@runCatching
                            val cmcTasks = tasks.filter { task ->
                                val profile = runCatching { task.reflect.call("getProfile") }.getOrNull()
                                val cmcType = runCatching { profile?.reflect?.call("getCmcType") as? Int }.getOrNull() ?: 0
                                val name = runCatching { profile?.reflect?.call("getName") as? String }.getOrNull() ?: ""
                                cmcType != 0 || name.contains("CMC")
                            }
                            val regMgr = getRegistrationManagerSafe(registryClass) ?: return@runCatching
                            for (task in cmcTasks) {
                                val stateStr = runCatching { task.reflect.call("getState")?.toString() }.getOrNull() ?: ""
                                val rat = runCatching { task.reflect.call("getRegistrationRat") as? Int }.getOrNull() ?: 0
                                if (stateStr != "REGISTERED") {
                                    regMgr.reflect.call("requestTryRegister", 0)
                                    diag("OneUIX: wifi validated, CMC task state=$stateStr -> requestTryRegister")
                                } else if (!isSipRelayingOverVirtualLan && rat != 18) {
                                    runCatching {
                                        regMgr.reflect.call("deregister", task, false, true, "wifi connected")
                                    }
                                    handler.postDelayed({
                                        runCatching { regMgr.reflect.call("requestTryRegister", 0) }
                                    }, 1_000L)
                                    diag("OneUIX: wifi validated, CMC stuck on rat=$rat -> re-register on WLAN")
                                }
                            }
                        }.onFailure { xlog(it) }
                    }
                    pendingCheck = r
                    handler.postDelayed(r, 2_000L)
                }

                val request = android.net.NetworkRequest.Builder()
                    .addTransportType(android.net.NetworkCapabilities.TRANSPORT_WIFI)
                    .build()
                cm.registerNetworkCallback(request, object : android.net.ConnectivityManager.NetworkCallback() {
                    override fun onAvailable(network: android.net.Network) {
                        scheduleCmcCheck()
                    }

                    override fun onCapabilitiesChanged(
                        network: android.net.Network,
                        caps: android.net.NetworkCapabilities
                    ) {
                        if (caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                            caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                        ) {
                            scheduleCmcCheck()
                        }
                    }
                })
                diag("OneUIX: state-aware CMC wifi NetworkCallback installed")
            }
        }.onFailure { xlog(it) }

        // CMC 注册守护（独立于 enableVirtualLanP2p）：每 120 秒巡检一次，连续两次缺失则主动请求重注册
        runCatching {
            val slotBasedConfigClass = classLoader.loadClass("com.sec.internal.ims.core.SlotBasedConfig")
            val getInstance = slotBasedConfigClass.getDeclaredMethod("getInstance", Int::class.javaPrimitiveType)
            val registryClass = classLoader.loadClass("com.sec.internal.ims.registry.ImsRegistry")
            val handler = android.os.Handler(android.os.Looper.getMainLooper())
            var missCount = 0
            val task = object : Runnable {
                override fun run() {
                    runCatching {
                        val slot = getInstance.invoke(null, 0)
                        val registrations = slot?.reflect?.call("getImsRegistrations") as? Map<*, *>
                        val cmcRegistered = registrations?.values?.any { registration ->
                            val profile = registration?.reflect?.call("getImsProfile")
                            val profileName = profile?.reflect?.call("getName") as? String ?: ""
                            profileName.contains("CMC")
                        } ?: false
                        if (cmcRegistered) {
                            if (missCount != 0) diag("OneUIX: CMC registration back")
                            missCount = 0
                            if (!isSipRelayingOverVirtualLan) {
                                relaySwitchTrigger?.invoke("watchdog")
                            }
                        } else {
                            missCount++
                            diag("OneUIX: CMC registration missing (miss=$missCount)")
                            if (missCount >= 2) {
                                missCount = 0
                                val regMgr = getRegistrationManagerSafe(registryClass)
                                regMgr?.reflect?.call("requestTryRegister", 0)
                                if (regMgr != null) diag("OneUIX: requested CMC re-registration")
                            }
                        }
                    }.onFailure { xlog(it) }
                    handler.postDelayed(this, 120_000L)
                }
            }
            handler.postDelayed(task, 120_000L)
        }.onFailure { xlog(it) }

        // CMC P2P 呼叫的 SIP 等待窗口保持系统原生 10s：
        // 压到 4s 会在 SIP INVITE 尚未到达前就判定失败，
        // 触发 resetConnection + 强制 deregister SamsungCMC_PD，呼叫直接失败。
    }

    context(xposedModule: XposedModule)
    private fun wakeUpKeepAliveStack() {
        val handler = resipMiscHandlerRef?.get() ?: return
        val alarmId = latestKeepaliveAlarmId ?: return
        try {
            @Suppress("UNCHECKED_CAST")
            val alarmMsgList = handler.reflect.get("mAlarmMessageList") as? android.util.SparseArray<Message>
            val msg = alarmMsgList?.get(alarmId)
            if (msg != null) {
                val alarmManager = handler.reflect.get("mAlarmManager")
                alarmManager?.reflect?.call("removeMessage", msg)
                alarmMsgList.remove(alarmId)
            }
            val stackIF = handler.reflect.get("mStackIF")
            stackIF?.reflect?.call("sendAlarmWakeUp", alarmId)
            xlog("OneUIX: Proactive wakeUpKeepAliveStack sent for alarmId=$alarmId")
        } catch (t: Throwable) {
            xlog("OneUIX: wakeUpKeepAliveStack failed: $t")
        }
    }

    // IMS 进程在 onPackageReady 阶段还没有 Application，
    // 所以优先从 hook 命中时的宿主对象取 mContext，其次 ImsRegistry，最后才 currentApplication。
    @Volatile private var imsClassLoader: ClassLoader? = null

    // 两台设备在同一局域网时，原始媒体地址本来就能直连；
    // 此时若改写成 ZeroTier 地址，包会走虚拟网卡而 socket 仍绑在 Wi-Fi 上，收不到回程。
    private fun sameIpv4Subnet(a: String?, b: String?): Boolean {
        if (a == null || b == null) return false
        if (a.contains(":") || b.contains(":")) return false
        val pa = a.split('.')
        val pb = b.split('.')
        if (pa.size != 4 || pb.size != 4) return false
        return pa[0] == pb[0] && pa[1] == pb[1] && pa[2] == pb[2]
    }

    private fun currentContext(hint: Any? = null): Context? {
        if (hint != null) {
            runCatching {
                val field = hint.javaClass.getDeclaredField("mContext").apply { isAccessible = true }
                (field.get(hint) as? Context)?.let { return it }
            }
        }
        runCatching {
            val clazz = imsClassLoader?.loadClass("com.sec.internal.ims.registry.ImsRegistry")
                ?: return@runCatching
            (clazz.getMethod("getContext").invoke(null) as? Context)?.let { return it }
        }
        return runCatching {
            val activityThread = Class.forName("android.app.ActivityThread")
            (activityThread.getMethod("currentApplication").invoke(null) as? Context)
                ?: (activityThread.getMethod("getSystemContext").invoke(null) as? Context)
        }.getOrNull()
    }

    // 媒体 socket 必须绑定到 ZeroTier 所在的 Network。
    // 只置 null 时会退回默认网络（Wi-Fi），于是从 zt* 接口回来的 RTP 进不了 socket，
    // 表现为 TX 正常、RX 恒为 0，最后 RTP Timeout(1401) 挂断。
    private fun virtualLanNetwork(context: Context?): android.net.Network? = try {
        if (context == null) {
            null
        } else {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
            cm.allNetworks.firstOrNull { network ->
                val iface = cm.getLinkProperties(network)?.interfaceName
                iface != null && (iface.startsWith("zt") || iface.startsWith("tun") || iface.startsWith("wg"))
            }
        }
    } catch (_: Throwable) {
        null
    }

    private fun isWifiNetwork(context: Context?, network: android.net.Network?): Boolean = try {
        if (context == null || network == null) {
            false
        } else {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
            cm.getNetworkCapabilities(network)
                ?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) == true
        }
    } catch (_: Throwable) {
        false
    }

    private fun isFakeIpOrBenchmark(ipv4: String): Boolean =
        ipv4.startsWith("198.18.") || ipv4.startsWith("198.19.")

    private fun selectVirtualLanInterface(peerIpHint: String? = configuredVirtualLanPeerIp): Pair<String, String>? = try {
        val validPeer = io.github.soclear.oneuix.common.PeerAddressValidator.validIpv4(peerIpHint)
        val candidates = NetworkInterface.getNetworkInterfaces()?.toList()?.mapNotNull { iface ->
            val name = iface.name ?: return@mapNotNull null
            val isCandidate = name.startsWith("zt") ||
                name.startsWith("wg") ||
                name.startsWith("tailscale") ||
                name.startsWith("tun")
            if (!isCandidate || !iface.isUp) return@mapNotNull null
            val ipv4 = iface.inetAddresses.toList()
                .firstOrNull { addr ->
                    addr is Inet4Address &&
                        !addr.isLoopbackAddress &&
                        !isFakeIpOrBenchmark(addr.hostAddress.orEmpty())
                }?.hostAddress ?: return@mapNotNull null
            name to ipv4
        }.orEmpty()

        candidates.minByOrNull { (name, ipv4) ->
            when {
                validPeer != null && sameIpv4Subnet(ipv4, validPeer) -> 0
                name.startsWith("zt") || name.startsWith("wg") || name.startsWith("tailscale") -> 1
                else -> 2
            }
        }
    } catch (_: Throwable) {
        null
    }

    private fun hasVirtualLanInterface(): Boolean = selectVirtualLanInterface() != null

    private fun getRegistrationManagerSafe(registryClass: Class<*>): Any? = try {
        registryClass.getDeclaredMethod("getRegistrationManager").invoke(null)
    } catch (e: java.lang.reflect.InvocationTargetException) {
        if (e.cause is NullPointerException) null else throw e
    }

    private fun getCurrentCmcPcscfHostname(classLoader: ClassLoader): String? = try {
        val slotBasedConfigClass = classLoader.loadClass("com.sec.internal.ims.core.SlotBasedConfig")
        val slot = slotBasedConfigClass.getDeclaredMethod("getInstance", Int::class.javaPrimitiveType).invoke(null, 0)
        @Suppress("UNCHECKED_CAST")
        val tasks = slot?.reflect?.call("getRegistrationTasks") as? List<Any>
        tasks?.firstNotNullOfOrNull { task ->
            val profile = runCatching { task.reflect.call("getProfile") }.getOrNull()
            val cmcType = runCatching { profile?.reflect?.call("getCmcType") as? Int }.getOrNull() ?: 0
            if (cmcType != 0) {
                (runCatching { task.reflect.call("getPcscfHostname") as? String }.getOrNull())
                    ?.takeIf { it.isNotBlank() }
            } else {
                null
            }
        }
    } catch (_: Throwable) {
        null
    }

    private fun getVirtualLanInterfaceName(): String? = selectVirtualLanInterface()?.first

    private fun getVirtualLanIp(): String? = selectVirtualLanInterface()?.second

    private fun getPeerVirtualLanIp(virtualLanPeerIp: String, currentAddress: String? = null): String? =
        peerAddresses.resolve(
            manualAddress = virtualLanPeerIp,
            localAddress = getVirtualLanIp(),
            currentAddress = currentAddress
        )

    private fun getZeroTierArpIps(): List<String> = try {
        File("/proc/net/arp").readLines().mapNotNull { line ->
            val parts = line.trim().split(Regex("\\s+"))
            if (parts.size >= 6) {
                val ip = parts[0]
                val flags = parts[2]
                val dev = parts[5]
                // 仅采纳 flags 非 0x0（已解析完成）的条目
                if (flags != "0x0" &&
                    (dev.startsWith("zt") || dev.startsWith("tun") || dev.startsWith("wg")) &&
                    PeerAddressCache.validAddress(ip) != null
                ) {
                    ip
                } else null
            } else null
        }
    } catch (_: Throwable) {
        emptyList()
    }

    private fun getVirtualWlanBssid(classLoader: ClassLoader): String = try {
        val imsRegistryClass = classLoader.loadClass("com.sec.internal.ims.registry.ImsRegistry")
        val accountMgr = imsRegistryClass.getDeclaredMethod("getCmcAccountManager").invoke(null)
        val cmcInfo = accountMgr?.reflect?.get("mCmcInfo")
        val ownerDevId = (cmcInfo?.reflect?.get("mLineOwnerDeviceId") as? String)
            ?: (accountMgr?.reflect?.call("getCurrentLineOwnerDeviceId") as? String)
        val lineId = cmcInfo?.reflect?.get("mLineId") as? String
        val rawSeed = ownerDevId?.ifBlank { null } ?: lineId?.ifBlank { null } ?: "OneUIX_CMC_VIRTUAL_BSSID"
        val cleanSeed = rawSeed.removePrefix("urn:duid:").trim()
        val md5 = java.security.MessageDigest.getInstance("MD5").digest(cleanSeed.toByteArray())
        val hex = md5.joinToString("") { "%02x".format(it) }
        "02" + hex.substring(0, 10)
    } catch (_: Throwable) {
        "020000c0ffee"
    }
}
