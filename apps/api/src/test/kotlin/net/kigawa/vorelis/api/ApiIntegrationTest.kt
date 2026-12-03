package net.kigawa.vorelis.api

import aws.sdk.kotlin.services.s3.S3Client
import aws.sdk.kotlin.services.s3.model.CreateBucketRequest
import aws.sdk.kotlin.runtime.auth.credentials.StaticCredentialsProvider
import aws.smithy.kotlin.runtime.net.url.Url as AwsUrl
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.Url
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.runBlocking
import net.kigawa.vorelis.auth.DiscordAuthorization
import net.kigawa.vorelis.auth.SessionTokens
import net.kigawa.vorelis.persistence.DatabaseConfig
import net.kigawa.vorelis.persistence.MariaDbPersistence
import net.kigawa.vorelis.persistence.SegmentMetadata
import net.kigawa.vorelis.persistence.TranscriptSegment
import net.kigawa.vorelis.storage.api.ExportKey
import net.kigawa.vorelis.storage.api.ObjectKey
import net.kigawa.vorelis.storage.s3.S3SegmentStorage
import net.kigawa.vorelis.storage.s3.S3StorageConfig
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.testcontainers.localstack.LocalStackContainer
import org.testcontainers.mariadb.MariaDBContainer
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.time.Instant
import java.util.UUID

class ApiIntegrationTest {
    @Test
    fun `MariaDB isolates guilds and a LocalStack presigned URL downloads the export`() {
        MariaDBContainer("mariadb:11.8").withPassword(UUID.randomUUID().toString()).use { mariaDb ->
            mariaDb.start()
            LocalStackContainer("localstack/localstack:4.9.2").withServices("s3").use { localStack ->
                localStack.start()
                val database = DatabaseConfig(
                    mariaDb.host, mariaDb.getMappedPort(3306), mariaDb.databaseName, mariaDb.username, mariaDb.password,
                )
                val s3 = S3StorageConfig("vorelis-api-exports", "us-east-1", localStack.endpoint.toString())
                verifyApi(database, s3)
            }
        }
    }

    @Test
    fun `authorized API reads persisted transcripts and summaries and hides unavailable artifacts`() {
        MariaDBContainer("mariadb:11.8").withPassword(UUID.randomUUID().toString()).use { mariaDb ->
            mariaDb.start()
            val config = DatabaseConfig(
                mariaDb.host, mariaDb.getMappedPort(3306), mariaDb.databaseName, mariaDb.username, mariaDb.password,
            )
            MariaDbPersistence.open(config).use { db ->
                val allowed = db.guilds.upsert(101u, "Guild A")
                val other = db.guilds.upsert(102u, "Guild B")
                val channel = db.channels.upsert(allowed.id, 201u, "voice-a")
                val otherChannel = db.channels.upsert(other.id, 202u, "voice-b")
                val recordingId = db.sessions.create(allowed.id, channel.id).id
                val emptyId = db.sessions.create(allowed.id, channel.id).id
                val otherId = db.sessions.create(other.id, otherChannel.id).id
                val segments = listOf(TranscriptSegment(25, 1400, "来週に延期"))
                val transcriptId = db.transcripts.save(recordingId, "ja", "stt-model", "来週に延期", 1.4, segments)
                db.summaries.upsert(transcriptId, "## 決定事項\n- 来週に延期", "chat-model")
                val createdAt = checkNotNull(db.summaries.findByTranscript(transcriptId)).createdAt.toString()
                val otherTranscriptId = db.transcripts.save(otherId, null, "stt-model", "other", null, emptyList())
                db.summaries.upsert(otherTranscriptId, "other", "chat-model")

                testApplication {
                    val tokens = SessionTokens(testSecret())
                    val session = tokens.issue("42", setOf(allowed.id.toString()))
                    val authorization = DiscordAuthorization(testSecret(), "client", testWeb.callbackUri)
                    application {
                        apiModule(testWeb, authorization, tokens, FakeDiscordOAuth(), MariaDbRecordingReads(db)) { _, _, _ ->
                            error("Unexpected download signing")
                        }
                    }
                    val base = "/api/v1/recordings"
                    val transcript = client.get("$base/$recordingId/transcript") { bearerAuth(session) }
                    assertEquals(HttpStatusCode.OK, transcript.status)
                    assertEquals(
                        TranscriptResponse("ja", "stt-model", "来週に延期", 1.4, segments.map(::TranscriptSegmentResponse)),
                        transcript.json<TranscriptResponse>(),
                    )
                    assertEquals(null, transcript.json<TranscriptResponse>().segments.single().userId)
                    val speakerId = db.sessions.create(allowed.id, channel.id).id
                    val speakerTranscript = db.transcripts.ensure(speakerId, "ja", "stt-model")
                    db.transcripts.replaceSegments(speakerTranscript, 98765uL, listOf(TranscriptSegment(5, 10, "話者", 98765uL)))
                    db.tracks.upsert(speakerId, 98765uL, 7u, "田中")
                    val speakerResponse = client.get("$base/$speakerId/transcript") { bearerAuth(session) }
                    assertEquals("98765", speakerResponse.json<TranscriptResponse>().segments.single().userId)
                    assertEquals(mapOf("98765" to "田中"), speakerResponse.json<TranscriptResponse>().userNames)
                    val summary = client.get("$base/$recordingId/summary") { bearerAuth(session) }
                    assertEquals(HttpStatusCode.OK, summary.status)
                    assertEquals(SummaryResponse("chat-model", "## 決定事項\n- 来週に延期", createdAt), summary.json<SummaryResponse>())
                    db.chatMessages.save(recordingId, 9001u, 42u, "たなか", 61_000, "資料を貼ります")
                    val chat = client.get("$base/$recordingId/chat") { bearerAuth(session) }
                    assertEquals(HttpStatusCode.OK, chat.status)
                    val messages = chat.json<List<ChatMessageResponse>>()
                    assertEquals(1, messages.size)
                    assertEquals("9001", messages.single().messageId)
                    assertEquals("42", messages.single().userId)
                    assertEquals("たなか", messages.single().displayName)
                    assertEquals(61_000L, messages.single().offsetMillis)
                    assertEquals("資料を貼ります", messages.single().text)
                    val emptyChat = client.get("$base/$emptyId/chat") { bearerAuth(session) }
                    assertEquals(HttpStatusCode.OK, emptyChat.status)
                    assertEquals(emptyList<ChatMessageResponse>(), emptyChat.json<List<ChatMessageResponse>>())
                    assertError(client.get("$base/$otherId/chat") { bearerAuth(session) },
                        HttpStatusCode.NotFound, "not_found")
                    for (id in listOf(emptyId, otherId, UUID.randomUUID())) {
                        for (artifact in listOf("transcript", "summary")) {
                            assertError(client.get("$base/$id/$artifact") { bearerAuth(session) },
                                HttpStatusCode.NotFound, "not_found")
                        }
                    }
                }
            }
        }
    }

