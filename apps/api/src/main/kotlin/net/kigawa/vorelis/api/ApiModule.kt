package net.kigawa.vorelis.api

import io.ktor.http.ContentType
import io.micrometer.core.instrument.config.MeterFilter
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
import io.ktor.server.request.httpMethod
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.RoutingContext
import io.ktor.server.routing.get
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import net.kigawa.vorelis.auth.DiscordAuthorization
import net.kigawa.vorelis.auth.DiscordOAuthClient
import net.kigawa.vorelis.auth.SessionClaims
import net.kigawa.vorelis.auth.SessionTokens
import net.kigawa.vorelis.metrics.isAuthorizedMetricsRequest
import net.kigawa.vorelis.persistence.RecordingSession
import net.kigawa.vorelis.storage.api.ExportKey
import java.time.Duration
import java.util.UUID

private val downloadLifetime = Duration.ofMinutes(5)

internal fun Application.apiModule(
    web: WebConfig,
    authorization: DiscordAuthorization,
    tokens: SessionTokens,
    oauth: DiscordOAuthClient,
    reads: RecordingReads,
    signDownload: suspend (ExportKey, Duration, Boolean) -> String,
) = apiModule(web, authorization, tokens, oauth, reads, ApiMetrics(), signDownload)

internal fun Application.apiModule(
    web: WebConfig,
    authorization: DiscordAuthorization,
    tokens: SessionTokens,
    oauth: DiscordOAuthClient,
    reads: RecordingReads,
    metrics: ApiMetrics,
    signDownload: suspend (ExportKey, Duration, Boolean) -> String,
) {
    val logger = environment.log
    install(ContentNegotiation) { json() }
    install(MicrometerMetrics) {
        // The default "address" tag comes from the client-controlled Host header, so drop it.
        metrics.registry.config().meterFilter(MeterFilter.ignoreTags("address"))
        registry = metrics.registry
        // JVM binders are added by newPrometheusRegistry(); avoid registering them twice.
        meterBinders = emptyList()
    }
    install(CallLogging) {
        format { call -> "${call.request.httpMethod.value} ${call.response.status()?.value ?: "-"}" }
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
            discordAuthRoutes(web, authorization, tokens, oauth, reads, cookies)
            authenticatedGet("/me", tokens, cookies) { session ->
                val guilds = withContext(Dispatchers.IO) {
                    reads.guildsByIds(session.guildIds.mapTo(mutableSetOf(), UUID::fromString))
                }
                call.respond(MeResponse(session.userId, session.guildIds, guilds.map(::GuildResponse)))
            }
            authenticatedGet("/recordings", tokens, cookies) { session ->
                val query = call.request.queryParameters
                val guildId = parseUuid(query["guildId"])
                requireGuild(session, guildId)
                val limit = query["limit"]?.let { it.toIntOrNull()?.takeIf { n -> n in 1..100 } ?: throw badRequest() } ?: 100
                val offset = query["offset"]?.let { it.toLongOrNull()?.takeIf { n -> n >= 0 } ?: throw badRequest() } ?: 0L
                val summaries = withContext(Dispatchers.IO) {
                    val recordings = reads.recordings(guildId, limit, offset)
                    val counts = reads.participantCounts(recordings.map { it.id })
                    recordings.map { RecordingSummary(it, counts[it.id] ?: 0) }
                }
                call.respond(summaries)
            }
            authenticatedGet("/recordings/{id}", tokens, cookies) { session ->
                val id = parseUuid(call.parameters["id"])
                val detail = withContext(Dispatchers.IO) {
                    val recording = reads.authorizedRecording(id, session)
                    val channel = reads.channel(recording.channelId)?.takeIf { it.guildId == recording.guildId }
                        ?: throw notFound()
                    RecordingDetail(
                        id.toString(), ChannelResponse(channel), recording.status,
                        recording.startedAt?.toString(), recording.endedAt?.toString(),
                        reads.participants(id).map(::ParticipantResponse), reads.tracks(id).map(::TrackResponse),
                        reads.segmentCount(id), reads.exports(id).map(::ExportResponse),
                    )
                }
                call.respond(detail)
            }
            authenticatedGet("/recordings/{id}/transcript", tokens, cookies) { session ->
                val id = parseUuid(call.parameters["id"])
                val transcript = withContext(Dispatchers.IO) {
                    reads.authorizedRecording(id, session)
                    reads.transcript(id) ?: throw notFound()
                }
                call.respond(TranscriptResponse(transcript))
            }
            authenticatedGet("/recordings/{id}/summary", tokens, cookies) { session ->
                val id = parseUuid(call.parameters["id"])
                val summary = withContext(Dispatchers.IO) {
                    reads.authorizedRecording(id, session)
                    reads.summary(id) ?: throw notFound()
                }
                call.respond(SummaryResponse(summary))
            }
            authenticatedGet("/recordings/{id}/exports/{exportId}/download", tokens, cookies) { session ->
                val id = parseUuid(call.parameters["id"])
                val exportId = parseUuid(call.parameters["exportId"])
                val attachment = when (call.request.queryParameters["disposition"]) {
                    null, "inline" -> false
                    "attachment" -> true
                    else -> throw badRequest()
                }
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
                call.respond(DownloadResponse(signDownload(key, downloadLifetime, attachment), downloadLifetime.seconds))
            }
            authenticatedGet("/guilds/{guildId}/channels", tokens, cookies) { session ->
                val guildId = parseUuid(call.parameters["guildId"])
                requireGuild(session, guildId)
                val channels = withContext(Dispatchers.IO) { reads.channels(guildId).map(::ChannelResponse) }
                call.respond(channels)
            }
        }
    }
}

