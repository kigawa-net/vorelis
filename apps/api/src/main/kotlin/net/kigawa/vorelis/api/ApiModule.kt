package net.kigawa.vorelis.api

import io.ktor.http.ContentType
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.application.call
import io.ktor.server.application.install
import io.ktor.server.plugins.BadRequestException
import io.ktor.server.metrics.micrometer.MicrometerMetrics
import io.ktor.server.plugins.calllogging.CallLogging
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.server.plugins.origin
import io.ktor.server.request.httpMethod
import io.ktor.server.request.path
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytes
import io.ktor.server.response.respondOutputStream
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.RoutingContext
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.server.request.receiveText
import kotlinx.serialization.json.JsonPrimitive
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import net.kigawa.vorelis.auth.DiscordAuthorization
import net.kigawa.vorelis.auth.DiscordOAuthClient
import net.kigawa.vorelis.auth.SessionClaims
import net.kigawa.vorelis.auth.SessionTokens
import net.kigawa.vorelis.metrics.isAuthorizedMetricsRequest
import net.kigawa.vorelis.persistence.summarize
import net.kigawa.vorelis.persistence.RecordingSession
import net.kigawa.vorelis.persistence.JobStatus
import net.kigawa.vorelis.persistence.RecordingStatus
import net.kigawa.vorelis.persistence.SearchRepository
import net.kigawa.vorelis.storage.api.ExportKey
import java.time.Duration
import java.time.Instant
import java.util.UUID

private val downloadLifetime = Duration.ofMinutes(5)
private val liveStatuses = setOf(
    RecordingStatus.RECORDING, RecordingStatus.RECONNECTING, RecordingStatus.CONNECTING,
)
/** Post-processing older than this with no job left to run is reported as stuck (matches the Prometheus rule). */
private val stuckProcessingMillis = Duration.ofMinutes(15)

/** Reads byte ranges of a stored export so audio players can seek without downloading the whole file. */
internal interface ExportRangeReader {
    suspend fun size(key: ExportKey): Long
    suspend fun read(key: ExportKey, firstByte: Long, lastByte: Long): ByteArray
}

/** Streams a byte range of a stored export without buffering the whole object in memory. */
internal interface ExportStreamer {
    suspend fun stream(key: ExportKey, firstByte: Long, lastByte: Long, sink: suspend (ByteArray) -> Unit)
}

internal fun Application.apiModule(
    web: WebConfig,
    authorization: DiscordAuthorization,
    tokens: SessionTokens,
    oauth: DiscordOAuthClient,
    reads: RecordingReads,
    loadExport: suspend (ExportKey) -> ByteArray = { throw notFound() },
    exportRange: ExportRangeReader? = null,
    exportStreamer: ExportStreamer? = null,
    signDownload: suspend (ExportKey, Duration, Boolean) -> String,
) = apiModule(
    web, authorization, tokens, oauth, reads, ApiMetrics(),
    loadExport = loadExport, exportRange = exportRange, exportStreamer = exportStreamer, signDownload = signDownload,
)

