package io.github.soclear.oneuix.hook

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.telecom.PhoneAccount
import android.telecom.PhoneAccountHandle

import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface
import io.github.soclear.oneuix.common.Package
import io.github.soclear.oneuix.hook.util.HookConfig
import io.github.soclear.oneuix.hook.util.afterAttach
import io.github.soclear.oneuix.hook.util.getHookConfig
import io.github.soclear.oneuix.hook.util.logError
import io.github.soclear.oneuix.hook.util.longVersionCode
import io.github.soclear.oneuix.hook.util.reflect
import io.github.soclear.oneuix.hook.util.xlog
import kotlinx.serialization.Serializable
import org.luckypray.dexkit.DexKitBridge
import org.luckypray.dexkit.result.MethodData
import org.luckypray.dexkit.wrap.DexField
import org.luckypray.dexkit.wrap.DexMethod
import java.lang.reflect.Field
import java.lang.reflect.Modifier
import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicBoolean

object Call {
    private val telecomHooked = AtomicBoolean(false)
    context(xposedModule: XposedModule, param: XposedModuleInterface.PackageReadyParam)
    fun supportVoiceCallRecording(preferRecordingButton: Boolean) {
        if (param.packageName != Package.TELEPHONYUI &&
            param.packageName != Package.INCALLUI &&
            param.packageName != Package.DIALER
        ) return

        try {
            val semCscFeatureClass =
                param.classLoader.loadClass("com.samsung.android.feature.SemCscFeature")
            semCscFeatureClass.declaredMethods
                .filter { it.name == "getString" }
                .forEach { method ->
                    xposedModule.hook(method).intercept { chain ->
                        if (chain.args.firstOrNull() == "CscFeature_VoiceCall_ConfigRecording") {
                            "RecordingAllowed" + if (preferRecordingButton) "" else "ByMenu"
                        } else {
                            chain.proceed()
                        }
                    }
                }
        } catch (t: Throwable) {
            xlog(t)
        }
    }

    context(xposedModule: XposedModule, param: XposedModuleInterface.PackageReadyParam)
    fun showGeocodedLocationInRecentCall() {
        if (param.packageName != Package.DIALER) return
        afterAttach {
            try {
                val hookConfig = getHookConfig { getHookConfigFromDexKit() } ?: return@afterAttach
                val methodInstance =
                    DexMethod(hookConfig.setSubTextMethod).getMethodInstance(classLoader)
                val geoCodedLocationField =
                    DexField(hookConfig.geoCodedLocationField).getFieldInstance(classLoader)
                val subTextField =
                    DexField(hookConfig.subTextField).getFieldInstance(classLoader)

                // 同时覆盖通用实现与地区分支，不能只挂包含特征字符串的国行实现。
                generateSequence(methodInstance.declaringClass) { it.superclass }
                    .mapNotNull { clazz ->
                        clazz.declaredMethods.singleOrNull {
                            it.name == methodInstance.name &&
                                it.parameterTypes.contentEquals(methodInstance.parameterTypes)
                        }
                    }.forEach { method ->
                        xposedModule.hook(method).intercept { chain ->
                            val result = chain.proceed()
                            val baseCallLog = chain.args[0]
                            val callLogViewItem = chain.args[1]
                            val geocodedLocation = geoCodedLocationField.get(baseCallLog) as? String
                            if (geocodedLocation.isNullOrBlank()) return@intercept result
                            val subText = (subTextField.get(callLogViewItem) as? String).orEmpty()
                            if (!subText.endsWith(geocodedLocation)) {
                                subTextField.set(callLogViewItem, "$subText $geocodedLocation".trim())
                            }
                            result
                        }
                    }
            } catch (t: Throwable) {
                xlog(t)
            }
        }
    }

    context(xposedModule: XposedModule, param: XposedModuleInterface.PackageReadyParam)
    fun isOpStyleCHN() {
        if (param.packageName != Package.DIALER) return
        try {
            val clazz =
                param.classLoader.loadClass("com.samsung.android.dialtacts.util.CscFeatureUtil")
            val method = clazz.getDeclaredMethod("isOpStyleCHNImpl")
            xposedModule.hook(method).intercept { true }
        } catch (t: Throwable) {
            xlog(t)
        }
    }

    context(xposedModule: XposedModule, param: XposedModuleInterface.PackageReadyParam)
    fun setCallAndTextDeviceType(
        mdecDeviceType: Int,
        askSimForNonDialpadCmcCalls: Boolean = true
    ) {
        setCallAndTextDeviceTypeImpl(
            param.packageName,
            param.classLoader,
            mdecDeviceType,
            askSimForNonDialpadCmcCalls
        )
    }

    context(xposedModule: XposedModule, param: XposedModuleInterface.SystemServerStartingParam)
    fun setCallAndTextDeviceType(
        mdecDeviceType: Int,
        askSimForNonDialpadCmcCalls: Boolean = true
    ) {
        setCallAndTextDeviceTypeImpl(
            Package.ANDROID,
            param.classLoader,
            mdecDeviceType,
            askSimForNonDialpadCmcCalls
        )
    }

    private fun ClassLoader.findClassOrNull(name: String): Class<*>? = try {
        loadClass(name)
    } catch (_: Throwable) {
        null
    }

    private fun resolveContext(hint: Any?): Context? {
        if (hint != null) {
            val ctx = runCatching {
                hint.javaClass.getDeclaredField("mContext")
                    .apply { isAccessible = true }
                    .get(hint) as? Context
            }.getOrNull()
            if (ctx != null) return ctx
        }
        return runCatching {
            val activityThread = Class.forName("android.app.ActivityThread")
            (activityThread.getMethod("currentApplication").invoke(null) as? Context)
                ?: (activityThread.getMethod("getSystemContext").invoke(null) as? Context)
        }.getOrNull()
    }

    private const val EXTRA_CALLBACK_ACCOUNT = "com.samsung.telecom.extra.CALL_BACK_PHONE_ACCOUNT_HANDLE"
    private const val EXTRA_CMC_PHONE_ACCOUNT = "com.samsung.telecom.extra.CMC_PHONE_ACCOUNT"
    private val cmcIconCache = java.util.concurrent.ConcurrentHashMap<Int, android.graphics.drawable.Icon>()
    @Volatile private var foregroundActivityRef: java.lang.ref.WeakReference<android.app.Activity>? = null
    @Volatile private var activeSimPickerRef: java.lang.ref.WeakReference<android.app.AlertDialog>? = null
    private val activityTrackerInstalled = AtomicBoolean(false)

    private fun unwrapActivity(context: Context?): android.app.Activity? {
        var ctx = context
        while (ctx is android.content.ContextWrapper) {
            if (ctx is android.app.Activity) return ctx
            ctx = ctx.baseContext
        }
        return null
    }

    private fun installActivityTracker(context: Context) {
        if (!activityTrackerInstalled.compareAndSet(false, true)) return
        val app = (context.applicationContext as? android.app.Application)
            ?: (context as? android.app.Application)
            ?: return
        app.registerActivityLifecycleCallbacks(object : android.app.Application.ActivityLifecycleCallbacks {
            override fun onActivityCreated(activity: android.app.Activity, savedInstanceState: Bundle?) {}
            override fun onActivityStarted(activity: android.app.Activity) {
                foregroundActivityRef = java.lang.ref.WeakReference(activity)
            }
            override fun onActivityResumed(activity: android.app.Activity) {
                foregroundActivityRef = java.lang.ref.WeakReference(activity)
            }
            override fun onActivityPaused(activity: android.app.Activity) {}
            override fun onActivityStopped(activity: android.app.Activity) {}
            override fun onActivitySaveInstanceState(activity: android.app.Activity, outState: Bundle) {}
            override fun onActivityDestroyed(activity: android.app.Activity) {
                if (foregroundActivityRef?.get() === activity) {
                    foregroundActivityRef = null
                }
                val dialog = activeSimPickerRef?.get()
                if (dialog != null && unwrapActivity(dialog.context) === activity) {
                    runCatching { dialog.dismiss() }
                    activeSimPickerRef = null
                }
            }
        })
    }

    private fun findForegroundActivity(): android.app.Activity? {
        foregroundActivityRef?.get()?.takeIf { !it.isFinishing && !it.isDestroyed }?.let { return it }
        return runCatching {
            val activityThreadClass = Class.forName("android.app.ActivityThread")
            val thread = activityThreadClass.getMethod("currentActivityThread").invoke(null) ?: return null
            val activitiesField = activityThreadClass.getDeclaredField("mActivities").apply { isAccessible = true }
            val activities = activitiesField.get(thread) as? Map<*, *> ?: return null
            for (record in activities.values) {
                if (record == null) continue
                val paused = runCatching {
                    record.javaClass.getDeclaredField("paused").apply { isAccessible = true }.getBoolean(record)
                }.getOrDefault(true)
                if (paused) continue
                val act = runCatching {
                    record.javaClass.getDeclaredField("activity").apply { isAccessible = true }.get(record) as? android.app.Activity
                }.getOrNull()
                if (act != null && !act.isFinishing && !act.isDestroyed) {
                    return act
                }
            }
            null
        }.getOrNull()
    }

    private data class SimPickerItem(
        val handle: PhoneAccountHandle,
        val title: String,
        val subtitle: String,
        val icon: android.graphics.drawable.Drawable?,
        val tintColor: Int?,
    )

