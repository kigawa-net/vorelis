package net.kigawa.vorelis.api

import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.request.post
import io.ktor.client.statement.bodyAsChannel
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.Url
import io.ktor.utils.io.toByteArray
import io.ktor.server.testing.testApplication
import net.kigawa.vorelis.auth.DiscordAuthorization
import net.kigawa.vorelis.auth.DiscordGuild
import net.kigawa.vorelis.auth.SessionTokens
import net.kigawa.vorelis.persistence.Channel
import net.kigawa.vorelis.persistence.Gap
import net.kigawa.vorelis.persistence.Guild
import net.kigawa.vorelis.persistence.Job
import net.kigawa.vorelis.persistence.JobStatus
import net.kigawa.vorelis.persistence.JobTypes
import net.kigawa.vorelis.persistence.RecordingExport
import net.kigawa.vorelis.persistence.RecordingParticipant
import net.kigawa.vorelis.persistence.RecordingSession
import net.kigawa.vorelis.persistence.RecordingStatus
import net.kigawa.vorelis.persistence.RecordingTrack
import net.kigawa.vorelis.storage.api.ExportKey
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.Duration
import java.time.Instant
import java.util.UUID

/** Realistic 18-digit Discord snowflakes, so cookie chunks reflect production token sizes. */
internal fun largeDiscordId(index: Int) = "12456386173475${20000 + index}"

class ApiRoutesTest {
    private val reads = FakeRecordingReads()
    private val oauth = FakeDiscordOAuth()
    private val tokens = SessionTokens(testSecret())
    private val authorization = DiscordAuthorization(testSecret(), "client", testWeb.callbackUri)
    private val session = tokens.issue("42", setOf(reads.guildA.id.toString()), setOf(reads.guildA.id.toString()))
    private val cookieName = "__Host-vorelis_session"
    private val sessionCookie = "$cookieName=$session"
    private val verifierName = "__Host-vorelis_oauth_verifier"
    private val signedUrl = "https://s3.example.test/signed"
    private val meResponse = MeResponse("42", setOf(reads.guildA.id.toString()), listOf(GuildResponse(reads.guildA)), setOf(reads.guildA.id.toString()))
    private var signCalls = 0
    private val exportBytes = byteArrayOf(1, 2, 3, 4, 5)

    private fun withApi(block: suspend io.ktor.server.testing.ApplicationTestBuilder.() -> Unit) = testApplication {
        application {
            apiModule(testWeb, authorization, tokens, oauth, reads, loadExport = { key ->
                assertEquals(reads.keyA, key)
                exportBytes
            }) { key, lifetime, attachment ->
                assertEquals(reads.keyA, key)
                assertEquals(Duration.ofMinutes(5), lifetime)
                signCalls++
                if (attachment) "$signedUrl?attachment" else signedUrl
            }
        }
        block()
    }

    @Test
    fun `health is public and auth accepts session cookie and bearer with bearer precedence`() = withApi {
        assertEquals(HealthResponse("ok"), client.get("/healthz").json<HealthResponse>())
        assertEquals(HttpStatusCode.OK, client.get("/healthz").status)
        assertError(client.get("/api/v1/me"), HttpStatusCode.Unauthorized, "unauthorized")
        assertError(client.get("/api/v1/me") {
            header(HttpHeaders.Cookie, sessionCookie)
            bearerAuth("invalid")
        }, HttpStatusCode.Unauthorized, "unauthorized")
        assertEquals(meResponse, client.get("/api/v1/me") { header(HttpHeaders.Cookie, sessionCookie) }.json<MeResponse>())
        assertEquals(meResponse, client.get("/api/v1/me") { bearerAuth(session) }.json<MeResponse>())
    }

    @Test
    fun `grafana auth gate admits only guild managers and names the caller`() = withApi {
        assertError(client.get("/api/v1/grafana/auth"), HttpStatusCode.Unauthorized, "unauthorized")
        val allowed = client.get("/api/v1/grafana/auth") { bearerAuth(session) }
        assertEquals(HttpStatusCode.NoContent, allowed.status)
        assertEquals("42", allowed.headers["X-WEBAUTH-USER"])
        val member = tokens.issue("42", setOf(reads.guildA.id.toString()))
        assertError(
            client.get("/api/v1/grafana/auth") { bearerAuth(member) },
            HttpStatusCode.Forbidden,
            "forbidden",
        )
    }