internal fun Application.apiModule(
    web: WebConfig,
    authorization: DiscordAuthorization,
    tokens: SessionTokens,
    oauth: DiscordOAuthClient,
    reads: RecordingReads,
    metrics: ApiMetrics,
    auditSink: AuditSink = AuditSink.None,
    rateLimiter: RateLimiter = RateLimiter(),
    trustedProxyHops: Int = 0,
    deletions: RecordingDeletionQueue = RecordingDeletionQueue.Unconfigured,
    requeues: RecordingRequeue = RecordingRequeue.Unconfigured,
    policies: PolicyStore = PolicyStore.Unconfigured,
    settings: SettingsResponse = SettingsResponse.fromEnvironment(emptyMap()),
    tracer: io.opentelemetry.api.trace.Tracer? = null,
    loadExport: suspend (ExportKey) -> ByteArray = { throw notFound() },
    exportRange: ExportRangeReader? = null,
    exportStreamer: ExportStreamer? = null,
    signDownload: suspend (ExportKey, Duration, Boolean) -> String,
) {
    val logger = environment.log
    val audit = SafeAuditSink(auditSink, logger)
    install(ContentNegotiation) { json() }
    install(MicrometerMetrics) {
        // "address" の除去は newPrometheusRegistry() でメーター登録前に設定済み。
        registry = metrics.registry
        // JVM binders are added by newPrometheusRegistry(); avoid registering them twice.
        meterBinders = emptyList()
    }
    install(ApiTracing) { this.tracer = tracer }
    install(CallLogging) {
        format { call ->
            val trace = call.traceId()?.let { " trace_id=$it" } ?: ""
            "${call.request.httpMethod.value} ${call.response.status()?.value ?: "-"}$trace"
        }
    }
    install(StatusPages) {
        exception<ApiFailure> { call, failure -> call.respondError(failure) }
        exception<BadRequestException> { call, _ -> call.respondError(badRequest()) }
        exception<Exception> { call, failure ->
            if (failure is CancellationException) throw failure
            logger.error("API request failed ({})", failure.javaClass.simpleName)
            call.respondError(ApiFailure(HttpStatusCode.InternalServerError, "internal_error", "Internal server error"))
        }
        status(HttpStatusCode.NotFound) { call, _ -> call.respondError(notFound()) }
        status(HttpStatusCode.MethodNotAllowed) { call, status ->
            call.respondError(ApiFailure(status, "method_not_allowed", "Method not allowed"))
        }
        status(HttpStatusCode.NotAcceptable) { call, status ->
            call.respondError(ApiFailure(status, "not_acceptable", "Unsupported response format"))
        }
    }
    intercept(ApplicationCallPipeline.Plugins) {
        call.response.header(HttpHeaders.CacheControl, "no-store")
        call.response.header("Referrer-Policy", "no-referrer")
    }

    val cookies = AuthCookies(web.secureCookies)
    intercept(ApplicationCallPipeline.Plugins) {
        val path = call.request.path()
        // /grafana/auth は nginx の auth_request が Grafana の全リクエストごとに呼ぶ内部判定。
        // 1 リクエスト 1 回の HMAC 検証（権限ありの場合のみ DB 1 クエリ）なので上限対象外にする。
        if (path == "/healthz" || path == "/metrics" || path == "/api/v1/grafana/auth") return@intercept
        val session = readSession(call, tokens, cookies)
        val decision = if (session != null) {
            rateLimiter.checkUser(session.userId)
        } else {
            rateLimiter.checkAnonymous(
                clientIp(call.request.origin.remoteAddress, call.request.headers.getAll("X-Forwarded-For").orEmpty(), trustedProxyHops),
            )
        }
        if (decision is RateLimitDecision.Limited) {
            call.response.header(HttpHeaders.RetryAfter, decision.retryAfterSeconds.toString())
            call.respondError(ApiFailure(HttpStatusCode.TooManyRequests, "rate_limited", "Too many requests"))
            finish()
        }
    }
    routing {
        get("/healthz") { call.respond(HealthResponse("ok")) }
        get("/metrics") {
            val token = metrics.token
            val registry = metrics.registry as? PrometheusMeterRegistry
            when {
                token == null || registry == null -> throw notFound()
                !isAuthorizedMetricsRequest(
                    token, call.request.headers[HttpHeaders.Authorization], call.request.headers["X-Metrics-Token"],
                ) -> {
                    call.response.header(HttpHeaders.WWWAuthenticate, "Bearer")
                    throw ApiFailure(HttpStatusCode.Unauthorized, "unauthorized", "A valid metrics token is required")
                }
                else -> call.respondText(registry.scrape(), ContentType.parse("text/plain; version=0.0.4; charset=utf-8"))
            }
        }
        route("/api/v1") {
            discordAuthRoutes(web, authorization, tokens, oauth, reads, cookies, audit)
            // nginx auth_request が /grafana/ の毎リクエストで叩く内部判定（GET・Cookie のみ）。
            // 204 のときだけ X-WEBAUTH-USER を返し、nginx がそれを Grafana の auth proxy へ渡す。
            // 許可条件は「Bot を知る Guild のいずれかで MANAGE_GUILD/ADMINISTRATOR を持つ」。
            get("/grafana/auth") {
                val token = readSession(call, tokens, cookies) ?: throw ApiFailure(
                    HttpStatusCode.Unauthorized, "unauthorized", "A valid session is required",
                )
                val session = resolveMembership(reads, token)
                if (session.manageGuildIds.isEmpty()) {
                    audit.denied(session, "/api/v1/grafana/auth", Denial("grafana_not_manage"))
                    throw ApiFailure(HttpStatusCode.Forbidden, "forbidden", "Access denied")
                }
                call.response.header("X-WEBAUTH-USER", session.userId)
                call.respond(HttpStatusCode.NoContent)
            }
            authenticatedGet(reads, "/me", tokens, cookies, audit) { session ->
                val guilds = withContext(Dispatchers.IO) {
                    reads.guildsByIds(session.guildIds.mapTo(mutableSetOf(), UUID::fromString))
                }
                call.respond(MeResponse(session.userId, session.guildIds, guilds.map(::GuildResponse), session.manageGuildIds))
            }
            authenticatedGet(reads, "/settings", tokens, cookies, audit) { _ ->
                call.respond(settings)
            }
            authenticatedGet(reads, "/live", tokens, cookies, audit) { session ->
                val guildIds = session.guildIds.mapTo(mutableSetOf(), UUID::fromString)
                val live = withContext(Dispatchers.IO) {
                    val guilds = reads.guildsByIds(guildIds).associateBy { it.id }
                    val recordings = reads.liveSessions(guildIds, liveStatuses, 100)
                    val orphanedIds = reads.orphanedSessions(recordings.map { it.id }, Instant.now())
                    recordings.mapNotNull { recording ->
                        val guild = guilds[recording.guildId] ?: return@mapNotNull null
                        val channel = reads.channel(recording.channelId)
                            ?.takeIf { it.guildId == recording.guildId } ?: return@mapNotNull null
                        LiveSessionResponse(
                            recording.id.toString(), guild.id.toString(), guild.name,
                            channel.id.toString(), channel.name, recording.status,
                            recording.startedAt?.toString(), recording.id in orphanedIds,
                        )
                    }
                }
                call.respond(live)
            }
            // Cross-guild view of stalled post-processing, so a stuck recording is visible without
            // opening each guild's list (the per-guild filter lives on /recordings?stuck=true).
            authenticatedGet(reads, "/stuck", tokens, cookies, audit) { session ->
                val guildIds = session.guildIds.mapTo(mutableSetOf(), UUID::fromString)
                val stuck = withContext(Dispatchers.IO) {
                    val cutoff = Instant.now().minus(stuckProcessingMillis)
                    val guilds = reads.guildsByIds(guildIds).associateBy { it.id }
                    reads.stuckSessions(guildIds, cutoff, 100).mapNotNull { recording ->
                        val guild = guilds[recording.guildId] ?: return@mapNotNull null
                        val channel = reads.channel(recording.channelId)
                            ?.takeIf { it.guildId == recording.guildId } ?: return@mapNotNull null
                        StuckSessionResponse(
                            recording.id.toString(), guild.id.toString(), guild.name,
                            channel.id.toString(), channel.name, recording.status,
                            recording.endedAt?.toString(),
                        )
                    }
                }
                call.respond(stuck)
            }
            authenticatedGet(reads, "/recordings", tokens, cookies, audit) { session ->
                val query = call.request.queryParameters
                val guildId = parseUuid(query["guildId"])
                requireGuild(session, guildId)
                val limit = query["limit"]?.let { it.toIntOrNull()?.takeIf { n -> n in 1..100 } ?: throw badRequest() } ?: 100
                val offset = query["offset"]?.let { it.toLongOrNull()?.takeIf { n -> n >= 0 } ?: throw badRequest() } ?: 0L
                val statuses = query["status"]?.let(::parseStatuses)
                val hasTranscript = query["hasTranscript"]?.let {
                    when (it.lowercase()) { "true" -> true; "false" -> false; else -> throw badRequest() }
                }
                val stuck = query["stuck"]?.let {
                    when (it.lowercase()) { "true" -> true; "false" -> false; else -> throw badRequest() }
                }
                val silent = query["silent"]?.let {
                    when (it.lowercase()) { "true" -> true; "false" -> false; else -> throw badRequest() }
                }
                val failedJobs = query["failedJobs"]?.let {
                    when (it.lowercase()) { "true" -> true; "false" -> false; else -> throw badRequest() }
                }
                val summaries = withContext(Dispatchers.IO) {
                    val cutoff = Instant.now().minus(stuckProcessingMillis)
                    val recordings = if (statuses == null && hasTranscript == null && stuck == null && silent == null && failedJobs == null) {
                        reads.recordings(guildId, limit, offset)
                    } else {
                        reads.recordings(guildId, limit, offset, statuses, hasTranscript, stuck, cutoff, silent, failedJobs)
                    }
                    val counts = reads.participantCounts(recordings.map { it.id })
                    // Flag the rest too, so a stuck row is visible without switching to the filter.
                    val stuckIds = if (stuck == true) {
                        recordings.mapTo(mutableSetOf()) { it.id }
                    } else if (recordings.any { it.status == RecordingStatus.FINALIZING || it.status == RecordingStatus.PROCESSING }) {
                        reads.stuckProcessing(recordings.map { it.id }, cutoff)
                    } else {
                        emptySet()
                    }
                    // Same for live rows whose recorder is gone: they read as stalled either way,
                    // but only the orphaned ones will never resume on their own.
                    val orphanedIds = if (recordings.any { it.status in liveStatuses }) {
                        reads.orphanedSessions(
                            recordings.filter { it.status in liveStatuses }.map { it.id }, Instant.now(),
                        )
                    } else {
                        emptySet()
                    }
                    // Completed rows with tracks but no stored audio lost their capture; flag them
                    // even without the filter so the data loss is visible in the normal list.
                    val silentIds = if (silent == true) {
                        recordings.mapTo(mutableSetOf()) { it.id }
                    } else if (recordings.any { it.status == RecordingStatus.COMPLETED }) {
                        val completed = recordings.filter { it.status == RecordingStatus.COMPLETED }.map { it.id }
                        val segments = reads.segmentCounts(completed)
                        val tracks = reads.trackCounts(completed)
                        completed.filterTo(mutableSetOf()) { (segments[it] ?: 0) == 0L && (tracks[it] ?: 0) > 0 }
                    } else {
                        emptySet()
                    }
                    // Terminal rows with a permanently failed job are missing an artifact; flag them
                    // even without the filter so the loss is visible in the normal list.
                    val failedJobIds = if (failedJobs == true) {
                        recordings.mapTo(mutableSetOf()) { it.id }
                    } else if (recordings.any { it.status == RecordingStatus.COMPLETED || it.status == RecordingStatus.FAILED }) {
                        reads.failedJobs(recordings.map { it.id })
                    } else {
                        emptySet()
                    }
                    recordings.map {
                        RecordingSummary(it, counts[it.id] ?: 0, it.id in stuckIds, it.id in orphanedIds,
                            it.id in silentIds, it.id in failedJobIds)
                    }
                }
                call.respond(summaries)
            }
            authenticatedGet(reads, "/search", tokens, cookies, audit) { session ->
                val query = call.request.queryParameters
                val guildId = parseUuid(query["guildId"])
                requireGuild(session, guildId)
                val term = query["q"]?.trim()
                    ?.takeIf { it.codePointCount(0, it.length) in SearchRepository.MIN_QUERY_LENGTH..SearchRepository.MAX_QUERY_LENGTH }
                    ?: throw badRequest()
                val limit = query["limit"]?.let { it.toIntOrNull()?.takeIf { n -> n in 1..100 } ?: throw badRequest() } ?: 50
                val offset = query["offset"]?.let { it.toIntOrNull()?.takeIf { n -> n >= 0 } ?: throw badRequest() } ?: 0
                val hits = withContext(Dispatchers.IO) { reads.search(setOf(guildId), term, limit, offset).hits }
                call.respond(SearchResponse(term, hits.map(::SearchResultResponse)))
            }
            authenticatedGet(reads, "/search/summaries", tokens, cookies, audit) { session ->
                val query = call.request.queryParameters
                val guildId = parseUuid(query["guildId"])
                requireGuild(session, guildId)
                val term = query["q"]?.trim()
                    ?.takeIf { it.codePointCount(0, it.length) in SearchRepository.MIN_QUERY_LENGTH..SearchRepository.MAX_QUERY_LENGTH }
                    ?: throw badRequest()
                val limit = query["limit"]?.let { it.toIntOrNull()?.takeIf { n -> n in 1..100 } ?: throw badRequest() } ?: 50
                val offset = query["offset"]?.let { it.toIntOrNull()?.takeIf { n -> n >= 0 } ?: throw badRequest() } ?: 0
                val hits = withContext(Dispatchers.IO) { reads.searchSummaries(setOf(guildId), term, limit, offset).hits }
                call.respond(SummarySearchResponse(term, hits.map(::SummarySearchResultResponse)))
            }
            authenticatedGet(reads, "/recordings/{id}", tokens, cookies, audit) { session ->
                val id = parseUuid(call.parameters["id"])
                val detail = withContext(Dispatchers.IO) {
                    val recording = reads.authorizedRecording(id, session)
                    val channel = reads.channel(recording.channelId)?.takeIf { it.guildId == recording.guildId }
                        ?: throw notFound()
                    val gaps = reads.gaps(id)
                    // Live rows show 保持なし so the detail can offer 後処理を開始 (same rule as the list).
                    val orphaned = recording.status in liveStatuses &&
                        id in reads.orphanedSessions(listOf(id), Instant.now())
                    val tracks = reads.tracks(id).map(::TrackResponse)
                    val segmentCount = reads.segmentCount(id)
                    // Completed with received tracks but no stored audio: the capture was lost.
                    val silent = recording.status == RecordingStatus.COMPLETED &&
                        segmentCount == 0L && tracks.isNotEmpty()
                    RecordingDetail(
                        id.toString(), ChannelResponse(channel), recording.status,
                        recording.startedAt?.toString(), recording.endedAt?.toString(),
                        reads.participants(id).map(::ParticipantResponse), tracks,
                        segmentCount, reads.exports(id).map(::ExportResponse),
                        gaps.map(::GapResponse), GapSummaryResponse(gaps.summarize()),
                        reads.jobs(id).map(::JobResponse), orphaned, silent,
                    )
                }
                call.respond(detail)
            }
            authenticatedDelete(reads, "/recordings/{id}", tokens, cookies, audit) { session ->
                requireSameOrigin(call, web)
                val id = parseUuid(call.parameters["id"])
                withContext(Dispatchers.IO) {
                    val recording = reads.authorizedRecording(id, session)
                    if (recording.status != RecordingStatus.COMPLETED && recording.status != RecordingStatus.FAILED) {
                        throw ApiFailure(HttpStatusCode.Conflict, "recording_in_progress", "Recording is still in progress")
                    }
                    deletions.request(id)
                    audit.record(recording.guildId, session.userId.toULongOrNull(), AuditActions.RECORDING_DELETE_REQUESTED,
                        buildJsonObject { put("recordingId", id.toString()) })
                }
                call.respond(HttpStatusCode.Accepted, DeletionAcceptedResponse("accepted"))
            }
            // Stalled or permanently failed post-processing is otherwise only fixable by hand in processing_jobs.
            authenticatedPost(reads, "/recordings/{id}/requeue", tokens, cookies, audit) { session ->
                requireSameOrigin(call, web)
                val id = parseUuid(call.parameters["id"])
                val queued = withContext(Dispatchers.IO) {
                    val recording = reads.authorizedRecording(id, session)
                    val queued = requeues.request(id, recording.status, reads.jobs(id))
                    if (queued.isEmpty()) {
                        throw ApiFailure(
                            HttpStatusCode.Conflict, "nothing_to_requeue",
                            "No stalled or failed job to requeue for this recording",
                        )
                    }
                    audit.record(recording.guildId, session.userId.toULongOrNull(), AuditActions.RECORDING_REQUEUED,
                        buildJsonObject {
                            put("recordingId", id.toString())
                            put("jobTypes", queued.joinToString(","))
                        })
                    queued
                }
                call.respond(HttpStatusCode.Accepted, RequeueAcceptedResponse("accepted", queued))
            }
            // An orphaned live session never finishes on its own (no bot holds the lease): move it
            // into post-processing by hand. The orphan check is re-done here so a revived bot wins.
            authenticatedPost(reads, "/recordings/{id}/finish", tokens, cookies, audit) { session ->
                requireSameOrigin(call, web)
                val id = parseUuid(call.parameters["id"])
                withContext(Dispatchers.IO) {
                    val recording = reads.authorizedRecording(id, session)
                    if (recording.status !in liveStatuses ||
                        id !in reads.orphanedSessions(listOf(id), Instant.now())
                    ) {
                        throw ApiFailure(
                            HttpStatusCode.Conflict, "not_orphaned",
                            "Only a live session with no lease holder can be finished by hand",
                        )
                    }
                    if (reads.jobs(id).any { it.status == JobStatus.PENDING || it.status == JobStatus.RUNNING }) {
                        throw ApiFailure(
                            HttpStatusCode.Conflict, "jobs_running",
                            "Jobs are still running for this recording",
                        )
                    }
                    if (!reads.finishOrphaned(id, Instant.now(), recording.status)) {
                        throw ApiFailure(
                            HttpStatusCode.Conflict, "not_orphaned",
                            "The recording already left the live state",
                        )
                    }
                    audit.record(recording.guildId, session.userId.toULongOrNull(), AuditActions.RECORDING_FINISH_REQUESTED,
                        buildJsonObject { put("recordingId", id.toString()) })
                }
                call.respond(HttpStatusCode.Accepted, FinishAcceptedResponse("accepted"))
            }
            authenticatedGet(reads, "/recordings/{id}/transcript", tokens, cookies, audit) { session ->
                val id = parseUuid(call.parameters["id"])
                val (transcript, userNames) = withContext(Dispatchers.IO) {
                    reads.authorizedRecording(id, session)
                    val transcript = reads.transcript(id) ?: throw notFound()
                    transcript to reads.tracks(id)
                        .mapNotNull { track -> track.displayName?.let { track.userId.toString() to it } }
                        .toMap()
                }
                call.respond(TranscriptResponse(transcript, userNames))
            }
            authenticatedGet(reads, "/recordings/{id}/summary", tokens, cookies, audit) { session ->
                val id = parseUuid(call.parameters["id"])
                val summary = withContext(Dispatchers.IO) {
                    reads.authorizedRecording(id, session)
                    reads.summary(id) ?: throw notFound()
                }
                call.respond(SummaryResponse(summary))
            }
            authenticatedGet(reads, "/recordings/{id}/chat", tokens, cookies, audit) { session ->
                val id = parseUuid(call.parameters["id"])
                val messages = withContext(Dispatchers.IO) {
                    reads.authorizedRecording(id, session)
                    reads.chatMessages(id)
                }
                call.respond(messages.map(::ChatMessageResponse))
            }
            // ブラウザから直接 S3 へ行けない構成（クラスタ内エンドポイント）でも再生・ダウンロードできるよう、
            // API がオブジェクトを中継する。外部公開の S3 がある場合は download（署名付き URL）を使えばよい。
            authenticatedGet(reads, "/recordings/{id}/exports/{exportId}/content", tokens, cookies, audit) { session ->
                val id = parseUuid(call.parameters["id"])
                val exportId = parseUuid(call.parameters["exportId"])
                val attachment = call.request.queryParameters["download"] == "1"
                val key = withContext(Dispatchers.IO) {
                    val recording = reads.authorizedRecording(id, session)
                    val export = reads.export(id, exportId) ?: throw notFound()
                    val channel = reads.channel(recording.channelId)?.takeIf { it.guildId == recording.guildId }
                        ?: throw notFound()
                    val guild = reads.guild(recording.guildId) ?: throw notFound()
                    ExportKey.parse(export.objectKey).takeIf {
                        it.sessionId == id && it.channelId == channel.discordId && it.guildId == guild.discordId
                    } ?: throw notFound()
                }
                if (attachment) {
                    call.response.header(HttpHeaders.ContentDisposition, "attachment; filename=\"${key.path}\"")
                }
                val total = if (exportRange != null) withContext(Dispatchers.IO) { exportRange.size(key) } else null
                if (total != null) call.response.header(HttpHeaders.AcceptRanges, "bytes")
                val requestedRange = call.request.headers[HttpHeaders.Range]
                val range = if (requestedRange != null && total != null) {
                    parseByteRange(requestedRange, total) ?: run {
                        call.response.header(HttpHeaders.ContentRange, "bytes */$total")
                        throw rangeNotSatisfiable()
                    }
                } else {
                    null
                }
                val firstByte = range?.firstByte ?: 0L
                val lastByte = range?.lastByte ?: total?.minus(1) ?: 0L
                val status = if (range != null) HttpStatusCode.PartialContent else HttpStatusCode.OK
                if (range != null) {
                    call.response.header(HttpHeaders.ContentRange, "bytes ${range.firstByte}-${range.lastByte}/$total")
                }
                if (exportStreamer != null && total != null && total > 0) {
                    // 長い録音を丸ごとメモリに載せない（API のメモリ上限は 512Mi）。
                    call.respondOutputStream(ContentType("audio", "ogg"), status, lastByte - firstByte + 1) {
                        exportStreamer.stream(key, firstByte, lastByte) { chunk -> write(chunk) }
                    }
                    return@authenticatedGet
                }
                val bytes = withContext(Dispatchers.IO) { loadExport(key) }
                call.respondBytes(bytes, ContentType("audio", "ogg"), status)
            }
            authenticatedGet(reads, "/recordings/{id}/exports/{exportId}/download", tokens, cookies, audit) { session ->
                val id = parseUuid(call.parameters["id"])
                val exportId = parseUuid(call.parameters["exportId"])
                val attachment = when (call.request.queryParameters["disposition"]) {
                    null, "inline" -> false
                    "attachment" -> true
                    else -> throw badRequest()
                }
                val (key, recording) = withContext(Dispatchers.IO) {
                    val recording = reads.authorizedRecording(id, session)
                    val export = reads.export(id, exportId) ?: throw notFound()
                    val channel = reads.channel(recording.channelId)?.takeIf { it.guildId == recording.guildId }
                        ?: throw notFound()
                    val guild = reads.guild(recording.guildId) ?: throw notFound()
                    ExportKey.parse(export.objectKey).takeIf {
                        it.sessionId == id && it.channelId == channel.discordId && it.guildId == guild.discordId
                    }?.let { it to recording } ?: throw notFound()
                }
                val url = signDownload(key, downloadLifetime, attachment)
                audit.record(recording.guildId, session.userId.toULongOrNull(), AuditActions.EXPORT_DOWNLOAD, buildJsonObject {
                    put("recordingId", id.toString())
                    put("exportId", exportId.toString())
                })
                call.respond(DownloadResponse(url, downloadLifetime.seconds))
            }
            authenticatedGet(reads, "/guilds/{guildId}/audit-logs", tokens, cookies, audit) { session ->
                val guildId = parseUuid(call.parameters["guildId"])
                requireManage(session, guildId)
                val query = call.request.queryParameters
                val limit = query["limit"]?.let { it.toIntOrNull()?.takeIf { n -> n in 1..200 } ?: throw badRequest() } ?: 50
                val offset = query["offset"]?.let { it.toLongOrNull()?.takeIf { n -> n >= 0 } ?: throw badRequest() } ?: 0L
                val action = query["action"]?.takeIf { it.isNotEmpty() }
                if (action != null && !auditActionPattern.matches(action)) throw badRequest()
                val from = query["from"]?.takeIf { it.isNotEmpty() }?.let(::parseInstant)
                val to = query["to"]?.takeIf { it.isNotEmpty() }?.let(::parseInstant)
                if (from != null && to != null && from >= to) throw badRequest()
                val logs = withContext(Dispatchers.IO) {
                    // A trailing "." selects a prefix such as "consent."; anything else is an exact match.
                    reads.auditLogs(guildId, limit, offset, action, action?.endsWith('.') == true, from, to)
                }
                call.respond(logs.map(::AuditLogResponse))
            }
            authenticatedGet(reads, "/guilds/{guildId}/policies", tokens, cookies, audit) { session ->
                val guildId = parseUuid(call.parameters["guildId"])
                requireManage(session, guildId)
                val response = withContext(Dispatchers.IO) { buildPoliciesResponse(guildId, policies.stored(guildId), reads.channels(guildId)) }
                call.respond(response)
            }
            authenticatedPut(reads, "/guilds/{guildId}/policies", tokens, cookies, audit) { session ->
                requireSameOrigin(call, web)
                val guildId = parseUuid(call.parameters["guildId"])
                requireManage(session, guildId)
                val update = parsePolicyUpdate(call.receiveText())
                withContext(Dispatchers.IO) {
                    val channelId = update.channelId
                    if (channelId != null && reads.channel(channelId)?.guildId != guildId) {
                        throw validationFailed(mapOf("channelId" to "channel does not belong to this guild"))
                    }
                    // An empty override means "follow the guild default", so it removes the row.
                    if (channelId != null && update.settings.isEmpty()) {
                        policies.deleteOverride(guildId, channelId)
                    } else {
                        policies.save(guildId, channelId, update.settings)
                    }
                    audit.record(guildId, session.userId.toULongOrNull(), AuditActions.POLICY_UPDATE, buildJsonObject {
                        channelId?.let { put("channelId", it.toString()) }
                        (update.settings["enabled"] as? JsonPrimitive)?.let { put("enabled", it) }
                    })
                    buildPoliciesResponse(guildId, policies.stored(guildId), reads.channels(guildId))
                }.let { call.respond(it) }
            }
            authenticatedGet(reads, "/guilds/{guildId}/channels", tokens, cookies, audit) { session ->
                val guildId = parseUuid(call.parameters["guildId"])
                requireGuild(session, guildId)
                val channels = withContext(Dispatchers.IO) { reads.channels(guildId).map(::ChannelResponse) }
                call.respond(channels)
            }
        }
    }
}

