package net.kigawa.vorelis.persistence

import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.flywaydb.core.Flyway
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import java.time.Instant
import java.util.UUID

class DatabaseConfig(
    val host: String,
    val port: Int,
    val databaseName: String,
    val user: String,
    private val password: String,
    /** Hikari pool ceiling per process. The DB user cap is shared by all pods, so keep this small. */
    val maxPoolSize: Int = 5,
    /** Steady-state floor per process. Idle extras above this are released. */
    val minIdle: Int = 2,
) {
    init {
        require(host.matches(Regex("[A-Za-z0-9.-]+|\\[[0-9A-Fa-f:]+\\]"))) { "Invalid VORELIS_DB_HOST" }
        require(port in 1..65535) { "Invalid VORELIS_DB_PORT" }
        require(databaseName.matches(Regex("[A-Za-z0-9_-]+"))) { "Invalid VORELIS_DB_NAME" }
        require(user.isNotBlank()) { "VORELIS_DB_USER must be set" }
    }

    internal fun hikariConfig() = HikariConfig().apply {
        jdbcUrl = "jdbc:mariadb://${this@DatabaseConfig.host}:${this@DatabaseConfig.port}/$databaseName"
        username = user
        password = this@DatabaseConfig.password
        connectionInitSql = "SET SESSION time_zone = '+00:00'"
        transactionIsolation = "TRANSACTION_READ_COMMITTED"
        // Hikari defaults to 10/10 per process; api x2 + worker + bot would hold 40 against a
        // shared per-user cap. Cap each pool so the four pods stay well under it together.
        maximumPoolSize = this@DatabaseConfig.maxPoolSize
        minimumIdle = this@DatabaseConfig.minIdle.coerceAtMost(this@DatabaseConfig.maxPoolSize)
        // Failover で primary が変わると、既存のプール接続は旧 primary
        //（read-only のレプリカ）に張り付いたまま残る。検証クエリは通るため
        // 検証では検出できず、書き込みだけが 1290 で失敗し続ける。
        // 既定の 30 分では復旧が遅すぎるので短命にして回転させる。
        maxLifetime = 60_000
    }

    companion object {
        fun fromEnvironment(environment: Map<String, String> = System.getenv()): DatabaseConfig {
            fun required(name: String): String =
                requireNotNull(environment[name]) { "$name must be set" }

            val port = environment["VORELIS_DB_PORT"]?.let {
                requireNotNull(it.toIntOrNull()) { "Invalid VORELIS_DB_PORT" }
            } ?: 3306

            return DatabaseConfig(
                host = environment["VORELIS_DB_HOST"] ?: "localhost",
                port = port,
                databaseName = required("VORELIS_DB_NAME"),
                user = required("VORELIS_DB_USER"),
                password = required("VORELIS_DB_PASSWORD"),
                maxPoolSize = environment["VORELIS_DB_MAX_POOL_SIZE"]?.toIntOrNull()
                    ?.takeIf { it in 1..32 } ?: 5,
                minIdle = environment["VORELIS_DB_MIN_IDLE"]?.toIntOrNull()
                    ?.takeIf { it in 1..32 } ?: 2,
            )
        }
    }
}