    @Test
    fun `lists paginate and reject unauthorized guilds or malformed input`() = withApi {
        val response = client.get("/api/v1/recordings?guildId=${reads.guildA.id}&limit=7&offset=3") { bearerAuth(session) }
        assertEquals(HttpStatusCode.OK, response.status)
        assertEquals(listOf(RecordingSummary(reads.recordingA, 1)), response.json<List<RecordingSummary>>())
        assertEquals(7 to 3L, reads.page)
        val guildA = "/api/v1/guilds/${reads.guildA.id}/channels"
        assertEquals(listOf(ChannelResponse(reads.channelA)), client.get(guildA) { bearerAuth(session) }.json<List<ChannelResponse>>())
        for (path in listOf("/api/v1/recordings?guildId=${reads.guildB.id}", "/api/v1/guilds/${reads.guildB.id}/channels")) {
            assertError(client.get(path) { bearerAuth(session) }, HttpStatusCode.Forbidden, "forbidden")
        }
        for (path in listOf("/api/v1/recordings?guildId=${reads.guildA.id}&limit=0", "/api/v1/recordings/not-a-uuid")) {
            assertError(client.get(path) { bearerAuth(session) }, HttpStatusCode.BadRequest, "bad_request")
        }
    }

    @Test
    fun `live overview lists only sessions in the caller guilds`() = withApi {
        assertError(client.get("/api/v1/live"), HttpStatusCode.Unauthorized, "unauthorized")
        val live = client.get("/api/v1/live") { bearerAuth(session) }.json<List<LiveSessionResponse>>()
        assertEquals(1, live.size)
        assertEquals(reads.recordingLive.id.toString(), live.single().id)
        assertEquals(reads.guildA.id.toString(), live.single().guildId)
        assertEquals("Guild A", live.single().guildName)
        assertEquals("voice-a", live.single().channelName)
        assertEquals(RecordingStatus.RECORDING, live.single().status)
    }

    @Test
    fun `search is scoped to the member guild and validates its input`() = withApi {
        val base = "/api/v1/search?guildId=${reads.guildA.id}"
        val ok = client.get("$base&q=%E4%BC%9A%E8%AD%B0%20&limit=5&offset=2") { bearerAuth(session) }
        assertEquals(HttpStatusCode.OK, ok.status)
        val body = ok.json<SearchResponse>()
        assertEquals("会議", body.query)
        assertEquals(reads.recordingA.id.toString(), body.results.single().recordingId)
        assertEquals("42", body.results.single().userId)
        assertEquals(1500L, body.results.single().startMillis)
        val call = reads.searchCalls.single()
        assertEquals(setOf(reads.guildA.id), call.guildIds)
        assertEquals(Triple("会議", 5, 2), Triple(call.query, call.limit, call.offset))
        client.get("$base&q=x") { bearerAuth(session) }
        assertEquals(50 to 0, reads.searchCalls.last().let { it.limit to it.offset })
        assertEquals(HttpStatusCode.OK, client.get("$base&q=${"a".repeat(100)}") { bearerAuth(session) }.status)
        val calls = reads.searchCalls.size
        for (bad in listOf("", "&q=", "&q=%20%20", "&q=${"a".repeat(101)}", "&q=x&limit=0", "&q=x&limit=101", "&q=x&offset=-1", "&q=x&limit=a")) {
            assertError(client.get("$base$bad") { bearerAuth(session) }, HttpStatusCode.BadRequest, "bad_request")
        }
        assertError(client.get("/api/v1/search?q=x") { bearerAuth(session) }, HttpStatusCode.BadRequest, "bad_request")
        assertError(client.get("/api/v1/search?guildId=${reads.guildB.id}&q=x") { bearerAuth(session) }, HttpStatusCode.Forbidden, "forbidden")
        assertError(client.get("$base&q=x"), HttpStatusCode.Unauthorized, "unauthorized")
        assertEquals(calls, reads.searchCalls.size)
    }

