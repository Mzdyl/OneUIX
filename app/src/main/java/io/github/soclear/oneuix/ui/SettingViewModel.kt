package io.github.soclear.oneuix.ui

import android.app.Application
import android.content.pm.PackageManager
import android.widget.Toast
import androidx.compose.ui.graphics.asImageBitmap
import androidx.core.graphics.drawable.toBitmap
import androidx.datastore.core.DataStore
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import io.github.soclear.oneuix.R
import io.github.soclear.oneuix.common.IgnoreUnknownKeysJson
import io.github.soclear.oneuix.common.Preference
import io.github.soclear.oneuix.common.decodePreference
import io.github.soclear.oneuix.ui.category.Category
import io.github.soclear.oneuix.ui.category.CategoryAppInfo
import io.github.soclear.oneuix.util.NfcController
import io.github.soclear.oneuix.util.NfcStateManager
import io.github.soclear.oneuix.util.createPlaceholderCategoryIcon
import io.github.soclear.oneuix.util.launchActivity
import io.github.soclear.oneuix.util.loadOneUiIcon
import io.github.soclear.oneuix.util.putSettings
import io.github.soclear.oneuix.util.setNavigationBarGestureHint
import java.io.InputStream
import java.io.OutputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.encodeToStream

class SettingViewModel(val application: Application) : ViewModel() {
    val categoryAppInfoList: StateFlow<List<CategoryAppInfo>> = flow {
        val packageManager = application.packageManager
        val fallbackIcon = application.createPlaceholderCategoryIcon()
        val categoryAppInfoList = Category.entries.filter { it != Category.Other }.map { category ->
            val applicationInfo = try {
                packageManager.getApplicationInfo(category.packageName, 0)
            } catch (_: PackageManager.NameNotFoundException) {
                null
            }
            val label = if (category == Category.NFC) application.getString(R.string.nfc_service)
                else applicationInfo?.loadLabel(packageManager)?.toString()
                ?: fallbackCategoryLabel(category)
            val icon = applicationInfo?.let { packageManager.loadOneUiIcon(it) }
                ?.toBitmap()?.asImageBitmap()
                ?: fallbackIcon
            (applicationInfo != null) to CategoryAppInfo(category, label, icon)
        }.partition { it.first }
            .let { (installed, missing) -> (installed + missing).map { it.second } }
        emit(categoryAppInfoList)
    }.flowOn(Dispatchers.IO).stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    private val dataStore: DataStore<Preference> = application.dataStore

    val preference = dataStore.data.stateIn(
        scope = viewModelScope, started = SharingStarted.Eagerly, initialValue = Preference()
    )

    fun updateData(nextPreference: (currentPreference: Preference) -> Preference) {
        viewModelScope.launch {
            dataStore.updateData {
                nextPreference(it)
            }
        }
    }

    val nfcStateManager = NfcStateManager(
        read = { dataStore.data.first().nfc },
        update = { transform ->
            dataStore.updateData { it.copy(nfc = transform(it.nfc)) }
        },
        applyCard = { NfcController.setUid(application, it.uid, it.sak, it.atqa) },
        resetCard = { NfcController.reset(application) }
    )

    private val navigationBarBusyState = MutableStateFlow(false)
    val navigationBarBusy = navigationBarBusyState.asStateFlow()

    private val notificationCategoryBusyState = MutableStateFlow(false)
    val notificationCategoryBusy = notificationCategoryBusyState.asStateFlow()

    fun changeShowNotificationCategory(show: Boolean) {
        if (notificationCategoryBusyState.value) return
        notificationCategoryBusyState.value = true
        viewModelScope.launch {
            try {
                // su 会阻塞到授权弹窗结束，必须离开主线程
                val written = withContext(Dispatchers.IO) {
                    putSettings(
                        "secure",
                        "show_notification_category_setting",
                        if (show) "1" else "0"
                    )
                }
                if (!written) {
                    Toast.makeText(application, R.string.operation_failed, Toast.LENGTH_LONG).show()
                    return@launch
                }
                dataStore.updateData {
                    it.copy(settings = it.settings.copy(showNotificationCategory = show))
                }
                // 只在打开时跳过去给用户看效果；关闭时跳过去没有意义
                if (show) {
                    withContext(Dispatchers.IO) {
                        launchActivity(
                            "com.android.settings",
                            ".Settings\$StatusBarNotificationActivity"
                        )
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Toast.makeText(application, R.string.operation_failed, Toast.LENGTH_LONG).show()
            } finally {
                notificationCategoryBusyState.value = false
            }
        }
    }

    fun changeNavigationBarGestureHint(hide: Boolean) {
        if (navigationBarBusyState.value) return
        navigationBarBusyState.value = true
        viewModelScope.launch {
            try {
                if (!setNavigationBarGestureHint(hide, application.cacheDir)) {
                    Toast.makeText(application, R.string.operation_failed, Toast.LENGTH_LONG).show()
                    return@launch
                }
                dataStore.updateData { it.copy(android = it.android.copy(hideNavigationBarGestureHint = hide)) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Toast.makeText(application, R.string.operation_failed, Toast.LENGTH_LONG).show()
            } finally {
                navigationBarBusyState.value = false
            }
        }
    }

    @OptIn(ExperimentalSerializationApi::class)
    suspend fun backupTo(output: OutputStream) = withContext(Dispatchers.IO) {
        IgnoreUnknownKeysJson.encodeToStream(
            Preference.serializer(),
            dataStore.data.first(),
            output
        )
    }

    suspend fun restoreFrom(input: InputStream) = withContext(Dispatchers.IO) {
        val restored = decodePreference(input.readBytes().decodeToString())
        dataStore.updateData { restored }
    }

    private fun fallbackCategoryLabel(category: Category): String = when (category) {
        Category.Notes -> application.getString(R.string.category_notes)
        Category.PhotoRetouching -> application.getString(R.string.category_photo_retouching)
        Category.MyFiles -> application.getString(R.string.category_my_files)
        Category.SketchBook -> application.getString(R.string.category_sketch_book)
        Category.SmartSuggestions -> application.getString(R.string.category_smart_suggestions)
        Category.QuickShare -> application.getString(R.string.category_quick_share)
        Category.Bixby -> application.getString(R.string.category_bixby)
        Category.WatchManager -> application.getString(R.string.category_watch_manager)
        Category.Health -> application.getString(R.string.category_health)
        Category.Email -> application.getString(R.string.category_email)
        Category.HealthMonitor -> application.getString(R.string.category_health_monitor)
        else -> category.name
    }
}
