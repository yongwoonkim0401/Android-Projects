package com.steadyplayer.app

import android.content.Context
import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSourceException
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultDataSource
import kotlin.math.min

/**
 * DataSource that serves a track from [RamAudioCache] (whole file in a byte array).
 * Falls back to normal disk/content reading when the file doesn't fit the RAM budget.
 */
class RamPreloadDataSource(
    private val cache: RamAudioCache,
    private val fallback: DataSource,
) : BaseDataSource(/* isNetwork = */ false) {

    private var data: ByteArray? = null
    private var uri: Uri? = null
    private var readPosition = 0
    private var bytesRemaining = 0L
    private var opened = false
    private var usingFallback = false

    override fun open(dataSpec: DataSpec): Long {
        val bytes = cache.getOrLoad(dataSpec.uri)
        if (bytes == null) {
            usingFallback = true
            return fallback.open(dataSpec)
        }
        uri = dataSpec.uri
        transferInitializing(dataSpec)
        if (dataSpec.position > bytes.size) {
            throw DataSourceException(PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE)
        }
        data = bytes
        readPosition = dataSpec.position.toInt()
        val available = (bytes.size - readPosition).toLong()
        bytesRemaining = if (dataSpec.length != C.LENGTH_UNSET.toLong()) min(dataSpec.length, available) else available
        opened = true
        transferStarted(dataSpec)
        return bytesRemaining
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (usingFallback) return fallback.read(buffer, offset, length)
        if (length == 0) return 0
        if (bytesRemaining == 0L) return C.RESULT_END_OF_INPUT
        val n = min(length.toLong(), bytesRemaining).toInt()
        System.arraycopy(data!!, readPosition, buffer, offset, n)
        readPosition += n
        bytesRemaining -= n
        bytesTransferred(n)
        return n
    }

    override fun getUri(): Uri? = if (usingFallback) fallback.uri else uri

    override fun close() {
        if (usingFallback) {
            usingFallback = false
            fallback.close()
            return
        }
        data = null
        uri = null
        if (opened) {
            opened = false
            transferEnded()
        }
    }

    class Factory(context: Context) : DataSource.Factory {
        private val appContext = context.applicationContext
        private val fallbackFactory = DefaultDataSource.Factory(appContext)

        override fun createDataSource(): DataSource =
            RamPreloadDataSource(RamAudioCache.get(appContext), fallbackFactory.createDataSource())
    }
}