private fun readSession(call: ApplicationCall, tokens: SessionTokens, cookies: AuthCookies): SessionClaims? {
    val header = call.request.headers[HttpHeaders.Authorization]
    val token = if (header == null) {
        cookies.readSession(call)
    } else {
        header.takeIf { it.startsWith("Bearer ", ignoreCase = true) }?.substring(7)
    }
    return token?.let(tokens::verify)
}

private fun Route.authenticatedGet(
    reads: RecordingReads,
    path: String,
    tokens: SessionTokens,
    cookies: AuthCookies,
    audit: SafeAuditSink,
    handler: suspend RoutingContext.(SessionClaims) -> Unit,
) {
    get(path) { authenticated(reads, path, tokens, cookies, audit, handler) }
}

private fun Route.authenticatedPut(
    reads: RecordingReads,
    path: String,
    tokens: SessionTokens,
    cookies: AuthCookies,
    audit: SafeAuditSink,
    handler: suspend RoutingContext.(SessionClaims) -> Unit,
) {
    put(path) { authenticated(reads, path, tokens, cookies, audit, handler) }
}

/** CSRF defence for cookie-authenticated state changes: refuse cross-site fetches and foreign Origins. */
internal fun requireSameOrigin(call: ApplicationCall, web: WebConfig) {
    val origin = call.request.headers[HttpHeaders.Origin]
    if (call.request.headers["Sec-Fetch-Site"] == "cross-site" || (origin != null && origin != web.origin)) {
        throw forbidden()
    }
}

