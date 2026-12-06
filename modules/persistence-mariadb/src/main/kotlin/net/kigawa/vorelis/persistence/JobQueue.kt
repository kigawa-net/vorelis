package net.kigawa.vorelis.persistence

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import org.jetbrains.exposed.v1.core.CustomFunction
import org.jetbrains.exposed.v1.core.Expression
import org.jetbrains.exposed.v1.core.IntegerColumnType
import org.jetbrains.exposed.v1.core.Op
import org.jetbrains.exposed.v1.core.QueryBuilder
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.greaterEq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.less
import org.jetbrains.exposed.v1.core.longLiteral
import org.jetbrains.exposed.v1.core.plus
import org.jetbrains.exposed.v1.javatime.JavaLocalDateTimeColumnType
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update
import org.jetbrains.exposed.v1.jdbc.upsert
import java.time.Duration
import java.time.Instant
import java.time.LocalDateTime
import java.util.UUID

object JobTypes {
    const val UPLOAD_SEGMENT = "UPLOAD_SEGMENT"
    const val FINALIZE_RECORDING = "FINALIZE_RECORDING"
    const val EXPORT_TRACK = "EXPORT_TRACK"
    const val MIX_AUDIO = "MIX_AUDIO"
    const val TRANSCRIBE_AUDIO = "TRANSCRIBE_AUDIO"
    const val TRANSCRIBE_SEGMENT = "TRANSCRIBE_SEGMENT"
    const val GENERATE_SUMMARY = "GENERATE_SUMMARY"
    const val SEND_WEBHOOK = "SEND_WEBHOOK"
    const val DELETE_RECORDING = "DELETE_RECORDING"

    /** One deletion job per session, shared by API requests and the retention sweeper. */
    fun deleteRecordingKey(sessionId: UUID): String = "$DELETE_RECORDING:$sessionId"
}

enum class JobStatus { PENDING, RUNNING, COMPLETED, FAILED }

data class Job(
    val id: UUID,
    val type: String,
    val payload: JsonElement,
    val idempotencyKey: String,
    val status: JobStatus,
    val runAt: Instant,
    val owner: String?,
    val leaseUntil: Instant?,
    val attempts: Int,
    val maxAttempts: Int,
    val lastError: String?,
    val sessionId: UUID? = null,
)

interface JobLeaseQueue {
    fun claim(owner: String, leaseDuration: Duration, limit: Int = 1): List<Job>
    fun renewLease(job: Job, duration: Duration): Boolean
    fun complete(job: Job): Boolean
    fun fail(job: Job, error: String): Boolean
    fun failPermanently(job: Job, error: String): Boolean
}

class JobQueue internal constructor(private val database: Database) : JobLeaseQueue {
    /**
     * The original job, including its payload and schedule, wins on duplicate keys. With [reviveFailed],
     * a duplicate that already failed permanently is put back in the queue so a new request can retry it.
     */
    fun enqueue(
        type: String,
        payload: JsonElement,
        idempotencyKey: String,
        runAt: Instant? = null,
        maxAttempts: Int = 5,
        sessionId: UUID? = null,
        reviveFailed: Boolean = false,
    ): Job {
        require(type.isNotBlank()) { "Job type must not be blank" }
        require(maxAttempts > 0) { "maxAttempts must be positive" }
        val key = idempotencyKey.encodeToByteArray(throwOnInvalidSequence = true)
        require(key.size in 1..512) { "Idempotency key must be 1–512 UTF-8 bytes" }

        return transaction(database) {
            Jobs.upsert(onUpdate = { it[Jobs.id] = Jobs.id }) {
                it[id] = UUID.randomUUID()
                it[Jobs.type] = type
                it[Jobs.sessionId] = sessionId
                it[Jobs.payload] = Json.encodeToString(JsonElement.serializer(), payload)
                it[Jobs.idempotencyKey] = key
                it[status] = JobStatus.PENDING
                if (runAt == null) it.update(Jobs.runAt, utcNow) else it[Jobs.runAt] = runAt.toUtcDateTime()
                it[attempts] = 0
                it[Jobs.maxAttempts] = maxAttempts
            }
            if (reviveFailed) {
                Jobs.update({ (Jobs.idempotencyKey eq key) and (Jobs.status eq JobStatus.FAILED) }) {
                    it[status] = JobStatus.PENDING
                    it[attempts] = 0
                    it[lastError] = null
                    it.update(Jobs.runAt, utcNow)
                }
            }
            Jobs.selectAll().where { Jobs.idempotencyKey eq key }.single().toJob()
        }
    }

