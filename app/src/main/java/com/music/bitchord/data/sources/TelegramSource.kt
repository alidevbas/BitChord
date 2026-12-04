package com.music.bitchord.data.sources

import com.music.bitchord.data.TrackLog
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.telegram.TelegramAuthStore
import com.music.bitchord.data.telegram.TelegramChannelIndex

private const val TAG = "BitChord"

/**
 * Telegram as a [MusicSource], modelled line-for-line on [JioSaavnSource]:
 * `search()` maps channel audio to [Song]s already tagged with this
 * source's id, and `stream()` turns one of those ids into something the
 * player can open.
 *
 * The track id inside the key is `tg:<chatId>:<messageId>:<fileId>` — it
 * carries no `::`, so [SourceRegistry.trackKey] round-trips it cleanly.
 * Streaming is a full download first (see [TelegramChannelIndex.downloadToFile]):
 * the returned `file://` URL flows through the exact path downloaded tracks
 * already use, so no new `DataSource` is needed for this phase.
 */
class TelegramSource(
    override val config: SourceConfig,
) : MusicSource, SourceRegistry.ConfigBacked {

    override val configId: String get() = config.id
    override val kind: SourceKind get() = SourceKind.TELEGRAM
    override val displayName: String get() = config.label.ifBlank { SourceKind.TELEGRAM.label }

    override suspend fun health(): SourceHealth =
        if (TelegramAuthStore.isReady) {
            SourceHealth.Ok()
        } else {
            SourceHealth.Unreachable("Sign in to Telegram to play from your channel")
        }

    override suspend fun search(
        query: String,
        limit: Int,
        waitForAll: Boolean,
        request: StreamRequest?,
        target: TrackMatcher.Target?,
    ): List<Song> {
        if (!TelegramAuthStore.isReady) return emptyList()
        TrackLog.d(TAG, "▶ Telegram searchAudio() query=\"$query\" limit=$limit")
        val tracks = TelegramChannelIndex.searchAudio(query, limit)
        TrackLog.d(TAG, "  ✓ Telegram returned ${tracks.size} tracks")
        return tracks.map { track ->
            Song(
                videoId = SourceRegistry.trackKey(
                    config.id,
                    "tg:${track.chatId}:${track.messageId}:${track.fileId}",
                ),
                title = track.title,
                artist = track.performer.ifBlank { "Unknown Artist" },
                albumName = track.chatTitle.ifBlank { null },
                thumbnailUrl = null,
                durationText = track.durationSec.takeIf { it > 0 }?.let { seconds ->
                    String.format("%d:%02d", seconds / 60, seconds % 60)
                },
                sourceQuality = if (isLossless(track.fileName)) "LOSSLESS" else "HIGH",
                isExplicit = false,
            )
        }
    }

    override suspend fun stream(trackId: String, request: StreamRequest): SourceStream? {
        TrackLog.d(TAG, "▶ Telegram stream() trackId=$trackId request=$request")
        val parts = trackId.removePrefix("tg:").split(":")
        if (parts.size != 3) {
            TrackLog.w(TAG, "  ✗ Telegram track id did not parse: $trackId")
            return null
        }
        val fileId = parts[2].toIntOrNull() ?: run {
            TrackLog.w(TAG, "  ✗ Telegram track id had no file id: $trackId")
            return null
        }
        val file = TelegramChannelIndex.downloadToFile(fileId)
        if (file == null) {
            TrackLog.w(TAG, "  ✗ Telegram download did not finish for fileId=$fileId")
            return null
        }
        TrackLog.d(TAG, "  ✓ Telegram serving ${file.absolutePath}")
        return SourceStream(
            url = "file://${file.absolutePath}",
            format = StreamFormat(codec = codecFor(file.name)),
            durationSec = TelegramChannelIndex.findByFileId(fileId)?.durationSec,
        )
    }

    private companion object {
        /** The containers TDLib hands back as the original file — see `StreamFormat.isLossless`. */
        private val LOSSLESS_EXTENSIONS = setOf("flac", "alac", "wav", "aiff", "ape", "wv", "dsf", "dff")

        private fun isLossless(fileName: String): Boolean =
            fileName.substringAfterLast('.', "").lowercase() in LOSSLESS_EXTENSIONS

        /** The codec the file really is, from its extension; ExoPlayer sniffs the container either way. */
        private fun codecFor(fileName: String): String =
            when (fileName.substringAfterLast('.', "").lowercase()) {
                "flac" -> "flac"
                "wav" -> "wav"
                "mp3" -> "mp3"
                "m4a", "aac" -> "mp4"
                "ogg", "opus" -> "opus"
                "alac" -> "alac"
                "aiff" -> "aiff"
                else -> fileName.substringAfterLast('.', "mp3").lowercase()
            }
    }
}
