package com.nuvio.tv.ui.screens.settings

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.tv.material3.Border
import androidx.tv.material3.ClickableSurfaceDefaults
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Surface
import androidx.tv.material3.Text
import com.nuvio.tv.R
import com.nuvio.tv.core.profile.ProfileManager
import com.nuvio.tv.data.yamtrack.YamtrackAuthError
import com.nuvio.tv.data.yamtrack.YamtrackRepository
import com.nuvio.tv.ui.components.NuvioDialog
import com.nuvio.tv.ui.screens.collection.requestFocusWhenReady
import com.nuvio.tv.ui.theme.NuvioTheme
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

data class YamtrackSettingsUiState(
    val isConnected: Boolean = false,
    val isBusy: Boolean = false,
    val serverUrl: String? = null,
    val username: String? = null,
    val error: YamtrackAuthError? = null,
    val lastActivityTitle: String? = null,
    val lastActivityOk: Boolean = true,
    val lastActivityMessage: String? = null,
)

@HiltViewModel
class YamtrackSettingsViewModel @Inject constructor(
    private val repository: YamtrackRepository,
    profiles: ProfileManager,
) : ViewModel() {
    val uiState: StateFlow<YamtrackSettingsUiState> =
        combine(repository.authState, profiles.activeProfileId) { state, profileId ->
            val current = state.scope.profileId == profileId
            YamtrackSettingsUiState(
                isConnected = current && state.isAuthenticated,
                isBusy = current && state.isBusy,
                serverUrl = state.serverUrl ?: repository.lastServerUrl(),
                username = state.username,
                error = state.error.takeIf { current },
                lastActivityTitle = state.lastScrobble?.title,
                lastActivityOk = state.lastScrobble?.ok ?: true,
                lastActivityMessage = state.lastScrobble?.message,
            )
        }.stateIn(viewModelScope, SharingStarted.Eagerly, YamtrackSettingsUiState())

    fun connect(server: String, username: String, secret: String) {
        viewModelScope.launch { repository.connect(server, username, secret) }
    }

    fun clearError() = repository.clearError()

    fun disconnect() = repository.disconnect()
}

@Composable
internal fun yamtrackConnectionPresentation(state: YamtrackSettingsUiState): TrackingConnectionPresentation = when {
    state.isBusy && !state.isConnected -> TrackingConnectionPresentation(
        stringResource(R.string.tracking_connecting_provider, stringResource(R.string.yamtrack_name)),
        stringResource(R.string.tracking_status_connecting), NuvioTheme.colors.Info
    )
    state.isConnected -> TrackingConnectionPresentation(
        stringResource(
            R.string.yamtrack_connected_to,
            state.username ?: state.serverUrl?.substringAfter("://") ?: stringResource(R.string.yamtrack_name)
        ),
        stringResource(R.string.tracking_status_connected), NuvioTheme.colors.Success
    )
    else -> TrackingConnectionPresentation(
        stringResource(R.string.yamtrack_tracking_description),
        stringResource(R.string.tracking_status_disconnected), NuvioTheme.colors.TextSecondary
    )
}

@Composable
private fun yamtrackErrorMessage(error: YamtrackAuthError?): String? = when (error) {
    null -> null
    YamtrackAuthError.MISSING_FIELDS -> stringResource(R.string.yamtrack_error_missing)
    YamtrackAuthError.INVALID_ADDRESS -> stringResource(R.string.yamtrack_error_address)
    YamtrackAuthError.NOT_YAMTRACK -> stringResource(R.string.yamtrack_error_not_yamtrack)
    YamtrackAuthError.API_DISABLED -> stringResource(R.string.yamtrack_error_api_disabled)
    YamtrackAuthError.BLOCKED_BY_PROXY -> stringResource(R.string.yamtrack_error_proxy)
    YamtrackAuthError.INTEGRATIONS_BLOCKED -> stringResource(R.string.yamtrack_error_integrations)
    YamtrackAuthError.INVALID_CREDENTIALS -> stringResource(R.string.yamtrack_error_credentials)
    YamtrackAuthError.INVALID_TOKEN -> stringResource(R.string.yamtrack_error_token)
    YamtrackAuthError.RATE_LIMITED -> stringResource(R.string.yamtrack_error_rate_limited)
    YamtrackAuthError.REQUEST_FAILED -> stringResource(R.string.yamtrack_error_request)
    YamtrackAuthError.AUTHORIZATION_REVOKED -> stringResource(R.string.yamtrack_error_revoked)
}