    fun find(id: UUID): Job? = transaction(database) {
        Jobs.selectAll().where { Jobs.id eq id }.singleOrNull()?.toJob()
    }

    /** Number of jobs in every status that are waiting to run (including retries scheduled for later). */
    fun countPending(): Long = transaction(database) {
        Jobs.selectAll().where { Jobs.status eq JobStatus.PENDING }.count()
    }

    /**
     * RUNNING になってから [threshold] を超えたジョブ数。
     * LLM/STT の上流が無応答でハンドラが返らない停滞を、完了イベント無しで検知する。
     * 順番待ちの長さに引きずられないよう、claim 時刻（`started_at`）で判定する。
     */
    fun countStaleRunning(threshold: Duration): Long = transaction(database) {
        val cutoff = CustomFunction(
            "TIMESTAMPADD", JavaLocalDateTimeColumnType(), Microsecond,
            longLiteral(-Math.multiplyExact(threshold.toMillis(), 1000L)), utcNow,
        )
        Jobs.selectAll().where {
            (Jobs.status eq JobStatus.RUNNING) and (Jobs.startedAt less cutoff)
        }.count()
    }

    fun hasOutstanding(sessionId: UUID, type: String): Boolean = transaction(database) {
        !Jobs.select(Jobs.id).where {
            (Jobs.sessionId eq sessionId) and (Jobs.type eq type) and
                (Jobs.status inList listOf(JobStatus.PENDING, JobStatus.RUNNING))
        }.limit(1).empty()
    }

    /**
     * Jobs of [sessionId], optionally limited to [types]; oldest first. Used to show the pipeline
     * progress of a recording (finalize → mix → transcribe → summary) in the admin UI.
     */
    fun listBySession(sessionId: UUID, types: Collection<String>? = null): List<Job> = transaction(database) {
        val condition = if (types == null) Jobs.sessionId eq sessionId
        else (Jobs.sessionId eq sessionId) and (Jobs.type inList types.toList())
        Jobs.selectAll().where { condition }.orderBy(Jobs.runAt to SortOrder.ASC).map { it.toJob() }
    }

    override fun claim(owner: String, leaseDuration: Duration, limit: Int): List<Job> {
        require(owner.isNotBlank() && owner.length <= 255) { "Owner must be 1–255 characters" }
        require(limit > 0) { "Claim limit must be positive" }
        val leaseMillis = leaseDuration.toMillis()
        require(leaseMillis > 0) { "Lease duration must be at least one millisecond" }
        val leaseEnd = utcAfterMillis(leaseMillis)

        return transaction(database) {
            val claimed = mutableListOf<Job>()
            while (claimed.size < limit) {
                val remaining = limit - claimed.size
                val ids = exec(CLAIM_SQL, listOf(IntegerColumnType() to remaining)) { rows ->
                    buildList {
                        while (rows.next()) add(checkNotNull(Jobs.id.columnType.valueFromDB(rows.getBytes(1))))
                    }
                }.orEmpty()
                if (ids.isEmpty()) break

                val exhausted = Jobs.select(Jobs.id, Jobs.attempts, Jobs.maxAttempts)
                    .where { Jobs.id inList ids }
                    .filter { it[Jobs.attempts] >= it[Jobs.maxAttempts] }
                    .mapTo(mutableSetOf()) { it[Jobs.id] }
                if (exhausted.isNotEmpty()) {
                    Jobs.update({ Jobs.id inList exhausted }) {
                        it[status] = JobStatus.FAILED
                        it[Jobs.owner] = null
                        it[leaseUntil] = null
                        it[startedAt] = null
                        it[lastError] = "Lease expired on the final attempt"
                    }
                }

                val available = ids.filterNot(exhausted::contains)
                if (available.isNotEmpty()) {
                    Jobs.update({ Jobs.id inList available }) {
                        it[status] = JobStatus.RUNNING
                        it[Jobs.owner] = owner
                        it.update(leaseUntil, leaseEnd)
                        it.update(attempts, attempts + 1)
                        it.update(startedAt, utcNow)
                    }
                    val byId = Jobs.selectAll().where { Jobs.id inList available }
                        .associateBy({ it[Jobs.id] }, { it.toJob() })
                    claimed.addAll(available.map(byId::getValue))
                }
                if (ids.size < remaining) break
            }
            claimed
        }
    }

