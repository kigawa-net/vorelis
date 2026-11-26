package net.kigawa.vorelis.bot

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import net.kigawa.vorelis.persistence.RecordingStatus.*
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.util.UUID

class RecordingRunTest {
    @Test
    fun `connection starts recording and stop detaches then drains before finalization`() = runBlocking {
        val sessionId = UUID.randomUUID()
        val connected = CompletableDeferred<Unit>()
        val stop = CompletableDeferred<Unit>()
        val events = mutableListOf<String>()
        val recorder = SegmentRecorder(1u, 2u, sessionId, 60_000) { events.add("flush") }
        val recording = RecordingRun(sessionId, recorder) { expected, next ->
            events.add("$expected->$next")
        }

        recording.run(
            stop, connected, CompletableDeferred(),
            connect = {
                events.add("connect")
                connected.complete(Unit)
            },
            setReceiver = { handler ->
                if (handler == null) {
                    events.add("detach")
                } else {
                    events.add("attach")
                    assertTrue(handler.offer(packet(20)))
                    stop.complete(Unit)
                }
            },
        )
        assertEquals(
            listOf("IDLE->CONNECTING", "connect", "CONNECTING->RECORDING", "attach", "detach", "flush",
                "RECORDING->FINALIZING"),
            events,
        )
    }

    @Test
    fun `failed voice join marks the connecting session failed`() {
        val sessionId = UUID.randomUUID()
        val disconnected = CompletableDeferred<Unit>()
        val states = mutableListOf(IDLE)
        val recorder = SegmentRecorder(1u, 2u, sessionId, 60_000) { error("Unexpected segment") }
        val recording = RecordingRun(sessionId, recorder) { expected, next ->
            assertEquals(states.last(), expected)
            states.add(next)
        }
        assertThrows<IllegalStateException> {
            runBlocking {
                recording.run(
                    CompletableDeferred(), CompletableDeferred(), disconnected,
                    connect = { disconnected.complete(Unit) },
                    setReceiver = { error("Unexpected receive handler") },
                )
            }
        }
        assertEquals(listOf(IDLE, CONNECTING, FAILED), states)
    }

    @Test
    fun `receive queue drops on overflow and closes to new packets`() {
        val handler = RecordingReceiveHandler()
        repeat(1024) { assertTrue(handler.offer(packet(it * 20L))) }
        assertFalse(handler.offer(packet(20_480)))
        assertEquals(1L, handler.droppedPackets)
        handler.close()
        assertFalse(handler.offer(packet(20_500)))
        assertEquals(1L, handler.droppedPackets)
    }
}
