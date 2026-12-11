package net.kigawa.vorelis.bot

import org.slf4j.LoggerFactory
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean

/** Receives finished segments from [SegmentRecorder]. A plain lambda is a synchronous sink. */
internal fun interface SegmentSink {
    fun submit(segment: RecordedSegment)

    /** Blocks until every segment submitted so far has been handled. */
    fun flush() {}

    /** Flushes, then releases resources. */
    fun close() {}
}

/**
 * Runs [delegate] on one dedicated thread so the consuming thread never waits for spool fsync or job enqueue.
 *
 * The queue is bounded: when it is full [submit] blocks (back-pressure) instead of dropping a segment.
 * Order of submission is preserved. A failing segment is logged and skipped; it never stops the worker.
 */
internal class AsyncSegmentSink(
    private val delegate: (RecordedSegment) -> Unit,
    capacity: Int = DEFAULT_CAPACITY,
    private val onFailure: (RecordedSegment, Exception) -> Unit = { _, failure ->
        LoggerFactory.getLogger(AsyncSegmentSink::class.java)
            .error("Could not store a segment ({})", failure.javaClass.simpleName)
    },
) : SegmentSink {
    private sealed interface Item
    private class Work(val segment: RecordedSegment) : Item
    private class Barrier(val done: CountDownLatch = CountDownLatch(1)) : Item
    private object Stop : Item

    private val queue = ArrayBlockingQueue<Item>(capacity.also { require(it > 0) })
    private val closed = AtomicBoolean()
    private val worker = Thread(::run, "segment-sink").apply { isDaemon = true; start() }

    private fun run() {
        while (true) {
            when (val item = queue.take()) {
                is Work -> try {
                    delegate(item.segment)
                } catch (failure: Exception) {
                    try {
                        onFailure(item.segment, failure)
                    } catch (_: Exception) {
                    }
                }
                is Barrier -> item.done.countDown()
                Stop -> return
            }
        }
    }

    override fun submit(segment: RecordedSegment) {
        check(!closed.get()) { "Segment sink is closed" }
        queue.put(Work(segment))
    }

    override fun flush() {
        if (!worker.isAlive) {
            LoggerFactory.getLogger(AsyncSegmentSink::class.java)
                .warn("Segment sink worker is dead; dropping all buffered segments")
            return
        }
        val barrier = Barrier()
        queue.put(barrier)
        barrier.done.await()
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        if (!worker.isAlive) {
            // A dead worker never drains the queue: blocking on it would hang finalization
            // forever, leaving a RECORDING session no detector can flag. Drop and let the
            // session complete so the silent-session gauge picks it up instead.
            LoggerFactory.getLogger(AsyncSegmentSink::class.java)
                .warn("Segment sink worker is dead; skipping drain on close")
            return
        }
        queue.put(Stop)
        worker.join()
    }

    companion object {
        const val DEFAULT_CAPACITY = 64
    }
}
