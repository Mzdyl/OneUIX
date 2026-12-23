package io.github.soclear.oneuix.hook

import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface
import io.github.soclear.oneuix.common.Package
import io.github.soclear.oneuix.common.SPenTranslationSource
import io.github.soclear.oneuix.hook.launcher.Launcher
import io.github.soclear.oneuix.hook.launcher.MediaPage
import io.github.soclear.oneuix.hook.systemui.AOD
import io.github.soclear.oneuix.hook.systemui.statusbar.ESIM
import io.github.soclear.oneuix.hook.systemui.statusbar.HideBatteryIcon
import io.github.soclear.oneuix.hook.systemui.Notification
import io.github.soclear.oneuix.hook.systemui.QS
import io.github.soclear.oneuix.hook.systemui.StatusBarClock
import io.github.soclear.oneuix.hook.systemui.statusbar.StatusBar
import io.github.soclear.oneuix.hook.systemui.statusbar.NetWorkSpeed
import io.github.soclear.oneuix.hook.systemui.PowerMenu
import io.github.soclear.oneuix.hook.util.PreferenceProvider
import io.github.soclear.oneuix.hook.util.diagBoth
import io.github.soclear.oneuix.hook.util.setSimOperator
import io.github.soclear.oneuix.hook.systemui.Other as SystemUIOther

class Main : XposedModule() {
    // 诊断构建开关：true=诊断版（有日志），false=干净版（一行都不写）
    private val DIAG = false
    private val systemUiApplied = java.util.concurrent.atomic.AtomicBoolean(false)
    private val screenshotApplied = java.util.concurrent.atomic.AtomicBoolean(false)
    private var processName = ""

    // 无条件诊断日志：双通道（logcat + LSPosed 模块日志），带常量标记 + processName。
    // 正式版把 DIAG 置 false 后这里彻底静音。
    private fun diag(message: String) {
        if (DIAG) diagBoth(this, message)
    }

    override fun onModuleLoaded(param: XposedModuleInterface.ModuleLoadedParam) {
        processName = param.processName
        diag("onModuleLoaded proc=$processName")
    }

