package com.steadyplayer.app

import android.content.Context
import android.net.Uri
import android.util.Log
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import java.io.File

/**
 * Remembers the play queue, current song, position, shuffle and repeat across app restarts.
 *
 * The queue (can be thousands of songs) goes to a small text file, written only when the queue
 * itself changes. The frequently changing bits (index, position, modes) go to SharedPreferences.
 */
object PlaybackStore {
    private const val TAG = "PlaybackStore"
    private const val FILE = "queue.tsv"
    private const val PREFS = "playback_state"
    private const val KEY_INDEX = "index"
    private const val KEY_POSITION = "position"
    private const val KEY_SHUFFLE = "shuffle"
    private const val KEY_REPEAT = "repeat"

    data class Entry(val uri: String, val title: String, val artist: String)

    data class Saved(
        val items: List<MediaItem>,
        val index: Int,
        val positionMs: Long,
        val shuffle: Boolean,
        val repeatMode: Int,
    )

    /** Snapshot on the main thread (player access), then write with [writeQueue] off the main thread. */
    fun snapshotQueue(player: Player): List<Entry> =
        (0 until player.mediaItemCount).map { i ->
            val item = player.getMediaItemAt(i)
            Entry(
                uri = item.localConfiguration?.uri?.toString() ?: item.mediaId,
                title = item.mediaMetadata.title?.toString() ?: "",
                artist = item.mediaMetadata.artist?.toString() ?: "",
            )
        }

    fun writeQueue(context: Context, entries: List<Entry>) {
        try {
            val tmp = File(context.filesDir, "$FILE.tmp")
            tmp.bufferedWriter().use { w ->
                for (e in entries) {
                    w.append(clean(e.uri)).append('\t')
                        .append(clean(e.title)).append('\t')
                        .append(clean(e.artist)).append('\n')
                }
            }
            tmp.renameTo(File(context.filesDir, FILE)) // atomic replace: never a half-written queue
        } catch (e: Exception) {
            Log.w(TAG, "queue save failed", e)
        }
    }

    fun saveState(context: Context, player: Player) {
        val edit = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            // Shuffle / repeat are user settings: keep them even when nothing is queued yet.
            .putBoolean(KEY_SHUFFLE, player.shuffleModeEnabled)
            .putInt(KEY_REPEAT, player.repeatMode)
        if (player.mediaItemCount > 0) {
            edit.putInt(KEY_INDEX, player.currentMediaItemIndex)
                .putLong(KEY_POSITION, player.currentPosition.coerceAtLeast(0))
        }
        edit.apply()
    }

    fun loadModes(context: Context): Pair<Boolean, Int> {
        val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return p.getBoolean(KEY_SHUFFLE, false) to p.getInt(KEY_REPEAT, Player.REPEAT_MODE_OFF)
    }

    fun load(context: Context): Saved? {
        val file = File(context.filesDir, FILE)
        if (!file.exists()) return null
        val items = try {
            file.readLines().mapNotNull { line ->
                val parts = line.split('\t')
                if (parts.isEmpty() || parts[0].isBlank()) null
                else toMediaItem(Entry(parts[0], parts.getOrElse(1) { "" }, parts.getOrElse(2) { "" }))
            }
        } catch (e: Exception) {
            Log.w(TAG, "queue load failed", e)
            return null
        }
        if (items.isEmpty()) return null
        val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return Saved(
            items = items,
            index = p.getInt(KEY_INDEX, 0).coerceIn(0, items.size - 1),
            positionMs = p.getLong(KEY_POSITION, 0L),
            shuffle = p.getBoolean(KEY_SHUFFLE, false),
            repeatMode = p.getInt(KEY_REPEAT, Player.REPEAT_MODE_OFF),
        )
    }

    /** Same shape as the UI builds: mediaId = Uri string, Uri also in requestMetadata. */
    fun toMediaItem(e: Entry): MediaItem {
        val uri = Uri.parse(e.uri)
        return MediaItem.Builder()
            .setMediaId(e.uri)
            .setUri(uri)
            .setRequestMetadata(MediaItem.RequestMetadata.Builder().setMediaUri(uri).build())
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setTitle(e.title.ifEmpty { null })
                    .setArtist(e.artist.ifEmpty { null })
                    .build()
            )
            .build()
    }

    private fun clean(s: String) = s.replace('\t', ' ').replace('\n', ' ').replace('\r', ' ')
}
