package com.music.bitchord.data.telegram

import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.drinkless.tdlib.TdApi
import java.io.File

/**
 * One audio track in a Telegram channel, as the music source sees it.
 *
 * The [fileId] is the TDLib file to download; [messageId] is the track's
 * stable identity inside its channel. Title/performer are the uploader's
 * tags and are often empty or wrong — the source falls back to the file
 * name, and then to "Unknown Artist", rather than inventing metadata.
 */
data class TelegramTrack(
    val chatId: Long,
    val chatTitle: String,
    val messageId: Long,
    val fileId: Int,
    val title: String,
    val performer: String,
    val fileName: String,
    val mimeType: String,
    val durationSec: Int,
    val fileSize: Long,
)

/**
 * The channel catalogue: which of the listener's channels hold audio, and
 * the audio inside them.
 *
 * There is no channel picker yet (Phase 4): every channel the account can
 * read is searched, so a listener with one private music channel gets
 * exactly that channel with no configuration. A picker will narrow this
 * later; the search below already takes a channel id, so the narrowing is
 * a one-line change at the call site.
 *
 * Both listings are cached in memory for five minutes — search runs on every
 * keystroke, and re-paging a channel's history for each one would be a
 * network round trip per letter.
 */
object TelegramChannelIndex {

    private const val PAGE_SIZE = 100
    private const val MAX_PAGES_PER_CHAT = 5
    private const val CACHE_TTL_MS = 5 * 60 * 1000L

    private val mutex = Mutex()
    private var audioChatsCache: Pair<Long, List<TdApi.Chat>>? = null
    private val audioCache = mutableMapOf<Long, Pair<Long, List<TelegramTrack>>>()

    /**
     * Audio across the listener's channels whose title, performer or file
     * name contains [query] (case-insensitive); an empty query returns the
     * most recent tracks first. Empty when Telegram is not signed in.
     */
    suspend fun searchAudio(query: String, limit: Int): List<TelegramTrack> {
        if (!TelegramAuthStore.isReady) return emptyList()
        val needle = query.trim().lowercase()
        val all = mutableListOf<TelegramTrack>()
        for (chat in audioChats()) {
            val tracks = chatAudio(chat.id)
            val matched = if (needle.isEmpty()) {
                tracks
            } else {
                tracks.filter {
                    it.title.lowercase().contains(needle) ||
                        it.performer.lowercase().contains(needle) ||
                        it.fileName.lowercase().contains(needle)
                }
            }
            all += matched
        }
        return all.sortedByDescending { it.messageId }.take(limit)
    }

    /** The cached track for [fileId], if this index has seen it. */
    suspend fun findByFileId(fileId: Int): TelegramTrack? {
        val cached = mutex.withLock { audioCache.values.flatMap { it.second } }
        return cached.firstOrNull { it.fileId == fileId }
    }

    /**
     * The local file for [fileId], downloading it first when it is not
     * already on disk. Full download before play in this phase (no
     * progressive streaming yet — see the plan); null when the download
     * fails or does not finish within [timeoutMs].
     */
    suspend fun downloadToFile(fileId: Int, timeoutMs: Long = 10 * 60 * 1000L): File? {
        if (!TelegramAuthStore.isReady) return null
        val first = runCatching { TelegramAuthStore.send(TdApi.GetFile(fileId)) }.getOrNull()
            ?: return null
        completedFile(first)?.let { return it }
        runCatching {
            TelegramAuthStore.send(TdApi.DownloadFile(fileId, 32, 0, 0, false))
        }.getOrNull() ?: return null
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            delay(500)
            val current = runCatching { TelegramAuthStore.send(TdApi.GetFile(fileId)) }
                .getOrNull() ?: return null
            completedFile(current)?.let { return it }
        }
        return null
    }

    /** The file behind a completed download, or null while it is still coming down. */
    private fun completedFile(file: TdApi.File): File? {
        if (!file.local.isDownloadingCompleted || file.local.path.isBlank()) return null
        val local = File(file.local.path)
        return local.takeIf { it.exists() }
    }

    /** The listener's channels (broadcast supergroups), cached for five minutes. */
    private suspend fun audioChats(): List<TdApi.Chat> {
        val now = System.currentTimeMillis()
        mutex.withLock {
            val cached = audioChatsCache
            if (cached != null && now - cached.first < CACHE_TTL_MS) return cached.second
        }
        val ids = runCatching {
            TelegramAuthStore.send(TdApi.GetChats(TdApi.ChatListMain(), 100))
        }.getOrNull()?.chatIds ?: return emptyList()
        // mapNotNull's lambda is not a coroutine body, so a suspend send()
        // cannot run inside it — walk the ids with a plain loop instead.
        val fetched = mutableListOf<TdApi.Chat>()
        for (id in ids) {
            runCatching { TelegramAuthStore.send(TdApi.GetChat(id)) }.getOrNull()?.let { fetched += it }
        }
        val chats = fetched.filter { chat ->
            val type = chat.type
            type is TdApi.ChatTypeSupergroup && type.isChannel
        }
        mutex.withLock { audioChatsCache = now to chats }
        return chats
    }

    /** A channel's audio, newest first, cached for five minutes. */
    private suspend fun chatAudio(chatId: Long): List<TelegramTrack> {
        val now = System.currentTimeMillis()
        mutex.withLock {
            val cached = audioCache[chatId]
            if (cached != null && now - cached.first < CACHE_TTL_MS) return cached.second
        }
        val chatTitle = runCatching { TelegramAuthStore.send(TdApi.GetChat(chatId)) }
            .getOrNull()?.title.orEmpty()
        val tracks = mutableListOf<TelegramTrack>()
        val seen = mutableSetOf<Long>()
        var fromMessageId = 0L
        var pages = 0
        while (pages < MAX_PAGES_PER_CHAT) {
            // First page from the newest message; after that, a negative
            // offset walks older than the oldest message seen so far.
            val page = runCatching {
                TelegramAuthStore.send(
                    TdApi.GetChatHistory(
                        chatId,
                        fromMessageId,
                        if (fromMessageId == 0L) 0 else -PAGE_SIZE,
                        PAGE_SIZE,
                        false,
                    ),
                )
            }.getOrNull() ?: break
            if (page.messages.isEmpty()) break
            for (message in page.messages) {
                if (!seen.add(message.id)) continue
                val audio = (message.content as? TdApi.MessageAudio)?.audio ?: continue
                tracks += TelegramTrack(
                    chatId = chatId,
                    chatTitle = chatTitle,
                    messageId = message.id,
                    fileId = audio.audio.id,
                    title = audio.title.ifBlank { audio.fileName.substringBeforeLast('.') },
                    performer = audio.performer,
                    fileName = audio.fileName,
                    mimeType = audio.mimeType,
                    durationSec = audio.duration,
                    fileSize = audio.audio.size,
                )
            }
            fromMessageId = page.messages.minOf { it.id }
            pages++
            if (page.messages.size < PAGE_SIZE) break
        }
        val sorted = tracks.sortedByDescending { it.messageId }
        mutex.withLock { audioCache[chatId] = now to sorted }
        return sorted
    }
}