class MariaDbPersistence private constructor(
    private val pool: HikariDataSource,
    private val database: Database,
    searchMaxResults: Int = SearchRepository.DEFAULT_MAX_RESULTS,
) : AutoCloseable {
    val guilds = GuildRepository(database)
    val channels = ChannelRepository(database)
    val sessions = RecordingSessionRepository(database)
    val participants = ParticipantRepository(database)
    val tracks = TrackRepository(database)
    val segments = SegmentRepository(database)
    val exports = ExportRepository(database)
    val transcripts = TranscriptRepository(database)
    val summaries = SummaryRepository(database)
    val chatMessages = ChatMessageRepository(database)
    val gaps = GapRepository(database)
    val jobs = JobQueue(database)
    val leases = LeaseRepository(database)
    val auditLogs = AuditLogRepository(database)
    val consents = ConsentRepository(database)
    val recordingDeletions = RecordingDeletionRepository(database)
    val recordingPolicies = RecordingPolicyRepository(database)
    val search: SearchRepository = MariaDbSearchRepository(database, searchMaxResults)

    fun startRecording(sessionId: UUID, startedAt: Instant): Boolean = transaction(database) {
        if (!sessions.transition(sessionId, RecordingStatus.CONNECTING, RecordingStatus.RECORDING)) {
            return@transaction false
        }
        check(sessions.setStartedAt(sessionId, startedAt))
        true
    }

    fun finalizeRecording(
        sessionId: UUID,
        endedAt: Instant,
        maxAttempts: Int,
        from: RecordingStatus = RecordingStatus.RECORDING,
    ): Boolean = transaction(database) {
        if (!sessions.transition(sessionId, from, RecordingStatus.FINALIZING)) {
            return@transaction false
        }
        check(sessions.setEndedAt(sessionId, endedAt))
        jobs.enqueue(
            JobTypes.FINALIZE_RECORDING,
            buildJsonObject { put("sessionId", sessionId.toString()) },
            "${JobTypes.FINALIZE_RECORDING}:$sessionId",
            maxAttempts = maxAttempts,
            sessionId = sessionId,
        )
        true
    }

    fun completeMix(sessionId: UUID, sttEnabled: Boolean, perTrack: Boolean = false, silent: Boolean = false): Boolean = transaction(database) {
        if (!sessions.transition(sessionId, RecordingStatus.PROCESSING, RecordingStatus.COMPLETED)) {
            return@transaction false
        }
        // 無音のミックスを STT に渡すと幻覚（「ううう…」）が出るため、投入しない。
        if (sttEnabled && silent) {
            return@transaction true
        }
        if (sttEnabled && perTrack) {
            // One job per speaker, keyed by the speaker's first track; the handler gathers all of that speaker's segments.
            tracks.listBySession(sessionId).distinctBy { it.userId }.forEach { track ->
                jobs.enqueue(
                    JobTypes.TRANSCRIBE_AUDIO,
                    buildJsonObject {
                        put("sessionId", sessionId.toString())
                        put("trackId", track.id.toString())
                    },
                    "${JobTypes.TRANSCRIBE_AUDIO}:$sessionId:${track.id}",
                    sessionId = sessionId,
                )
            }
        } else if (sttEnabled) {
            jobs.enqueue(
                JobTypes.TRANSCRIBE_AUDIO,
                buildJsonObject { put("sessionId", sessionId.toString()) },
                "${JobTypes.TRANSCRIBE_AUDIO}:$sessionId",
                sessionId = sessionId,
            )
        }
        true
    }

    fun saveTranscript(
        sessionId: UUID,
        language: String?,
        model: String,
        text: String,
        durationSeconds: Double?,
        segments: List<TranscriptSegment>,
        summaryEnabled: Boolean,
    ): Unit = transaction(database) {
        transcripts.save(sessionId, language, model, text, durationSeconds, segments)
        // 空の文字起こしでもチャットがあれば議事録を作る（無音セッションの定型文生成は避けつつ、チャットの議論は拾う）。
        val hasChat = try {
            chatMessages.hasMessages(sessionId)
        } catch (_: Exception) {
            false
        }
        if (summaryEnabled && (text.isNotBlank() || hasChat)) {
            jobs.enqueue(
                JobTypes.GENERATE_SUMMARY,
                buildJsonObject { put("sessionId", sessionId.toString()) },
                "${JobTypes.GENERATE_SUMMARY}:$sessionId",
                sessionId = sessionId,
            )
        }
    }

    /**
     * Stores one speaker's segments (already on the session timeline) without touching other speakers' rows.
     * When every speaker in [totalSpeakers] has finished, the full text is rebuilt and the summary job queued.
     * Returns true if the transcript was completed by this call.
     */
    fun saveTrackTranscript(
        sessionId: UUID,
        userId: ULong,
        language: String?,
        model: String,
        segments: List<TranscriptSegment>,
        totalSpeakers: Int,
        summaryEnabled: Boolean,
    ): Boolean = transaction(database) {
        val id = transcripts.ensure(sessionId, language, model)
        transcripts.replaceSegments(id, userId, segments)
        if (transcripts.completedTrackCount(id) < totalSpeakers) return@transaction false
        val text = transcripts.rebuildText(id)
        val hasChat = try {
            chatMessages.hasMessages(sessionId)
        } catch (_: Exception) {
            false
        }
        if (summaryEnabled && (text.isNotBlank() || hasChat)) {
            jobs.enqueue(
                JobTypes.GENERATE_SUMMARY,
                buildJsonObject { put("sessionId", sessionId.toString()) },
                "${JobTypes.GENERATE_SUMMARY}:$sessionId",
                sessionId = sessionId,
            )
        }
        true
    }

    /**
     * Stores one uploaded segment's transcript while the session is still recording.
     * Rows are scoped to the segment window so retries converge without touching other windows.
     * Queues a provisional summary (unique key per segment) unless one is already outstanding.
     */
    fun saveLiveSegment(
        sessionId: UUID,
        userId: ULong,
        windowStart: Long,
        windowEnd: Long,
        language: String?,
        model: String,
        segments: List<TranscriptSegment>,
        summaryLiveEnabled: Boolean,
        segmentSeqNo: Long,
    ): Unit = transaction(database) {
        // 完了後の全体転写と競合したら暫定側を捨てる。遅延した暫定ジョブが確定稿を汚さないための二重防御。
        when (sessions.find(sessionId)?.status) {
            RecordingStatus.COMPLETED, RecordingStatus.FAILED -> return@transaction
            else -> Unit
        }
        val id = transcripts.ensure(sessionId, language, model)
        transcripts.replaceWindow(id, userId, windowStart, windowEnd, segments)
        val text = transcripts.rebuildText(id)
        if (summaryLiveEnabled && text.isNotBlank() &&
            !jobs.hasOutstanding(sessionId, JobTypes.GENERATE_SUMMARY)
        ) {
            jobs.enqueue(
                JobTypes.GENERATE_SUMMARY,
                buildJsonObject { put("sessionId", sessionId.toString()) },
                "${JobTypes.GENERATE_SUMMARY}:$sessionId:live:$segmentSeqNo",
                sessionId = sessionId,
            )
        }
    }

    override fun close() {
        TransactionManager.closeAndUnregister(database)
        pool.close()
    }

    companion object {
        fun open(config: DatabaseConfig = DatabaseConfig.fromEnvironment()): MariaDbPersistence =
            open(config, readOnly = false)

        /** Opens an existing schema using a read-only connection pool, without running Flyway. */
        fun openReadOnly(config: DatabaseConfig): MariaDbPersistence = open(config, readOnly = true)

        private fun open(config: DatabaseConfig, readOnly: Boolean): MariaDbPersistence {
            val pool = HikariDataSource(config.hikariConfig().apply { isReadOnly = readOnly })
            val searchMax = System.getenv("VORELIS_SEARCH_MAX_RESULTS")?.let {
                requireNotNull(it.toIntOrNull()?.takeIf { n -> n >= 1 }) { "Invalid VORELIS_SEARCH_MAX_RESULTS" }
            } ?: SearchRepository.DEFAULT_MAX_RESULTS
            try {
                if (!readOnly) Flyway.configure().dataSource(pool).load().migrate()
                return MariaDbPersistence(pool, Database.connect(pool), searchMax)
            } catch (failure: Throwable) {
                pool.close()
                throw failure
            }
        }
    }
}