    override fun onPackageReady(param: XposedModuleInterface.PackageReadyParam) = with(param) {
        // SystemUI 进程必须无条件放行：LSPosed 在 systemui 进程里可能只 dispatch 到
        // pkg=android，且 isFirstPackage=false；用 isFirstPackage 当通行证会把整个
        // QS hook 拦在门外（2026-11-04 02:34 实测：pkg=android first=false 被拦掉）。
        val inSystemUiProcess = packageName == Package.SYSTEMUI && (
            processName == Package.SYSTEMUI ||
                processName == "${Package.SYSTEMUI}:screenshot"
            )
        diag("onPackageReady pkg=$packageName proc=$processName first=$isFirstPackage inSystemUi=$inSystemUiProcess")
        if (!inSystemUiProcess && !isFirstPackage && packageName != Package.TELECOM) {
            diag("skip: !isFirstPackage pkg=$packageName")
            return@with
        }
        val preference = PreferenceProvider.loadPreference() ?: run {
            diag("skip: loadPreference()==null pkg=$packageName proc=$processName")
            return@with
        }
        diag(
            "preference ok pkg=$packageName qsAlpha=" +
                preference.systemUI.qs.removeQsBarTileAlpha
        )

        if (preference.other.disableWritingToolkit &&
            packageName in preference.other.disableWritingToolkitPackages
        ) {
            Other.disableWritingToolkit()
        }

        if (preference.other.hideScreenshotDetection &&
            packageName in preference.other.hideScreenshotDetectionPackages
        ) {
            Other.hideScreenshotDetection()
        }

        // systemui 进程里 LSPosed 可能只把 pkg=android 送进来（见上），所以分支键要用
        // "若是 systemui 进程则一律按 SYSTEMUI 处理"，否则 Package.SYSTEMUI 那两支永远匹配不上。
        val dispatchPackage = packageName
        diag("dispatch pkg=$packageName -> key=$dispatchPackage")
        when (dispatchPackage) {
            Package.BROWSER -> {
                if (preference.other.showMorePlaybackSpeeds) {
                    Browser.showMorePlaybackSpeeds()
                }

                if (preference.other.spoofBrowserCountryCodeToUS) {
                    Browser.setCountryIsoCode("US")
                }

                if (preference.other.redirectCustomTab) {
                    Browser.redirectCustomTab()
                }
            }

            Package.CALENDAR -> {
                if (preference.other.enableChineseHolidayDisplay) {
                    Calendar.enableChineseHolidayDisplay()
                }
            }

            Package.CAMERA -> {
                Camera.setBooleanFeature(
                    supportAllMenu = preference.camera.supportAllCameraMenu,
                    disableTemperatureCheck = preference.camera.disableCameraTemperatureCheck,
                    supportFrameWatermark = preference.camera.supportFrameWatermark,
                    supportBodyBeauty = preference.camera.supportBodyBeauty
                )
            }

            Package.DIALER -> {
                if (preference.call.supportVoiceCallRecording) {
                    Call.supportVoiceCallRecording(
                        preference.call.preferRecordingButton
                    )
                }

                if (preference.call.showGeocodedLocationInRecentCall) {
                    Call.showGeocodedLocationInRecentCall()
                }

                if (preference.call.isOpStyleCHN) {
                    Call.isOpStyleCHN()
                }

                if (preference.call.mdecDeviceType != 0) {
                    Call.setCallAndTextDeviceType(
                        preference.call.mdecDeviceType,
                        preference.call.askSimForNonDialpadCmcCalls
                    )
                }
            }

            Package.CONTACTS -> {
                if (preference.call.mdecDeviceType != 0) {
                    Call.setCallAndTextDeviceType(
                        preference.call.mdecDeviceType,
                        preference.call.askSimForNonDialpadCmcCalls
                    )
                }
            }

            Package.DUAL_APP -> {
                if (preference.other.makeAllUserAppsAvailable) {
                    DualApp.makeAllUserAppsAvailable()
                }
            }

            Package.GALLERY -> {
                if (preference.other.supportAllGallerySettings) {
                    Gallery.supportAllSettings()
                }

                if (preference.other.supportSharedAlbumsInHide) {
                    Gallery.supportSharedAlbumsInHide()
                }

                if (preference.other.hideVideoEditorStudio) {
                    Gallery.hideVideoEditorStudio()
                }
                if (preference.other.supportGalleryGoogleSync) {
                    Gallery.supportGoogleSync()
                }
                Gallery.applyFeatureOverrides(preference.other)
            }

            Package.STORAGE_AGENT -> {
                if (preference.other.supportGalleryGoogleSync) {
                    StorageAgent.bypassCountryCheck()
                }
            }

            Package.HEALTH -> {
                if (preference.other.hideSamsungHealthDiscover) {
                    SamsungHealth.hideDiscover()
                }
                SamsungHealth.init(preference.samsungHealth)
            }

            Package.HEALTH_MONITOR -> {
                if (preference.other.bypassHealthMonitorCountryCheck) {
                    HealthMonitor.bypassCountryCheck()
                }
            }

            Package.INCALLUI -> {
                if (preference.call.supportVoiceCallRecording) {
                    Call.supportVoiceCallRecording(
                        preference.call.preferRecordingButton
                    )
                }

                if (preference.call.mdecDeviceType != 0) {
                    Call.setCallAndTextDeviceType(preference.call.mdecDeviceType, preference.call.askSimForNonDialpadCmcCalls)
                }
            }

            Package.LAUNCHER -> {
                if (preference.other.embedAppInMediaPage) {
                    MediaPage.embedAppInMediaPage()
                }

                if (preference.other.modifyDockBottomPadding) {
                    Launcher.setDockBottomPadding(preference.other.dockBottomPaddingDp)
                }

                if (preference.other.showMemoryUsageInRecents) {
                    Launcher.showMemoryUsageInRecents()
                }

                if (preference.other.recentsGridThreeRows) {
                    Launcher.enableThreeRowsRecentsGrid()
                }

                if (preference.other.hideRecentsCloseAllButton) {
                    Launcher.hideRecentsCloseAllButton()
                }

                if (preference.other.hideAppsSearchBar) {
                    Launcher.hideAppsSearchBar()
                }

                if (preference.other.removeShortcutBadge) {
                    Launcher.removeShortcutBadge()
                }
            }

            Package.MDEC_SERVICE -> {
                if (preference.call.bypassSameWifiRestriction ||
                    preference.call.unlockCmcMobileNetwork ||
                    preference.call.bypassChinaSimRestriction ||
                    preference.call.useChinaCmcServer ||
                    preference.call.fixCmcPushToken ||
                    preference.call.enableVirtualLanP2p ||
                    preference.call.mdecDeviceType != 0
                ) {
                    MdecService.handleHooks(
                        bypassSameWifi = preference.call.bypassSameWifiRestriction,
                        unlockMobileNetwork = preference.call.unlockCmcMobileNetwork,
                        bypassChinaSim = preference.call.bypassChinaSimRestriction,
                        useChinaCmcServer = preference.call.useChinaCmcServer,
                        fixCmcPushToken = preference.call.fixCmcPushToken,
                        enableVirtualLanP2p = preference.call.enableVirtualLanP2p,
                        mdecDeviceType = preference.call.mdecDeviceType
                    )
                } else if (preference.call.supportCallAndTextOnOtherDevices) {
                    MdecService.supportCallAndTextOnOtherDevices()
                }
            }

            Package.PHONE -> {
                if (preference.call.mdecDeviceType != 0) {
                    Call.setCallAndTextDeviceType(preference.call.mdecDeviceType, preference.call.askSimForNonDialpadCmcCalls)
                }
            }

            Package.IMS_SERVICE if (processName == Package.IMS_SERVICE) -> {
                if (preference.call.mdecDeviceType != 0) {
                    Call.setCallAndTextDeviceType(preference.call.mdecDeviceType, preference.call.askSimForNonDialpadCmcCalls)
                }
                if (preference.call.enableVirtualLanP2p ||
                    preference.call.useChinaCmcServer ||
                    preference.call.bypassSameWifiRestriction ||
                    preference.call.unlockCmcMobileNetwork
                ) {
                    ImsService.handleHooks(
                        enableVirtualLanP2p = preference.call.enableVirtualLanP2p,
                        virtualLanPeerIp = preference.call.virtualLanPeerIp,
                        relayCmcSipViaPd = preference.call.relayCmcSipViaPd,
                        useChinaCmcServer = preference.call.useChinaCmcServer,
                        bypassSameWifiRestriction = preference.call.bypassSameWifiRestriction,
                        unlockMobileNetwork = preference.call.unlockCmcMobileNetwork,
                        mdecDeviceType = preference.call.mdecDeviceType
                    )
                }
            }

            Package.TELECOM -> {
                if (preference.call.mdecDeviceType != 0) {
                    Call.setCallAndTextDeviceType(preference.call.mdecDeviceType, preference.call.askSimForNonDialpadCmcCalls)
                }
            }

            Package.MESSAGING -> {
                if (preference.other.supportBlockMessage) {
                    Messaging.isSupportBlock()
                }
                if (preference.call.bypassSameWifiRestriction ||
                    preference.call.unlockCmcMobileNetwork ||
                    preference.call.bypassChinaSimRestriction ||
                    preference.call.useChinaCmcServer ||
                    preference.call.mdecDeviceType != 0 ||
                    preference.call.supportCallAndTextOnOtherDevices
                ) {
                    Messaging.preventCmcRestart()
                    Messaging.showCmcMessageIndicator()
                }
                if (preference.other.unlockRcs) {
                    Messaging.unlockRcs()
                }
            }

            Package.MY_FILES -> {
                if (preference.other.fixMyFilesNetworkStorage) {
                    MyFiles.fixNetworkStorageUpdateCheck()
                }
            }
            Package.NOTES -> {
                if (preference.other.supportAllNotesFeatures) {
                    Notes.supportAllFeatures()
                }
            }

            Package.PHOTO_RETOUCHING -> {
                if (preference.other.noAIWatermark) {
                    PhotoRetouching.noAIWatermark()
                }

                if (preference.other.enableSketch) {
                    PhotoRetouching.enableSketch()
                }
            }

            Package.SETTINGS -> {
                if (preference.android.setBlockableNotificationChannel) {
                    Android.setBlockableNotificationChannel()
                }

                if (preference.settings.showForcePeakRefreshRatePreference) {
                    Settings.showForcePeakRefreshRatePreference()
                }

                if (preference.settings.supportOutdoorMode) {
                    Settings.supportOutdoorMode()
                }

                if (preference.settings.showMoreBatteryInfo) {
                    Settings.showMoreBatteryInfo()
                }

                if (preference.settings.showPackageInfo) {
                    Settings.showPackageInfo()
                }

                if (preference.settings.showWiFiLinkSpeed) {
                    Settings.showWiFiLinkSpeed()
                }

                if (preference.settings.supportAnyFont) {
                    Settings.supportAnyFont()
                }

                if (preference.android.supportAppJumpBlock) {
                    CoreRune.supportAppJumpBlockSettings()
                }

                if (preference.settings.supportAutoPowerOnOff) {
                    Settings.supportAutoPowerOnOff()
                }

                if (preference.settings.spoofPhoneStatusAsOfficial) {
                    Settings.spoofPhoneStatusAsOfficial()
                }
            }

            Package.SKETCH_BOOK -> {
                if (preference.other.noAIWatermark) {
                    SketchBook.noAIWatermark()
                }
            }

            Package.SM_CN -> {
                if (preference.settings.spoofPhoneStatusAsOfficial) {
                    SMCN.spoofPhoneStatusAsOfficial()
                }
            }

            Package.SMART_SUGGESTIONS -> {
                if (preference.other.unlockSmartSuggestions) {
                    SmartSuggestions.applyHooks(
                        chatTranslation = preference.other.smartSuggestionsChatTranslation,
                        globalCards = preference.other.smartSuggestionsGlobalCards,
                        healthCards = preference.other.smartSuggestionsHealthCards,
                        nowNudge = preference.other.smartSuggestionsNowNudge
                    )
                }
            }

            Package.SHARE_LIVE -> {
                QuickShare.handleHooks(
                    enableGoogleQuickShare = preference.other.enableGoogleQuickShare,
                    unlockQuickShareLabs = preference.other.unlockQuickShareLabs
                )
            }

            Package.STORE -> {
                GalaxyStore.hideTabs(
                    preference.other.hideGalaxyStoreDiscover,
                    preference.other.hideGalaxyStoreBenefits,
                )
                if (preference.other.setGalaxyStoreSimOperator) {
                    setSimOperator(preference.other.galaxyStoreSimOperator)
                }
                if (preference.other.blockGalaxyStoreAds) {
                    GalaxyStore.blockGalaxyStoreAds()
                }

                if (preference.other.changeRegion) {
                    GalaxyStore.changeRegion(preference.other.regionCode)
                }
            }

            Package.SPP -> {
                SamsungPushService.handleHooks(
                    useChinaCmcServer = preference.call.useChinaCmcServer,
                    optimizeCmcPush = preference.call.unlockCmcMobileNetwork ||
                        preference.call.enableVirtualLanP2p ||
                        preference.call.mdecDeviceType != 0 ||
                        preference.call.useChinaCmcServer
                )
            }

            Package.SYSTEMUI if (processName == Package.SYSTEMUI) -> {
                if (!systemUiApplied.compareAndSet(false, true)) {
                    diag("SYSTEMUI branch already applied, skip duplicate")
                    return@with
                }
                diag("SYSTEMUI branch enter (proc=$processName pkg=$packageName first=$isFirstPackage)")
                if (preference.android.setBlockableNotificationChannel) {
                    Android.setBlockableNotificationChannel()
                }

                if (preference.systemUI.other.allowLowBatteryFlashlight) {
                    SystemUIOther.allowLowBatteryFlashlight()
                }

                if (preference.systemUI.notification.autoExpandNotifications) {
                    Notification.autoExpandNotifications()
                }

                run {
                    val leftPaddingDp =
                        if (preference.systemUI.statusBar.modifyStatusBarLeftPadding) {
                            preference.systemUI.statusBar.statusBarLeftPaddingDp
                        } else null
                    val rightPaddingDp =
                        if (preference.systemUI.statusBar.modifyStatusBarRightPadding) {
                            preference.systemUI.statusBar.statusBarRightPaddingDp
                        } else null
                    StatusBar.setStatusBarPaddingDp(leftPaddingDp, rightPaddingDp)
                }

                run {
                    val widthScale = if (preference.systemUI.statusBar.setBatteryIconWidthScale) {
                        preference.systemUI.statusBar.batteryIconWidthScale
                    } else null
                    val heightScale = if (preference.systemUI.statusBar.setBatteryIconHeightScale) {
                        preference.systemUI.statusBar.batteryIconHeightScale
                    } else null
                    StatusBar.setBatteryIconScale(widthScale, heightScale)
                }

                if (preference.systemUI.statusBar.alignStatusBarContentToTop) {
                    StatusBar.alignContentToTop()
                }

                if (preference.systemUI.other.hideLockscreenEmergencyButton) {
                    SystemUIOther.hideLockscreenEmergencyButton()
                }

                if (preference.systemUI.other.deferFaceUnlockUntilSwipe) {
                    SystemUIOther.deferFaceUnlockUntilSwipe()
                }

                if (preference.systemUI.statusBar.hideBatteryPercentageSign) {
                    StatusBar.hideBatteryPercentageSign()
                }

                if (preference.systemUI.statusBar.hideBatteryIcon) {
                    HideBatteryIcon.apply()
                }

                if (preference.systemUI.statusBar.addBatteryLevelText) {
                    StatusBar.addBatteryLevelText(
                        hidePercentSign = preference.systemUI.statusBar.hideBatteryLevelTextPercentageSign,
                        hideChargingIcon = preference.systemUI.statusBar.hideBatteryLevelTextChargingIcon,
                    )
                }

                with(preference.systemUI.statusBar.networkSpeed) {
                    if (supportRealTime) {
                        NetWorkSpeed.supportRealTime()
                        NetWorkSpeed.configure(this)
                    }
                }

                if (preference.systemUI.statusBar.setStatusBarClockFormat) {
                    val format = preference.systemUI.statusBar.statusBarClockFormat
                    StatusBarClock.setStatusBarClockStyle(
                        format = format,
                        needsSecondUpdate = preference.systemUI.statusBar.updateStatusBarClockEverySecond,
                    )
                }

                if (preference.systemUI.statusBar.setStatusBarClockTextScale) {
                    val scale = preference.systemUI.statusBar.statusBarClockTextScale
                    StatusBar.setStatusBarClockTextScale(scale)
                }

                if (preference.systemUI.statusBar.updateStatusBarClockEverySecond) {
                    StatusBarClock.updateStatusBarClockEverySecond()
                }

                if (preference.systemUI.statusBar.hideSecureFolderStatusBarIcon) {
                    StatusBar.hideSecureFolderStatusBarIcon()
                }

                if (preference.systemUI.statusBar.restoreBluetoothStatusBarIcon) {
                    StatusBar.restoreBluetoothStatusBarIcon()
                }

                if (preference.systemUI.statusBar.physicalEsimAdapterWorkaround) {
                    ESIM.workaroundPhysicalEsimAdapter(
                        preference.systemUI.statusBar.physicalEsimAdapterSimSlot
                    )
                }

                if (preference.systemUI.statusBar.doubleTapStatusBarToSleep) {
                    StatusBar.doubleTapStatusBarToSleep()
                }

                if (preference.systemUI.statusBar.modifyStatusBarMaxNotificationIcons) {
                    val max = preference.systemUI.statusBar.statusBarMaxNotificationIcons
                    StatusBar.setStatusBarMaxNotificationIcons(max)
                }

                if (preference.systemUI.statusBar.showColoredNotificationIcons) {
                    StatusBar.showColoredNotificationIcons()
                }

                if (preference.systemUI.statusBar.setCustomCarrierName) {
                    StatusBar.setCustomCarrierName(preference.systemUI.statusBar.customCarrierName)
                }

                if (preference.systemUI.statusBar.hideLockscreenStatusBar) {
                    StatusBar.hideLockscreenStatusBar()
                }

                if (preference.settings.supportOutdoorMode) {
                    QS.supportOutdoorMode()
                }

                run {
                    val monospaced = preference.systemUI.qs.setQsClockMonospaced
                    val modifyTextSize = preference.systemUI.qs.modifyQSClockTextSize
                    val textSize = preference.systemUI.qs.qsClockTextSize
                    QS.setQsClockStyle(monospaced, modifyTextSize, textSize)
                }

                if (preference.systemUI.qs.quickQsTileCount != 0) {
                    QS.setQuickQsTileCount(preference.systemUI.qs.quickQsTileCount)
                }

                if (preference.systemUI.qs.hideQuickQsTiles) {
                    QS.hideQuickQsTiles()
                }

                if (preference.systemUI.qs.hideDeviceControlQsTile) {
                    QS.hideDeviceControlQsTile()
                }

                if (preference.systemUI.qs.hideSmartViewQsTile) {
                    QS.hideSmartViewQsTile()
                }

                if (preference.systemUI.qs.hideAudioEraserBanner) {
                    QS.hideAudioEraserBanner()
                }

                if (preference.systemUI.qs.turnOn5gQsTile) {
                    QS.turnOn5gQsTile()
                }

                run {
                    val qsBarSet = buildSet {
                        if (preference.systemUI.qs.hideQsBarMediaPlayer) {
                            add(QS.QsBar.MediaPlayer)
                        }
                        if (preference.systemUI.qs.hideQsBarNearbyDevicesAndDeviceControl) {
                            add(QS.QsBar.NearbyDevicesAndDeviceControl)
                        }
                        if (preference.systemUI.qs.hideQsBarSecurityFooter) {
                            add(QS.QsBar.SecurityFooter)
                        }
                        if (preference.systemUI.qs.hideQsBarDataUsage) {
                            add(QS.QsBar.DataUsage)
                        }
                        if (preference.systemUI.qs.hideQsBarSmartViewAndModes) {
                            add(QS.QsBar.SmartViewAndModes)
                        }
                    }

                    QS.hideQsBar(qsBarSet)
                }

                if (preference.systemUI.qs.alwaysExpandQsTileChunk) {
                    QS.alwaysExpandQsTileChunk()
                }

                if (preference.systemUI.qs.alwaysShowTimeDateOnQs) {
                    QS.alwaysShowTimeDateOnQs()
                }

                if (preference.systemUI.qs.disableHighBrightnessDialog) {
                    QS.disableHighBrightnessDialog()
                }

                if (preference.systemUI.qs.addBrightnessProgressToQsBar) {
                    QS.addBrightnessProgressToQsBar()
                }

                if (preference.systemUI.qs.addVolumeProgressToQsBar) {
                    QS.addVolumeProgressToQsBar()
                }

                if (preference.systemUI.qs.showTraditionalChineseDateOnQS) {
                    QS.showTraditionalChineseDateOnQS()
                }

                // 让 bar tile（亮度/音量/按钮背景/媒体播放器）的自定义图不再被
                // SystemUI 的 alpha(0.5) 淡化，效果等同 quick tile
                if (preference.systemUI.qs.removeQsBarTileAlpha) {
                    QS.removeQsBarTileAlpha()
                } else {
                    diag("SYSTEMUI: removeQsBarTileAlpha switch is OFF, hook skipped")
                }
                // 无 UI 刷新 QS 主题：注册导出广播接收器，让 qstuner 侧一条 am broadcast
                // 就能走"授权 URI + 写 Settings.Secure + notifyChange"，不必打开 QsTuner 界面
                if (preference.systemUI.qs.enableQsRefreshReceiver) {
                    QS.registerQsRefreshReceiver()
                } else {
                    diag("SYSTEMUI: enableQsRefreshReceiver switch is OFF, receiver not registered")
                }

                run {
                    QS.openCalendarAndClockWhenTappingDateAndTime(
                        openCalendar = preference.systemUI.qs.openCalendarWhenTappingDate,
                        openClock = preference.systemUI.qs.openClockWhenTappingTime,
                    )
                }

                if (preference.systemUI.aod.wallpaperOnly) {
                    AOD.wallpaperOnly()
                }

                if (preference.systemUI.aod.hideAODChargingInfo) {
                    AOD.hideAODChargingInfo()
                }

                if (preference.systemUI.aod.hideAODStatusBar) {
                    AOD.hideAODStatusBar()
                }

                if (preference.systemUI.aod.removeAODBrightnessLimit) {
                    AOD.removeAODBrightnessLimit()
                }

                if (preference.systemUI.aod.aodLockSupportLunar) {
                    AOD.aodLockSupportLunar()
                }

                if (preference.systemUI.notification.disableNotificationGrouping) {
                    Notification.disableNotificationGrouping()
                }
                if (preference.systemUI.notification.hideOngoingActivityMedia) {
                    Notification.hideOngoingActivityMedia(
                        preference.systemUI.notification.hideOngoingActivityMediaPackages
                            .split(",")
                            .map { it.trim() }
                            .filter { it.isNotEmpty() }
                            .toSet()
                    )
                }
                if (preference.systemUI.other.customPowerMenu) {
                    PowerMenu.hookPowerMenuActions(
                        preference.systemUI.other.powerMenuActions,
                    )
                }

                if (preference.android.disableFlagSecure) {
                    DisableFlagSecure.hookSystemUI(classLoader)
                }
            }

            Package.SYSTEMUI if (processName == "${Package.SYSTEMUI}:screenshot") -> {
                if (!screenshotApplied.compareAndSet(false, true)) return@with
                if (preference.android.disableFlagSecure) {
                    DisableFlagSecure.hookSystemUI(classLoader)
                }
                if (preference.systemUI.other.disableScreenshotCaptureSound) {
                    SystemUIOther.disableScreenshotCaptureSound()
                }
            }

            Package.TELEPHONYUI -> {
                if (preference.call.supportVoiceCallRecording) {
                    Call.supportVoiceCallRecording(
                        preference.call.preferRecordingButton
                    )
                }

                if (preference.systemUI.qs.turnOn5gQsTile) {
                    QS.turnOn5gQsTile()
                }
            }

            Package.THEME_CENTER -> {
                if (preference.other.setThemeTrialNeverExpired) {
                    ThemeCenter.setTrialNeverExpired()
                }
            }

            Package.THEME_STORE -> {
                if (preference.other.setThemeStoreSimOperator) {
                    setSimOperator(preference.other.themeStoreSimOperator)
                }
            }

            Package.WEATHER -> {
                if (preference.other.setWeatherProviderCN) {
                    Weather.setProviderCN()
                }
            }

            Package.VIDEO -> {
                if (preference.other.showMorePlaybackSpeeds) {
                    Video.showMorePlaybackSpeeds()
                }
            }

            Package.WATCH_MANAGER -> {
                if (preference.other.bypassWatchPairingRegionCheck ||
                    preference.other.watchPairingConnectionMode != WatchPairing.MODE_NONE
                ) {
                    WatchPairing.init(
                        bypassRegionCheck = preference.other.bypassWatchPairingRegionCheck,
                        connectionMode = preference.other.watchPairingConnectionMode,
                        supplementChinaWearOsGms = preference.other.supplementChinaWearOsGms
                    )
                }
            }

            Package.SAMSUNG_PAY_GEAR -> {
                if (preference.other.bypassSamsungPayWearableCnCheck) {
                    SamsungPayGear.init()
                }
            }

            Package.WATCH_UNITE_PLUGIN,
            Package.WATER_PLUGIN,
            Package.GEAR_O_PLUGIN,
            Package.GEAR_G_PLUGIN,
            Package.GEAR_P_PLUGIN,
            Package.GEAR_N_PLUGIN,
            Package.GEAR_R_PLUGIN -> {
                WatchPlugin.init(preference.other)
            }

            Package.SREMINDER -> ReminderWear.init(preference.other)

            Package.SMART_SWITCH -> {
                if (preference.other.fixSmartSwitchWearableGms ||
                    preference.other.unlockSmartSwitchWatchAutoBackup
                ) {
                    SmartSwitch.init(
                        fixWearableGms = preference.other.fixSmartSwitchWearableGms,
                        unlockWatchAutoBackup = preference.other.unlockSmartSwitchWatchAutoBackup,
                    )
                }
            }

            Package.EMAIL -> {
                if (preference.other.spoofEmailGlobalRegion) {
                    Email.spoofGlobalRegion()
                }
            }

            Package.TRANSLATION -> {
                if (preference.other.sPenTranslationSource != SPenTranslationSource.DEFAULT) {
                    SPen.switchTranslateSource(preference.other.sPenTranslationSource)
                }
            }

            // Bixby packages
            Package.BIXBY_AGENT,
            Package.BIXBY_WAKEUP -> {
                if (preference.bixby.injectModel ||
                    preference.bixby.labsMgr ||
                    preference.bixby.wwvBypass) {
                    Bixby.init(preference.bixby)
                }
            }

            Package.NFC -> {
                NFC.filterNfcCards()
                NfcEmulation.init()
            }
        }
    }

