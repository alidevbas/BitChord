package com.music.bitchord.auth

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.music.bitchord.R
import com.music.bitchord.data.telegram.TelegramAuthState
import com.music.bitchord.data.telegram.TelegramAuthStore
import com.music.bitchord.ui.icons.SfIcons
import com.music.bitchord.ui.theme.stableStatusBarInsets

/**
 * Telegram sign-in, driven by [TelegramAuthStore].
 *
 * Steps follow the store's auth state, in order:
 * [TelegramAuthState.WaitingApiCredentials] (api_id + api_hash from
 * my.telegram.org) → [TelegramAuthState.WaitingPhone] → [TelegramAuthState.WaitingCode]
 * → [TelegramAuthState.WaitingPassword] (2FA password, only when the account
 * has one) → [TelegramAuthState.Ready], which calls [onSignedIn] so the host
 * can dismiss this screen.
 *
 * The credentials are handed straight to the store, which keeps them in
 * EncryptedPrefs; they are never written to a log and never leave this file
 * except through the store's own calls. The api_hash and the 2FA password are
 * shown obscured.
 *
 * [TelegramAuthStore] itself lives in `data/telegram/` (written by a parallel
 * worker) and is supplied by the host — this screen owns no TDLib lifecycle.
 * Kept in the same `auth` package and the same Scaffold + TopAppBar +
 * OutlinedTextField shape as [SpotifyCanvasAuthScreen], so the sign-in reads
 * as part of BitChord rather than a foreign form.
 *
 * NOTE: the strings here are literals on purpose — `strings.xml` is owned by
 * another worker in this phase; extract them there before release.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TelegramLoginScreen(
    authStore: TelegramAuthStore,
    /** Called once, when the store reaches [TelegramAuthState.Ready]. */
    onSignedIn: () -> Unit = {},
    onNavigateUp: () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val state by authStore.state.collectAsStateWithLifecycle()

    // The form shown for the step in progress. An Error keeps the form of the
    // step that failed, so the listener can fix the input and retry instead
    // of being dropped back to the start.
    var step by remember { mutableStateOf<TelegramAuthState>(TelegramAuthState.WaitingApiCredentials) }
    LaunchedEffect(state) {
        if (state !is TelegramAuthState.Error) step = state
    }
    // A submit is in flight until the store answers with a new state.
    var busy by remember { mutableStateOf(false) }
    LaunchedEffect(state) { busy = false }
    // Dismiss exactly once, on the transition into Ready.
    LaunchedEffect(state) {
        if (state is TelegramAuthState.Ready) onSignedIn()
    }

    val errorMessage = (state as? TelegramAuthState.Error)?.message

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Sign in with Telegram") },
                navigationIcon = {
                    IconButton(onClick = onNavigateUp) {
                        Icon(
                            SfIcons.ArrowBack,
                            contentDescription = stringResource(R.string.back),
                        )
                    }
                },
                // Kept clear of the status bar even while the player has it hidden.
                windowInsets = stableStatusBarInsets(),
            )
        },
        modifier = modifier,
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(16.dp)
                .verticalScroll(rememberScrollState()),
        ) {
            Text(
                text = "Telegram is where your music lives. Sign in with your " +
                    "Telegram account to play audio from your private channel.",
                style = MaterialTheme.typography.bodyLarge,
                modifier = Modifier.padding(bottom = 24.dp),
            )

            if (errorMessage != null) {
                Text(
                    text = errorMessage,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.padding(bottom = 16.dp),
                )
            }

            when (step) {
                is TelegramAuthState.Idle,
                is TelegramAuthState.WaitingApiCredentials -> ApiCredentialsStep(
                    busy = busy,
                    onSubmit = { apiId, apiHash ->
                        busy = true
                        authStore.setApiCredentials(apiId, apiHash)
                    },
                )
                is TelegramAuthState.WaitingPhone -> PhoneStep(
                    busy = busy,
                    onSubmit = { phone ->
                        busy = true
                        authStore.sendPhone(phone)
                    },
                )
                is TelegramAuthState.WaitingCode -> CodeStep(
                    busy = busy,
                    onSubmit = { code ->
                        busy = true
                        authStore.sendCode(code)
                    },
                )
                is TelegramAuthState.WaitingPassword -> PasswordStep(
                    busy = busy,
                    onSubmit = { password ->
                        busy = true
                        authStore.sendPassword(password)
                    },
                )
                is TelegramAuthState.Ready -> {
                    // onSignedIn fires from the LaunchedEffect above; this is
                    // only the frame before the host dismisses the screen.
                    Text(
                        text = "Signed in to Telegram.",
                        style = MaterialTheme.typography.bodyLarge,
                    )
                }
                is TelegramAuthState.Error -> Unit
            }
        }
    }
}

