package dev.cubewhy.freefilemanager.archive

import com.github.luben.zstd.Zstd
import kotlinx.coroutines.Job
import java.io.IOException
import java.io.OutputStream
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Compresses an output stream into concatenated Zstandard frames (RFC 8878) across a bounded
 * worker pool. Bounded chunking keeps memory usage predictable even at high compression levels
 * and allows prompt cancellation without waiting for a native ZSTDMT thread pool to drain.
 */
internal class ParallelZstdOutputStream(
    private val delegate: OutputStream,
    private val level: Int,
    workers: Int,
    private val job: Job?,
    private val onChunkCommitted: ((uncompressedBytes: Long) -> Unit)? = null
) : OutputStream() {

    private val workerCount = workers.coerceAtLeast(1)
    private val maxInFlight = (workerCount * 2).coerceAtLeast(2)
    private val chunkBuffer = ByteArray(CHUNK_SIZE)
    private var chunkOffset = 0
    private var totalSubmittedBytes = 0L
    private var closed = false
    private val cancelled = AtomicBoolean(false)

    private val executor = Executors.newFixedThreadPool(workerCount) { runnable ->
        Thread(runnable, "zstd-compress-worker").apply { isDaemon = true }
    }
    private val pendingChunks = ArrayDeque<Future<CompressedChunk>>()
    private val singleByte = ByteArray(1)

    private class CompressedChunk(
        val data: ByteArray,
        val compressedSize: Int,
        val uncompressedSize: Int
    )

    private fun isCancelled(): Boolean {
        if (cancelled.get()) return true
        if (job?.isCancelled == true) {
            cancelled.set(true)
            return true
        }
        return false
    }

    private fun throwIfCancelled() {
        if (isCancelled()) {
            executor.shutdownNow()
            throw IOException("Compression cancelled")
        }
    }

    override fun write(b: Int) {
        singleByte[0] = b.toByte()
        write(singleByte, 0, 1)
    }

    override fun write(b: ByteArray, off: Int, len: Int) {
        if (closed) throw IOException("Stream closed")
        if (off < 0 || len < 0 || off + len > b.size) {
            throw IndexOutOfBoundsException()
        }
        throwIfCancelled()
        if (len == 0) return

        var srcPos = off
        var remaining = len
        while (remaining > 0) {
            throwIfCancelled()
            val space = CHUNK_SIZE - chunkOffset
            val toCopy = minOf(space, remaining)
            System.arraycopy(b, srcPos, chunkBuffer, chunkOffset, toCopy)
            chunkOffset += toCopy
            srcPos += toCopy
            remaining -= toCopy

            if (chunkOffset == CHUNK_SIZE) {
                submitCurrentChunk()
            }
        }
    }

    override fun flush() {
        if (closed) throw IOException("Stream closed")
        throwIfCancelled()
        if (chunkOffset > 0) {
            submitCurrentChunk()
        }
        drainAllPending()
        delegate.flush()
    }

    override fun close() {
        if (closed) return
        closed = true
        try {
            if (!isCancelled()) {
                if (chunkOffset > 0 || totalSubmittedBytes == 0L) {
                    submitCurrentChunk()
                }
                drainAllPending()
                delegate.flush()
            }
        } finally {
            cancelled.set(true)
            pendingChunks.clear()
            executor.shutdownNow()
            runCatching { delegate.close() }
        }
    }

    private fun submitCurrentChunk() {
        while (pendingChunks.size >= maxInFlight) {
            drainOldestChunk()
        }
        throwIfCancelled()

        val length = chunkOffset
        val payload = chunkBuffer.copyOf(length)
        chunkOffset = 0
        totalSubmittedBytes += length

        val compressionLevel = level
        val future = executor.submit(
            Callable {
                if (isCancelled() || Thread.currentThread().isInterrupted) {
                    throw IOException("Compression cancelled")
                }
                val maxDstSize = Zstd.compressBound(length.toLong()).toInt()
                val compressed = ByteArray(maxDstSize)
                val result = Zstd.compressByteArray(
                    compressed,
                    0,
                    maxDstSize,
                    payload,
                    0,
                    length,
                    compressionLevel
                )
                if (Zstd.isError(result)) {
                    throw IOException("Zstd compression error: ${Zstd.getErrorName(result)}")
                }
                CompressedChunk(
                    data = compressed,
                    compressedSize = result.toInt(),
                    uncompressedSize = length
                )
            }
        )
        pendingChunks.addLast(future)
    }

    private fun drainOldestChunk() {
        val future = pendingChunks.firstOrNull() ?: return
        val chunk = awaitChunk(future)
        pendingChunks.removeFirst()
        throwIfCancelled()
        delegate.write(chunk.data, 0, chunk.compressedSize)
        if (chunk.uncompressedSize > 0) {
            onChunkCommitted?.invoke(chunk.uncompressedSize.toLong())
        }
    }

    private fun drainAllPending() {
        while (pendingChunks.isNotEmpty()) {
            drainOldestChunk()
        }
    }

    private fun awaitChunk(future: Future<CompressedChunk>): CompressedChunk {
        while (true) {
            throwIfCancelled()
            try {
                return future.get(POLL_INTERVAL_MS, TimeUnit.MILLISECONDS)
            } catch (_: TimeoutException) {
                // Continue polling cancellation state
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                throw IOException("Compression cancelled", e)
            } catch (e: ExecutionException) {
                val cause = e.cause
                if (cause is IOException) throw cause
                throw IOException(cause?.message ?: "Zstd worker failed", cause ?: e)
            }
        }
    }

    private companion object {
        const val CHUNK_SIZE = 2 * 1024 * 1024 // 2 MiB per independent Zstd frame
        const val POLL_INTERVAL_MS = 50L
    }
}