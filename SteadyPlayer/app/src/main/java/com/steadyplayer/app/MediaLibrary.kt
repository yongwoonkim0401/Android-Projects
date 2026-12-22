package com.steadyplayer.app

import android.content.ContentUris
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import java.text.Collator
import java.util.Locale

data class MediaEntry(
    val id: Long,
    val uri: Uri,
    val title: String,
    val subtitle: String,
    val durationMs: Long,
    /** Folder path relative to storage root, e.g. "Music/Album" ("" = storage root). */
    val folder: String = "",
    /** File name, used to order songs inside a folder (keeps "01 ...", "02 ..." in track order). */
    val fileName: String = title,
)

data class MediaFolder(
    val key: String,
    val name: String,
    val path: String,
    val count: Int,
    val totalDurationMs: Long,
)

object MediaLibrary {

    /** Pseudo-folder key for "every file". Can't collide with a real path. */
    const val ALL_KEY = "\u0000all"

    private val modernPaths = Build.VERSION.SDK_INT >= 29

    /** Locale-aware ordering (한글/English/case). New instance per use: Collator isn't thread-safe. */
    private val collator: Collator
        get() = Collator.getInstance(Locale.getDefault()).apply { strength = Collator.SECONDARY }

    fun loadAudio(context: Context): List<MediaEntry> {
        val collection = MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
        val projection = arrayOf(
            MediaStore.Audio.Media._ID,
            MediaStore.Audio.Media.TITLE,
            MediaStore.Audio.Media.ARTIST,
            MediaStore.Audio.Media.ALBUM,
            MediaStore.Audio.Media.DURATION,
            MediaStore.Audio.Media.DISPLAY_NAME,
        ) + folderColumns()
        val out = ArrayList<MediaEntry>()
        // No "COLLATE LOCALIZED" in the sort order: Android 11+ MediaStore rejects it
        // ("Invalid token LOCALIZED"). Sort here with a locale-aware Collator instead.
        context.contentResolver.query(
            collection, projection,
            "${MediaStore.Audio.Media.IS_MUSIC} != 0", null, null,
        )?.use { c ->
            val idCol = c.getColumnIndexOrThrow(MediaStore.Audio.Media._ID)
            val titleCol = c.getColumnIndexOrThrow(MediaStore.Audio.Media.TITLE)
            val artistCol = c.getColumnIndexOrThrow(MediaStore.Audio.Media.ARTIST)
            val albumCol = c.getColumnIndexOrThrow(MediaStore.Audio.Media.ALBUM)
            val durCol = c.getColumnIndexOrThrow(MediaStore.Audio.Media.DURATION)
            val nameCol = c.getColumnIndexOrThrow(MediaStore.Audio.Media.DISPLAY_NAME)
            val folderOf = folderReader(c)
            while (c.moveToNext()) {
                val id = c.getLong(idCol)
                val artist = c.getString(artistCol)?.takeUnless { it == MediaStore.UNKNOWN_STRING } ?: ""
                val album = c.getString(albumCol)?.takeUnless { it == MediaStore.UNKNOWN_STRING } ?: ""
                val title = c.getString(titleCol) ?: "?"
                out += MediaEntry(
                    id = id,
                    uri = ContentUris.withAppendedId(collection, id),
                    title = title,
                    subtitle = listOf(artist, album).filter { it.isNotBlank() }.joinToString(" · "),
                    durationMs = c.getLong(durCol),
                    folder = folderOf(),
                    fileName = c.getString(nameCol) ?: title,
                )
            }
        }
        return out.sortedWith(compareBy(collator) { it.title })
    }

