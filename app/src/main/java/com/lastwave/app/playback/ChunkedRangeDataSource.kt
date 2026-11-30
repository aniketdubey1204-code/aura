package com.lastwave.app.playback

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener

/**
 * Wraps an upstream [DataSource] to issue chunked HTTP Range requests (~1 MB range chunks)
 * for YouTube / googlevideo media.
 *
 * This prevents YouTube's server-side bandwidth throttling on open-ended Range requests
 * and prevents HTTP 403 on client profiles (such as IOS) that strictly mandate bounded Range headers.
 */
class ChunkedRangeDataSource(
    private val upstream: DataSource,
    private val chunkSize: Long = DEFAULT_CHUNK_SIZE,
) : DataSource {

    private var currentDataSpec: DataSpec? = null
    private var currentPosition: Long = 0L
    private var requestedLength: Long = C.LENGTH_UNSET.toLong()
    private var bytesReadTotal: Long = 0L
    private var currentChunkRemaining: Long = 0L
    private var isCurrentChunkOpen: Boolean = false

    override fun addTransferListener(transferListener: TransferListener) {
        upstream.addTransferListener(transferListener)
    }

    override fun open(dataSpec: DataSpec): Long {
        if (isCurrentChunkOpen) {
            runCatching { upstream.close() }
            isCurrentChunkOpen = false
            currentChunkRemaining = 0L
        }
        currentDataSpec = dataSpec
        currentPosition = dataSpec.position
        requestedLength = dataSpec.length
        bytesReadTotal = 0L

        val isYouTube = dataSpec.uri.host?.let { host ->
            host.contains("googlevideo.com") || host.contains("youtube.com")
        } == true

        if (!isYouTube || (dataSpec.length != C.LENGTH_UNSET.toLong() && dataSpec.length <= chunkSize)) {
            // Non-YouTube requests or small requests pass through directly
            return openUpstream(dataSpec)
        }

        openNextChunk()
        return if (requestedLength != C.LENGTH_UNSET.toLong()) requestedLength else C.LENGTH_UNSET.toLong()
    }

    private fun openNextChunk() {
        if (isCurrentChunkOpen) {
            runCatching { upstream.close() }
            isCurrentChunkOpen = false
            currentChunkRemaining = 0L
        }
        val spec = currentDataSpec ?: return
        val chunkLength = if (requestedLength != C.LENGTH_UNSET.toLong()) {
            val remaining = requestedLength - bytesReadTotal
            if (remaining <= 0) return
            minOf(chunkSize, remaining)
        } else {
            chunkSize
        }

        val chunkSpec = spec.buildUpon()
            .setPosition(currentPosition)
            .setLength(chunkLength)
            .build()

        val opened = openUpstream(chunkSpec)
        currentChunkRemaining = if (opened != C.LENGTH_UNSET.toLong()) opened else chunkLength
    }

    private fun openUpstream(dataSpec: DataSpec): Long {
        // DefaultDataSource assigns its active source before open() completes.
        // Even a failed open therefore needs close() before the next request.
        if (isCurrentChunkOpen) {
            runCatching { upstream.close() }
            isCurrentChunkOpen = false
            currentChunkRemaining = 0L
        }
        isCurrentChunkOpen = true
        return try {
            upstream.open(dataSpec)
        } catch (error: Exception) {
            runCatching { upstream.close() }
            isCurrentChunkOpen = false
            currentChunkRemaining = 0L
            throw error
        }
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        val spec = currentDataSpec ?: return C.RESULT_END_OF_INPUT

        val isYouTube = spec.uri.host?.let { host ->
            host.contains("googlevideo.com") || host.contains("youtube.com")
        } == true

        if (!isYouTube || (requestedLength != C.LENGTH_UNSET.toLong() && requestedLength <= chunkSize)) {
            return upstream.read(buffer, offset, length)
        }

        if (requestedLength != C.LENGTH_UNSET.toLong() && bytesReadTotal >= requestedLength) {
            return C.RESULT_END_OF_INPUT
        }

        if (currentChunkRemaining <= 0) {
            openNextChunkWithRetry()
            if (!isCurrentChunkOpen || currentChunkRemaining <= 0) {
                return C.RESULT_END_OF_INPUT
            }
        }

        val bytesToRead = minOf(length.toLong(), currentChunkRemaining).toInt()
        val bytesRead = upstream.read(buffer, offset, bytesToRead)
        if (bytesRead == C.RESULT_END_OF_INPUT) {
            if (requestedLength != C.LENGTH_UNSET.toLong() && bytesReadTotal >= requestedLength) {
                return C.RESULT_END_OF_INPUT
            }
            openNextChunkWithRetry()
            if (!isCurrentChunkOpen || currentChunkRemaining <= 0) {
                return C.RESULT_END_OF_INPUT
            }
            val nextBytesToRead = minOf(length.toLong(), currentChunkRemaining).toInt()
            val nextBytesRead = upstream.read(buffer, offset, nextBytesToRead)
            if (nextBytesRead > 0) {
                currentPosition += nextBytesRead
                bytesReadTotal += nextBytesRead
                currentChunkRemaining -= nextBytesRead
            }
            return nextBytesRead
        }

        if (bytesRead > 0) {
            currentPosition += bytesRead
            bytesReadTotal += bytesRead
            currentChunkRemaining -= bytesRead
        }
        return bytesRead
    }

    private fun openNextChunkWithRetry() {
        var lastError: Exception? = null
        for (attempt in 0..MAX_SUBSEQUENT_CHUNK_RETRIES) {
            try {
                openNextChunk()
                return
            } catch (error: Exception) {
                lastError = error
                if (attempt < MAX_SUBSEQUENT_CHUNK_RETRIES) {
                    try {
                        Thread.sleep(SUBSEQUENT_CHUNK_RETRY_DELAY_MS)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        throw error
                    }
                }
            }
        }
        if (lastError != null) throw lastError
    }

    override fun getUri(): Uri? = upstream.uri

    override fun close() {
        if (isCurrentChunkOpen) {
            runCatching { upstream.close() }
            isCurrentChunkOpen = false
            currentChunkRemaining = 0L
        }
        currentDataSpec = null
    }

    companion object {
        const val DEFAULT_CHUNK_SIZE = 512 * 1024L // 512 KB bounded chunks avoid YouTube mid-stream throttling
        private const val MAX_SUBSEQUENT_CHUNK_RETRIES = 2
        private const val SUBSEQUENT_CHUNK_RETRY_DELAY_MS = 150L
    }
}