    private fun verifyApi(database: DatabaseConfig, s3: S3StorageConfig) {
        val credentials = StaticCredentialsProvider {
            accessKeyId = "test"
            secretAccessKey = "test"
        }
        S3Client {
            region = s3.region
            endpointUrl = AwsUrl.parse(checkNotNull(s3.endpoint))
            forcePathStyle = s3.forcePathStyle
            credentialsProvider = credentials
        }.use { client ->
            runBlocking { client.createBucket(CreateBucketRequest { bucket = s3.bucket }) }
        }
        MariaDbPersistence.open(database).use { db ->
            S3SegmentStorage.open(s3, credentials).use { storage ->
                exerciseRoutes(db, storage)
            }
        }
    }

    private fun exerciseRoutes(db: MariaDbPersistence, storage: S3SegmentStorage) {
        val a = db.guilds.upsert(101u, "Guild A")
        val b = db.guilds.upsert(102u, "Guild B")
        val channelA = db.channels.upsert(a.id, 201u, "voice-a")
        val channelB = db.channels.upsert(b.id, 202u, "voice-b")
        val recordingA = db.sessions.create(a.id, channelA.id)
        val recordingB = db.sessions.create(b.id, channelB.id)
        val start = Instant.parse("2026-01-01T00:00:00Z")
        val firstVisit = db.participants.join(recordingA.id, 42u, start)
        db.participants.leave(firstVisit, start.plusSeconds(1))
        db.participants.join(recordingA.id, 42u, start.plusSeconds(2))
        val track = db.tracks.upsert(recordingA.id, 42u, 123u)
        val segment = ObjectKey(a.discordId, channelA.discordId, recordingA.id, 42u, 1)
        db.segments.register(SegmentMetadata(recordingA.id, track.id, 1, segment.toString(), 1, 10, 0, 20))

        val trackGap = db.gaps.recordTrackGap(recordingA.id, track.id, 2_000, 2_100, "packet.loss")
        val sessionGap = db.gaps.recordSessionGap(recordingA.id, 500, 1_500, "voice.disconnected")
        val keyA = ExportKey(a.discordId, channelA.discordId, recordingA.id, "mix.ogg")
        val keyB = ExportKey(b.discordId, channelB.discordId, recordingB.id, "mix.ogg")
        val expectedBytes = byteArrayOf(6, 7, 8, 9)
        runBlocking { storage.put(keyA, expectedBytes) }
        val exportA = db.exports.register(recordingA.id, "ogg", keyA.toString(), expectedBytes.size.toLong())
        val exportB = db.exports.register(recordingB.id, "ogg", keyB.toString(), 1)

        testApplication {
            val tokens = SessionTokens(testSecret())
            val authorization = DiscordAuthorization(testSecret(), "client", testWeb.callbackUri)
            application {
                apiModule(
                    testWeb, authorization, tokens, FakeDiscordOAuth(), MariaDbRecordingReads(db),
                    signDownload = storage::presignedGetUrl, loadExport = storage::get,
                )
            }

            val browser = createClient { followRedirects = false }
            val login = browser.get("/api/v1/auth/discord/login")
            val authorizeUrl = Url(checkNotNull(login.headers[HttpHeaders.Location]))
            val callback = browser.get("/api/v1/auth/discord/callback") {
                parameter("code", "test-code")
                parameter("state", authorizeUrl.parameters["state"])
                header(HttpHeaders.Cookie, checkNotNull(login.headers[HttpHeaders.SetCookie]).substringBefore(';'))
            }
            assertEquals(HttpStatusCode.Found, callback.status)
            val cookie = checkNotNull(callback.headers.getAll(HttpHeaders.SetCookie))
                .single { it.startsWith("__Host-vorelis_session=") }.substringBefore(';')

            val list = browser.get("/api/v1/recordings?guildId=${a.id}") { header(HttpHeaders.Cookie, cookie) }
            assertEquals(HttpStatusCode.OK, list.status)
            assertEquals(listOf(RecordingSummary(recordingA, 1)), list.json<List<RecordingSummary>>())
            val channels = browser.get("/api/v1/guilds/${a.id}/channels") { header(HttpHeaders.Cookie, cookie) }
            assertEquals(listOf(ChannelResponse(channelA)), channels.json<List<ChannelResponse>>())
            val detailResponse = browser.get("/api/v1/recordings/${recordingA.id}") { header(HttpHeaders.Cookie, cookie) }
            assertEquals(HttpStatusCode.OK, detailResponse.status)
            val detail = detailResponse.json<RecordingDetail>()
            assertEquals(ChannelResponse(channelA), detail.channel)
            assertEquals(2, detail.participants.size)
            assertEquals(listOf(TrackResponse(track)), detail.tracks)
            assertEquals(1L, detail.segmentCount)
            assertEquals(listOf(ExportResponse(exportA)), detail.exports)
            assertEquals(
                listOf(
                    GapResponse(sessionGap.toString(), null, 500, 1_500, "voice.disconnected"),
                    GapResponse(trackGap.toString(), track.id.toString(), 2_000, 2_100, "packet.loss"),
                ),
                detail.gaps,
            )
            assertEquals(GapSummaryResponse(2, 1_100, 1_000), detail.gapSummary)

            assertError(browser.get("/api/v1/recordings?guildId=${b.id}") { header(HttpHeaders.Cookie, cookie) },
                HttpStatusCode.Forbidden, "forbidden")
            assertError(browser.get("/api/v1/recordings/${recordingB.id}") { header(HttpHeaders.Cookie, cookie) },
                HttpStatusCode.NotFound, "not_found")
            assertError(browser.get("/api/v1/recordings/${recordingB.id}/exports/${exportB.id}/download") {
                header(HttpHeaders.Cookie, cookie)
            }, HttpStatusCode.NotFound, "not_found")
            assertError(browser.get("/api/v1/recordings/${recordingA.id}/exports/${exportB.id}/download") {
                header(HttpHeaders.Cookie, cookie)
            }, HttpStatusCode.NotFound, "not_found")

            val downloadResponse = browser.get("/api/v1/recordings/${recordingA.id}/exports/${exportA.id}/download") {
                header(HttpHeaders.Cookie, cookie)
                parameter("disposition", "attachment")
            }
            assertEquals(HttpStatusCode.OK, downloadResponse.status)
            val download = downloadResponse.json<DownloadResponse>()
            assertEquals(300L, download.expiresInSeconds)
            assertEquals("300", Url(download.url).parameters["X-Amz-Expires"])
            HttpClient.newHttpClient().use { client ->
                val request = HttpRequest.newBuilder(URI(download.url)).timeout(Duration.ofSeconds(10)).build()
                val response = client.send(request, HttpResponse.BodyHandlers.ofByteArray())
                assertEquals(200, response.statusCode())
                assertEquals("attachment", response.headers().firstValue("Content-Disposition").orElseThrow())
                assertArrayEquals(expectedBytes, response.body())
            }
        }
    }
}