/** Connect (server address plus API token or password) or show the connected account. */
@Composable
internal fun YamtrackAccountDialog(
    state: YamtrackSettingsUiState,
    onConnect: (server: String, username: String, secret: String) -> Unit,
    onDisconnect: () -> Unit,
    onDismiss: () -> Unit,
) {
    if (state.isConnected) {
        NuvioDialog(
            onDismiss = onDismiss,
            title = stringResource(R.string.yamtrack_name),
            subtitle = stringResource(
                R.string.yamtrack_connected_to,
                listOfNotNull(state.username, state.serverUrl?.substringAfter("://")).joinToString(" · ")
            ),
            width = 560.dp,
        ) {
            state.lastActivityTitle?.let { title ->
                Text(
                    text = if (state.lastActivityOk) {
                        stringResource(R.string.yamtrack_last_recorded, title)
                    } else {
                        stringResource(R.string.yamtrack_last_failed, title, state.lastActivityMessage.orEmpty())
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = NuvioTheme.colors.TextSecondary
                )
            }
            SettingsDialogActionRow {
                SettingsDialogActionButton(text = stringResource(R.string.action_cancel), onClick = onDismiss)
                SettingsDialogActionButton(text = stringResource(R.string.trakt_disconnect), onClick = onDisconnect, primary = true)
            }
        }
        return
    }

    var server by rememberSaveable { mutableStateOf(state.serverUrl?.substringAfter("://").orEmpty()) }
    var usePassword by rememberSaveable { mutableStateOf(false) }
    var username by rememberSaveable { mutableStateOf("") }
    var secret by remember { mutableStateOf("") }
    val firstField = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { firstField.requestFocus() } }

    NuvioDialog(
        onDismiss = onDismiss,
        title = stringResource(R.string.yamtrack_connect_title),
        subtitle = stringResource(R.string.yamtrack_connect_subtitle),
        width = 620.dp,
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(NuvioTheme.spacing.sm)) {
            YamtrackTextField(
                value = server,
                onValueChange = { server = it },
                placeholder = stringResource(R.string.yamtrack_server_placeholder),
                keyboardType = KeyboardType.Uri,
                focusRequester = firstField,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(NuvioTheme.spacing.sm)) {
                SettingsDialogActionButton(
                    text = stringResource(R.string.yamtrack_use_token),
                    onClick = { usePassword = false; secret = "" },
                    primary = !usePassword,
                )
                SettingsDialogActionButton(
                    text = stringResource(R.string.yamtrack_use_password),
                    onClick = { usePassword = true; secret = "" },
                    primary = usePassword,
                )
            }
            if (usePassword) {
                YamtrackTextField(
                    value = username,
                    onValueChange = { username = it },
                    placeholder = stringResource(R.string.yamtrack_username_placeholder),
                )
            }
            YamtrackTextField(
                value = secret,
                onValueChange = { secret = it },
                placeholder = stringResource(
                    if (usePassword) R.string.yamtrack_password_placeholder else R.string.yamtrack_token_placeholder
                ),
                keyboardType = if (usePassword) KeyboardType.Password else KeyboardType.Text,
                masked = usePassword,
            )
            yamtrackErrorMessage(state.error)?.let { message ->
                Text(text = message, style = MaterialTheme.typography.bodySmall, color = NuvioTheme.colors.Error)
            }
            SettingsDialogActionRow {
                SettingsDialogActionButton(text = stringResource(R.string.action_cancel), onClick = onDismiss)
                SettingsDialogActionButton(
                    text = stringResource(if (state.isBusy) R.string.tracking_status_connecting else R.string.yamtrack_connect),
                    onClick = { onConnect(server, if (usePassword) username else "", secret) },
                    primary = true,
                    enabled = !state.isBusy,
                )
            }
        }
    }
}

/** A text field for the TV remote: select it to type, Back or Done to leave it. */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun YamtrackTextField(
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
    keyboardType: KeyboardType = KeyboardType.Text,
    masked: Boolean = false,
    focusRequester: FocusRequester? = null,
) {
    var isEditing by remember { mutableStateOf(false) }
    val textFieldFocusRequester = remember { FocusRequester() }
    val surfaceFocusRequester = focusRequester ?: remember { FocusRequester() }
    val keyboardController = LocalSoftwareKeyboardController.current

    LaunchedEffect(isEditing) {
        if (isEditing) requestFocusWhenReady(textFieldFocusRequester)
    }
    BackHandler(enabled = isEditing) {
        isEditing = false
        keyboardController?.hide()
        runCatching { surfaceFocusRequester.requestFocus() }
    }

    Surface(
        onClick = { isEditing = true },
        modifier = Modifier.fillMaxWidth().focusRequester(surfaceFocusRequester),
        colors = ClickableSurfaceDefaults.colors(
            containerColor = NuvioTheme.colors.BackgroundElevated,
            focusedContainerColor = NuvioTheme.colors.BackgroundElevated
        ),
        border = ClickableSurfaceDefaults.border(
            border = Border(
                border = BorderStroke(NuvioTheme.spacing.hairline, NuvioTheme.colors.Border),
                shape = RoundedCornerShape(NuvioTheme.radii.md)
            ),
            focusedBorder = Border(
                border = NuvioTheme.focusRing.border(NuvioTheme.spacing.xxs),
                shape = RoundedCornerShape(NuvioTheme.radii.md)
            )
        ),
        shape = ClickableSurfaceDefaults.shape(RoundedCornerShape(NuvioTheme.radii.md)),
        scale = ClickableSurfaceDefaults.scale(focusedScale = 1f)
    ) {
        Box(modifier = Modifier.padding(NuvioTheme.spacing.md)) {
            BasicTextField(
                value = value,
                onValueChange = onValueChange,
                modifier = Modifier
                    .fillMaxWidth()
                    .focusProperties { canFocus = isEditing }
                    .focusRequester(textFieldFocusRequester)
                    .onFocusChanged {
                        if (!it.isFocused && isEditing) {
                            isEditing = false
                            keyboardController?.hide()
                        }
                    },
                singleLine = true,
                visualTransformation = if (masked) PasswordVisualTransformation() else VisualTransformation.None,
                keyboardOptions = KeyboardOptions(keyboardType = keyboardType, imeAction = ImeAction.Done, autoCorrectEnabled = false),
                keyboardActions = KeyboardActions(
                    onDone = {
                        isEditing = false
                        keyboardController?.hide()
                        runCatching { surfaceFocusRequester.requestFocus() }
                    }
                ),
                textStyle = MaterialTheme.typography.bodyMedium.copy(color = NuvioTheme.colors.TextPrimary),
                cursorBrush = SolidColor(if (isEditing) NuvioTheme.colors.Primary else Color.Transparent),
                decorationBox = { innerTextField ->
                    if (value.isEmpty()) {
                        Text(text = placeholder, style = MaterialTheme.typography.bodyMedium, color = NuvioTheme.colors.TextTertiary)
                    }
                    innerTextField()
                }
            )
        }
    }
}
