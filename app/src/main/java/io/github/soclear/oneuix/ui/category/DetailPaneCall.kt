package io.github.soclear.oneuix.ui.category

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.res.vectorResource
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.unit.dp
import io.github.soclear.oneuix.R
import io.github.soclear.oneuix.common.Package
import io.github.soclear.oneuix.common.PeerAddressValidator
import io.github.soclear.oneuix.common.Preference
import io.github.soclear.oneuix.ui.SettingViewModel
import io.github.soclear.oneuix.ui.component.ForceStopApp
import io.github.soclear.oneuix.ui.component.SelectItem
import io.github.soclear.oneuix.ui.component.SwitchItem

@Composable
fun DetailPaneCall(
    uiState: Preference.Call,
    onEvent: (CallEvent) -> Unit,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
    ) {
        ForceStopApp(Package.DIALER, Package.INCALLUI, Package.TELEPHONYUI, Package.MDEC_SERVICE)
        SwitchItem(
            icon = ImageVector.vectorResource(id = R.drawable.call_recording),
            title = stringResource(id = R.string.supportVoiceCallRecording_title),
            summary = stringResource(id = R.string.supportVoiceCallRecording_summary),
            checked = uiState.supportVoiceCallRecording,
            onCheckedChange = { onEvent(CallEvent.SupportVoiceCallRecording(it)) }
        )
        SwitchItem(
            icon = ImageVector.vectorResource(id = R.drawable.call_recording),
            title = stringResource(id = R.string.preferRecordingButton_title),
            checked = uiState.preferRecordingButton,
            onCheckedChange = { onEvent(CallEvent.PreferRecordingButton(it)) }
        )
        SwitchItem(
            icon = ImageVector.vectorResource(id = R.drawable.person_pin_circle),
            title = stringResource(id = R.string.showGeocodedLocationInRecentCall_title),
            checked = uiState.showGeocodedLocationInRecentCall,
            onCheckedChange = { onEvent(CallEvent.ShowGeocodedLocationInRecentCall(it)) }
        )
        SwitchItem(
            icon = ImageVector.vectorResource(id = R.drawable.call_log),
            title = stringResource(id = R.string.isOpStyleCHN_title),
            checked = uiState.isOpStyleCHN,
            onCheckedChange = { onEvent(CallEvent.IsOpStyleCHN(it)) }
        )
        SwitchItem(
            icon = ImageVector.vectorResource(id = R.drawable.wifi_link_speed),
            title = stringResource(id = R.string.bypassSameWifiRestriction_title),
            summary = stringResource(id = R.string.bypassSameWifiRestriction_summary),
            checked = uiState.bypassSameWifiRestriction,
            onCheckedChange = { onEvent(CallEvent.BypassSameWifiRestriction(it)) }
        )
        SwitchItem(
            icon = ImageVector.vectorResource(id = R.drawable.net_speed),
            title = stringResource(id = R.string.unlockCmcMobileNetwork_title),
            summary = stringResource(id = R.string.unlockCmcMobileNetwork_summary),
            checked = uiState.unlockCmcMobileNetwork,
            onCheckedChange = { onEvent(CallEvent.UnlockCmcMobileNetwork(it)) }
        )
        SwitchItem(
            icon = ImageVector.vectorResource(id = R.drawable.sim_card),
            title = stringResource(id = R.string.bypassChinaSimRestriction_title),
            summary = stringResource(id = R.string.bypassChinaSimRestriction_summary),
            checked = uiState.bypassChinaSimRestriction,
            onCheckedChange = { onEvent(CallEvent.BypassChinaSimRestriction(it)) }
        )
        SwitchItem(
            icon = ImageVector.vectorResource(id = R.drawable.globe),
            title = stringResource(id = R.string.useChinaCmcServer_title),
            summary = stringResource(id = R.string.useChinaCmcServer_summary),
            checked = uiState.useChinaCmcServer,
            onCheckedChange = { onEvent(CallEvent.UseChinaCmcServer(it)) }
        )
        SwitchItem(
            icon = ImageVector.vectorResource(id = R.drawable.notifications),
            title = stringResource(id = R.string.fixCmcPushToken_title),
            summary = stringResource(id = R.string.fixCmcPushToken_summary),
            checked = uiState.fixCmcPushToken,
            onCheckedChange = { onEvent(CallEvent.FixCmcPushToken(it)) }
        )
        SwitchItem(
            icon = ImageVector.vectorResource(id = R.drawable.globe),
            title = stringResource(id = R.string.enableVirtualLanP2p_title),
            summary = stringResource(id = R.string.enableVirtualLanP2p_summary),
            checked = uiState.enableVirtualLanP2p,
            onCheckedChange = { onEvent(CallEvent.EnableVirtualLanP2p(it)) }
        )
        AnimatedVisibility(visible = uiState.enableVirtualLanP2p) {
            Column(
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 24.dp, vertical = 8.dp)
                ) {
                    var text by rememberSaveable(uiState.virtualLanPeerIp) {
                        mutableStateOf(uiState.virtualLanPeerIp)
                    }
                    val trimmed = text.trim()
                    val isInvalidIp = trimmed.isNotEmpty() && PeerAddressValidator.validIpv4(trimmed) == null
                    OutlinedTextField(
                        value = text,
                        onValueChange = {
                            val sanitized = it.trim()
                            text = sanitized
                            onEvent(CallEvent.SetVirtualLanPeerIp(sanitized))
                        },
                        modifier = Modifier.fillMaxWidth(),
                        isError = isInvalidIp,
                        label = { Text(stringResource(id = R.string.virtualLanPeerIp_title)) },
                        placeholder = { Text(stringResource(id = R.string.virtualLanPeerIp_hint)) },
                        supportingText = {
                            Text(
                                stringResource(
                                    id = if (isInvalidIp) R.string.virtualLanPeerIp_invalid else R.string.virtualLanPeerIp_summary
                                )
                            )
                        },
                        singleLine = true
                    )
                }
                SwitchItem(
                    icon = ImageVector.vectorResource(id = R.drawable.phone_forwarded),
                    title = stringResource(id = R.string.relayCmcSipViaPd_title),
                    summary = stringResource(id = R.string.relayCmcSipViaPd_summary),
                    checked = uiState.relayCmcSipViaPd,
                    onCheckedChange = { onEvent(CallEvent.RelayCmcSipViaPd(it)) }
                )
            }
        }
        SelectItem(
            icon = ImageVector.vectorResource(id = R.drawable.phone_forwarded),
            title = stringResource(id = R.string.mdecDeviceType_title),
            summary = stringResource(id = R.string.mdecDeviceType_summary),
            entries = listOf(
                stringResource(id = R.string.mdecDeviceType_default),
                stringResource(id = R.string.mdecDeviceType_phone),
                stringResource(id = R.string.mdecDeviceType_tablet),
            ),
            selectedIndex = uiState.mdecDeviceType,
            onSelectedIndexChange = { onEvent(CallEvent.SetMdecDeviceType(it)) }
        )
        AnimatedVisibility(visible = uiState.mdecDeviceType == 2) {
            SwitchItem(
                icon = ImageVector.vectorResource(id = R.drawable.phone_forwarded),
                title = stringResource(id = R.string.askSimForNonDialpadCmcCalls_title),
                summary = stringResource(id = R.string.askSimForNonDialpadCmcCalls_summary),
                checked = uiState.askSimForNonDialpadCmcCalls,
                onCheckedChange = { onEvent(CallEvent.AskSimForNonDialpadCmcCalls(it)) }
            )
        }
    }
}