    private fun showInstantSimPickerDialog(
        activity: android.app.Activity,
        tm: android.telecom.TelecomManager,
        handles: List<PhoneAccountHandle>,
        onSelected: (PhoneAccountHandle) -> Unit,
    ) {
        val showBlock = Runnable {
            if (activity.isFinishing || activity.isDestroyed) return@Runnable
            val existing = activeSimPickerRef?.get()
            if (existing?.isShowing == true) {
                if (unwrapActivity(existing.context) === activity) {
                    // 弹窗已在当前界面显示，忽略重复连点，避免误关闭或堆叠
                    return@Runnable
                }
                runCatching { existing.dismiss() }
                activeSimPickerRef = null
            }

            val isZh = java.util.Locale.getDefault().language == "zh"
            val items = handles.map { h ->
                val isCmc = h.id?.contains("CMC") == true
                val account = runCatching { tm.getPhoneAccount(h) }.getOrNull()
                val slot = cmcSlotOf(h)
                val title = account?.label?.toString()?.takeIf { it.isNotBlank() }
                    ?: if (isCmc) {
                        if (isZh) "远程设备 SIM${slot + 1}" else "Remote SIM ${slot + 1}"
                    } else {
                        h.id
                    }
                val addrNum = account?.address?.schemeSpecificPart?.takeIf { it.isNotBlank() }
                val subtitle = if (isCmc) {
                    if (isZh) "跨设备远程呼叫 · 卡 ${slot + 1}" else "Cross-device call · SIM ${slot + 1}"
                } else {
                    addrNum ?: if (isZh) "本机 SIM 卡" else "This device"
                }
                val icon = runCatching {
                    if (isCmc) {
                        createCmcBadgeIcon(slot).loadDrawable(activity)
                    } else {
                        account?.icon?.loadDrawable(activity)?.mutate()
                    }
                }.getOrNull()
                val tint = if (isCmc) null else account?.highlightColor?.takeIf { it != 0 }
                SimPickerItem(h, title, subtitle, icon, tint)
            }

            val density = activity.resources.displayMetrics.density
            val padH = (22f * density).toInt()
            val padV = (14f * density).toInt()
            val iconSize = (32f * density).toInt()
            val iconGap = (16f * density).toInt()
            val subTop = (2f * density).toInt()

            val adapter = object : android.widget.BaseAdapter() {
                override fun getCount(): Int = items.size
                override fun getItem(position: Int): Any = items[position]
                override fun getItemId(position: Int): Long = position.toLong()
                override fun getView(position: Int, convertView: android.view.View?, parent: android.view.ViewGroup): android.view.View {
                    val item = items[position]
                    val ctx = parent.context
                    val ta = ctx.obtainStyledAttributes(
                        intArrayOf(android.R.attr.textColorPrimary, android.R.attr.textColorSecondary)
                    )
                    val primaryColor = ta.getColor(0, android.graphics.Color.BLACK)
                    val secondaryColor = ta.getColor(1, android.graphics.Color.GRAY)
                    ta.recycle()

                    val row = android.widget.LinearLayout(ctx).apply {
                        orientation = android.widget.LinearLayout.HORIZONTAL
                        gravity = android.view.Gravity.CENTER_VERTICAL
                        setPadding(padH, padV, padH, padV)
                    }

                    val iv = android.widget.ImageView(ctx).apply {
                        layoutParams = android.widget.LinearLayout.LayoutParams(iconSize, iconSize)
                        scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
                        if (item.icon != null) {
                            setImageDrawable(item.icon)
                            if (item.tintColor != null) {
                                setColorFilter(item.tintColor)
                            }
                        } else {
                            setImageResource(android.R.drawable.stat_sys_phone_call)
                            setColorFilter(primaryColor)
                        }
                    }
                    row.addView(iv)

                    val textCol = android.widget.LinearLayout(ctx).apply {
                        orientation = android.widget.LinearLayout.VERTICAL
                        layoutParams = android.widget.LinearLayout.LayoutParams(
                            0,
                            android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
                            1f
                        ).apply { marginStart = iconGap }
                    }
                    val titleTv = android.widget.TextView(ctx).apply {
                        text = item.title
                        textSize = 16f
                        setTextColor(primaryColor)
                        maxLines = 1
                        ellipsize = android.text.TextUtils.TruncateAt.END
                    }
                    val subTv = android.widget.TextView(ctx).apply {
                        text = item.subtitle
                        textSize = 13f
                        setTextColor(secondaryColor)
                        maxLines = 1
                        ellipsize = android.text.TextUtils.TruncateAt.END
                        setPadding(0, subTop, 0, 0)
                    }
                    textCol.addView(titleTv)
                    textCol.addView(subTv)
                    row.addView(textCol)
                    return row
                }
            }

            runCatching {
                val dialog = android.app.AlertDialog.Builder(
                    activity,
                    android.R.style.Theme_DeviceDefault_Dialog_Alert
                )
                    .setTitle(if (isZh) "选择通话 SIM 卡" else "Select SIM for call")
                    .setAdapter(adapter) { d, which ->
                        d.dismiss()
                        activeSimPickerRef = null
                        if (which in items.indices) {
                            onSelected(items[which].handle)
                        }
                    }
                    .setNegativeButton(android.R.string.cancel) { d, _ ->
                        d.dismiss()
                        activeSimPickerRef = null
                    }
                    .setOnDismissListener {
                        if (activeSimPickerRef?.get() === it) {
                            activeSimPickerRef = null
                        }
                    }
                    .create()
                dialog.window?.setGravity(android.view.Gravity.BOTTOM)
                dialog.show()
                activeSimPickerRef = java.lang.ref.WeakReference(dialog)
            }.onFailure {
                activeSimPickerRef = null
            }
        }

        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
            showBlock.run()
        } else {
            android.os.Handler(android.os.Looper.getMainLooper()).post(showBlock)
        }
    }

    private fun createCmcBadgeIcon(slot: Int): android.graphics.drawable.Icon =
        cmcIconCache.getOrPut(slot) {
            runCatching {
                val size = 96
                val bmp = android.graphics.Bitmap.createBitmap(size, size, android.graphics.Bitmap.Config.ARGB_8888)
                val canvas = android.graphics.Canvas(bmp)
                val bgPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                    color = if (slot == 1) 0xFF00897B.toInt() else 0xFF1E88E5.toInt()
                    style = android.graphics.Paint.Style.FILL
                }
                val simPath = android.graphics.Path().apply {
                    moveTo(24f, 12f)
                    lineTo(62f, 12f)
                    lineTo(80f, 30f)
                    lineTo(80f, 84f)
                    lineTo(16f, 84f)
                    lineTo(16f, 20f)
                    close()
                }
                canvas.drawPath(simPath, bgPaint)
                val textPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                    color = android.graphics.Color.WHITE
                    textSize = 44f
                    typeface = android.graphics.Typeface.DEFAULT_BOLD
                    textAlign = android.graphics.Paint.Align.CENTER
                }
                val fm = textPaint.fontMetrics
                val cy = 54f - (fm.ascent + fm.descent) / 2f
                canvas.drawText("${slot + 1}", 48f, cy, textPaint)
                android.graphics.drawable.Icon.createWithBitmap(bmp)
            }.getOrElse {
                android.graphics.drawable.Icon.createWithResource("android", android.R.drawable.stat_sys_phone_call)
            }
        }

    // 主设备 (PD) 的活跃 CMC line 由 cmc_selected_sims_on_pd 决定：
    //   0 = 仅卡1   1 = 仅卡2   2 = 双卡   -1 = 同步瞬态（回退检查 cmc_is_dual_sim_supported_on_pd）
    // 双卡时两个槽位都要暴露，呼叫时由 CMC_EXTERNAL_CALL_SLOT 指定实际使用哪张卡。
    private fun cmcHandles(context: Context?): List<PhoneAccountHandle> {
        val component = ComponentName("com.android.phone", "com.android.services.telephony.TelephonyConnectionService")
        val userHandle = android.os.Process.myUserHandle()
        val cr = context?.contentResolver
        val selectedSims = runCatching {
            cr?.let { Settings.Global.getInt(it, "cmc_selected_sims_on_pd", -1) } ?: -1
        }.getOrDefault(-1)
        val slots = when (selectedSims) {
            0 -> listOf(0)
            1 -> listOf(1)
            2 -> listOf(0, 1)
            else -> {
                val dualSupported = runCatching {
                    cr?.let { Settings.Global.getInt(it, "cmc_is_dual_sim_supported_on_pd", 0) } ?: 0
                }.getOrDefault(0)
                if (dualSupported == 1) listOf(0, 1) else listOf(0)
            }
        }
        return slots.map { PhoneAccountHandle(component, "CMC_$it", userHandle) }
    }

    private fun isCmcActivated(context: Context?): Boolean = runCatching {
        context?.contentResolver?.let { Settings.Global.getInt(it, "cmc_activation", 0) == 1 } ?: false
    }.getOrDefault(false)

    private fun cmcSlotOf(handle: PhoneAccountHandle): Int =
        handle.id.substringAfter("CMC_", "0").toIntOrNull() ?: 0

    private fun mockAccount(handle: PhoneAccountHandle): PhoneAccount {
        val slot = cmcSlotOf(handle)
        val icon = createCmcBadgeIcon(slot)
        val bundle = Bundle().apply {
            putBoolean("com.samsung.telecom.extra.NO_CHECK_IF_VIDEO_CAPABLE", true)
            putBoolean("com.samsung.telecom.extra.CAN_COEXIST_ACCOUNT", true)
            putBoolean(EXTRA_CMC_PHONE_ACCOUNT, true)
            putInt("com.samsung.telephony.extra.CMC_EXTERNAL_CALL_SLOT", slot)
        }
        val isZh = java.util.Locale.getDefault().language == "zh"
        val label = if (isZh) "远程设备 SIM${slot + 1}" else "Remote SIM ${slot + 1}"
        return PhoneAccount.builder(handle, label)
            .setAddress(Uri.fromParts("tel", "", null))
            .setSubscriptionAddress(Uri.fromParts("tel", "", null))
            .setCapabilities(
                PhoneAccount.CAPABILITY_CALL_PROVIDER or
                32 // CAPABILITY_MULTI_USER
            )
            .setHighlightColor(if (slot == 1) 0xFF00897B.toInt() else -16743937)
            .setShortDescription(label)
            .setSupportedUriSchemes(listOf("tel", "voicemail"))
            .setExtras(bundle)
            .setIcon(icon)
            .build()
    }

    @Suppress("DEPRECATION")
    private fun extractHandleFromBundle(bundle: Bundle?, cmcOnly: Boolean): PhoneAccountHandle? {
        if (bundle == null) return null
        val direct = bundle.getParcelable<PhoneAccountHandle>("android.telecom.extra.PHONE_ACCOUNT_HANDLE")
        if (direct != null && (!cmcOnly || direct.id?.contains("CMC") == true)) return direct
        val callback = bundle.getParcelable<PhoneAccountHandle>(EXTRA_CALLBACK_ACCOUNT)
        if (callback != null && (!cmcOnly || callback.id?.contains("CMC") == true)) return callback
        val nested = bundle.getBundle(android.telecom.TelecomManager.EXTRA_OUTGOING_CALL_EXTRAS)
        if (nested != null && nested !== bundle) {
            return extractHandleFromBundle(nested, cmcOnly)
        }
        return null
    }

    @Suppress("DEPRECATION")
    private fun getCmcHandleFromCall(call: Any?): PhoneAccountHandle? {
        if (call == null) return null
        val target = runCatching { call.reflect.callAs<PhoneAccountHandle>("getTargetPhoneAccount") }.getOrNull()
            ?: runCatching {
                val f = call.javaClass.getDeclaredField("mTargetPhoneAccountHandle").apply { isAccessible = true }
                f.get(call) as? PhoneAccountHandle
            }.getOrNull()
        if (target?.id?.contains("CMC") == true) return target

        val remote = runCatching { call.reflect.callAs<PhoneAccountHandle>("getRemotePhoneAccountHandle") }.getOrNull()
            ?: runCatching {
                val f = call.javaClass.getDeclaredField("mRemotePhoneAccountHandle").apply { isAccessible = true }
                f.get(call) as? PhoneAccountHandle
            }.getOrNull()
        if (remote?.id?.contains("CMC") == true) return remote

        val intentExtras = runCatching { call.reflect.callAs<Bundle>("getIntentExtras") }.getOrNull()
            ?: runCatching {
                val f = call.javaClass.getDeclaredField("mIntentExtras").apply { isAccessible = true }
                f.get(call) as? Bundle
            }.getOrNull()
        extractHandleFromBundle(intentExtras, cmcOnly = true)?.let { return it }

        val callExtras = runCatching { call.reflect.callAs<Bundle>("getExtras") }.getOrNull()
        extractHandleFromBundle(callExtras, cmcOnly = true)?.let { return it }

        val intent = runCatching {
            val f = call.javaClass.getDeclaredField("mOriginalCallIntent").apply { isAccessible = true }
            f.get(call) as? Intent
        }.getOrNull()
        val intentAccount = intent?.getParcelableExtra<PhoneAccountHandle>("android.telecom.extra.PHONE_ACCOUNT_HANDLE")
            ?: intent?.getParcelableExtra<PhoneAccountHandle>(EXTRA_CALLBACK_ACCOUNT)
        if (intentAccount?.id?.contains("CMC") == true) return intentAccount
        extractHandleFromBundle(intent?.extras, cmcOnly = true)?.let { return it }

        return null
    }

    @Suppress("DEPRECATION")
    private fun hasExplicitAccountHandle(call: Any?): Boolean {
        if (call == null) return false
        val intentExtras = runCatching { call.reflect.callAs<Bundle>("getIntentExtras") }.getOrNull()
        if (extractHandleFromBundle(intentExtras, cmcOnly = false) != null) return true
        val callExtras = runCatching { call.reflect.callAs<Bundle>("getExtras") }.getOrNull()
        if (extractHandleFromBundle(callExtras, cmcOnly = false) != null) return true
        val intent = runCatching {
            val f = call.javaClass.getDeclaredField("mOriginalCallIntent").apply { isAccessible = true }
            f.get(call) as? Intent
        }.getOrNull()
        if (intent?.getParcelableExtra<PhoneAccountHandle>("android.telecom.extra.PHONE_ACCOUNT_HANDLE") != null ||
            intent?.getParcelableExtra<PhoneAccountHandle>(EXTRA_CALLBACK_ACCOUNT) != null
        ) return true
        return extractHandleFromBundle(intent?.extras, cmcOnly = false) != null
    }

    context(xposedModule: XposedModule)
    private fun setCallAndTextDeviceTypeImpl(
        packageName: String,
        classLoader: ClassLoader,
        mdecDeviceType: Int,
        askSimForNonDialpadCmcCalls: Boolean = true
    ) {
        if (packageName != Package.DIALER &&
            packageName != Package.CONTACTS &&
            packageName != Package.INCALLUI &&
            packageName != Package.PHONE &&
            packageName != Package.ANDROID &&
            packageName != Package.TELECOM &&
            packageName != Package.IMS_SERVICE
        ) return

        if (mdecDeviceType == 2) {
            // 1. 让拨号盘和通话框架识别到 CMC 呼叫账户
            try {
                val telecomManagerClass = classLoader.findClassOrNull("android.telecom.TelecomManager")
                telecomManagerClass?.declaredMethods
                    ?.filter { it.name == "getCallCapablePhoneAccounts" }
                    ?.forEach { method ->
                        xposedModule.hook(method).intercept { chain ->
                            val result = chain.proceed()
                            val list = (result as? List<*>)?.filterIsInstance<PhoneAccountHandle>() ?: return@intercept result
                            if (list.isEmpty()) return@intercept list
                            val missing = cmcHandles(resolveContext(chain.thisObject))
                                .filter { handle -> list.none { it.id == handle.id } }
                            if (missing.isNotEmpty()) ArrayList(list).apply { addAll(missing) } else list
                        }
                    }
            } catch (t: Throwable) {
                logError("setCallAndTextDeviceType: TelecomManager.getCallCapablePhoneAccounts failed", t)
            }

            try {
                val telecomManagerClass = classLoader.findClassOrNull("android.telecom.TelecomManager")
                telecomManagerClass?.declaredMethods
                    ?.filter { it.name == "getPhoneAccount" && it.parameterTypes.contentEquals(arrayOf(PhoneAccountHandle::class.java)) }
                    ?.forEach { method ->
                        xposedModule.hook(method).intercept { chain ->
                            val handle = chain.args.firstOrNull() as? PhoneAccountHandle
                            if (handle?.id?.contains("CMC") == true) {
                                try {
                                    mockAccount(handle)
                                } catch (t: Throwable) {
                                    logError("setCallAndTextDeviceType: mock PhoneAccount failed", t)
                                    chain.proceed()
                                }
                            } else {
                                chain.proceed()
                            }
                        }
                    }
            } catch (t: Throwable) {
                logError("setCallAndTextDeviceType: TelecomManager.getPhoneAccount failed", t)
            }

            // 1.5 在拨号盘与联系人中：
            //   (a) 补齐未接远程来电回拨句柄（CALL_BACK_PHONE_ACCOUNT_HANDLE -> PHONE_ACCOUNT_HANDLE）
            //   (b) 当未指定呼出 SIM 卡（如联系人详情/通话记录直接点拨号）时，直接在当前前台 Activity 内瞬时弹出选卡框，
            //       选中后携带明确 PHONE_ACCOUNT_HANDLE 进入 Telecom，彻底绕过系统 SELECT_PHONE_ACCOUNT 2.5-5s 锁卡顿与抢焦取消。
            if (packageName == Package.DIALER || packageName == Package.CONTACTS) {
                afterAttach {
                    installActivityTracker(this)
                }

                runCatching {
                    val telecomManagerClass = classLoader.findClassOrNull("android.telecom.TelecomManager")
                    telecomManagerClass?.declaredMethods
                        ?.filter { it.name == "placeCall" && it.parameterTypes.size == 2 }
                        ?.forEach { method ->
                            xposedModule.hook(method).intercept { chain ->
                                val address = chain.args.getOrNull(0) as? Uri
                                val extras = chain.args.getOrNull(1) as? Bundle
                                if (extras != null) {
                                    @Suppress("DEPRECATION")
                                    val direct = extras.getParcelable<PhoneAccountHandle>("android.telecom.extra.PHONE_ACCOUNT_HANDLE")
                                    if (direct == null) {
                                        val cbCmc = extractHandleFromBundle(extras, cmcOnly = true)
                                        if (cbCmc != null) {
                                            extras.putParcelable("android.telecom.extra.PHONE_ACCOUNT_HANDLE", cbCmc)
                                        }
                                    }
                                }

                                if (askSimForNonDialpadCmcCalls &&
                                    address != null &&
                                    address.scheme.equals("tel", ignoreCase = true) &&
                                    !address.schemeSpecificPart.isNullOrBlank() &&
                                    extractHandleFromBundle(extras, cmcOnly = false) == null
                                ) {
                                    val ctx = resolveContext(chain.thisObject)
                                    val isEmergency = runCatching {
                                        ctx?.getSystemService(android.telephony.TelephonyManager::class.java)
                                            ?.isEmergencyNumber(address.schemeSpecificPart) == true
                                    }.getOrDefault(false)
                                    val tm = chain.thisObject as? android.telecom.TelecomManager
                                    if (!isEmergency && tm != null && isCmcActivated(ctx)) {
                                        val handles = runCatching { tm.callCapablePhoneAccounts }.getOrNull().orEmpty()
                                        if (handles.size >= 2 && handles.any { it.id?.contains("CMC") == true }) {
                                            val activity = unwrapActivity(ctx)?.takeIf { !it.isFinishing && !it.isDestroyed }
                                                ?: findForegroundActivity()
                                            if (activity != null) {
                                                val savedExtras = extras?.let { Bundle(it) } ?: Bundle()
                                                showInstantSimPickerDialog(activity, tm, handles) { chosen ->
                                                    savedExtras.putParcelable("android.telecom.extra.PHONE_ACCOUNT_HANDLE", chosen)
                                                    tm.placeCall(address, savedExtras)
                                                }
                                                return@intercept null
                                            }
                                        }
                                    }
                                }
                                chain.proceed()
                            }
                        }
                }.onFailure { logError("setCallAndTextDeviceType: TelecomManager.placeCall failed", it) }

                runCatching {
                    android.app.Activity::class.java.declaredMethods
                        .filter {
                            it.name == "startActivityForResult" &&
                                it.parameterTypes.size == 3 &&
                                it.parameterTypes[0] == Intent::class.java &&
                                it.parameterTypes[1] == Int::class.javaPrimitiveType &&
                                it.parameterTypes[2] == Bundle::class.java
                        }
                        .forEach { method ->
                            xposedModule.hook(method).intercept { chain ->
                                val intent = chain.args.getOrNull(0) as? Intent ?: return@intercept chain.proceed()
                                val action = intent.action
                                if (action != Intent.ACTION_CALL && action != "android.intent.action.CALL_PRIVILEGED") {
                                    return@intercept chain.proceed()
                                }
                                val uri = intent.data
                                if (uri == null || !uri.scheme.equals("tel", ignoreCase = true) || uri.schemeSpecificPart.isNullOrBlank()) {
                                    return@intercept chain.proceed()
                                }

                                @Suppress("DEPRECATION")
                                val direct = intent.getParcelableExtra<PhoneAccountHandle>("android.telecom.extra.PHONE_ACCOUNT_HANDLE")
                                if (direct == null) {
                                    @Suppress("DEPRECATION")
                                    val cbCmc = intent.getParcelableExtra<PhoneAccountHandle>(EXTRA_CALLBACK_ACCOUNT)
                                        ?.takeIf { it.id?.contains("CMC") == true }
                                        ?: extractHandleFromBundle(intent.extras, cmcOnly = true)
                                    if (cbCmc != null) {
                                        intent.putExtra("android.telecom.extra.PHONE_ACCOUNT_HANDLE", cbCmc)
                                        return@intercept chain.proceed()
                                    }
                                } else {
                                    return@intercept chain.proceed()
                                }

                                if (askSimForNonDialpadCmcCalls &&
                                    extractHandleFromBundle(intent.extras, cmcOnly = false) == null
                                ) {
                                    val activity = chain.thisObject as? android.app.Activity
                                    if (activity != null && !activity.isFinishing && !activity.isDestroyed && isCmcActivated(activity)) {
                                        val isEmergency = runCatching {
                                            activity.getSystemService(android.telephony.TelephonyManager::class.java)
                                                ?.isEmergencyNumber(uri.schemeSpecificPart) == true
                                        }.getOrDefault(false)
                                        val tm = activity.getSystemService(android.telecom.TelecomManager::class.java)
                                        if (!isEmergency && tm != null) {
                                            val handles = runCatching { tm.callCapablePhoneAccounts }.getOrNull().orEmpty()
                                            if (handles.size >= 2 && handles.any { it.id?.contains("CMC") == true }) {
                                                val newIntent = Intent(intent)
                                                val reqCode = chain.args.getOrNull(1) as? Int ?: -1
                                                val savedOptions = (chain.args.getOrNull(2) as? Bundle)?.let { Bundle(it) }
                                                showInstantSimPickerDialog(activity, tm, handles) { chosen ->
                                                    newIntent.putExtra("android.telecom.extra.PHONE_ACCOUNT_HANDLE", chosen)
                                                    activity.startActivityForResult(newIntent, reqCode, savedOptions)
                                                }
                                                return@intercept null
                                            }
                                        }
                                    }
                                }
                                chain.proceed()
                            }
                        }
                }.onFailure { logError("setCallAndTextDeviceType: Activity.startActivityForResult failed", it) }
            }

            // 2. 仅在拨号盘进程中使用 DexKit 动态匹配并放行底部跨设备切换栏
            if (packageName == Package.DIALER) {
                afterAttach {
                    try {
                        System.loadLibrary("dexkit")
                        DexKitBridge.create(classLoader, true).use { bridge ->
                            // 2.1 伪装 ContinuityModel (跨设备状态模型)
                            val continuityClassData = bridge.findClass {
                                matcher {
                                    usingStrings("ContinuityModel", "isSecondaryDevice : ")
                                }
                            }.firstOrNull()

                            if (continuityClassData != null) {
                                val isSecondaryMethod = bridge.findMethod {
                                    matcher {
                                        declaredClass(continuityClassData.name)
                                        usingStrings("isSecondaryDevice : ")
                                    }
                                }.firstOrNull()?.getMethodInstance(classLoader)
                                if (isSecondaryMethod != null) {
                                    xposedModule.hook(isSecondaryMethod).intercept { true }
                                }

                                val isCallAllowedMethod = bridge.findMethod {
                                    matcher {
                                        declaredClass(continuityClassData.name)
                                        usingStrings("isCallAllowedSdByPd : ")
                                    }
                                }.firstOrNull()?.getMethodInstance(classLoader)
                                if (isCallAllowedMethod != null) {
                                    xposedModule.hook(isCallAllowedMethod).intercept { true }
                                }
                            }

                            // 2.2 动态查找 CMC 切换器 (DialPadBottomToggleCmc) 并放开双卡限制
                            val cmcToggleClassData = bridge.findClass {
                                matcher {
                                    usingStrings("DialPadBottomToggleCmc", "isShowBottomToggle ")
                                }
                            }.firstOrNull()
                            val cmcClass = cmcToggleClassData?.getInstance(classLoader)

                            if (cmcClass != null) {
                                val dMethodData = bridge.findMethod {
                                    matcher {
                                        declaredClass(cmcToggleClassData.name)
                                        usingStrings("phone account size : ")
                                    }
                                }.firstOrNull()
                                val dMethod = dMethodData?.getMethodInstance(classLoader)

                                val qMethodData = bridge.findMethod {
                                    matcher {
                                        declaredClass(cmcToggleClassData.name)
                                        usingStrings("isShowBottomToggle ")
                                    }
                                }.firstOrNull()
                                val qMethodName = qMethodData?.name ?: "q"
                                val isCurrentCmcMethodName = bridge.findMethod {
                                    matcher {
                                        declaredClass(cmcToggleClassData.name)
                                        returnType("boolean")
                                        paramCount(0)
                                        usingNumbers(10)
                                    }
                                }.firstOrNull()?.name ?: "k"

                                for (m in cmcClass.declaredMethods) {
                                    if (m.name != isCurrentCmcMethodName &&
                                        m.returnType == java.lang.Boolean.TYPE &&
                                        m.parameterTypes.isEmpty()
                                    ) {
                                        xposedModule.hook(m).intercept { chain ->
                                            if (m.name == qMethodName) {
                                                try {
                                                    dMethod?.invoke(chain.thisObject)
                                                } catch (_: Throwable) {}
                                            }
                                            true
                                        }
                                    }
                                }
                            }

                            // 2.3 动态查找 DialPadBottomToggleHelper，兜底确保选用 CMC 切换器
                            val helperClassData = bridge.findClass {
                                matcher {
                                    usingStrings("DialPadBottomToggleHelper", "changeVisibility : ")
                                }
                            }.firstOrNull()

                            if (helperClassData != null) {
                                val helperClass = helperClassData.getInstance(classLoader)

                                val createToggleMethod = bridge.findMethod {
                                    matcher {
                                        declaredClass(helperClassData.name)
                                        usingStrings("DialPadBottomToggleCmc", "DialPadBottomToggleDsds")
                                    }
                                }.firstOrNull()?.getMethodInstance(classLoader)

                                if (createToggleMethod != null && cmcClass != null) {
                                    xposedModule.hook(createToggleMethod).intercept { chain ->
                                        val currentResult = chain.proceed()
                                        if (currentResult == null || !cmcClass.isInstance(currentResult)) {
                                            try {
                                                val ctor = cmcClass.declaredConstructors.firstOrNull { it.parameterTypes.size == 1 }
                                                if (ctor != null) {
                                                    ctor.isAccessible = true
                                                    val paramType = ctor.parameterTypes[0]
                                                    val modelSet = helperClass.declaredFields
                                                        .filter { !Modifier.isStatic(it.modifiers) }
                                                        .mapNotNull { f ->
                                                            try {
                                                                f.isAccessible = true
                                                                f.get(chain.thisObject)
                                                            } catch (_: Throwable) { null }
                                                        }
                                                        .firstOrNull { paramType.isInstance(it) }
                                                    if (modelSet != null) {
                                                        ctor.newInstance(modelSet)
                                                    } else {
                                                        currentResult
                                                    }
                                                } else {
                                                    currentResult
                                                }
                                            } catch (t: Throwable) {
                                                logError("Replace toggle with CMC failed", t)
                                                currentResult
                                            }
                                        } else {
                                            currentResult
                                        }
                                    }
                                }

                                // 2.3.1 长按拨号盘底部切换胶囊弹出直选菜单，避免单向盲点循环 3 次
                                val changeVisMethod = bridge.findMethod {
                                    matcher {
                                        declaredClass(helperClassData.name)
                                        usingStrings("changeVisibility : ")
                                    }
                                }.firstOrNull()?.getMethodInstance(classLoader)

                                if (changeVisMethod != null && cmcClass != null) {
                                    xposedModule.hook(changeVisMethod).intercept { chain ->
                                        val res = chain.proceed()
                                        runCatching {
                                            val helperObj = chain.thisObject
                                            val toggleView = helperClass.declaredFields
                                                .filter { !Modifier.isStatic(it.modifiers) }
                                                .mapNotNull { f ->
                                                    runCatching {
                                                        f.isAccessible = true
                                                        f.get(helperObj) as? android.view.View
                                                    }.getOrNull()
                                                }
                                                .firstOrNull { it.isClickable || it.hasOnClickListeners() }
                                                ?: helperClass.declaredFields
                                                    .filter { !Modifier.isStatic(it.modifiers) }
                                                    .mapNotNull { f ->
                                                        runCatching {
                                                            f.isAccessible = true
                                                            f.get(helperObj) as? android.view.View
                                                        }.getOrNull()
                                                    }
                                                    .firstOrNull()

                                            val toggleObj = helperClass.declaredFields
                                                .filter { !Modifier.isStatic(it.modifiers) }
                                                .mapNotNull { f ->
                                                    runCatching {
                                                        f.isAccessible = true
                                                        f.get(helperObj)
                                                    }.getOrNull()
                                                }
                                                .firstOrNull { cmcClass.isInstance(it) }

                                            if (toggleView != null && toggleObj != null) {
                                                val tagKey = 0x534D4301
                                                if (toggleView.getTag(tagKey) != true) {
                                                    toggleView.setTag(tagKey, true)
                                                    toggleView.isLongClickable = true
                                                    toggleView.setOnLongClickListener { v ->
                                                        runCatching {
                                                            val ctx = v.context
                                                            val tm = ctx.getSystemService(Context.TELECOM_SERVICE) as? android.telecom.TelecomManager
                                                            val handles = tm?.callCapablePhoneAccounts.orEmpty()
                                                            if (handles.size < 2) return@setOnLongClickListener false

                                                            var curIdx = -1
                                                            var listSize = handles.size
                                                            for (f in toggleObj.javaClass.declaredFields) {
                                                                if (Modifier.isStatic(f.modifiers)) continue
                                                                f.isAccessible = true
                                                                val value = f.get(toggleObj)
                                                                if (value is List<*> && value.size >= 2) {
                                                                    listSize = value.size
                                                                } else if (f.type == java.lang.Integer.TYPE) {
                                                                    val n = value as? Int ?: -1
                                                                    if (n in 0 until listSize && curIdx == -1) {
                                                                        curIdx = n
                                                                    }
                                                                }
                                                            }
                                                            val popup = android.widget.PopupMenu(ctx, v)
                                                            handles.forEachIndexed { idx, h ->
                                                                val label = runCatching {
                                                                    tm?.getPhoneAccount(h)?.label?.toString()
                                                                }.getOrNull()?.takeIf { it.isNotBlank() } ?: h.id
                                                                popup.menu.add(0, idx, idx, label)
                                                            }
                                                            popup.setOnMenuItemClickListener { item ->
                                                                val targetIdx = item.itemId
                                                                val steps = if (curIdx in 0 until handles.size) {
                                                                    (targetIdx - curIdx + handles.size) % handles.size
                                                                } else {
                                                                    1
                                                                }
                                                                repeat(steps) { v.performClick() }
                                                                true
                                                            }
                                                            popup.show()
                                                            true
                                                        }.getOrDefault(false)
                                                    }
                                                }
                                            }
                                        }
                                        res
                                    }
                                }
                            }

                            // 2.4 强制副设备 (SD) 采用单呼叫按键布局 (LayoutType = 0)
                            // 在国行双卡环境下，DialpadButtonHelperCHN 会因 isMultiSim && isManualMode 强制返回布局 21 (双按键)，
                            // 双按键硬编码呼叫本地 SIM 1 / SIM 2，完全绕过底部药丸切换栏，导致第 3/4 张 CMC 远程卡无法呼出。
                            // 强制 LayoutType = 0 并重置双卡控制位后，拨号盘将呈现居中单按键，
                            // 并在下方药丸栏中支持在全部本地卡与全部远程 CMC 卡（最多 4 张卡）之间平滑循环切换与外拨。
                            val helperClasses = bridge.findClass {
                                matcher {
                                    usingStrings("getLayoutType")
                                }
                            }

                            for (helperClassData in helperClasses) {
                                val methodData = bridge.findMethod {
                                    matcher {
                                        declaredClass(helperClassData.name)
                                        returnType("int")
                                        paramCount(0)
                                        usingStrings("getLayoutType")
                                    }
                                }.firstOrNull() ?: continue

                                val fieldsToClear = mutableSetOf<Field>()
                                methodData.usingFields.forEach { uf ->
                                    runCatching {
                                        val f = uf.field.getFieldInstance(classLoader)
                                        if (f.type == java.lang.Boolean.TYPE) {
                                            f.isAccessible = true
                                            fieldsToClear.add(f)
                                        }
                                    }
                                }

                                val getLayoutTypeMethod = methodData.getMethodInstance(classLoader)
                                xposedModule.hook(getLayoutTypeMethod).intercept { chain ->
                                    try {
                                        val target = chain.thisObject
                                        if (fieldsToClear.isNotEmpty()) {
                                            fieldsToClear.forEach { f ->
                                                runCatching { f.setBoolean(target, false) }
                                            }
                                        } else {
                                            var clz: Class<*>? = target.javaClass
                                            while (clz != null && clz != Any::class.java) {
                                                clz.declaredFields.forEach { f ->
                                                    if (!Modifier.isStatic(f.modifiers) && f.type == java.lang.Boolean.TYPE) {
                                                        f.isAccessible = true
                                                        f.setBoolean(target, false)
                                                    }
                                                }
                                                clz = clz.superclass
                                            }
                                        }
                                    } catch (_: Throwable) {}
                                    0
                                }
                            }

                            val callLogsModelClassData = bridge.findClass {
                                matcher {
                                    usingStrings("CallLogsModel")
                                }
                            }.firstOrNull()

                            if (callLogsModelClassData != null) {
                                val modelClass = callLogsModelClassData.getInstance(classLoader)
                                for (ctor in modelClass.declaredConstructors) {
                                    xposedModule.hook(ctor).intercept { chain ->
                                        val result = chain.proceed()
                                        for (f in modelClass.declaredFields) {
                                            if (!Modifier.isStatic(f.modifiers) && f.type == java.lang.Boolean.TYPE) {
                                                if (f.name == "y") {
                                                    f.isAccessible = true
                                                    f.setBoolean(chain.thisObject, true)
                                                }
                                            }
                                        }
                                        result
                                    }
                                }
                            }

                            val callLogHelperClassData = bridge.findClass {
                                matcher {
                                    usingStrings("CallLogHelperCommon", "mTelephonyModel.getVoiceMailAlphaTag is null!!!")
                                }
                            }.firstOrNull()

                            if (callLogHelperClassData != null) {
                                val cMethod = bridge.findMethod {
                                    matcher {
                                        declaredClass(callLogHelperClassData.name)
                                        usingStrings("mTelephonyModel.getVoiceMailAlphaTag is null!!!")
                                    }
                                }.firstOrNull()?.getMethodInstance(classLoader)

                                val vClass = runCatching {
                                    val itemLayout = classLoader.loadClass("com.samsung.android.dialer.calllog.view.widget.CallLogItemLayout")
                                    itemLayout.declaredMethods.firstOrNull { it.name == "setThirdIcon" }?.parameterTypes?.firstOrNull()
                                }.getOrNull() ?: runCatching {
                                    classLoader.loadClass("com.samsung.android.dialtacts.model.data.V")
                                }.getOrNull()

                                val vCtor = vClass?.declaredConstructors?.firstOrNull {
                                    it.parameterTypes.size == 2 && it.parameterTypes[0] == Int::class.javaPrimitiveType && it.parameterTypes[1] == Int::class.javaPrimitiveType
                                }?.apply { isAccessible = true }

                                val subBadgeFieldData = runCatching {
                                    bridge.findField {
                                        matcher {
                                            type("java.lang.String")
                                            readMethods {
                                                add {
                                                    addInvoke {
                                                        declaredClass("com.samsung.android.dialer.calllog.view.widget.CallLogItemLayout")
                                                        name("setSubTextBadge")
                                                    }
                                                }
                                            }
                                        }
                                    }.firstOrNull()
                                }.getOrNull()

                                val isBadgeVisibleFieldData = runCatching {
                                    bridge.findField {
                                        matcher {
                                            type("boolean")
                                            readMethods {
                                                add {
                                                    addInvoke {
                                                        declaredClass("com.samsung.android.dialer.calllog.view.widget.CallLogItemLayout")
                                                        name("setSubTextBadge")
                                                    }
                                                }
                                            }
                                        }
                                    }.firstOrNull()
                                }.getOrNull()

                                val thirdIconFieldData = runCatching {
                                    bridge.findField {
                                        matcher {
                                            if (vClass != null) type(vClass.name)
                                            readMethods {
                                                add {
                                                    addInvoke {
                                                        declaredClass("com.samsung.android.dialer.calllog.view.widget.CallLogItemLayout")
                                                        name("setThirdIcon")
                                                    }
                                                }
                                            }
                                        }
                                    }.firstOrNull()
                                }.getOrNull()

                                var cachedSubBadgeField: Field? = runCatching { subBadgeFieldData?.getFieldInstance(classLoader) }.getOrNull()
                                var cachedBadgeVisibleField: Field? = runCatching { isBadgeVisibleFieldData?.getFieldInstance(classLoader) }.getOrNull()
                                var cachedThirdIconField: Field? = runCatching { thirdIconFieldData?.getFieldInstance(classLoader) }.getOrNull()
                                var cachedCmcTabletField: Field? = null
                                var cachedLabeledField: Field? = null
                                var cachedExpandedField: Field? = null
                                var cachedActionDataField: Field? = null
                                var fieldsInitialized = false

                                xlog("OneUIX: callLogHelperClassData = ${callLogHelperClassData.name}, cMethod = ${cMethod?.name}")

                                if (cMethod != null) {
                                    xposedModule.hook(cMethod).intercept { chain ->
                                        val result = chain.proceed()
                                        val callLogViewItem = chain.args.getOrNull(0) ?: return@intercept result
                                        val callLogGroup = chain.args.getOrNull(1) ?: return@intercept result

                                        if (!fieldsInitialized) {
                                            val itemClass = callLogViewItem.javaClass
                                            if (cachedSubBadgeField == null || cachedSubBadgeField?.type != String::class.java) {
                                                cachedSubBadgeField = itemClass.declaredFields.firstOrNull {
                                                    (it.name == "j" || it.name == "f28950j") && it.type == String::class.java
                                                }
                                            }
                                            if (cachedBadgeVisibleField == null || cachedBadgeVisibleField?.name == "R" || cachedBadgeVisibleField?.name == "f28925R" || cachedBadgeVisibleField?.type != java.lang.Boolean.TYPE) {
                                                cachedBadgeVisibleField = itemClass.declaredFields.firstOrNull {
                                                    (it.name == "o" || it.name == "f28957o") && it.type == java.lang.Boolean.TYPE
                                                }
                                            }
                                            if (cachedCmcTabletField == null || cachedCmcTabletField?.type != java.lang.Boolean.TYPE) {
                                                cachedCmcTabletField = itemClass.declaredFields.firstOrNull {
                                                    (it.name == "g0" || it.name == "f28946g0") && it.type == java.lang.Boolean.TYPE
                                                }
                                            }
                                            if (cachedLabeledField == null || cachedLabeledField?.type != java.lang.Boolean.TYPE) {
                                                cachedLabeledField = itemClass.declaredFields.firstOrNull {
                                                    (it.name == "n" || it.name == "f28956n") && it.type == java.lang.Boolean.TYPE
                                                }
                                            }
                                            if (cachedExpandedField == null || cachedExpandedField?.type != java.lang.Boolean.TYPE) {
                                                cachedExpandedField = itemClass.declaredFields.firstOrNull {
                                                    (it.name == "V" || it.name == "f28929V") && it.type == java.lang.Boolean.TYPE
                                                }
                                            }
                                            if (cachedThirdIconField == null || vClass?.isAssignableFrom(cachedThirdIconField!!.type) != true) {
                                                cachedThirdIconField = itemClass.declaredFields.firstOrNull {
                                                    (it.name == "B" || it.name == "f28909B") && vClass?.isAssignableFrom(it.type) == true
                                                }
                                            }
                                            if (cachedActionDataField == null) {
                                                cachedActionDataField = itemClass.declaredFields.firstOrNull {
                                                    !Modifier.isStatic(it.modifiers) && runCatching {
                                                        it.isAccessible = true
                                                        val obj = it.get(callLogViewItem)
                                                        obj != null && (obj.javaClass.name.contains("ActionData") || obj.javaClass.interfaces.any { iface -> iface.name.contains("Action") } || obj.javaClass.name.endsWith(".f"))
                                                    }.getOrDefault(false)
                                                }
                                            }
                                            cachedSubBadgeField?.isAccessible = true
                                            cachedBadgeVisibleField?.isAccessible = true
                                            cachedCmcTabletField?.isAccessible = true
                                            cachedLabeledField?.isAccessible = true
                                            cachedExpandedField?.isAccessible = true
                                            cachedThirdIconField?.isAccessible = true
                                            cachedActionDataField?.isAccessible = true
                                            fieldsInitialized = true
                                            xlog("OneUIX: Resolved CallLogViewItem fields: badge=${cachedSubBadgeField?.name}, visible=${cachedBadgeVisibleField?.name}, cmc=${cachedCmcTabletField?.name}, labeled=${cachedLabeledField?.name}, thirdIcon=${cachedThirdIconField?.name}, actionData=${cachedActionDataField?.name}")
                                        }

                                        val baseCallLog = try {
                                            callLogGroup.javaClass.declaredMethods
                                                .firstOrNull { it.parameterTypes.isEmpty() && it.returnType != java.lang.Void.TYPE && it.returnType != java.lang.Boolean.TYPE }
                                                ?.invoke(callLogGroup)
                                        } catch (_: Throwable) { null }

                                        if (baseCallLog != null) {
                                            var isCmc = false
                                            for (field in baseCallLog.javaClass.declaredFields) {
                                                if (Modifier.isStatic(field.modifiers)) continue
                                                if (field.type != String::class.java) continue
                                                field.isAccessible = true
                                                val s = field.get(baseCallLog) as? String ?: continue
                                                if (s.isEmpty()) continue

                                                if (s.startsWith("CMC") || s.contains("mdecservice") || s.contains("cmc") || (field.name.contains("secCMC") && s.isNotEmpty())) {
                                                    isCmc = true
                                                    break
                                                }
                                            }

                                            if (isCmc) {
                                                cachedSubBadgeField?.set(callLogViewItem, "跨设备")
                                                cachedBadgeVisibleField?.setBoolean(callLogViewItem, true)
                                                cachedCmcTabletField?.setBoolean(callLogViewItem, true)
                                                cachedLabeledField?.setBoolean(callLogViewItem, false)
                                                cachedExpandedField?.setBoolean(callLogViewItem, false)

                                                if (cachedThirdIconField != null && vCtor != null) {
                                                    val helperInstance = chain.thisObject
                                                    val ctx = helperInstance?.javaClass?.declaredFields
                                                        ?.firstOrNull { Context::class.java.isAssignableFrom(it.type) }
                                                        ?.let {
                                                            it.isAccessible = true
                                                            it.get(helperInstance) as? Context
                                                        }
                                                    val iconPdId = ctx?.resources?.getIdentifier("icon_device_pd", "drawable", "com.samsung.android.dialer") ?: 0x7f0802da
                                                    val tintColorId = ctx?.resources?.getIdentifier("call_log_indicator_icon_tint_color", "color", "com.samsung.android.dialer") ?: 0x7f060168
                                                    val tintedIcon = vCtor.newInstance(iconPdId, tintColorId)
                                                    cachedThirdIconField?.set(callLogViewItem, tintedIcon)
                                                }

                                                val actionData = cachedActionDataField?.get(callLogViewItem)
                                                if (actionData != null) {
                                                    for (af in actionData.javaClass.declaredFields) {
                                                        if (af.type == java.lang.Boolean.TYPE && (af.name == "s" || af.name == "f14022s")) {
                                                            af.isAccessible = true
                                                            af.setBoolean(actionData, true)
                                                        }
                                                    }
                                                }
                                            }
                                        }
                                        result
                                    }
                                }
                            }
                        }
                    } catch (t: Throwable) {
                        logError("setCallAndTextDeviceType: DexKit resolution failed", t)
                    }
                }
            }

            // 3. 在系统核心服务 (system_server / Telecom) 中放行并识别 CMC 呼叫账户
            if (packageName == Package.ANDROID || packageName == Package.TELECOM) {
                val registrarClass = classLoader.findClassOrNull("com.android.server.telecom.PhoneAccountRegistrar")
                if (registrarClass != null && telecomHooked.compareAndSet(false, true)) {
                    val cmcAccounts: (Any?) -> List<PhoneAccountHandle> = { hint ->
                        cmcHandles(resolveContext(hint))
                    }
                    val cmcHandle = PhoneAccountHandle(
                        ComponentName("com.android.phone", "com.android.services.telephony.TelephonyConnectionService"),
                        "CMC_0",
                        android.os.Process.myUserHandle()
                    )

                    // 3.1 拦截 PhoneAccountRegistrar: 报告 CMC 账户具有外拨通话能力 (getCallCapablePhoneAccounts)
                    try {
                        registrarClass.declaredMethods
                            .filter { it.name == "getCallCapablePhoneAccounts" }
                            .forEach { m ->
                                xposedModule.hook(m).intercept { chain ->
                                    val result = chain.proceed()
                                    val list = (result as? List<*>)?.filterIsInstance<PhoneAccountHandle>() ?: return@intercept result
                                    val missing = cmcAccounts(chain.thisObject)
                                    .filter { handle -> list.none { it.id == handle.id } }
                                    if (missing.isNotEmpty()) ArrayList(list).apply { addAll(missing) } else list
                                }
                            }

                        registrarClass.declaredMethods
                            .filter { it.name == "getAllPhoneAccounts" || it.name == "getAllPhoneAccountsOfUser" }
                            .forEach { m ->
                                xposedModule.hook(m).intercept { chain ->
                                    val result = chain.proceed()
                                    val list = (result as? List<*>) ?: return@intercept result
                                    val ctx = resolveContext(chain.thisObject)
                                    if (!isCmcActivated(ctx)) return@intercept result
                                    if (list.isNotEmpty() && list.first() is PhoneAccountHandle) {
                                        val handles = list.filterIsInstance<PhoneAccountHandle>()
                                        val missing = cmcAccounts(chain.thisObject)
                                            .filter { h -> handles.none { it.id == h.id } }
                                        if (missing.isNotEmpty()) ArrayList(handles).apply { addAll(missing) } else list
                                    } else {
                                        val accounts = list.filterIsInstance<PhoneAccount>()
                                        val missing = cmcAccounts(chain.thisObject)
                                            .filter { h -> accounts.none { it.accountHandle?.id == h.id } }
                                            .map { mockAccount(it) }
                                        if (missing.isNotEmpty()) ArrayList(accounts).apply { addAll(missing) } else list
                                    }
                                }
                            }

                        registrarClass.declaredMethods
                            .filter { it.name == "getPhoneAccount" || it.name == "getPhoneAccountUnchecked" }
                            .forEach { m ->
                                xposedModule.hook(m).intercept { chain ->
                                    val handle = chain.args.firstOrNull() as? PhoneAccountHandle
                                    if (handle?.id?.contains("CMC") == true) {
                                        mockAccount(handle)
                                    } else {
                                        chain.proceed()
                                    }
                                }
                            }
                    } catch (t: Throwable) {
                    logError("setCallAndTextDeviceType: PhoneAccountRegistrar hooks failed", t)
                }

                // 3.2 拦截 CallsManager: 找到外拨账户以及构建可能账户时包含 CMC
                try {
                    val callsManagerClass = classLoader.findClassOrNull("com.android.server.telecom.CallsManager")
                    if (callsManagerClass != null) {
                        callsManagerClass.declaredMethods
                            .filter { it.name == "findOutgoingCallPhoneAccount" }
                            .forEach { m ->
                                xposedModule.hook(m).intercept { chain ->
                                    val callObj = chain.args.firstOrNull { it != null && it.javaClass.name.endsWith(".Call") }
                                    val callInitHandle = getCmcHandleFromCall(callObj)
                                    val handleArg = chain.args.filterIsInstance<PhoneAccountHandle>().firstOrNull()
                                    val cmc = listOfNotNull(handleArg, callInitHandle).firstOrNull { it.id?.contains("CMC") == true }
                                    if (cmc != null) {
                                        return@intercept CompletableFuture.completedFuture(listOf(cmc))
                                    }

                                    val ctx = resolveContext(chain.thisObject)
                                    val explicitLocal = handleArg != null || hasExplicitAccountHandle(callObj)
                                    val isEmergency = runCatching {
                                        callObj?.reflect?.callAs<Boolean>("isEmergencyCall") == true
                                    }.getOrDefault(false)
                                    val isSelfManaged = runCatching {
                                        callObj?.reflect?.callAs<Boolean>("isSelfManaged") == true
                                    }.getOrDefault(false)
                                    val scheme = runCatching {
                                        callObj?.reflect?.callAs<Uri>("getHandle")?.scheme
                                    }.getOrNull()

                                    val result = chain.proceed()
                                    if (askSimForNonDialpadCmcCalls &&
                                        !explicitLocal &&
                                        !isEmergency &&
                                        !isSelfManaged &&
                                        (scheme == null || scheme == "tel") &&
                                        isCmcActivated(ctx) &&
                                        result is CompletableFuture<*>
                                    ) {
                                        val extraCmc = cmcAccounts(chain.thisObject)
                                        if (extraCmc.isNotEmpty()) {
                                            return@intercept result.thenApply { rawList ->
                                                val list = (rawList as? List<*>)?.filterIsInstance<PhoneAccountHandle>()
                                                    ?: return@thenApply rawList
                                                val missing = extraCmc.filter { h -> list.none { it.id == h.id } }
                                                if (missing.isNotEmpty()) ArrayList(list).apply { addAll(missing) } else list
                                            }
                                        }
                                    }
                                    result
                                }
                            }

                        val multiSimListenerClass = classLoader.findClassOrNull(
                            "com.samsung.server.telecom.advancedcall.multisim.SamsungMultiSimPhoneAccountHandleListener"
                        )
                        if (askSimForNonDialpadCmcCalls && multiSimListenerClass != null) {
                            multiSimListenerClass.declaredMethods
                                .filter { it.name == "useDefaultPhoneAccountHandle" || it.name == "usePhoneAccountHandle" }
                                .forEach { m ->
                                    xposedModule.hook(m).intercept { chain ->
                                        val extras = chain.args.filterIsInstance<Bundle>().firstOrNull()
                                        val hasExplicit = extractHandleFromBundle(extras, cmcOnly = false) != null
                                        val ctx = resolveContext(chain.thisObject)
                                        if (!hasExplicit && isCmcActivated(ctx)) {
                                            false
                                        } else {
                                            chain.proceed()
                                        }
                                    }
                                }
                        }

                        callsManagerClass.declaredMethods
                            .filter { it.name == "constructPossiblePhoneAccounts" }
                            .forEach { m ->
                                xposedModule.hook(m).intercept { chain ->
                                    val result = chain.proceed()
                                    val list = (result as? List<*>)?.filterIsInstance<PhoneAccountHandle>() ?: return@intercept result
                                    val missing = cmcAccounts(chain.thisObject)
                                        .filter { handle -> list.none { it.id == handle.id } }
                                    if (missing.isNotEmpty()) ArrayList(list).apply { addAll(missing) } else list
                                }
                            }

                        val samsungRegistrarClass = classLoader.findClassOrNull(
                            "com.samsung.server.telecom.basiccall.callsmanager.phoneaccount.SamsungPhoneAccountHandleRegistrar"
                        )
                        samsungRegistrarClass?.declaredMethods
                            ?.filter { it.name == "constructPossiblePhoneAccounts" }
                            ?.forEach { m ->
                                xposedModule.hook(m).intercept { chain ->
                                    val result = chain.proceed()
                                    val list = (result as? List<*>)?.filterIsInstance<PhoneAccountHandle>() ?: return@intercept result
                                    val missing = cmcAccounts(chain.thisObject)
                                        .filter { handle -> list.none { it.id == handle.id } }
                                    if (missing.isNotEmpty()) ArrayList(list).apply { addAll(missing) } else list
                                }
                            }

                        val samsungNotifierClass = classLoader.findClassOrNull(
                            "com.samsung.server.telecom.basiccall.callsmanager.phoneaccount.SamsungPhoneAccountHandleNotifier"
                        )
                        samsungNotifierClass?.declaredMethods
                            ?.filter { it.name == "constructPossiblePhoneAccounts" }
                            ?.forEach { m ->
                                xposedModule.hook(m).intercept { chain ->
                                    val result = chain.proceed()
                                    val list = (result as? List<*>)?.filterIsInstance<PhoneAccountHandle>() ?: return@intercept result
                                    val missing = cmcAccounts(chain.thisObject)
                                        .filter { handle -> list.none { it.id == handle.id } }
                                    if (missing.isNotEmpty()) ArrayList(list).apply { addAll(missing) } else list
                                }
                            }

                        val samsungAccountInfoClass = classLoader.findClassOrNull(
                            "com.samsung.server.telecom.basiccall.call.info.SamsungPhoneAccountInfo"
                        )
                        samsungAccountInfoClass?.declaredMethods
                            ?.filter { it.name == "setTargetPhoneAccount" && it.parameterTypes.size == 2 }
                            ?.forEach { m ->
                                xposedModule.hook(m).intercept { chain ->
                                    val oldHandle = chain.args[0] as? PhoneAccountHandle
                                    val newHandle = chain.args[1] as? PhoneAccountHandle
                                    if (oldHandle?.id?.contains("CMC") == true && newHandle?.id?.contains("CMC") != true) {
                                        val newArgs = chain.args.toTypedArray()
                                        newArgs[1] = oldHandle
                                        chain.proceed(newArgs)
                                    } else {
                                        chain.proceed()
                                    }
                                }
                            }

                        callsManagerClass.declaredMethods
                            .filter { it.name == "onCallRedirectionComplete" }
                            .forEach { m ->
                                xposedModule.hook(m).intercept { chain ->
                                    val callObj = chain.args.firstOrNull { it != null && it.javaClass.name.endsWith(".Call") }
                                    val callInitHandle = getCmcHandleFromCall(callObj)
                                    if (callInitHandle?.id?.contains("CMC") == true && chain.args.size > 2) {
                                        if ((chain.args[2] as? PhoneAccountHandle)?.id?.contains("CMC") != true) {
                                            val newArgs = chain.args.toTypedArray()
                                            newArgs[2] = callInitHandle
                                            return@intercept chain.proceed(newArgs)
                                        }
                                    }
                                    chain.proceed()
                                }
                            }
                    }
                } catch (t: Throwable) {
                    logError("setCallAndTextDeviceType: CallsManager hooks failed", t)
                }

                // 3.3 拦截 Call.setTargetPhoneAccount: 防止 CMC 目标账号被强行篡改为本地实体 SIM
                try {
                    val callClass = classLoader.findClassOrNull("com.android.server.telecom.Call")
                    if (callClass != null) {
                        callClass.declaredMethods
                            .filter { it.name == "setTargetPhoneAccount" }
                            .forEach { m ->
                                xposedModule.hook(m).intercept { chain ->
                                    val newHandle = chain.args.firstOrNull() as? PhoneAccountHandle
                                    val cmcHandleInCall = getCmcHandleFromCall(chain.thisObject)
                                    if (cmcHandleInCall != null && newHandle?.id?.contains("CMC") != true) {
                                        xlog("OneUIX: Call.setTargetPhoneAccount blocking replacement of $cmcHandleInCall by $newHandle")
                                        val newArgs = chain.args.toTypedArray()
                                        newArgs[0] = cmcHandleInCall
                                        chain.proceed(newArgs)
                                    } else {
                                        chain.proceed()
                                    }
                                }
                            }

                        callClass.declaredMethods
                            .filter { it.name == "getIntentExtras" }
                            .forEach { m ->
                                xposedModule.hook(m).intercept { chain ->
                                    val cmcHandleInCall = getCmcHandleFromCall(chain.thisObject)
                                    val result = chain.proceed()
                                    if (cmcHandleInCall != null) {
                                        val slot = cmcSlotOf(cmcHandleInCall)
                                        val extras = (result as? Bundle) ?: Bundle()
                                        extras.putInt("com.samsung.telephony.extra.CMC_TYPE", 2)
                                        extras.putInt("com.samsung.telephony.extra.CMC_EXTERNAL_CALL_SLOT", slot)
                                        val oemExtras = extras.getBundle("android.telephony.ims.extra.OEM_EXTRAS") ?: Bundle()
                                        oemExtras.putInt("com.samsung.telephony.extra.CMC_TYPE", 2)
                                        oemExtras.putInt("com.samsung.telephony.extra.CMC_EXTERNAL_CALL_SLOT", slot)
                                        extras.putBundle("android.telephony.ims.extra.OEM_EXTRAS", oemExtras)
                                        extras
                                    } else {
                                        result
                                    }
                                }
                            }
                    }
                } catch (t: Throwable) {
                    logError("setCallAndTextDeviceType: Call hooks failed", t)
                }

                // 3.4 让 Telecom 的 SamsungMultiDeviceCallInfo 识别 CMC_TYPE = 2
                try {
                    val multiDeviceInfoClass = classLoader.findClassOrNull("com.samsung.server.telecom.basiccall.call.info.SamsungMultiDeviceCallInfo")
                    multiDeviceInfoClass?.declaredMethods
                        ?.filter { it.name == "getCmcType" }
                        ?.forEach { m ->
                            xposedModule.hook(m).intercept { chain ->
                                val call = chain.thisObject.reflect.get("call")
                                val target = try { call?.reflect?.callAs<PhoneAccountHandle>("getTargetPhoneAccount") } catch (_: Throwable) { null }
                                val init = try { call?.reflect?.callAs<PhoneAccountHandle>("getInitiatingAccountHandle") } catch (_: Throwable) { null }
                                if (target?.id?.contains("CMC") == true || init?.id?.contains("CMC") == true) {
                                    2
                                } else {
                                    chain.proceed()
                                }
                            }
                        }
                } catch (t: Throwable) {
                    logError("setCallAndTextDeviceType: SamsungMultiDeviceCallInfo.getCmcType failed", t)
                }
                }
            }

            // 4. 在电信连接服务 (com.android.phone) 中允许为手机注册副设备 CMC 账户并放行呼叫
            if (packageName == Package.PHONE) {
                // 4.1 防止 PhoneUtils 与 SamsungPhoneAccountHandleUtil 将 CMC 账号映射为本地卡 1 (SIM 1)
                try {
                    val phoneUtilsClass = classLoader.findClassOrNull("com.android.phone.PhoneUtils")
                    val phoneFactoryClass = classLoader.findClassOrNull("com.android.internal.telephony.PhoneFactory")
                    if (phoneUtilsClass != null) {
                        phoneUtilsClass.declaredMethods
                            .filter { it.name == "getSubIdForPhoneAccountHandle" && it.parameterTypes.contentEquals(arrayOf(PhoneAccountHandle::class.java)) }
                            .forEach { m ->
                                xposedModule.hook(m).intercept { chain ->
                                    val handle = chain.args.firstOrNull() as? PhoneAccountHandle
                                    if (handle?.id?.contains("CMC") == true) {
                                        -1
                                    } else {
                                        chain.proceed()
                                    }
                                }
                            }

                        phoneUtilsClass.declaredMethods
                            .filter { it.name == "getPhoneForPhoneAccountHandle" && it.parameterTypes.contentEquals(arrayOf(PhoneAccountHandle::class.java)) }
                            .forEach { m ->
                                xposedModule.hook(m).intercept { chain ->
                                    val handle = chain.args.firstOrNull() as? PhoneAccountHandle
                                    if (handle?.id?.contains("CMC") == true) {
                                        try {
                                            phoneFactoryClass?.reflect?.call("getDefaultPhone") ?: chain.proceed()
                                        } catch (_: Throwable) {
                                            chain.proceed()
                                        }
                                    } else {
                                        chain.proceed()
                                    }
                                }
                            }
                    }

                    val accountUtilClass = classLoader.findClassOrNull(
                        "com.samsung.telephony.phone.basic.phoneaccounthandle.SamsungPhoneAccountHandleUtil"
                    )
                    accountUtilClass?.declaredMethods
                        ?.filter { it.name == "getPhoneFromSubId" }
                        ?.forEach { m ->
                            xposedModule.hook(m).intercept { chain ->
                                val subId = chain.args.firstOrNull { it is String } as? String
                                if (subId?.contains("CMC") == true) {
                                    try {
                                        phoneFactoryClass?.reflect?.call("getDefaultPhone") ?: chain.proceed()
                                    } catch (_: Throwable) {
                                        chain.proceed()
                                    }
                                } else {
                                    chain.proceed()
                                }
                            }
                        }
                } catch (t: Throwable) {
                    logError("setCallAndTextDeviceType: PhoneUtils hook failed", t)
                }

                // 4.2 欺骗 SamsungSdPstnAccountRegistry 允许副机 CMC 账户注册
                try {
                    val registryClass = classLoader.findClassOrNull("com.samsung.telephony.services.advanced.cmc.SamsungSdPstnAccountRegistry")
                    if (registryClass != null) {
                        registryClass.declaredMethods.filter { it.name == "isVoiceCapable" }.forEach { xposedModule.hook(it).intercept { false } }
                        registryClass.declaredMethods.filter { it.name == "ensureCmcPhoneAccountRegistered" }.forEach { xposedModule.hook(it).intercept { true } }
                        registryClass.declaredMethods.filter { it.name == "isPdCmcAvailable" }.forEach { xposedModule.hook(it).intercept { true } }
                        registryClass.declaredMethods.filter { it.name == "hasActivatedSimSlotOnPd" }.forEach { xposedModule.hook(it).intercept { true } }
                        registryClass.declaredMethods.filter { it.name == "shouldRemovePstnCapabilities" }.forEach { xposedModule.hook(it).intercept { false } }
                    }
                } catch (t: Throwable) {
                    logError("setCallAndTextDeviceType: SamsungSdPstnAccountRegistry failed", t)
                }

                // 4.3 拦截 TelephonyConnectionService.adjustAccountHandle 防止账号被篡改
                try {
                    val serviceClass = classLoader.findClassOrNull("com.android.services.telephony.TelephonyConnectionService")
                    if (serviceClass != null) {
                        serviceClass.declaredMethods
                            .filter { it.name == "adjustAccountHandle" }
                            .forEach { m ->
                                xposedModule.hook(m).intercept { chain ->
                                    val handle = chain.args.filterIsInstance<PhoneAccountHandle>().firstOrNull()
                                    if (handle?.id?.contains("CMC") == true) {
                                        handle
                                    } else {
                                        chain.proceed()
                                    }
                                }
                            }

                        // 4.4 注入 CMC_TYPE=2 到 ConnectionRequest 与 Bundle 中，引导通话路由至 IMS PS 域
                        serviceClass.declaredMethods
                            .filter { it.name == "onCreateOutgoingConnection" }
                            .forEach { m ->
                                xposedModule.hook(m).intercept { chain ->
                                    val handle = chain.args.firstOrNull { it is PhoneAccountHandle } as? PhoneAccountHandle
                                    val request = chain.args.firstOrNull { it != null && it.javaClass.name.endsWith("ConnectionRequest") }
                                    val reqHandle = request?.let {
                                        try { it.reflect.callAs<PhoneAccountHandle>("getAccountHandle") } catch (_: Throwable) { null }
                                    }
                                    if (handle?.id?.contains("CMC") == true || reqHandle?.id?.contains("CMC") == true) {
                                        val slot = cmcSlotOf(handle ?: reqHandle!!)
                                        val extras = request?.let {
                                            try { it.reflect.callAs<Bundle>("getExtras") } catch (_: Throwable) { null }
                                        }
                                        if (extras != null) {
                                            extras.putInt("com.samsung.telephony.extra.CMC_TYPE", 2)
                                            extras.putInt("com.samsung.telephony.extra.CMC_EXTERNAL_CALL_SLOT", slot)
                                            val oem = extras.getBundle("android.telephony.ims.extra.OEM_EXTRAS") ?: Bundle()
                                            oem.putInt("com.samsung.telephony.extra.CMC_TYPE", 2)
                                            oem.putInt("com.samsung.telephony.extra.CMC_EXTERNAL_CALL_SLOT", slot)
                                            extras.putBundle("android.telephony.ims.extra.OEM_EXTRAS", oem)
                                        }
                                    }
                                    chain.proceed()
                                }
                            }

                        serviceClass.declaredMethods
                            .filter { it.name == "placeOutgoingConnection" }
                            .forEach { m ->
                                xposedModule.hook(m).intercept { chain ->
                                    val bundle = chain.args.filterIsInstance<Bundle>().firstOrNull()
                                    val conn = chain.args.firstOrNull { it != null && it.javaClass.name.contains("TelephonyConnection") }
                                    val connHandle = conn?.let {
                                        try { it.reflect.callAs<PhoneAccountHandle>("getPhoneAccountHandle") } catch (_: Throwable) { null }
                                    }
                                    val isCmc = connHandle?.id?.contains("CMC") == true ||
                                                bundle?.containsKey("com.samsung.telephony.extra.CMC_TYPE") == true
                                    if (isCmc && bundle != null) {
                                        bundle.putInt("com.samsung.telephony.extra.CMC_TYPE", 2)
                                        connHandle?.let {
                                            bundle.putInt("com.samsung.telephony.extra.CMC_EXTERNAL_CALL_SLOT", cmcSlotOf(it))
                                        }
                                        val oem = bundle.getBundle("android.telephony.ims.extra.OEM_EXTRAS") ?: Bundle()
                                        oem.putInt("com.samsung.telephony.extra.CMC_TYPE", 2)
                                        connHandle?.let {
                                            oem.putInt("com.samsung.telephony.extra.CMC_EXTERNAL_CALL_SLOT", cmcSlotOf(it))
                                        }
                                        bundle.putBundle("android.telephony.ims.extra.OEM_EXTRAS", oem)
                                    }
                                    chain.proceed()
                                }
                            }
                    }
                } catch (t: Throwable) {
                    logError("setCallAndTextDeviceType: TelephonyConnectionService hooks failed", t)
                }

                // 4.5 强制 SemCallTrackerHelper.useMdecEnabled 返回 true
                try {
                    val helperClass = classLoader.findClassOrNull("com.android.internal.telephony.SemCallTrackerHelper")
                    helperClass?.declaredMethods
                        ?.filter { it.name == "useMdecEnabled" }
                        ?.forEach { xposedModule.hook(it).intercept { true } }
                } catch (t: Throwable) {
                    logError("setCallAndTextDeviceType: SemCallTrackerHelper.useMdecEnabled failed", t)
                }

                // 4.6 拦截 GsmCdmaPhone.dial 确保包含 CMC_TYPE=2，使拨号直接走 IMS PS 域
                try {
                    val phoneClass = classLoader.findClassOrNull("com.android.internal.telephony.GsmCdmaPhone")
                    phoneClass?.declaredMethods
                        ?.filter { it.name == "dial" }
                        ?.forEach { m ->
                            xposedModule.hook(m).intercept { chain ->
                                val dialArgs = chain.args.getOrNull(1)
                                val intentExtras = dialArgs?.let {
                                    try { it.reflect.getAs<Bundle>("intentExtras") } catch (_: Throwable) { null }
                                }
                                if (intentExtras != null) {
                                    val oem = intentExtras.getBundle("android.telephony.ims.extra.OEM_EXTRAS")
                                    if (intentExtras.containsKey("com.samsung.telephony.extra.CMC_TYPE") || oem?.containsKey("com.samsung.telephony.extra.CMC_TYPE") == true) {
                                        intentExtras.putInt("com.samsung.telephony.extra.CMC_TYPE", 2)
                                        val newOem = oem ?: Bundle()
                                        newOem.putInt("com.samsung.telephony.extra.CMC_TYPE", 2)
                                        intentExtras.putBundle("android.telephony.ims.extra.OEM_EXTRAS", newOem)
                                    }
                                }
                                chain.proceed()
                            }
                        }
                } catch (t: Throwable) {
                    logError("setCallAndTextDeviceType: GsmCdmaPhone.dial failed", t)
                }

                // 4.7 拦截 SamsungCmcRepositoryImpl.isCmcTypeSd 返回 true
                try {
                    val cmcRepoClass = classLoader.findClassOrNull("com.samsung.telephony.model.cmc.SamsungCmcRepositoryImpl")
                    cmcRepoClass?.declaredMethods
                        ?.filter { it.name == "isCmcTypeSd" }
                        ?.forEach { m ->
                            xposedModule.hook(m).intercept { chain ->
                                val arg = chain.args.firstOrNull()
                                if (arg is Bundle) {
                                    val oem = arg.getBundle("android.telephony.ims.extra.OEM_EXTRAS")
                                    if (arg.getInt("com.samsung.telephony.extra.CMC_TYPE") == 2 || oem?.getInt("com.samsung.telephony.extra.CMC_TYPE") == 2) {
                                        return@intercept true
                                    }
                                } else if (arg != null) {
                                    val connExtras = try { arg.reflect.callAs<Bundle>("getConnectionExtras") } catch (_: Throwable) { null }
                                    val oem = connExtras?.getBundle("android.telephony.ims.extra.OEM_EXTRAS")
                                    if (connExtras?.getInt("com.samsung.telephony.extra.CMC_TYPE") == 2 || oem?.getInt("com.samsung.telephony.extra.CMC_TYPE") == 2) {
                                        return@intercept true
                                    }
                                }
                                chain.proceed()
                            }
                        }
                } catch (t: Throwable) {
                    logError("setCallAndTextDeviceType: SamsungCmcRepositoryImpl.isCmcTypeSd failed", t)
                }
            }

            // 5. 在 IMS 服务 (com.sec.imsservice) 中放行副设备 (SD) CMC 呼叫建立
            if (packageName == Package.IMS_SERVICE) {
                try {
                    val volteNotifierClass = classLoader.findClassOrNull(
                        "com.sec.internal.ims.servicemodules.volte2.VolteNotifier"
                    )
                    volteNotifierClass?.declaredMethods
                        ?.filter { it.name == "getCmcCallEventListenerSize" }
                        ?.forEach { m ->
                            xposedModule.hook(m).intercept { chain ->
                                val size = (chain.proceed() as? Int) ?: 0
                                if (size <= 0) 1 else size
                            }
                        }
                } catch (t: Throwable) {
                    logError("setCallAndTextDeviceType: VolteNotifier hook failed", t)
                }
            }
        }
    }

    @Serializable
    private data class CallHookConfig(
        override val versionCode: Long,
        val geoCodedLocationField: String,
        val subTextField: String,
        val setSubTextMethod: String,
    ) : HookConfig

    context(xposedModule: XposedModule)
    private fun Context.getHookConfigFromDexKit(): CallHookConfig? {
        val exclusions = listOf(
            "android",
            "androidx",
            "appfunctions_aggregated_deps",
            "com",
            "dagger",
            "kotlin",
            "kotlinx"
        )

        fun geoCodedLocation(bridge: DexKitBridge): Field? {
            val baseCallLogClassData = bridge.findClass {
                excludePackages(exclusions)
                matcher {
                    modifiers = Modifier.PUBLIC or Modifier.FINAL
                    superClass = "java.lang.Object"
                    usingStrings("BaseCallLog(id=")
                }
            }.singleOrNull() ?: return null
            val baseCallLogClass = baseCallLogClassData.getInstance(classLoader)
            // 仅用于注入字段标记，不依赖宿主类的构造器签名。
            val instance = xposedModule.getInvoker(Any::class.java.getDeclaredConstructor())
                .newInstanceSpecial(baseCallLogClass)

            val tokenToField = mutableMapOf<String, Field>()

            baseCallLogClass.declaredFields.forEach { field ->
                if (field.type == String::class.java && !Modifier.isStatic(field.modifiers)) {
                    field.isAccessible = true
                    val token = "TOKEN_${field.name}"

                    // 将 token 注入到实例中
                    field.set(instance, token)
                    tokenToField[token] = field
                }
            }

            // 调用 toString() 方法
            // 目标代码： ... + ", geoCodedLocation=" + this.p + ...
            val result = instance.toString()

            // 分析结果
            val keyword = "geoCodedLocation="
            val index = result.indexOf(keyword)
            if (index != -1) {
                // 截取 geoCodedLocation= 之后的内容
                val after = result.substring(index + keyword.length)

                // 检查内容是以哪个 TOKEN 开头
                for ((key, value) in tokenToField) {
                    if (after.startsWith(key)) {
                        // 找到了 geoCodedLocation 对应字段
                        return value
                    }
                }
            }
            return null
        }

        fun subText(bridge: DexKitBridge): Field? {
            val callLogViewItemClassData = bridge.findClass {
                excludePackages(exclusions)
                matcher {
                    modifiers = Modifier.PUBLIC or Modifier.FINAL
                    superClass = "java.lang.Object"
                    usingStrings("CallLogViewItem {id=")
                }
            }.singleOrNull() ?: return null

            val toStingMethodData = callLogViewItemClassData.findMethod {
                matcher {
                    usingStrings("CallLogViewItem {id=")
                }
            }.singleOrNull() ?: return null

            val callLogGroupClassData = bridge.findClass {
                excludePackages(exclusions)
                matcher {
                    modifiers = Modifier.PUBLIC or Modifier.FINAL
                    superClass = "java.lang.Object"
                    usingStrings("CallLogGroup(isDateChanged=")
                }
            }.singleOrNull() ?: return null

            val callLogGroupClass = callLogGroupClassData.getInstance(classLoader)
            val callLogGroup = callLogGroupClass.reflect.new(true, true)

            val callLogViewItemClass = callLogViewItemClassData.getInstance(classLoader)
            val callLogViewItem = callLogViewItemClass.reflect.new(callLogGroup)

            val tokenToField = mutableMapOf<String, Field>()

            callLogViewItemClass.declaredFields.forEach { field ->
                if (field.type == String::class.java && !Modifier.isStatic(field.modifiers)) {
                    field.isAccessible = true
                    val token = "TOKEN_${field.name}"

                    // 将 token 注入到实例中
                    field.set(callLogViewItem, token)
                    tokenToField[token] = field
                }
            }

            val toStingMethodInstance = toStingMethodData.getMethodInstance(classLoader)

            val result = if (toStingMethodData.paramCount == 0) {
                toStingMethodInstance.invoke(callLogViewItem)
            } else {
                toStingMethodInstance.invoke(null, callLogViewItem)
            } as String

            // 分析结果
            val keyword = "subText="
            val index = result.indexOf(keyword)
            if (index != -1) {
                // 截取 geoCodedLocation= 之后的内容
                val after = result.substring(index + keyword.length)

                // 检查内容是以哪个 TOKEN 开头
                for ((key, value) in tokenToField) {
                    if (after.startsWith(key)) {
                        // 找到了 geoCodedLocation 对应字段
                        return value
                    }
                }
            }
            return null
        }

        fun setSubText(bridge: DexKitBridge, subText: Field): MethodData? {
            return bridge.findClass {
                excludePackages(exclusions)
                matcher {
                    modifiers = Modifier.PUBLIC or Modifier.FINAL
                    usingStrings("screencall;autopickupreply")
                }
            }.findMethod {
                matcher {
                    paramCount = 2
                    returnType = "void"
                    usingStrings("screencall;autopickupreply")
                    addUsingField {
                        name = subText.name
                        declaredClass(subText.declaringClass)
                    }
                }
            }.singleOrNull()
        }

        System.loadLibrary("dexkit")
        DexKitBridge.create(classLoader, true).use { bridge ->
            val geoCodedLocation = geoCodedLocation(bridge) ?: return null
            val subText = subText(bridge) ?: return null
            val setSubText = setSubText(bridge, subText) ?: return null
            return CallHookConfig(
                versionCode = longVersionCode,
                geoCodedLocationField = DexField(geoCodedLocation).serialize(),
                subTextField = DexField(subText).serialize(),
                setSubTextMethod = setSubText.toDexMethod().serialize(),
            )
        }
    }
}
