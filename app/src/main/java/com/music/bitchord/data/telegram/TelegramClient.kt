package com.music.bitchord.data.telegram

import android.content.Context
import io.github.tdlibandroid.ktx.TdClient
import io.github.tdlibandroid.ktx.authStateFlow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharedFlow
import org.drinkless.tdlib.TdApi
import java.io.File

/**
 * The one TDLib client, over the `tdlib-android` prebuilt AAR
 * (`io.github.tdlib-android:core:0.1.3`, TDLib 1.8.71) and its `:ktx`
 * coroutines wrapper ([TdClient] with `suspend fun send()` and a
 * `SharedFlow<Update>`).
 *
 * One client per process, owned by [TelegramAuthStore]: the store creates it
 * once the api_id/api_hash are known and closes it on sign-out. Nothing else
 * constructs one — [TelegramChannelIndex] and [TelegramSource][com.music.bitchord.data.sources.TelegramSource]
 * reach TDLib through the store's `send()`.
 *
 * The saved proxy is applied here, right after the client starts and before
 * any authorization step: TDLib routes the login itself through it, which is
 * the whole point on a network where Telegram is blocked. The proxy lives in
 * TDLib's own database once added, so on a later start the stored entry is
 * re-enabled rather than added a second time.
 */
class TelegramClient(context: Context, apiId: Int, apiHash: String) {

    private val tdClient = TdClient(
        filesDir = File(context.filesDir, "tdlib").absolutePath,
        apiId = apiId,
        apiHash = apiHash,
    )

    /** Every update TDLib emits, including authorization-state changes. */
    val updates: SharedFlow<TdApi.Update> get() = tdClient.updates

    /** Background errors from the wrapper (init failures, update exceptions). */
    val errors: SharedFlow<Throwable> get() = tdClient.errors

    /** The authorization states, as a flow — the store's state machine. */
    fun authStates(): Flow<TdApi.AuthorizationState> = tdClient.authStateFlow()

    /**
     * Starts the native client, waits for `SetTdlibParameters` to be
     * accepted, then applies the saved proxy (if any) before the
     * authorization flow proceeds.
     */
    suspend fun start() {
        tdClient.init()
        tdClient.awaitInit()
        applySavedProxy()
    }

    /** One TDLib call, suspending until its answer arrives. Throws [io.github.tdlibandroid.ktx.TdException] on a TDLib error. */
    suspend fun <T : TdApi.Object> send(function: TdApi.Function<T>): T = tdClient.send(function)

    /** Sends `Close()` and releases the client. It cannot be reused after this. */
    fun close() = tdClient.close()

    private suspend fun applySavedProxy() {
        val saved = TelegramProxyStore.loadEnabled() ?: return
        val existing = runCatching { tdClient.send(TdApi.GetProxies()) }.getOrNull()
        val match = existing?.proxies?.firstOrNull { sameProxy(it.proxy, saved) }
        if (match != null) {
            if (!match.isEnabled) tdClient.send(TdApi.EnableProxy(match.id))
        } else {
            tdClient.send(TdApi.AddProxy(saved, true, "BitChord"))
        }
    }

    private fun sameProxy(a: TdApi.Proxy, b: TdApi.Proxy): Boolean {
        if (!a.server.equals(b.server, ignoreCase = true) || a.port != b.port) return false
        val aType = a.type
        val bType = b.type
        return when {
            aType is TdApi.ProxyTypeMtproto && bType is TdApi.ProxyTypeMtproto ->
                aType.secret == bType.secret
            aType is TdApi.ProxyTypeSocks5 && bType is TdApi.ProxyTypeSocks5 ->
                aType.username == bType.username && aType.password == bType.password
            else -> false
        }
    }
}