private fun Route.authenticatedDelete(
    reads: RecordingReads,
    path: String,
    tokens: SessionTokens,
    cookies: AuthCookies,
    audit: SafeAuditSink,
    handler: suspend RoutingContext.(SessionClaims) -> Unit,
) {
    delete(path) { authenticated(reads, path, tokens, cookies, audit, handler) }
}

private fun Route.authenticatedPost(
    reads: RecordingReads,
    path: String,
    tokens: SessionTokens,
    cookies: AuthCookies,
    audit: SafeAuditSink,
    handler: suspend RoutingContext.(SessionClaims) -> Unit,
) {
    post(path) { authenticated(reads, path, tokens, cookies, audit, handler) }
}

private suspend fun RoutingContext.authenticated(
    reads: RecordingReads,
    path: String,
    tokens: SessionTokens,
    cookies: AuthCookies,
    audit: SafeAuditSink,
    handler: suspend RoutingContext.(SessionClaims) -> Unit,
) {
    val token = readSession(call, tokens, cookies) ?: throw ApiFailure(
        HttpStatusCode.Unauthorized, "unauthorized", "A valid session is required",
    )
    val session = resolveMembership(reads, token)
    try {
        handler(session)
    } catch (failure: ApiFailure) {
        failure.denial?.let { audit.denied(session, "/api/v1$path", it) }
        throw failure
    }
}

