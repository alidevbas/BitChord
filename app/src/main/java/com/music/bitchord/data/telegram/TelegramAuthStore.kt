package com.music.bitchord.data.telegram

import android.content.Context
import android.content.SharedPreferences
import com.music.bitchord.auth.EncryptedPrefs
import io.github.tdlibandroid.ktx.TdException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import org.drinkless.tdlib.TdApi
import java.io.File

/**
 * The Telegram account: its api_id/api_hash, its TDLib client and the
 * authorization state machine, modelled on [com.music.bitchord.auth.AuthStore].
 *
 * The api_id/api_hash are typed in by the listener at first launch (from
 * my.telegram.org) and live only in [EncryptedPrefs] — never in source, never
 * in a log. The TDLib session itself persists in TDLib's files dir
 * (`filesDir/tdlib`), so a signed-in listener stays signed in across
 * launches; sign-out wipes that dir along with the stored credentials.
 *
 * One deliberate limitation, inherited from the `:ktx` wrapper: its `init()`
 * sends `SetTdlibParameters` with an empty database encryption key, so the
 * TDLib database is not encrypted at rest. It lives in app-private storage,
 * which is the sandbox boundary that protects it; the api_id/api_hash above
 * are the part that gets the encrypted store.
 */
object TelegramAuthStore {

    private const val PREFS_NAME = "bitchord_telegram"
    private const val PREFS_PLAIN_NAME = "bitchord_telegram_plain"
    private const val KEY_API_ID = "api_id"
    private const val KEY_API_HASH = "api_hash"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _state = MutableStateFlow<TelegramAuthState>(TelegramAuthState.Idle)

    /** Where sign-in stands; the login screen and the onboarding collect this. */
    val state: StateFlow<TelegramAuthState> = _state.asStateFlow()

    private val _user = MutableStateFlow<TdApi.User?>(null)

    /** The signed-in account, once [TelegramAuthState.Ready]; null before that. */
    val user: StateFlow<TdApi.User?> = _user.asStateFlow()

    /** True once the account is signed in and TDLib is ready. */
    val isReady: Boolean get() = _state.value is TelegramAuthState.Ready

    @Volatile
    private var initialized = false

    private lateinit var appContext: Context
    private lateinit var prefs: SharedPreferences
    private var client: TelegramClient? = null
    private var startJob: Job? = null

    /**
     * Opens the store. Called once at startup, off the main thread next to
     * `SourceRegistry.init` — [EncryptedPrefs.open] is the slow part. When
     * credentials are already stored, the client starts here so a signed-in
     * listener is restored without opening the login screen.
     */
    @Synchronized
    fun init(context: Context) {
        if (initialized) return
        initialized = true
        appContext = context.applicationContext
        prefs = EncryptedPrefs.open(appContext, PREFS_NAME, PREFS_PLAIN_NAME)
        val apiId = prefs.getInt(KEY_API_ID, 0)
        val apiHash = prefs.getString(KEY_API_HASH, null).orEmpty()
        if (apiId != 0 && apiHash.isNotBlank()) {
            startClient(apiId, apiHash)
        } else {
            _state.value = TelegramAuthState.WaitingApiCredentials
        }
    }

    /**
     * Stores the api_id/api_hash the listener typed in and (re)starts the
     * client with them. Called from the login screen's first step.
     */
    fun setApiCredentials(apiId: Int, apiHash: String) {
        prefs.edit().putInt(KEY_API_ID, apiId).putString(KEY_API_HASH, apiHash).apply()
        startClient(apiId, apiHash)
    }

    /** Sends the phone number; TDLib answers by moving to [TelegramAuthState.WaitingCode]. */
    fun sendPhone(phone: String) {
        scope.launch {
            runCatching {
                send(
                    TdApi.SetAuthenticationPhoneNumber(
                        phone,
                        TdApi.PhoneNumberAuthenticationSettings(
                            false, false, false, false, false, null, null,
                        ),
                    ),
                )
            }.onFailure { _state.value = TelegramAuthState.Error(friendly(it)) }
        }
    }