    @Test
    fun `summary search is scoped to the member guild and validates its input`() = withApi {
        val base = "/api/v1/search/summaries?guildId=${reads.guildA.id}"
        val ok = client.get("$base&q=%E8%AD%B0%E9%A1%8C%20&limit=5&offset=2") { bearerAuth(session) }
        assertEquals(HttpStatusCode.OK, ok.status)
        val body = ok.json<SummarySearchResponse>()
        assertEquals("議題", body.query)
        assertEquals(reads.recordingA.id.toString(), body.results.single().recordingId)
        assertEquals("mock-llm", body.results.single().model)
        val call = reads.summarySearchCalls.single()
        assertEquals(setOf(reads.guildA.id), call.guildIds)
        assertEquals(Triple("議題", 5, 2), Triple(call.query, call.limit, call.offset))
        client.get("$base&q=x") { bearerAuth(session) }
        assertEquals(50 to 0, reads.summarySearchCalls.last().let { it.limit to it.offset })
        val calls = reads.summarySearchCalls.size
        for (bad in listOf("", "&q=", "&q=%20%20", "&q=${"a".repeat(101)}", "&q=x&limit=0", "&q=x&limit=101", "&q=x&offset=-1", "&q=x&limit=a")) {
            assertError(client.get("$base$bad") { bearerAuth(session) }, HttpStatusCode.BadRequest, "bad_request")
        }
        assertError(client.get("/api/v1/search/summaries?q=x") { bearerAuth(session) }, HttpStatusCode.BadRequest, "bad_request")
        assertError(client.get("/api/v1/search/summaries?guildId=${reads.guildB.id}&q=x") { bearerAuth(session) }, HttpStatusCode.Forbidden, "forbidden")
        assertError(client.get("$base&q=x"), HttpStatusCode.Unauthorized, "unauthorized")
        assertEquals(calls, reads.summarySearchCalls.size)
    }

    @Test
    fun `export content is streamed through the API with an optional attachment header`() = withApi {
        val url = "/api/v1/recordings/${reads.recordingA.id}/exports/${reads.exportA.id}/content"
        val inline = client.get(url) { bearerAuth(session) }
        assertEquals(HttpStatusCode.OK, inline.status)
        assertTrue(inline.headers[HttpHeaders.ContentType]?.startsWith("audio/ogg") == true)
        assertEquals(exportBytes.toList(), inline.bodyAsChannel().toByteArray().toList())

        val attachment = client.get("$url?download=1") { bearerAuth(session) }
        assertEquals(HttpStatusCode.OK, attachment.status)
        assertEquals("attachment; filename=\"mix.ogg\"", attachment.headers[HttpHeaders.ContentDisposition])

        assertError(client.get(url), HttpStatusCode.Unauthorized, "unauthorized")
        assertError(client.get("$url") { bearerAuth(tokens.issue("43", setOf(reads.guildB.id.toString()))) },
            HttpStatusCode.NotFound, "not_found")
    }