/**
 * Maps the Discord guild IDs captured at login to internal IDs on every request. Resolving per request (instead of
 * trusting the IDs frozen into the token) makes guilds the bot joined after login visible without signing in again.
 * Only guilds the bot actually knows about are granted; Discord IDs the bot has not joined are ignored.
 * Sessions issued before Discord IDs were stored keep the internal IDs they carry.
 */
private suspend fun resolveMembership(reads: RecordingReads, session: SessionClaims): SessionClaims {
    if (session.discordGuildIds.isEmpty()) return session
    val discordIds = session.discordGuildIds.mapNotNullTo(mutableSetOf()) { it.toULongOrNull() }
    if (discordIds.isEmpty()) return session
    val known = withContext(Dispatchers.IO) { reads.guildsByDiscordIds(discordIds) }
    val guildIds = known.mapTo(mutableSetOf()) { it.id.toString() }
    val manageGuildIds = known
        .filter { it.discordId.toString() in session.manageDiscordGuildIds }
        .mapTo(mutableSetOf()) { it.id.toString() }
    return session.copy(guildIds = guildIds, manageGuildIds = manageGuildIds)
}

private fun requireGuild(session: SessionClaims, guildId: UUID) {
    if (guildId.toString() !in session.guildIds) {
        throw ApiFailure(HttpStatusCode.Forbidden, "forbidden", "Access denied", Denial("guild_not_member"))
    }
}

