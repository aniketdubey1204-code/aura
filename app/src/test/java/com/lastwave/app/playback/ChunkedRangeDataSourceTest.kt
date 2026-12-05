package com.lastwave.app.playback

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import java.io.IOException
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
class ChunkedRangeDataSourceTest {
    @Test fun failedChunkOpenIsClosedBeforeRetry() {
        val upstream = FailingUpstream()
        val source = ChunkedRangeDataSource(upstream, chunkSize = 4)
        val spec = DataSpec.Builder().setUri("https://media.googlevideo.com/videoplayback").build()
        try {
            source.open(spec)
            fail("Expected the original request failure")
        } catch (expected: IOException) {
            assertEquals("request failed", expected.message)
        }
        assertFalse(upstream.open)
        assertEquals(1, upstream.closeCount)
        source.open(spec)
        assertTrue(upstream.open)
        source.close()
        assertFalse(upstream.open)
    }

    @Test fun failedPassThroughOpenIsAlsoClosed() {
        val upstream = FailingUpstream()
        val source = ChunkedRangeDataSource(upstream)
        val spec = DataSpec.Builder().setUri("https://example.test/audio").build()
        try {
            source.open(spec)
            fail("Expected the original request failure")
        } catch (_: IOException) { }
        assertFalse(upstream.open)
        source.open(spec)
        source.close()
        assertEquals(2, upstream.closeCount)
    }

    @Test fun multipleChunksReadContinuouslyWhenRequestedLengthUnset() {
        val totalSize = 10
        val upstream = MultiChunkUpstream(totalSize)
        val source = ChunkedRangeDataSource(upstream, chunkSize = 4)
        val spec = DataSpec.Builder().setUri("https://media.googlevideo.com/videoplayback").build()
        val opened = source.open(spec)
        assertEquals(C.LENGTH_UNSET.toLong(), opened)
        val buffer = ByteArray(10)
        var totalBytesRead = 0
        while (totalBytesRead < totalSize) {
            val read = source.read(buffer, totalBytesRead, totalSize - totalBytesRead)
            if (read == C.RESULT_END_OF_INPUT) break
            totalBytesRead += read
        }
        assertEquals(totalSize, totalBytesRead)
        source.close()
    }

    @Test fun earlyEndOfInputAcrossChunkBoundary_updatesPositionAndReadsAllBytesWithoutOverlap() {
        val totalSize = 11
        val upstream = LengthUnsetChunkUpstream(totalSize)
        val source = ChunkedRangeDataSource(upstream, chunkSize = 4)
        val spec = DataSpec.Builder().setUri("https://media.googlevideo.com/videoplayback").build()
        source.open(spec)
        val buffer = ByteArray(totalSize)
        var totalBytesRead = 0
        // Force read() right onto the 4-byte boundary so read() itself hits C.RESULT_END_OF_INPUT
        // and opens the next chunk inside the same read() call.
        val first = source.read(buffer, 0, 3)
        assertEquals(3, first)
        totalBytesRead += first
        val second = source.read(buffer, totalBytesRead, 1)
        assertEquals(1, second)
        totalBytesRead += second
        while (totalBytesRead < totalSize) {
            val read = source.read(buffer, totalBytesRead, 3)
            if (read == C.RESULT_END_OF_INPUT) break
            totalBytesRead += read
        }
        assertEquals(totalSize, totalBytesRead)
        for (i in 0 until totalSize) {
            assertEquals("Byte mismatch at index $i", i.toByte(), buffer[i])
        }
        source.close()
    }

    @Test fun subsequentChunkTransientFailure_retriesAndContinues() {
        val totalSize = 8
        val upstream = TransientSecondChunkUpstream(totalSize)
        val source = ChunkedRangeDataSource(upstream, chunkSize = 4)
        val spec = DataSpec.Builder().setUri("https://media.googlevideo.com/videoplayback").build()
        source.open(spec)
        val buffer = ByteArray(totalSize)
        var totalBytesRead = 0
        while (totalBytesRead < totalSize) {
            val read = source.read(buffer, totalBytesRead, 4)
            if (read == C.RESULT_END_OF_INPUT) break
            totalBytesRead += read
        }
        assertEquals(totalSize, totalBytesRead)
        for (i in 0 until totalSize) {
            assertEquals(i.toByte(), buffer[i])
        }
        source.close()
    }