    /** Sends the login code Telegram sent (SMS or in-app). */
    fun sendCode(code: String) {
        scope.launch {
            runCatching { send(TdApi.CheckAuthenticationCode(code)) }
                .onFailure { _state.value = TelegramAuthState.Error(friendly(it)) }
        }
    }

    /** Sends the two-step verification password. */
    fun sendPassword(password: String) {
        scope.launch {
            runCatching { send(TdApi.CheckAuthenticationPassword(password)) }
                .onFailure { _state.value = TelegramAuthState.Error(friendly(it)) }
        }
    }

    /**
     * Signs out: `LogOut`, close the client, wipe TDLib's files dir (session
     * and downloads with it) and forget the stored credentials.
     */
    fun signOut() {
        scope.launch {
            startJob?.cancel()
            runCatching { client?.send(TdApi.LogOut()) }
            runCatching { client?.close() }
            client = null
            runCatching { File(appContext.filesDir, "tdlib").deleteRecursively() }
            prefs.edit().clear().apply()
            _user.value = null
            _state.value = TelegramAuthState.Idle
        }
    }

    /**
     * One TDLib call, for [TelegramChannelIndex] and the sources. Throws
     * [IllegalStateException] when there is no client (never signed in) and
     * [TdException] when TDLib answers with an error.
     */
    suspend fun <T : TdApi.Object> send(function: TdApi.Function<T>): T {
        val current = client ?: throw IllegalStateException("Telegram is not signed in")
        return current.send(function)
    }

    private fun startClient(apiId: Int, apiHash: String) {
        startJob?.cancel()
        startJob = scope.launch {
            try {
                runCatching { client?.close() }
                val started = TelegramClient(appContext, apiId, apiHash)
                client = started
                started.start()
                collectAuthStates(started)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.value = TelegramAuthState.Error(friendly(e))
            }
        }
    }

    /**
     * Drives the state machine off the client's authorization states, until
     * it reaches Ready (then the account is fetched) or the client closes.
     * Runs inside [startJob], so starting a new client cancels the old
     * collector with it.
     */
    private suspend fun collectAuthStates(started: TelegramClient) {
        val terminal = started.authStates()
            .onEach { authorizationState ->
                when (authorizationState) {
                    is TdApi.AuthorizationStateWaitTdlibParameters -> Unit
                    is TdApi.AuthorizationStateWaitEncryptionKey -> {
                        // The wrapper starts TDLib with an empty database
                        // encryption key, so the stored one is empty too.
                        started.send(TdApi.SetDatabaseEncryptionKey(ByteArray(0)))
                    }
                    is TdApi.AuthorizationStateWaitPhoneNumber ->
                        _state.value = TelegramAuthState.WaitingPhone
                    is TdApi.AuthorizationStateWaitCode ->
                        _state.value = TelegramAuthState.WaitingCode
                    is TdApi.AuthorizationStateWaitPassword ->
                        _state.value = TelegramAuthState.WaitingPassword
                    is TdApi.AuthorizationStateWaitOtherDeviceConfirmation ->
                        _state.value = TelegramAuthState.Error(
                            "Sign-in needs confirmation on another device. " +
                                "Use the phone-number flow instead.",
                        )
                    is TdApi.AuthorizationStateReady -> Unit
                    is TdApi.AuthorizationStateLoggingOut,
                    is TdApi.AuthorizationStateClosing,
                    is TdApi.AuthorizationStateClosed -> Unit
                }
            }
            .first {
                it is TdApi.AuthorizationStateReady ||
                    it is TdApi.AuthorizationStateLoggingOut ||
                    it is TdApi.AuthorizationStateClosing ||
                    it is TdApi.AuthorizationStateClosed
            }
        if (terminal is TdApi.AuthorizationStateReady) {
            _user.value = runCatching { started.send(TdApi.GetMe()) }.getOrNull()
            _state.value = TelegramAuthState.Ready
        } else {
            _state.value = TelegramAuthState.Idle
        }
    }

    /** TDLib's message, without anything that could carry a credential. */
    private fun friendly(e: Throwable): String =
        (e as? TdException)?.message?.takeIf { it.isNotBlank() }
            ?: e.message?.takeIf { it.isNotBlank() }
            ?: "Something went wrong signing in to Telegram"
}