    @Test
    fun `export content serves byte ranges so players can seek`() = testApplication {
        application {
            apiModule(
                testWeb, authorization, tokens, oauth, reads,
                loadExport = { exportBytes },
                signDownload = { _, _, _ -> signedUrl },
                exportRange = object : ExportRangeReader {
                    override suspend fun size(key: ExportKey): Long {
                        assertEquals(reads.keyA, key)
                        return exportBytes.size.toLong()
                    }

                    override suspend fun read(key: ExportKey, firstByte: Long, lastByte: Long): ByteArray {
                        assertEquals(reads.keyA, key)
                        return exportBytes.copyOfRange(firstByte.toInt(), lastByte.toInt() + 1)
                    }
                },
                exportStreamer = object : ExportStreamer {
                    override suspend fun stream(
                        key: ExportKey,
                        firstByte: Long,
                        lastByte: Long,
                        sink: suspend (ByteArray) -> Unit,
                    ) {
                        assertEquals(reads.keyA, key)
                        // 2 バイトずつ渡し、チャンク分割でも本文が壊れないことを確かめる。
                        var index = firstByte.toInt()
                        while (index <= lastByte.toInt()) {
                            val end = minOf(index + 2, lastByte.toInt() + 1)
                            sink(exportBytes.copyOfRange(index, end))
                            index = end
                        }
                    }
                },
            )
        }
        val url = "/api/v1/recordings/${reads.recordingA.id}/exports/${reads.exportA.id}/content"

        val partial = client.get(url) { bearerAuth(session); header(HttpHeaders.Range, "bytes=1-3") }
        assertEquals(HttpStatusCode.PartialContent, partial.status)
        assertEquals("bytes", partial.headers[HttpHeaders.AcceptRanges])
        assertEquals("bytes 1-3/5", partial.headers[HttpHeaders.ContentRange])
        assertEquals(listOf<Byte>(2, 3, 4), partial.bodyAsChannel().toByteArray().toList())

        val suffix = client.get(url) { bearerAuth(session); header(HttpHeaders.Range, "bytes=-2") }
        assertEquals(HttpStatusCode.PartialContent, suffix.status)
        assertEquals("bytes 3-4/5", suffix.headers[HttpHeaders.ContentRange])

        val openEnded = client.get(url) { bearerAuth(session); header(HttpHeaders.Range, "bytes=2-") }
        assertEquals("bytes 2-4/5", openEnded.headers[HttpHeaders.ContentRange])

        val beyondEnd = client.get(url) { bearerAuth(session); header(HttpHeaders.Range, "bytes=1-99") }
        assertEquals("bytes 1-4/5", beyondEnd.headers[HttpHeaders.ContentRange])

        val unsatisfiable = client.get(url) { bearerAuth(session); header(HttpHeaders.Range, "bytes=5-") }
        assertEquals(HttpStatusCode.RequestedRangeNotSatisfiable, unsatisfiable.status)
        assertEquals("bytes */5", unsatisfiable.headers[HttpHeaders.ContentRange])

        val full = client.get(url) { bearerAuth(session) }
        assertEquals(HttpStatusCode.OK, full.status)
        assertEquals("bytes", full.headers[HttpHeaders.AcceptRanges])
        assertEquals(exportBytes.toList(), full.bodyAsChannel().toByteArray().toList())
    }

    @Test
    fun `recording detail and downloads hide other guilds and exports from other sessions`() = withApi {
        val path = "/api/v1/recordings"
        val a = "$path/${reads.recordingA.id}"
        val b = "$path/${reads.recordingB.id}"
        val detail = client.get(a) { bearerAuth(session) }.json<RecordingDetail>()
        assertEquals(ChannelResponse(reads.channelA), detail.channel)
        assertEquals(RecordingStatus.COMPLETED, detail.status)
        assertEquals(reads.participants(reads.recordingA.id).map(::ParticipantResponse), detail.participants)
        assertEquals(reads.tracks(reads.recordingA.id).map(::TrackResponse), detail.tracks)
        assertEquals(2L, detail.segmentCount)
        assertEquals(listOf(ExportResponse(reads.exportA)), detail.exports)
        assertEquals(reads.gapsA.map(::GapResponse), detail.gaps)
        assertEquals(GapSummaryResponse(2, 2_040, 2_000), detail.gapSummary)
        assertEquals(listOf("MIX_AUDIO", "GENERATE_SUMMARY"), detail.jobs.map { it.type })
        assertEquals("COMPLETED", detail.jobs[0].status)
        assertEquals(false, detail.jobs[0].failed)
        assertEquals("FAILED", detail.jobs[1].status)
        assertEquals(true, detail.jobs[1].failed)
        assertEquals(null, detail.gaps[1].trackId)
        // Additive fields: the raw JSON carries them under stable names, and a session without gaps has an empty summary.
        val raw = client.get(a) { bearerAuth(session) }.bodyAsText()
        assertTrue("\"gapSummary\":{\"count\":2,\"totalMillis\":2040,\"longestMillis\":2000}" in raw, raw)
        assertTrue("\"trackId\":null" in raw.substringAfter("\"gaps\""), raw)

        val missing = client.get("$path/${UUID.randomUUID()}") { bearerAuth(session) }
        val foreign = client.get(b) { bearerAuth(session) }
        assertError(missing, HttpStatusCode.NotFound, "not_found")
        assertError(foreign, HttpStatusCode.NotFound, "not_found")
        assertEquals(missing.json<ErrorResponse>(), foreign.json<ErrorResponse>())
        for (denied in listOf(b, a)) {
            assertError(client.get("$denied/exports/${reads.exportB.id}/download") { bearerAuth(session) },
                HttpStatusCode.NotFound, "not_found")
        }
        assertEquals(0, signCalls)
        val download = client.get("$a/exports/${reads.exportA.id}/download") { bearerAuth(session) }
        assertEquals(HttpStatusCode.OK, download.status)
        assertEquals(DownloadResponse(signedUrl, 300), download.json<DownloadResponse>())
        val attachment = client.get("$a/exports/${reads.exportA.id}/download?disposition=attachment") { bearerAuth(session) }
        assertEquals(DownloadResponse("$signedUrl?attachment", 300), attachment.json<DownloadResponse>())
        assertEquals(2, signCalls)
    }