    private class LengthUnsetChunkUpstream(private val totalBytes: Int) : DataSource {
        private var open = false
        private var currentPos = 0L
        private var chunkRemaining = 0L
        override fun addTransferListener(transferListener: TransferListener) = Unit
        override fun open(dataSpec: DataSpec): Long {
            check(!open) { "Previous source was not closed" }
            open = true
            currentPos = dataSpec.position
            val avail = (totalBytes - currentPos).coerceAtLeast(0L)
            // Simulate upstream ending a chunk early (3 bytes instead of requested 4) so read()
            // hits C.RESULT_END_OF_INPUT before currentChunkRemaining drops to 0.
            chunkRemaining = minOf(3L, avail)
            if (currentPos >= totalBytes) throw IOException("EOF")
            return C.LENGTH_UNSET.toLong()
        }
        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (chunkRemaining <= 0) return C.RESULT_END_OF_INPUT
            val bytesToRead = minOf(length.toLong(), chunkRemaining).toInt()
            for (i in 0 until bytesToRead) {
                buffer[offset + i] = (currentPos + i).toByte()
            }
            currentPos += bytesToRead
            chunkRemaining -= bytesToRead
            return bytesToRead
        }
        override fun getUri(): Uri? = null
        override fun close() { open = false }
    }

    private class TransientSecondChunkUpstream(private val totalBytes: Int) : DataSource {
        private var open = false
        private var currentPos = 0L
        private var chunkRemaining = 0L
        private var failedOnce = false
        override fun addTransferListener(transferListener: TransferListener) = Unit
        override fun open(dataSpec: DataSpec): Long {
            check(!open) { "Previous source was not closed" }
            open = true
            currentPos = dataSpec.position
            if (currentPos > 0L && !failedOnce) {
                failedOnce = true
                throw IOException("transient chunk timeout")
            }
            val avail = (totalBytes - currentPos).coerceAtLeast(0L)
            chunkRemaining = minOf(dataSpec.length.takeIf { it > 0 } ?: avail, avail)
            return chunkRemaining
        }
        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (chunkRemaining <= 0) return C.RESULT_END_OF_INPUT
            val bytesToRead = minOf(length.toLong(), chunkRemaining).toInt()
            for (i in 0 until bytesToRead) {
                buffer[offset + i] = (currentPos + i).toByte()
            }
            currentPos += bytesToRead
            chunkRemaining -= bytesToRead
            return bytesToRead
        }
        override fun getUri(): Uri? = null
        override fun close() { open = false }
    }

    private class FailingUpstream : DataSource {
        var open = false
        var closeCount = 0
        private var first = true
        override fun addTransferListener(transferListener: TransferListener) = Unit
        override fun open(dataSpec: DataSpec): Long {
            check(!open) { "Previous source was not closed" }
            open = true
            if (first) {
                first = false
                throw IOException("request failed")
            }
            return dataSpec.length
        }
        override fun read(buffer: ByteArray, offset: Int, length: Int): Int = -1
        override fun getUri(): Uri? = null
        override fun close() { open = false; closeCount++ }
    }

    private class MultiChunkUpstream(private val totalBytes: Int) : DataSource {
        private var open = false
        private var currentPos = 0L
        private var currentLength = 0L
        private var chunkRemaining = 0L
        override fun addTransferListener(transferListener: TransferListener) = Unit
        override fun open(dataSpec: DataSpec): Long {
            check(!open) { "Previous source was not closed" }
            open = true
            currentPos = dataSpec.position
            currentLength = if (dataSpec.length != C.LENGTH_UNSET.toLong()) {
                minOf(dataSpec.length, (totalBytes - currentPos).coerceAtLeast(0L))
            } else {
                (totalBytes - currentPos).coerceAtLeast(0L)
            }
            if (currentPos >= totalBytes) throw IOException("EOF")
            chunkRemaining = currentLength
            return currentLength
        }
        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (chunkRemaining <= 0) return C.RESULT_END_OF_INPUT
            val bytesToRead = minOf(length.toLong(), chunkRemaining).toInt()
            for (i in 0 until bytesToRead) {
                buffer[offset + i] = (currentPos + i).toByte()
            }
            currentPos += bytesToRead
            chunkRemaining -= bytesToRead
            return bytesToRead
        }
        override fun getUri(): Uri? = null
        override fun close() { open = false }
    }
}
