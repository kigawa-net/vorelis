package net.kigawa.vorelis.api

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.ceil
import kotlin.math.min

class RateLimitConfig(
    val perMinute: Int = 60,
    val anonPerMinute: Int = 120,
    /** Number of trusted reverse proxies in front of the API; 0 uses the direct peer address. */
    val trustedProxyHops: Int = 0,
) {
    init {
        require(perMinute in 1..1_000_000) { "Invalid VORELIS_RATE_LIMIT_PER_MINUTE" }
        require(anonPerMinute in 1..1_000_000) { "Invalid VORELIS_RATE_LIMIT_ANON_PER_MINUTE" }
        require(trustedProxyHops in 0..10) { "Invalid VORELIS_TRUSTED_PROXY_HOPS" }
    }

    companion object {
        fun fromEnvironment(env: Map<String, String>): RateLimitConfig {
            fun int(name: String, default: Int) = env[name]?.takeIf { it.isNotBlank() }?.let {
                requireNotNull(it.trim().toIntOrNull()) { "Invalid $name" }
            } ?: default
            return RateLimitConfig(
                int("VORELIS_RATE_LIMIT_PER_MINUTE", 60),
                int("VORELIS_RATE_LIMIT_ANON_PER_MINUTE", 120),
                int("VORELIS_TRUSTED_PROXY_HOPS", 0),
            )
        }
    }
}

sealed interface RateLimitDecision {
    data object Allowed : RateLimitDecision
    data class Limited(val retryAfterSeconds: Long) : RateLimitDecision
}

/**
 * In-memory token buckets (capacity = per-minute limit, refilled continuously). Per-process state:
 * with several replicas each keeps its own counters. Idle buckets are swept opportunistically from
 * [check], so no background thread is needed; the number of buckets is bounded by [maxBuckets]
 * (further keys then share one overflow bucket per kind).
 */
class RateLimiter(
    private val config: RateLimitConfig = RateLimitConfig(),
    private val nanoTime: () -> Long = System::nanoTime,
    private val idleNanos: Long = 5L * 60 * 1_000_000_000,
    private val sweepIntervalNanos: Long = 60L * 1_000_000_000,
    private val maxBuckets: Int = 100_000,
) {
    private class Bucket(var tokens: Double, var refilledAt: Long, var lastAccess: Long)

    private val buckets = ConcurrentHashMap<String, Bucket>()
    private val lastSweep = AtomicLong(nanoTime())

    internal val size get() = buckets.size

    fun checkUser(userId: String) = check("u:$userId", config.perMinute)

    fun checkAnonymous(clientIp: String) = check("ip:$clientIp", config.anonPerMinute)

    private fun check(key: String, perMinute: Int): RateLimitDecision {
        val now = nanoTime()
        sweepIfDue(now)
        val bucketKey = if (buckets.size >= maxBuckets && !buckets.containsKey(key)) {
            sweep(now)
            if (buckets.size >= maxBuckets) "overflow:${key.substringBefore(':')}" else key
        } else {
            key
        }
        val ratePerNano = perMinute / 60.0 / 1_000_000_000
        var decision: RateLimitDecision = RateLimitDecision.Allowed
        buckets.compute(bucketKey) { _, existing ->
            val bucket = existing ?: Bucket(perMinute.toDouble(), now, now)
            val elapsed = (now - bucket.refilledAt).coerceAtLeast(0)
            bucket.tokens = min(perMinute.toDouble(), bucket.tokens + elapsed * ratePerNano)
            bucket.refilledAt = now
            bucket.lastAccess = now
            if (bucket.tokens >= 1.0) {
                bucket.tokens -= 1.0
            } else {
                decision = RateLimitDecision.Limited(ceil((1.0 - bucket.tokens) / ratePerNano / 1e9).toLong().coerceAtLeast(1))
            }
            bucket
        }
        return decision
    }

    private fun sweepIfDue(now: Long) {
        val last = lastSweep.get()
        if (now - last >= sweepIntervalNanos && lastSweep.compareAndSet(last, now)) sweep(now)
    }

    /** Removes buckets idle for [idleNanos]; a bucket idle that long has refilled, so nothing is lost. */
    internal fun sweep(now: Long = nanoTime()) {
        buckets.entries.removeIf { now - it.value.lastAccess >= idleNanos }
    }
}

private val ipLiteral = Regex("[0-9A-Fa-f:.]{2,45}")

/**
 * Client address for rate limiting. X-Forwarded-For is only consulted when [trustedProxyHops] > 0,
 * and then only the entry appended by the outermost trusted proxy (hops-th from the right) is used;
 * anything missing or malformed falls back to [remoteAddress] so a client cannot pick its own bucket.
 */
internal fun clientIp(remoteAddress: String, forwardedFor: List<String>, trustedProxyHops: Int): String {
    if (trustedProxyHops <= 0) return remoteAddress
    val entries = forwardedFor.flatMap { it.split(',') }.map(String::trim)
    val entry = entries.getOrNull(entries.size - trustedProxyHops) ?: return remoteAddress
    return entry.takeIf { ipLiteral.matches(it) } ?: remoteAddress
}