    @Test
    fun `login and callback bind state to browser and issue a cookie that logout clears`() = withApi {
        val browser = createClient { followRedirects = false }
        val login = browser.get("/api/v1/auth/discord/login") { parameter("redirect", "/return?from=oauth") }
        assertEquals(HttpStatusCode.Found, login.status)
        val url = Url(checkNotNull(login.headers[HttpHeaders.Location]))
        val verifierCookie = checkNotNull(login.headers[HttpHeaders.SetCookie])
        assertTrue(verifierCookie.startsWith("$verifierName="))
        assertCookieFlags(verifierCookie)

        suspend fun callback(cookie: String?) = browser.get("/api/v1/auth/discord/callback") {
            parameter("code", "test-code")
            parameter("state", url.parameters["state"])
            cookie?.let { header(HttpHeaders.Cookie, it) }
        }
        assertError(callback(null), HttpStatusCode.BadRequest, "bad_request")
        assertError(callback("$verifierName=${"a".repeat(43)}"), HttpStatusCode.BadRequest, "bad_request")
        assertEquals(0, oauth.exchangeCount)
        val result = callback(verifierCookie.substringBefore(';'))
        assertEquals(HttpStatusCode.Found, result.status)
        assertEquals("${testWeb.origin}/return?from=oauth", result.headers[HttpHeaders.Location])
        val setCookies = checkNotNull(result.headers.getAll(HttpHeaders.SetCookie))
        val issuedCookie = setCookies.single { it.startsWith("$cookieName=") }
        assertCookieFlags(issuedCookie)
        assertTrue(setCookies.single { it.startsWith("$verifierName=") }.contains("Max-Age=0", ignoreCase = true))
        assertEquals(verifierCookie.substringBefore(';').substringAfter('='), oauth.verifier)
        val me = browser.get("/api/v1/me") { header(HttpHeaders.Cookie, issuedCookie.substringBefore(';')) }
        assertEquals(meResponse, me.json<MeResponse>())

        val crossOrigin = browser.post("/api/v1/auth/logout") { header(HttpHeaders.Origin, "https://other.example") }
        assertError(crossOrigin, HttpStatusCode.Forbidden, "forbidden")
        val logout = browser.post("/api/v1/auth/logout") { header(HttpHeaders.Origin, testWeb.origin) }
        assertEquals(HttpStatusCode.NoContent, logout.status)
        val cleared = checkNotNull(logout.headers[HttpHeaders.SetCookie])
        assertTrue(cleared.startsWith("$cookieName=;"))
        assertTrue(cleared.contains("Max-Age=0", ignoreCase = true))
        assertCookieFlags(cleared)
    }

