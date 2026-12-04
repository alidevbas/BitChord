package com.music.bitchord.data.telegram

import android.content.Context
import android.content.SharedPreferences
import com.music.bitchord.auth.EncryptedPrefs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.drinkless.tdlib.TdApi
import java.net.InetSocketAddress
import java.net.Socket

/**
 * The proxy TDLib routes all Telegram traffic through — including the
 * authorization flow itself, so it has to be set before login starts.
 *
 * Telegram is blocked on some networks (Iraq included), where the app cannot
 * reach Telegram at all without one. The config is a single proxy: TDLib has
 * one enabled proxy at a time, and one saved config is what the settings
 * screen edits.
 *
 * The credentials are typed in by the user at runtime and live only in the
 * encrypted store — never in source, never in a backup, never in a log.
 */
enum class ProxyType {
    MTPROTO,
    SOCKS5,
}

/**
 * One saved proxy.
 *
 * Only the fields the [type] needs are read: [secret] for [ProxyType.MTPROTO],
 * [username]/[password] for [ProxyType.SOCKS5] (both may be empty — an open
 * SOCKS5 proxy needs neither). [enabled] = false is how "no proxy" is stored:
 * the fields are kept, so turning the proxy back on is one tap rather than
 * retyping the address.
 */
@Serializable
data class ProxyConfig(
    val type: ProxyType = ProxyType.MTPROTO,
    val server: String = "",
    val port: Int = 443,
    val secret: String = "",
    val username: String = "",
    val password: String = "",
    val enabled: Boolean = false,
) {
    /** Whether there is anything here TDLib could be handed at all. */
    val isComplete: Boolean
        get() = server.trim().isNotEmpty() && port in 1..65535 &&
            (type != ProxyType.MTPROTO || secret.trim().isNotEmpty())

    /**
     * This config as the TDLib object the client hands to `AddProxy` — or
     * null when the proxy is off or incomplete.
     *
     * The constructor shapes are the real ones from the shipped TDLib
     * bindings (`io.github.tdlib-android:core:0.1.3`, verified against the
     * AAR): there is no `TdApi.ProxyMtproto` / `TdApi.ProxySocks5` class.
     * A proxy is a [TdApi.Proxy] carrying a [TdApi.ProxyType] —
     * `Proxy(server, port, ProxyTypeMtproto(secret))` and
     * `Proxy(server, port, ProxyTypeSocks5(username, password))`.
     */
    fun toTdApiProxy(): TdApi.Proxy? {
        if (!enabled || !isComplete) return null
        val host = server.trim()
        val proxyType = when (type) {
            ProxyType.MTPROTO -> TdApi.ProxyTypeMtproto(secret.trim().replace("\\s".toRegex(), ""))
            ProxyType.SOCKS5 -> TdApi.ProxyTypeSocks5(username, password)
        }
        return TdApi.Proxy(host, port, proxyType)
    }
}

/**
 * The saved proxy config, in the same encrypted store as the other
 * credentials — [EncryptedPrefs] with AES256-GCM, falling back the way
 * [com.music.bitchord.auth.AuthStore] does. Nothing here is ever logged.
 *
 * Call [init] once at startup (next to `SourceRegistry.init`) and the store
 * answers after that; until then [load] and [loadEnabled] return null rather
 * than crashing, so a missed init fails closed to "no proxy".
 */
object TelegramProxyStore {

    private const val PREFS_NAME = "bitchord_telegram_proxy"
    private const val PREFS_PLAIN_NAME = "bitchord_telegram_proxy_plain"
    private const val KEY_CONFIG = "proxy_config"

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    @Volatile
    private var prefs: SharedPreferences? = null

    @Synchronized
    fun init(context: Context) {
        if (prefs == null) {
            prefs = EncryptedPrefs.open(context.applicationContext, PREFS_NAME, PREFS_PLAIN_NAME)
        }
    }

    /** The saved config, or null when nothing has been saved yet. */
    fun load(): ProxyConfig? {
        val raw = prefs?.getString(KEY_CONFIG, null) ?: return null
        return runCatching { json.decodeFromString<ProxyConfig>(raw) }.getOrNull()
    }

    /**
     * Every saved config, for the settings UI. One proxy is supported, so
     * this is a list of zero or one — kept a list so the screen reads it the
     * way it reads any other saved set.
     */
    fun loadAll(): List<ProxyConfig> = listOfNotNull(load())

    /** Persists [config], replacing whatever was saved. */
    fun save(config: ProxyConfig) {
        prefs?.edit()?.putString(KEY_CONFIG, json.encodeToString(config))?.apply()
    }

    /** Forgets the saved proxy entirely. */
    fun clear() {
        prefs?.edit()?.remove(KEY_CONFIG)?.apply()
    }

    /**
     * The currently enabled proxy as a TDLib [TdApi.Proxy], or null when no
     * proxy is configured or enabled.
     *
     * The Telegram client calls this before authorization starts and hands
     * the result to TDLib (`AddProxy(proxy, enable = true)`), so all traffic
     * — login included — goes through it. A null here means "connect direct".
     */
    fun loadEnabled(): TdApi.Proxy? = load()?.toTdApiProxy()

    /**
     * Whether `server:port` answers a TCP connect, within [timeoutMs].
     *
     * A reachability probe only — no bytes are written, so no credential is
     * ever sent. It proves the proxy host is up and reachable from this
     * network, not that TDLib can authenticate through it; that check is
     * `TdApi.TestProxy`, which needs a live TDLib client and belongs to the
     * client, not the store.
     */
    suspend fun testReachability(config: ProxyConfig, timeoutMs: Int = 5_000): Boolean {
        val host = config.server.trim()
        if (host.isEmpty() || config.port !in 1..65535) return false
        return withContext(Dispatchers.IO) {
            runCatching {
                Socket().use { socket ->
                    socket.connect(InetSocketAddress(host, config.port), timeoutMs)
                    socket.isConnected
                }
            }.getOrDefault(false)
        }
    }
}