    /** Extends a live claim to at least the given duration from the database clock. */
    override fun renewLease(job: Job, duration: Duration): Boolean {
        val millis = duration.toMillis()
        require(millis > 0) { "Lease duration must be at least one millisecond" }
        val leaseEnd = CustomFunction(
            "GREATEST", JavaLocalDateTimeColumnType(), Jobs.leaseUntil, utcAfterMillis(millis),
        )
        return transaction(database) {
            Jobs.update({ activeLease(job) }) { it.update(leaseUntil, leaseEnd) } == 1
        }
    }

    /** Returns false for a stale or expired claim. */
    override fun complete(job: Job): Boolean = transaction(database) {
        Jobs.update({ activeLease(job) }) {
            it[status] = JobStatus.COMPLETED
            it[owner] = null
            it[leaseUntil] = null
            it[startedAt] = null
            it[lastError] = null
        } == 1
    }

    /** Returns false for a stale or expired claim. */
    override fun fail(job: Job, error: String): Boolean = transaction(database) {
        val current = Jobs.select(Jobs.maxAttempts).where { activeLease(job) }.forUpdate().singleOrNull()
            ?: return@transaction false
        val retry = job.attempts < current[Jobs.maxAttempts]

        Jobs.update({ activeLease(job) }) {
            it[status] = if (retry) JobStatus.PENDING else JobStatus.FAILED
            it[owner] = null
            it[leaseUntil] = null
            it[startedAt] = null
            it[lastError] = error
            if (retry) {
                val delaySeconds = minOf(3600L, 5L shl (job.attempts - 1).coerceAtMost(10))
                it.update(runAt, utcAfterMillis(delaySeconds * 1000))
            }
        } == 1
    }

    /** Returns false for a stale or expired claim. */
    override fun failPermanently(job: Job, error: String): Boolean = transaction(database) {
        Jobs.update({ activeLease(job) }) {
            it[status] = JobStatus.FAILED
            it[owner] = null
            it[leaseUntil] = null
            it[startedAt] = null
            it[lastError] = error
        } == 1
    }

    private fun activeLease(job: Job): Op<Boolean> =
        (Jobs.id eq job.id) and (Jobs.status eq JobStatus.RUNNING) and (Jobs.owner eq job.owner) and
            (Jobs.attempts eq job.attempts) and (Jobs.leaseUntil greaterEq utcNow)

    private fun ResultRow.toJob() = Job(
        this[Jobs.id], this[Jobs.type], Json.parseToJsonElement(this[Jobs.payload]),
        this[Jobs.idempotencyKey].decodeToString(), this[Jobs.status], this[Jobs.runAt].toUtcInstant(),
        this[Jobs.owner], this[Jobs.leaseUntil]?.toUtcInstant(), this[Jobs.attempts],
        this[Jobs.maxAttempts], this[Jobs.lastError], this[Jobs.sessionId],
    )

    private fun utcAfterMillis(millis: Long) = CustomFunction(
        "TIMESTAMPADD", JavaLocalDateTimeColumnType(), Microsecond,
        longLiteral(Math.multiplyExact(millis, 1000L)), utcNow,
    )

    private object Microsecond : Expression<LocalDateTime>() {
        override fun toQueryBuilder(queryBuilder: QueryBuilder) {
            queryBuilder.append("MICROSECOND")
        }
    }

    private companion object {
        val CLAIM_SQL = """
            SELECT id FROM processing_jobs
            WHERE run_at <= UTC_TIMESTAMP(3)
              AND (status = 'PENDING' OR (status = 'RUNNING' AND lease_until < UTC_TIMESTAMP(3)))
            ORDER BY run_at, id
            LIMIT ? FOR UPDATE SKIP LOCKED
        """.trimIndent()
    }
}