/** Guild membership plus Discord MANAGE_GUILD/ADMINISTRATOR as captured in the session at login. */
internal fun requireManage(session: SessionClaims, guildId: UUID) {
    requireGuild(session, guildId)
    if (guildId.toString() !in session.manageGuildIds) {
        throw ApiFailure(HttpStatusCode.Forbidden, "forbidden", "Access denied", Denial("guild_not_manage", guildId))
    }
}

private val auditActionPattern = Regex("[a-z0-9_.]{1,64}")

private fun parseInstant(value: String): java.time.Instant = try {
    java.time.Instant.parse(value)
} catch (_: java.time.format.DateTimeParseException) {
    try {
        java.time.OffsetDateTime.parse(value).toInstant()
    } catch (_: java.time.format.DateTimeParseException) {
        throw badRequest()
    }
}

private fun RecordingReads.authorizedRecording(id: UUID, session: SessionClaims): RecordingSession =
    recording(id)?.also {
        if (it.guildId.toString() !in session.guildIds) {
            throw ApiFailure(
                HttpStatusCode.NotFound, "not_found", "Resource not found", Denial("recording_other_guild", it.guildId, id),
            )
        }
    } ?: throw notFound()

private fun parseUuid(value: String?): UUID {
    val id = try {
        UUID.fromString(value ?: throw badRequest())
    } catch (_: IllegalArgumentException) {
        throw badRequest()
    }
    if (!id.toString().equals(value, ignoreCase = true)) throw badRequest()
    return id
}