sealed interface CallEvent {
    @JvmInline
    value class SupportVoiceCallRecording(val value: Boolean) : CallEvent

    @JvmInline
    value class PreferRecordingButton(val value: Boolean) : CallEvent

    @JvmInline
    value class ShowGeocodedLocationInRecentCall(val value: Boolean) : CallEvent

    @JvmInline
    value class IsOpStyleCHN(val value: Boolean) : CallEvent

    @JvmInline
    value class BypassSameWifiRestriction(val value: Boolean) : CallEvent

    @JvmInline
    value class UnlockCmcMobileNetwork(val value: Boolean) : CallEvent

    @JvmInline
    value class BypassChinaSimRestriction(val value: Boolean) : CallEvent

    @JvmInline
    value class UseChinaCmcServer(val value: Boolean) : CallEvent

    @JvmInline
    value class FixCmcPushToken(val value: Boolean) : CallEvent

    @JvmInline
    value class EnableVirtualLanP2p(val value: Boolean) : CallEvent


    @JvmInline
    value class SetVirtualLanPeerIp(val value: String) : CallEvent

    @JvmInline
    value class RelayCmcSipViaPd(val value: Boolean) : CallEvent

    @JvmInline
    value class AskSimForNonDialpadCmcCalls(val value: Boolean) : CallEvent

    @JvmInline
    value class SetMdecDeviceType(val value: Int) : CallEvent
}

fun SettingViewModel.onCallEvent(event: CallEvent) {
    updateData {
        when (event) {
            is CallEvent.SupportVoiceCallRecording -> {
                it.copy(call = it.call.copy(supportVoiceCallRecording = event.value))
            }

            is CallEvent.PreferRecordingButton -> {
                it.copy(call = it.call.copy(preferRecordingButton = event.value))
            }

            is CallEvent.ShowGeocodedLocationInRecentCall -> {
                it.copy(call = it.call.copy(showGeocodedLocationInRecentCall = event.value))
            }

            is CallEvent.IsOpStyleCHN -> {
                it.copy(call = it.call.copy(isOpStyleCHN = event.value))
            }

            is CallEvent.BypassSameWifiRestriction -> {
                it.copy(call = it.call.copy(bypassSameWifiRestriction = event.value))
            }

            is CallEvent.UnlockCmcMobileNetwork -> {
                it.copy(call = it.call.copy(unlockCmcMobileNetwork = event.value))
            }

            is CallEvent.BypassChinaSimRestriction -> {
                it.copy(call = it.call.copy(bypassChinaSimRestriction = event.value))
            }

            is CallEvent.UseChinaCmcServer -> {
                it.copy(call = it.call.copy(useChinaCmcServer = event.value))
            }

            is CallEvent.FixCmcPushToken -> {
                it.copy(call = it.call.copy(fixCmcPushToken = event.value))
            }

            is CallEvent.EnableVirtualLanP2p -> {
                it.copy(call = it.call.copy(enableVirtualLanP2p = event.value))
            }


            is CallEvent.SetVirtualLanPeerIp -> {
                it.copy(call = it.call.copy(virtualLanPeerIp = event.value.trim()))
            }

            is CallEvent.RelayCmcSipViaPd -> {
                it.copy(call = it.call.copy(relayCmcSipViaPd = event.value))
            }

            is CallEvent.AskSimForNonDialpadCmcCalls -> {
                it.copy(call = it.call.copy(askSimForNonDialpadCmcCalls = event.value))
            }

            is CallEvent.SetMdecDeviceType -> {
                it.copy(call = it.call.copy(mdecDeviceType = event.value))
            }
        }
    }
}