/** Step (a): the api_id + api_hash the listener created at my.telegram.org. */
@Composable
private fun ApiCredentialsStep(
    busy: Boolean,
    onSubmit: (apiId: Int, apiHash: String) -> Unit,
) {
    var apiId by remember { mutableStateOf("") }
    var apiHash by remember { mutableStateOf("") }
    var localError by remember { mutableStateOf<String?>(null) }

    Text(
        text = "First, your Telegram API credentials. Create them at " +
            "my.telegram.org — they identify this app to Telegram, and " +
            "they stay on this device.",
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(bottom = 16.dp),
    )
    OutlinedTextField(
        value = apiId,
        onValueChange = { apiId = it.filter { ch -> ch.isDigit() } },
        label = { Text("API ID") },
        modifier = Modifier.fillMaxWidth(),
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
        enabled = !busy,
    )
    Spacer(Modifier.height(12.dp))
    OutlinedTextField(
        value = apiHash,
        onValueChange = { apiHash = it.trim() },
        label = { Text("API hash") },
        modifier = Modifier.fillMaxWidth(),
        singleLine = true,
        visualTransformation = PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
        enabled = !busy,
    )
    if (localError != null) {
        Spacer(Modifier.height(12.dp))
        Text(
            text = localError!!,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.error,
        )
    }
    Spacer(Modifier.height(24.dp))
    SubmitButton(
        label = "Continue",
        busy = busy,
        enabled = apiId.isNotBlank() && apiHash.isNotBlank(),
        onClick = {
            val id = apiId.toIntOrNull()
            if (id == null) {
                localError = "Enter the numeric API ID from my.telegram.org."
            } else {
                localError = null
                onSubmit(id, apiHash)
            }
        },
    )
}

/** Step (b): the phone number of the Telegram account. */
@Composable
private fun PhoneStep(
    busy: Boolean,
    onSubmit: (phone: String) -> Unit,
) {
    var phone by remember { mutableStateOf("") }

    Text(
        text = "Enter the phone number of your Telegram account, with its " +
            "country code. Telegram will send you a login code.",
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(bottom = 16.dp),
    )
    OutlinedTextField(
        value = phone,
        onValueChange = { phone = it },
        label = { Text("Phone number") },
        placeholder = { Text("+964 …") },
        modifier = Modifier.fillMaxWidth(),
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Phone),
        enabled = !busy,
    )
    Spacer(Modifier.height(24.dp))
    SubmitButton(
        label = "Send code",
        busy = busy,
        enabled = phone.isNotBlank(),
        onClick = { onSubmit(phone.trim()) },
    )
}

/** Step (c): the login code Telegram sent (SMS or in-app). */
@Composable
private fun CodeStep(
    busy: Boolean,
    onSubmit: (code: String) -> Unit,
) {
    var code by remember { mutableStateOf("") }

    Text(
        text = "Enter the login code Telegram sent you.",
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(bottom = 16.dp),
    )
    OutlinedTextField(
        value = code,
        onValueChange = { code = it.filter { ch -> ch.isDigit() } },
        label = { Text("Login code") },
        modifier = Modifier.fillMaxWidth(),
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
        enabled = !busy,
    )
    Spacer(Modifier.height(24.dp))
    SubmitButton(
        label = "Verify code",
        busy = busy,
        enabled = code.isNotBlank(),
        onClick = { onSubmit(code.trim()) },
    )
}

/** Step (d): the account's two-step verification password, if it has one. */
@Composable
private fun PasswordStep(
    busy: Boolean,
    onSubmit: (password: String) -> Unit,
) {
    var password by remember { mutableStateOf("") }

    Text(
        text = "Your account has two-step verification. Enter its password " +
            "to finish signing in.",
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(bottom = 16.dp),
    )
    OutlinedTextField(
        value = password,
        onValueChange = { password = it },
        label = { Text("Two-step verification password") },
        modifier = Modifier.fillMaxWidth(),
        singleLine = true,
        visualTransformation = PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
        enabled = !busy,
    )
    Spacer(Modifier.height(24.dp))
    SubmitButton(
        label = "Sign in",
        busy = busy,
        enabled = password.isNotBlank(),
        onClick = { onSubmit(password) },
    )
}

/** Full-width submit button; a spinner replaces the label while waiting. */
@Composable
private fun SubmitButton(
    label: String,
    busy: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    Button(
        onClick = onClick,
        enabled = enabled && !busy,
        modifier = Modifier.fillMaxWidth(),
    ) {
        if (busy) {
            CircularProgressIndicator(
                modifier = Modifier.size(20.dp),
                strokeWidth = 2.dp,
            )
        } else {
            Text(label)
        }
    }
}
