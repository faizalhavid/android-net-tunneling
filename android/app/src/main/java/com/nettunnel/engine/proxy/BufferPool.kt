package com.nettunnel.engine.proxy

import java.util.concurrent.ArrayBlockingQueue

/**
 * Fixed-size reusable byte buffer pool to minimize heap churn and GC pauses
 * under high concurrent TCP throughput.
 */
object BufferPool {
    const val BUFFER_SIZE = 64 * 1024
    private const val MAX_POOLED = 128

    private val pool = ArrayBlockingQueue<ByteArray>(MAX_POOLED)

    fun borrow(): ByteArray = pool.poll() ?: ByteArray(BUFFER_SIZE)

    fun release(buffer: ByteArray) {
        if (buffer.size == BUFFER_SIZE) {
            pool.offer(buffer)
        }
    }
}