internal class ApiFailure(
    val status: HttpStatusCode,
    val code: String,
    message: String,
    val denial: Denial? = null,
    val fields: Map<String, String>? = null,
) : RuntimeException(message)

internal fun parseStatuses(raw: String): Set<RecordingStatus> =
    raw.split(',').map { name ->
        RecordingStatus.entries.firstOrNull { it.name.equals(name.trim(), ignoreCase = true) } ?: throw badRequest()
    }.toSet()

internal fun badRequest() = ApiFailure(HttpStatusCode.BadRequest, "bad_request", "Invalid request")

internal fun rangeNotSatisfiable() =
    ApiFailure(HttpStatusCode.RequestedRangeNotSatisfiable, "range_not_satisfiable", "Requested range is not satisfiable")

/** A single inclusive byte range, as requested by an HTTP `Range` header. */
internal data class ByteRange(val firstByte: Long, val lastByte: Long)

/**
 * Parses a single `bytes=` range against [total]. Returns null when the header is malformed or unsatisfiable
 * (multiple ranges are not supported because audio players only need one).
 */
internal fun parseByteRange(header: String, total: Long): ByteRange? {
    val spec = header.trim()
    if (!spec.startsWith("bytes=", ignoreCase = true)) return null
    val part = spec.substring(6)
    if (part.contains(',')) return null
    val dash = part.indexOf('-')
    if (dash < 0) return null
    val first = part.substring(0, dash).trim()
    val last = part.substring(dash + 1).trim()
    if (first.isEmpty() && last.isEmpty()) return null
    if (total <= 0) return null
    return if (first.isEmpty()) {
        // bytes=-500: the last 500 bytes.
        val suffix = last.toLongOrNull()?.takeIf { it > 0 } ?: return null
        ByteRange(maxOf(0, total - suffix), total - 1)
    } else {
        val start = first.toLongOrNull()?.takeIf { it >= 0 } ?: return null
        if (start >= total) return null
        val end = if (last.isEmpty()) total - 1 else last.toLongOrNull()?.takeIf { it >= start } ?: return null
        ByteRange(start, minOf(end, total - 1))
    }
}

internal fun forbidden() = ApiFailure(HttpStatusCode.Forbidden, "forbidden", "Access denied")

private fun notFound() = ApiFailure(HttpStatusCode.NotFound, "not_found", "Resource not found")

internal suspend fun ApplicationCall.respondError(failure: ApiFailure) {
    if (failure.status == HttpStatusCode.Unauthorized) response.header(HttpHeaders.WWWAuthenticate, "Bearer")
    val body = Json.encodeToString(ErrorResponse(ErrorDetails(failure.code, failure.message.orEmpty(), failure.fields)))
    respondText(body, ContentType.Application.Json, failure.status)
}