    @Test
    fun `open redirects are rejected and oauth failures are sanitized`() = withApi {
        val browser = createClient { followRedirects = false }
        for (invalid in listOf("https://other.example", "//other.example", "/%2fother.example", "/%5cother.example")) {
            val response = browser.get("/api/v1/auth/discord/login") { parameter("redirect", invalid) }
            assertError(response, HttpStatusCode.BadRequest, "bad_request")
        }
        val login = browser.get("/api/v1/auth/discord/login")
        val url = Url(checkNotNull(login.headers[HttpHeaders.Location]))
        val result = browser.get("/api/v1/auth/discord/callback") {
            parameter("state", url.parameters["state"])
            parameter("code", "unrecognized")
            header(HttpHeaders.Cookie, checkNotNull(login.headers[HttpHeaders.SetCookie]).substringBefore(';'))
        }
        assertError(result, HttpStatusCode.BadGateway, "discord_oauth_failed")
        assertEquals("Discord authorization failed", result.json<ErrorResponse>().error.message)
    }

    @Test
    fun `guilds the bot joins after login are visible without signing in again`() = withApi {
        val browser = createClient { followRedirects = false }
        val login = browser.get("/api/v1/auth/discord/login")
        val url = Url(checkNotNull(login.headers[HttpHeaders.Location]))
        val callback = browser.get("/api/v1/auth/discord/callback") {
            parameter("state", url.parameters["state"])
            parameter("code", "test-code")
            header(HttpHeaders.Cookie, checkNotNull(login.headers[HttpHeaders.SetCookie]).substringBefore(';'))
        }
        val cookie = checkNotNull(callback.headers.getAll(HttpHeaders.SetCookie))
            .single { it.startsWith(cookieName) }.substringBefore(';')

        // The bot joins Discord guild 999 only after this session was issued.
        reads.botJoinedUnknownGuild = true

        val me = browser.get("/api/v1/me") { header(HttpHeaders.Cookie, cookie) }.json<MeResponse>()
        assertEquals(setOf(reads.guildA.id.toString(), reads.guildC.id.toString()), me.guildIds)
        assertEquals(setOf(reads.guildA.id.toString()), me.manageGuildIds)
        assertEquals(
            setOf(reads.guildA.id.toString(), reads.guildC.id.toString()),
            me.guilds.map { it.id }.toSet(),
        )
        val recordings = browser.get("/api/v1/recordings?guildId=${reads.guildC.id}") { header(HttpHeaders.Cookie, cookie) }
        assertEquals(HttpStatusCode.OK, recordings.status)
    }

    @Test
    fun `large guild memberships survive cookie issuance and logout clears every chunk`() = withApi {
        reads.largeGuildMembership = true
        oauth.guilds = (1000 until 1200).map { DiscordGuild(largeDiscordId(it), "32") }
        val browser = createClient { followRedirects = false }
        val login = browser.get("/api/v1/auth/discord/login")
        val url = Url(checkNotNull(login.headers[HttpHeaders.Location]))
        val callback = browser.get("/api/v1/auth/discord/callback") {
            parameter("state", url.parameters["state"])
            parameter("code", "test-code")
            header(HttpHeaders.Cookie, checkNotNull(login.headers[HttpHeaders.SetCookie]).substringBefore(';'))
        }
        val chunks = checkNotNull(callback.headers.getAll(HttpHeaders.SetCookie)).filter { it.startsWith(cookieName) }
        assertTrue(chunks.size in 2..4, "expected the session to span cookie chunks, got ${chunks.size}")
        assertTrue(chunks.all { it.length < 4096 })
        val cookieHeader = chunks.joinToString("; ") { it.substringBefore(';') }
        val me = browser.get("/api/v1/me") { header(HttpHeaders.Cookie, cookieHeader) }
        val membership = me.json<MeResponse>()
        assertEquals(200, membership.guildIds.size)
        assertEquals(SessionTokens.MAX_MANAGE_GUILDS, membership.manageGuildIds.size)
        assertEquals(membership.guildIds, membership.guilds.map { it.id }.toSet())
        val logout = browser.post("/api/v1/auth/logout") { header(HttpHeaders.Cookie, cookieHeader) }
        assertEquals(chunks.size, checkNotNull(logout.headers.getAll(HttpHeaders.SetCookie)).count {
            it.contains("Max-Age=0", ignoreCase = true)
        })
    }

    private fun assertCookieFlags(cookie: String) {
        for (flag in listOf("HttpOnly", "SameSite=Lax", "Secure", "Path=/")) {
            assertTrue(cookie.contains("; $flag", ignoreCase = true))
        }
    }

