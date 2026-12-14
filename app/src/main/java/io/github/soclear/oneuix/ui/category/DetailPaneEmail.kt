package io.github.soclear.oneuix.ui.category

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.res.vectorResource
import io.github.soclear.oneuix.R
import io.github.soclear.oneuix.common.Preference
import io.github.soclear.oneuix.ui.SettingViewModel
import io.github.soclear.oneuix.ui.component.SwitchItem

@Composable
fun DetailPaneEmail(
    uiState: Preference.Other,
    onEvent: (EmailEvent) -> Unit,
    modifier: Modifier = Modifier
) {
    PackagePane(modifier) {
        SwitchItem(
            icon = ImageVector.vectorResource(id = R.drawable.language_us),
            title = stringResource(id = R.string.spoofEmailGlobalRegion_title),
            summary = stringResource(id = R.string.spoofEmailGlobalRegion_summary),
            checked = uiState.spoofEmailGlobalRegion,
            onCheckedChange = { onEvent(EmailEvent.SpoofGlobalRegion(it)) }
        )
    }
}

sealed interface EmailEvent {
    @JvmInline
    value class SpoofGlobalRegion(val value: Boolean) : EmailEvent
}

fun SettingViewModel.onEmailEvent(event: EmailEvent) {
    updateData { preference ->
        when (event) {
            is EmailEvent.SpoofGlobalRegion -> preference.copy(
                other = preference.other.copy(
                    spoofEmailGlobalRegion = event.value
                )
            )
        }
    }
}