    fun loadVideo(context: Context): List<MediaEntry> {
        val collection = MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        val projection = arrayOf(
            MediaStore.Video.Media._ID,
            MediaStore.Video.Media.DISPLAY_NAME,
            MediaStore.Video.Media.DURATION,
            MediaStore.Video.Media.SIZE,
            MediaStore.Video.Media.WIDTH,
            MediaStore.Video.Media.HEIGHT,
        ) + folderColumns()
        val out = ArrayList<MediaEntry>()
        context.contentResolver.query(
            collection, projection, null, null,
            "${MediaStore.Video.Media.DATE_ADDED} DESC",
        )?.use { c ->
            val idCol = c.getColumnIndexOrThrow(MediaStore.Video.Media._ID)
            val nameCol = c.getColumnIndexOrThrow(MediaStore.Video.Media.DISPLAY_NAME)
            val durCol = c.getColumnIndexOrThrow(MediaStore.Video.Media.DURATION)
            val sizeCol = c.getColumnIndexOrThrow(MediaStore.Video.Media.SIZE)
            val wCol = c.getColumnIndexOrThrow(MediaStore.Video.Media.WIDTH)
            val hCol = c.getColumnIndexOrThrow(MediaStore.Video.Media.HEIGHT)
            val folderOf = folderReader(c)
            while (c.moveToNext()) {
                val id = c.getLong(idCol)
                val sizeMb = c.getLong(sizeCol) / (1024.0 * 1024.0)
                val w = c.getInt(wCol)
                val h = c.getInt(hCol)
                val res = if (w > 0 && h > 0) "${w}×${h} · " else ""
                val name = c.getString(nameCol) ?: "?"
                out += MediaEntry(
                    id = id,
                    uri = ContentUris.withAppendedId(collection, id),
                    title = name,
                    subtitle = res + String.format("%.1f MB", sizeMb),
                    durationMs = c.getLong(durCol),
                    folder = folderOf(),
                    fileName = name,
                )
            }
        }
        return out
    }

    // ---------------------------------------------------------------- folders

    @Suppress("DEPRECATION")
    private fun folderColumns(): Array<String> =
        if (modernPaths) {
            arrayOf(MediaStore.MediaColumns.RELATIVE_PATH, MediaStore.MediaColumns.VOLUME_NAME)
        } else {
            arrayOf(MediaStore.MediaColumns.DATA)
        }

    /** Returns a function that reads the current row's folder path. */
    @Suppress("DEPRECATION")
    private fun folderReader(c: Cursor): () -> String =
        if (modernPaths) {
            val relCol = c.getColumnIndexOrThrow(MediaStore.MediaColumns.RELATIVE_PATH)
            val volCol = c.getColumnIndexOrThrow(MediaStore.MediaColumns.VOLUME_NAME)
            fun(): String {
                val rel = (c.getString(relCol) ?: "").trim('/')
                val vol = c.getString(volCol)
                // Files on an SD card get the volume name in front so they don't merge with internal storage.
                return if (vol == null || vol == MediaStore.VOLUME_EXTERNAL_PRIMARY) rel else "[$vol] $rel".trimEnd()
            }
        } else {
            val dataCol = c.getColumnIndexOrThrow(MediaStore.MediaColumns.DATA)
            fun(): String {
                val path = c.getString(dataCol) ?: return ""
                return path.substringBeforeLast('/', "")
                    .removePrefix("/storage/emulated/0")
                    .trim('/')
            }
        }

    /** Groups entries by folder, sorted by path. */
    fun folders(entries: List<MediaEntry>): List<MediaFolder> =
        entries.groupBy { it.folder }
            .map { (path, list) ->
                MediaFolder(
                    key = path,
                    name = folderDisplayName(path),
                    path = path.ifEmpty { "/" },
                    count = list.size,
                    totalDurationMs = list.sumOf { it.durationMs.coerceAtLeast(0) },
                )
            }
            .sortedWith(compareBy(collator) { it.path })

    /** Files of one folder (or all files for [ALL_KEY]) in playing order. */
    fun entriesIn(entries: List<MediaEntry>, folderKey: String): List<MediaEntry> =
        if (folderKey == ALL_KEY) entries
        else entries.filter { it.folder == folderKey }
            .sortedWith(compareBy(collator) { it.fileName })

    fun folderDisplayName(path: String): String =
        path.substringAfterLast('/').ifEmpty { if (path.isEmpty()) "(저장소 최상위)" else path }

    fun formatDuration(ms: Long): String {
        if (ms <= 0) return ""
        val total = ms / 1000
        val h = total / 3600
        val m = (total % 3600) / 60
        val s = total % 60
        return if (h > 0) String.format("%d:%02d:%02d", h, m, s) else String.format("%d:%02d", m, s)
    }
}