    @Test
    fun `transcript and summary require a session and a valid recording ID`() = withApi {
        for (artifact in listOf("transcript", "summary")) {
            val path = "/api/v1/recordings/${reads.recordingA.id}/$artifact"
            assertError(client.get(path), HttpStatusCode.Unauthorized, "unauthorized")
            assertError(client.get("/api/v1/recordings/invalid/$artifact") { bearerAuth(session) },
                HttpStatusCode.BadRequest, "bad_request")
            assertError(client.get(path) { bearerAuth(session) }, HttpStatusCode.NotFound, "not_found")
        }
    }

    internal class FakeRecordingReads : RecordingReads {
        val guildA = Guild(UUID.randomUUID(), 101u, "Guild A")
        val guildB = Guild(UUID.randomUUID(), 102u, "Guild B")
        /** A guild the bot has joined; hidden until [botJoinedUnknownGuild] so the session predates it. */
        val guildC = Guild(UUID.randomUUID(), 999u, "Guild C")
        var botJoinedUnknownGuild = false
        val channelA = Channel(UUID.randomUUID(), guildA.id, 201u, "voice-a")
        val channelB = Channel(UUID.randomUUID(), guildB.id, 202u, "voice-b")
        private val now = Instant.parse("2026-01-01T00:00:00Z")
        val recordingA = RecordingSession(UUID.randomUUID(), guildA.id, channelA.id, RecordingStatus.COMPLETED, now, now, now)
        val recordingB = RecordingSession(UUID.randomUUID(), guildB.id, channelB.id, RecordingStatus.IDLE, now, null, null)
        val recordingLive = RecordingSession(
            UUID.randomUUID(), guildA.id, channelA.id, RecordingStatus.RECORDING, now, now, null,
        )
        val recordingLiveB = RecordingSession(
            UUID.randomUUID(), guildB.id, channelB.id, RecordingStatus.RECORDING, now, now, null,
        )
        val keyA = ExportKey(guildA.discordId, channelA.discordId, recordingA.id, "mix.ogg")
        val exportA = RecordingExport(UUID.randomUUID(), recordingA.id, null, "ogg", keyA.toString(), 10, now)
        val exportB = RecordingExport(UUID.randomUUID(), recordingB.id, null, "ogg", "placeholder", 10, now)
        private val participant = RecordingParticipant(UUID.randomUUID(), 42u, now, now)
        private val track = RecordingTrack(UUID.randomUUID(), recordingA.id, 42u, 1u, 2)
        var page: Pair<Int, Long>? = null
        var largeGuildMembership = false
        private val largeGuilds by lazy {
            List(200) { index -> guildA.copy(id = UUID.randomUUID(), discordId = largeDiscordId(1000 + index).toULong()) }
        }

        override fun guildsByDiscordIds(ids: Set<ULong>): List<Guild> {
            if (largeGuildMembership) return largeGuilds
            val known = listOfNotNull(guildA, guildB, guildC.takeIf { botJoinedUnknownGuild })
            return known.filter { it.discordId in ids }
        }

        override fun guild(id: UUID) = listOf(guildA, guildB, guildC).singleOrNull { it.id == id }
        override fun guildsByIds(ids: Set<UUID>) =
            (if (largeGuildMembership) largeGuilds else listOf(guildA, guildB, guildC)).filter { it.id in ids }
        override fun channels(guildId: UUID) = listOf(channelA, channelB).filter { it.guildId == guildId }
        override fun recordings(guildId: UUID, limit: Int, offset: Long): List<RecordingSession> {
            page = limit to offset
            return listOf(recordingA, recordingB).filter { it.guildId == guildId }
        }

        override fun liveSessions(guildIds: Set<UUID>, statuses: Set<RecordingStatus>, limit: Int) =
            listOf(recordingLive, recordingLiveB)
                .filter { it.guildId in guildIds && it.status in statuses }
                .take(limit)

