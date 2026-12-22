package com.steadyplayer.app

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Log

/**
 * Whole-file RAM cache for audio tracks.
 *
 * An MP3 is small (3~15 MB), so the simplest way to make playback immune to storage stalls
 * (another app hammering flash, media scanner, a slow SD card, thermal throttling) is to read the
 * whole file into memory once and let the player read from the byte array from then on.
 * The current track and the next track are kept; older ones are evicted LRU-first.
 *
 * The budget is user-selectable (Settings) and clamped to a fraction of the app's heap limit.
 */
class RamAudioCache private constructor(private val appContext: Context) {

    private val entries = LinkedHashMap<Uri, ByteArray>(16, 0.75f, /* accessOrder = */ true)
    private val loadLocks = java.util.concurrent.ConcurrentHashMap<Uri, Any>()

    @Volatile var budgetBytes: Long = clampBudget(Prefs.ramCacheMb(appContext) * MB)
        private set

    val usedBytes: Long
        get() = synchronized(entries) { entries.values.sumOf { it.size.toLong() } }

    fun setBudgetMb(mb: Int) {
        Prefs.setRamCacheMb(appContext, mb)
        budgetBytes = clampBudget(mb * MB)
        synchronized(entries) { trimLocked(budgetBytes) }
    }

    /** Drop everything (called when playback goes idle, so a paused app doesn't pin tens of MB). */
    fun clear() {
        synchronized(entries) { entries.clear() }
        loadLocks.clear()
    }

    fun peek(uri: Uri): ByteArray? = synchronized(entries) { entries[uri] }

    /**
     * Returns the full contents of [uri], loading it into RAM if needed.
     * Returns null when the file is too big for the budget (caller falls back to streaming from disk).
     * Blocking: call from a loader / background thread only.
     */
    fun getOrLoad(uri: Uri): ByteArray? {
        peek(uri)?.let { return it }
        // One lock per file: the preloader and ExoPlayer's loader never read the same file twice,
        // but loading the *next* song (low-priority thread) never blocks reading the *current* one.
        synchronized(loadLocks.computeIfAbsent(uri) { Any() }) {
            peek(uri)?.let { return it }
            val size = querySize(uri)
            // A single file may use at most half the budget so current + next always fit together.
            if (size <= 0 || size > budgetBytes / 2 || size > Int.MAX_VALUE) return null
            val bytes = try {
                readFully(uri, size.toInt())
            } catch (e: Exception) {
                Log.w(TAG, "preload failed for $uri", e)
                return null
            } catch (oom: OutOfMemoryError) {
                Log.w(TAG, "OOM preloading $uri; shrinking cache")
                synchronized(entries) { trimLocked(0) }
                return null
            }
            synchronized(entries) {
                trimLocked(budgetBytes - bytes.size)
                entries[uri] = bytes
            }
            return bytes
        }
    }

    private fun trimLocked(limit: Long) {
        var used = entries.values.sumOf { it.size.toLong() }
        val it = entries.entries.iterator()
        while (used > limit && it.hasNext()) {
            used -= it.next().value.size
            it.remove()
        }
    }

    private fun querySize(uri: Uri): Long {
        try {
            appContext.contentResolver.openAssetFileDescriptor(uri, "r")?.use { afd ->
                if (afd.length >= 0) return afd.length
            }
        } catch (_: Exception) { }
        try {
            appContext.contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { c ->
                if (c.moveToFirst() && !c.isNull(0)) return c.getLong(0)
            }
        } catch (_: Exception) { }
        return -1
    }

    private fun readFully(uri: Uri, size: Int): ByteArray {
        val out = ByteArray(size)
        appContext.contentResolver.openInputStream(uri)!!.use { input ->
            var off = 0
            while (off < size) {
                val n = input.read(out, off, size - off)
                if (n < 0) break
                off += n
            }
            if (off < size) return out.copyOf(off)
        }
        return out
    }

    private fun clampBudget(requested: Long): Long {
        // Never let the cache take more than ~45% of what the VM allows this app.
        val heapCap = (Runtime.getRuntime().maxMemory() * 0.45).toLong()
        return requested.coerceIn(8 * MB, heapCap.coerceAtLeast(8 * MB))
    }

    companion object {
        private const val TAG = "RamAudioCache"
        const val MB = 1024L * 1024L

        @Volatile private var instance: RamAudioCache? = null

        fun get(context: Context): RamAudioCache =
            instance ?: synchronized(this) {
                instance ?: RamAudioCache(context.applicationContext).also { instance = it }
            }
    }
}