private fun Route.authenticatedGet(
    path: String,
    tokens: SessionTokens,
    cookies: AuthCookies,
    handler: suspend RoutingContext.(SessionClaims) -> Unit,
) {
    get(path) {
        val header = call.request.headers[HttpHeaders.Authorization]
        val token = if (header == null) {
            cookies.readSession(call)
        } else {
            header.takeIf { it.startsWith("Bearer ", ignoreCase = true) }?.substring(7)
        }
        val session = token?.let(tokens::verify) ?: throw ApiFailure(
            HttpStatusCode.Unauthorized, "unauthorized", "A valid session is required",
        )
        handler(session)
    }
}

private fun requireGuild(session: SessionClaims, guildId: UUID) {
    if (guildId.toString() !in session.guildIds) throw forbidden()
}

private fun RecordingReads.authorizedRecording(id: UUID, session: SessionClaims): RecordingSession =
    recording(id)?.takeIf { it.guildId.toString() in session.guildIds } ?: throw notFound()

private fun parseUuid(value: String?): UUID {
    val id = try {
        UUID.fromString(value ?: throw badRequest())
    } catch (_: IllegalArgumentException) {
        throw badRequest()
    }
    if (!id.toString().equals(value, ignoreCase = true)) throw badRequest()
    return id
}

internal class ApiFailure(val status: HttpStatusCode, val code: String, message: String) : RuntimeException(message)

internal fun badRequest() = ApiFailure(HttpStatusCode.BadRequest, "bad_request", "Invalid request")

internal fun forbidden() = ApiFailure(HttpStatusCode.Forbidden, "forbidden", "Access denied")

private fun notFound() = ApiFailure(HttpStatusCode.NotFound, "not_found", "Resource not found")

private suspend fun ApplicationCall.respondError(failure: ApiFailure) {
    if (failure.status == HttpStatusCode.Unauthorized) response.header(HttpHeaders.WWWAuthenticate, "Bearer")
    val body = Json.encodeToString(ErrorResponse(ErrorDetails(failure.code, failure.message.orEmpty())))
    respondText(body, ContentType.Application.Json, failure.status)
}