        override fun recording(id: UUID) = listOf(recordingA, recordingB).singleOrNull { it.id == id }
        override fun channel(id: UUID) = listOf(channelA, channelB).singleOrNull { it.id == id }
        override fun participantCounts(sessionIds: List<UUID>) = sessionIds.associateWith { participants(it).size.toLong() }
        override fun participants(sessionId: UUID) = listOf(participant).filter { sessionId == recordingA.id }
        override fun tracks(sessionId: UUID) = listOf(track).filter { it.sessionId == sessionId }
        override fun segmentCount(sessionId: UUID) = if (sessionId == recordingA.id) 2L else 0L
        override fun exports(sessionId: UUID) = listOf(exportA, exportB).filter { it.sessionId == sessionId }
        val gapsA = listOf(
            Gap(UUID.randomUUID(), track.id, 1_000, 1_040, "packet.loss"),
            Gap(UUID.randomUUID(), null, 5_000, 7_000, "voice.disconnected"),
        )
        override fun gaps(sessionId: UUID) = if (sessionId == recordingA.id) gapsA else emptyList()
        override fun jobs(sessionId: UUID) = if (sessionId == recordingA.id) listOf(
            Job(
                UUID.randomUUID(), JobTypes.MIX_AUDIO, kotlinx.serialization.json.JsonPrimitive("payload"), "k",
                JobStatus.COMPLETED, now, null, null, 1, 5, null, recordingA.id,
            ),
            // failPermanently() ends a job before the attempt limit, so FAILED alone must read as failed.
            Job(
                UUID.randomUUID(), JobTypes.GENERATE_SUMMARY, kotlinx.serialization.json.JsonPrimitive("payload"), "k2",
                JobStatus.FAILED, now, null, null, 1, 5, "boom", recordingA.id,
            ),
        ) else emptyList()
        override fun transcript(sessionId: UUID) = null
        override fun summary(sessionId: UUID) = null
        override fun export(sessionId: UUID, exportId: UUID) = exports(sessionId).singleOrNull { it.id == exportId }

        class SearchCall(val guildIds: Set<UUID>, val query: String, val limit: Int, val offset: Int)

        val searchCalls = mutableListOf<SearchCall>()

        override fun search(guildIds: Set<UUID>, query: String, limit: Int, offset: Int): net.kigawa.vorelis.persistence.SearchResult {
            searchCalls += SearchCall(guildIds, query, limit, offset)
            return net.kigawa.vorelis.persistence.SearchResult(
                listOf(
                    net.kigawa.vorelis.persistence.SearchHit(
                        recordingA.id, UUID.randomUUID(), UUID.randomUUID(), 1500, 2500, "text <b>$query</b>", 42u,
                    ),
                ),
            )
        }

        class SummarySearchCall(val guildIds: Set<UUID>, val query: String, val limit: Int, val offset: Int)

        val summarySearchCalls = mutableListOf<SummarySearchCall>()

        override fun searchSummaries(
            guildIds: Set<UUID>, query: String, limit: Int, offset: Int,
        ): net.kigawa.vorelis.persistence.SummarySearchResult {
            summarySearchCalls += SummarySearchCall(guildIds, query, limit, offset)
            return net.kigawa.vorelis.persistence.SummarySearchResult(
                listOf(
                    net.kigawa.vorelis.persistence.SummaryHit(
                        recordingA.id, UUID.randomUUID(), UUID.randomUUID(), "excerpt <b>$query</b>", "mock-llm", now,
                    ),
                ),
            )
        }

        class AuditQuery(
            val guildId: UUID, val limit: Int, val offset: Long, val action: String?, val prefix: Boolean,
            val from: java.time.Instant?, val to: java.time.Instant?,
        )

        val auditQueries = mutableListOf<AuditQuery>()
        var auditResult: List<net.kigawa.vorelis.persistence.AuditLog> = emptyList()

        override fun auditLogs(
            guildId: UUID, limit: Int, offset: Long, action: String?, actionPrefix: Boolean,
            from: java.time.Instant?, to: java.time.Instant?,
        ): List<net.kigawa.vorelis.persistence.AuditLog> {
            auditQueries += AuditQuery(guildId, limit, offset, action, actionPrefix, from, to)
            return auditResult
        }
    }
}