    override fun onSystemServerStarting(param: XposedModuleInterface.SystemServerStartingParam) = with(param) {
        val preference = PreferenceProvider.loadPreference() ?: return@with

        if (preference.android.disablePinVerifyPer72h) {
            Android.disablePinVerifyPer72h()
        }

        if (preference.android.modifyMaxNeverKilledAppNum) {
            Android.setMaxNeverKilledAppNum(
                preference.android.maxNeverKilledAppNum
            )
        }

        if (preference.android.setBlockableNotificationChannel) {
            Android.setBlockableNotificationChannel()
        }

        if (preference.android.supportAppJumpBlock) {
            CoreRune.supportAppJumpBlockAndroid()
        }

        if (preference.android.allowAllRotation) {
            CoreRune.allowAllRotation()
        }

        if (preference.android.liftFcmNetworkLimit) {
            Android.liftFcmNetworkLimit()
        }

        if (preference.android.fcmFix) {
            Android.fcmFix()
        }

        if (preference.android.disableScreenWakeOnPowerUnplugged) {
            Android.disableScreenWakeOnPowerUnplugged()
        }

        if (preference.call.mdecDeviceType != 0) {
            Call.setCallAndTextDeviceType(preference.call.mdecDeviceType, preference.call.askSimForNonDialpadCmcCalls)
        }

        if (preference.call.mdecDeviceType != 0 ||
            preference.call.supportCallAndTextOnOtherDevices ||
            preference.call.unlockCmcMobileNetwork
        ) {
            Android.fixPermissionManagerNullPermissionNpe()
        }

        if (preference.android.disableLowBatteryDimming) {
            Android.disableLowBatteryDimming()
        }

        if (preference.android.disableFlagSecure) {
            DisableFlagSecure.hookSystemServer(classLoader)
        }
        if (preference.android.removeAasaInstallRestriction) {
            Android.removeAasaInstallRestriction()
        }
    }
}
