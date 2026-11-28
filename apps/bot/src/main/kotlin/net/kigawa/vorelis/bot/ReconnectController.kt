package net.kigawa.vorelis.bot

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.selects.select
import org.slf4j.LoggerFactory

/** Reconnect tuning plus the clock and sleep it uses; both are injectable so tests never wait in real time. */
internal class ReconnectPolicy(
    val attempts: Int = DEFAULT_ATTEMPTS,
    val initialMillis: Long = DEFAULT_INITIAL_MILLIS,
    val maxMillis: Long = MAX_BACKOFF_MILLIS,
    val sleep: suspend (Long) -> Unit = { delay(it) },
    val nanoTime: () -> Long = System::nanoTime,
) {
    init {
        require(attempts >= 0) { "Reconnect attempts must not be negative" }
        require(initialMillis > 0) { "Reconnect initial delay must be positive" }
        require(maxMillis >= initialMillis) { "Reconnect max delay must not be below the initial delay" }
    }

    /** Delay before the [attempt]-th try (1-based): initial, doubling, capped at [maxMillis]. */
    fun backoffMillis(attempt: Int): Long {
        var wait = initialMillis
        repeat(attempt - 1) {
            if (wait >= maxMillis) return maxMillis
            wait = minOf(wait * 2, maxMillis)
        }
        return wait
    }

    companion object {
        const val DEFAULT_ATTEMPTS = 10
        const val DEFAULT_INITIAL_MILLIS = 2_000L
        const val MAX_BACKOFF_MILLIS = 60_000L
    }
}

internal sealed interface ReconnectOutcome {
    val attempts: Int

    data class Recovered(override val attempts: Int) : ReconnectOutcome
    data class Exhausted(override val attempts: Int) : ReconnectOutcome
    data class Stopped(override val attempts: Int) : ReconnectOutcome
}

/**
 * Discord-independent retry loop with exponential backoff. [attempt] makes one connection try and reports
 * whether it worked; it should itself give up promptly when stop is requested. Waiting between tries
 * always ends as soon as [stop] completes.
 */
internal class ReconnectController(private val policy: ReconnectPolicy) {
    private val log = LoggerFactory.getLogger(ReconnectController::class.java)

    suspend fun recover(stop: Deferred<Unit>, attempt: suspend () -> Boolean): ReconnectOutcome {
        for (number in 1..policy.attempts) {
            val wait = policy.backoffMillis(number)
            if (stop.isCompleted || waitOrStop(stop, wait)) return ReconnectOutcome.Stopped(number - 1)
            val ok = try {
                attempt()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                log.warn("Voice reconnect attempt {} failed ({})", number, failure.javaClass.simpleName)
                false
            }
            if (ok) return ReconnectOutcome.Recovered(number)
            if (stop.isCompleted) return ReconnectOutcome.Stopped(number)
            log.warn("Voice reconnect attempt {}/{} did not succeed", number, policy.attempts)
        }
        return ReconnectOutcome.Exhausted(policy.attempts)
    }

    /** Returns true when stop won the race. */
    private suspend fun waitOrStop(stop: Deferred<Unit>, millis: Long): Boolean = coroutineScope {
        val timer = async { policy.sleep(millis) }
        val stopped = select {
            stop.onAwait { true }
            timer.onAwait { false }
        }
        if (stopped) timer.cancel()
        stopped
    }
}
