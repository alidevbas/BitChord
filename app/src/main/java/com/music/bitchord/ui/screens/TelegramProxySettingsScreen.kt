package com.music.bitchord.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import com.music.bitchord.R
import com.music.bitchord.data.telegram.ProxyConfig
import com.music.bitchord.data.telegram.ProxyType
import com.music.bitchord.data.telegram.TelegramProxyStore
import com.music.bitchord.ui.components.PillSegmentedControl
import kotlinx.coroutines.launch

/**
 * The Telegram proxy: MTProto or SOCKS5, for networks where Telegram is
 * blocked.
 *
 * The proxy has to be in place before Telegram signs in — TDLib routes all
 * of its traffic through it, login included — which is what the footer says
 * in plain language. The fields are a draft of the stored config until Save
 * (or Test, which saves first) writes it; nothing is typed into the store on
 * every keystroke.
 *
 * The credentials are the user's own, entered here at runtime. The secret
 * and the SOCKS5 password are obscured in the field, and nothing on this
 * screen is ever logged.
 */
@Composable
fun TelegramProxySettingsScreen(
    contentPadding: PaddingValues,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var draft by remember { mutableStateOf(ProxyConfig()) }
    var portText by remember { mutableStateOf("443") }
    /** The last type the segments picked, so the switch can turn the proxy back on with it. */
    var lastType by remember { mutableStateOf(ProxyType.MTPROTO) }
    var secretVisible by remember { mutableStateOf(false) }
    var passwordVisible by remember { mutableStateOf(false) }
    var serverError by remember { mutableStateOf<String?>(null) }
    var portError by remember { mutableStateOf<String?>(null) }
    var secretError by remember { mutableStateOf<String?>(null) }
    var status by remember { mutableStateOf<ProxyStatus>(ProxyStatus.Idle) }
    var testing by remember { mutableStateOf(false) }

    // Resolved here, in composition, because the checks run from click
    // handlers — which run outside composition and cannot call stringResource.
    val invalidServerText = stringResource(R.string.telegram_proxy_invalid_server)
    val invalidPortText = stringResource(R.string.telegram_proxy_invalid_port)
    val invalidSecretText = stringResource(R.string.telegram_proxy_invalid_secret)

    LaunchedEffect(Unit) {
        TelegramProxyStore.init(context)
        TelegramProxyStore.load()?.let { stored ->
            draft = stored
            portText = stored.port.toString()
            lastType = stored.type
        }
    }

    /** The fields as they stand, or null when one of them is not usable yet. */
    fun validate(): ProxyConfig? {
        if (!draft.enabled) return draft
        serverError = if (draft.server.trim().isEmpty()) invalidServerText else null
        val port = portText.trim().toIntOrNull()
        portError = if (port == null || port !in 1..65535) invalidPortText else null
        secretError = if (draft.type == ProxyType.MTPROTO) {
            val secret = draft.secret.trim().replace("\\s".toRegex(), "")
            if (secret.isEmpty() || secret.length % 2 != 0 ||
                secret.any { it !in '0'..'9' && it !in 'a'..'f' && it !in 'A'..'F' }
            ) invalidSecretText else null
        } else {
            null
        }
        if (serverError != null || portError != null || secretError != null) return null
        return draft.copy(port = port ?: draft.port)
    }

    val typeOptions = listOf(
        stringResource(R.string.telegram_proxy_none),
        stringResource(R.string.telegram_proxy_mtproto),
        stringResource(R.string.telegram_proxy_socks5),
    )
    val selectedTypeIndex = if (!draft.enabled) 0 else when (draft.type) {
        ProxyType.MTPROTO -> 1
        ProxyType.SOCKS5 -> 2
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(contentPadding),
    ) {
        SettingsPageTitle(stringResource(R.string.telegram_proxy))

        SettingsGroup(
            header = stringResource(R.string.telegram_proxy_type),
            footer = stringResource(R.string.telegram_proxy_note),
        ) {
            Column(
                Modifier
                    .padding(horizontal = ROW_INSET)
                    .padding(top = 12.dp, bottom = 4.dp),
            ) {
                PillSegmentedControl(
                    options = typeOptions,
                    selectedIndex = selectedTypeIndex,
                    onSelect = { index ->
                        status = ProxyStatus.Idle
                        when (index) {
                            0 -> draft = draft.copy(enabled = false)
                            1 -> {
                                // A port left at the other kind's conventional
                                // default follows the switch rather than
                                // staying wrong for the new kind.
                                if (portText.trim() == "1080") portText = "443"
                                lastType = ProxyType.MTPROTO
                                draft = draft.copy(type = ProxyType.MTPROTO, enabled = true)
                            }
                            2 -> {
                                if (portText.trim() == "443") portText = "1080"
                                lastType = ProxyType.SOCKS5
                                draft = draft.copy(type = ProxyType.SOCKS5, enabled = true)
                            }
                        }
                    },
                )
            }
            RowDivider()
            SettingsSubRow(
                title = stringResource(R.string.telegram_proxy_use),
                checked = draft.enabled,
                onCheckedChange = { checked ->
                    status = ProxyStatus.Idle
                    draft = if (checked) {
                        draft.copy(type = lastType, enabled = true)
                    } else {
                        draft.copy(enabled = false)
                    }
                },
            )
            if (draft.enabled) {
                RowDivider()
                Column(Modifier.padding(ROW_INSET)) {
                    OutlinedTextField(
                        value = draft.server,
                        onValueChange = {
                            draft = draft.copy(server = it)
                            serverError = null
                            status = ProxyStatus.Idle
                        },
                        label = { Text(stringResource(R.string.telegram_proxy_server)) },
                        placeholder = { Text(stringResource(R.string.telegram_proxy_server_hint)) },
                        singleLine = true,
                        isError = serverError != null,
                        supportingText = serverError?.let { { Text(it) } },
                        keyboardOptions = KeyboardOptions(
                            keyboardType = KeyboardType.Uri,
                            capitalization = KeyboardCapitalization.None,
                            autoCorrect = false,
                        ),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Spacer(Modifier.height(12.dp))
                    OutlinedTextField(
                        value = portText,
                        onValueChange = {
                            portText = it.filter { char -> char.isDigit() }.take(5)
                            portError = null
                            status = ProxyStatus.Idle
                        },
                        label = { Text(stringResource(R.string.telegram_proxy_port)) },
                        singleLine = true,
                        isError = portError != null,
                        supportingText = portError?.let { { Text(it) } },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    if (draft.type == ProxyType.MTPROTO) {
                        Spacer(Modifier.height(12.dp))
                        OutlinedTextField(
                            value = draft.secret,
                            onValueChange = {
                                draft = draft.copy(secret = it)
                                secretError = null
                                status = ProxyStatus.Idle
                            },
                            label = { Text(stringResource(R.string.telegram_proxy_secret)) },
                            placeholder = { Text(stringResource(R.string.telegram_proxy_secret_hint)) },
                            singleLine = true,
                            isError = secretError != null,
                            supportingText = secretError?.let { { Text(it) } },
                            visualTransformation = if (secretVisible) {
                                VisualTransformation.None
                            } else {
                                PasswordVisualTransformation()
                            },
                            trailingIcon = {
                                IconButton(onClick = { secretVisible = !secretVisible }) {
                                    Icon(
                                        imageVector = if (secretVisible) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility,
                                        contentDescription = null,
                                    )
                                }
                            },
                            keyboardOptions = KeyboardOptions(
                                keyboardType = KeyboardType.Password,
                                capitalization = KeyboardCapitalization.None,
                                autoCorrect = false,
                            ),
                            modifier = Modifier.fillMaxWidth(),
                        )
                    } else {
                        Spacer(Modifier.height(12.dp))
                        OutlinedTextField(
                            value = draft.username,
                            onValueChange = {
                                draft = draft.copy(username = it)
                                status = ProxyStatus.Idle
                            },
                            label = { Text(stringResource(R.string.username)) },
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(
                                capitalization = KeyboardCapitalization.None,
                                autoCorrect = false,
                            ),
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Spacer(Modifier.height(12.dp))
                        OutlinedTextField(
                            value = draft.password,
                            onValueChange = {
                                draft = draft.copy(password = it)
                                status = ProxyStatus.Idle
                            },
                            label = { Text(stringResource(R.string.password)) },
                            singleLine = true,
                            visualTransformation = if (passwordVisible) {
                                VisualTransformation.None
                            } else {
                                PasswordVisualTransformation()
                            },
                            trailingIcon = {
                                IconButton(onClick = { passwordVisible = !passwordVisible }) {
                                    Icon(
                                        imageVector = if (passwordVisible) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility,
                                        contentDescription = null,
                                    )
                                }
                            },
                            keyboardOptions = KeyboardOptions(
                                keyboardType = KeyboardType.Password,
                                capitalization = KeyboardCapitalization.None,
                                autoCorrect = false,
                            ),
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            }
        }

        // What the last Save or Test came back with, in the group's own
        // footer style — a line under the card rather than a toast that
        // disappears before it is read.
        val statusText = when (val current = status) {
            ProxyStatus.Idle -> null
            ProxyStatus.Saved -> stringResource(R.string.telegram_proxy_saved)
            ProxyStatus.Reachable -> stringResource(R.string.telegram_proxy_reachable)
            is ProxyStatus.Unreachable ->
                stringResource(R.string.telegram_proxy_unreachable, current.server, current.port)
        }
        if (statusText != null) {
            Text(
                text = statusText,
                style = MaterialTheme.typography.bodyMedium,
                color = if (status is ProxyStatus.Unreachable) {
                    MaterialTheme.colorScheme.error
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
                modifier = Modifier.padding(
                    start = GROUP_INSET + 4.dp,
                    end = GROUP_INSET + 4.dp,
                    top = 12.dp,
                ),
            )
        }

        Row(
            modifier = Modifier.padding(horizontal = GROUP_INSET, vertical = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            OutlinedButton(
                onClick = {
                    val config = validate() ?: return@OutlinedButton
                    TelegramProxyStore.save(config)
                    draft = config
                    testing = true
                    status = ProxyStatus.Idle
                    scope.launch {
                        val ok = TelegramProxyStore.testReachability(config)
                        testing = false
                        status = if (ok) {
                            ProxyStatus.Reachable
                        } else {
                            ProxyStatus.Unreachable(config.server.trim(), config.port)
                        }
                    }
                },
                enabled = draft.enabled && !testing,
                modifier = Modifier.weight(1f),
            ) {
                Text(stringResource(if (testing) R.string.testing else R.string.test))
            }
            Button(
                onClick = {
                    val config = validate() ?: return@Button
                    TelegramProxyStore.save(config)
                    draft = config
                    status = ProxyStatus.Saved
                },
                modifier = Modifier.weight(1f),
            ) {
                Text(stringResource(R.string.save))
            }
        }
    }
}

/** What the last Save or Test on this screen came back with. */
private sealed interface ProxyStatus {
    data object Idle : ProxyStatus
    data object Saved : ProxyStatus
    data object Reachable : ProxyStatus
    data class Unreachable(val server: String, val port: Int) : ProxyStatus
}
