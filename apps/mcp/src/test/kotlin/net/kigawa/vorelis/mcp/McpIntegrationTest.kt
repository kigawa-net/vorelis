package net.kigawa.vorelis.mcp

import aws.sdk.kotlin.services.s3.S3Client
import aws.sdk.kotlin.services.s3.model.CreateBucketRequest
import aws.sdk.kotlin.runtime.auth.credentials.StaticCredentialsProvider
import aws.smithy.kotlin.runtime.net.url.Url
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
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
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.testcontainers.DockerClientFactory
import org.testcontainers.localstack.LocalStackContainer
import org.testcontainers.mariadb.MariaDBContainer
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.sql.DriverManager
import java.time.Duration
import java.time.Instant
import java.util.UUID

class McpIntegrationTest {
    @Test
    fun `production process isolates two guilds and downloads an allowed LocalStack export`() {
        assumeTrue(DockerClientFactory.instance().isDockerAvailable, "Docker unavailable")
        MariaDBContainer("mariadb:11.8").withPassword(UUID.randomUUID().toString()).use { mariaDb ->
            mariaDb.start()
            LocalStackContainer("localstack/localstack:4.9.2").withServices("s3").use { localStack ->
                localStack.start()
                verifyMcp(mariaDb, localStack)
            }
        }
    }

    private fun verifyMcp(mariaDb: MariaDBContainer, localStack: LocalStackContainer) {
        val database = DatabaseConfig(
            mariaDb.host, mariaDb.getMappedPort(3306), mariaDb.databaseName, mariaDb.username, mariaDb.password,
        )
        val s3 = S3StorageConfig("vorelis-mcp-exports", "us-east-1", localStack.endpoint.toString())
        val credentials = StaticCredentialsProvider {
            accessKeyId = "test"
            secretAccessKey = "test"
        }
        S3Client {
            region = s3.region
            endpointUrl = Url.parse(checkNotNull(s3.endpoint))
            forcePathStyle = true
            credentialsProvider = credentials
        }.use { client ->
            runBlocking { client.createBucket(CreateBucketRequest { bucket = s3.bucket }) }
        }
        val readerPassword = UUID.randomUUID().toString()
        DriverManager.getConnection(mariaDb.jdbcUrl, "root", mariaDb.password).use { connection ->
            connection.createStatement().use { statement ->
                statement.executeUpdate("CREATE USER 'mcp_reader'@'%' IDENTIFIED BY '$readerPassword'")
                statement.executeUpdate("GRANT SELECT ON `${mariaDb.databaseName}`.* TO 'mcp_reader'@'%'")
            }
        }
        val expectedBytes = byteArrayOf(7, 8, 9, 10)
        MariaDbPersistence.open(database).use { db ->
            S3SegmentStorage.open(s3, credentials).use { storage ->
                val a = db.guilds.upsert(101u, "A")
                val b = db.guilds.upsert(102u, "B")
                val voiceA = db.channels.upsert(a.id, 201u, "voice-a")
                val voiceB = db.channels.upsert(b.id, 202u, "voice-b")
                val recordingA = db.sessions.create(a.id, voiceA.id)
                val recordingB = db.sessions.create(b.id, voiceB.id)
                val start = Instant.parse("2026-01-01T00:00:00Z")
                db.sessions.setStartedAt(recordingA.id, start)
                db.sessions.setEndedAt(recordingA.id, start.plusSeconds(1))
                val firstVisit = db.participants.join(recordingA.id, 42u, start)
                db.participants.leave(firstVisit, start.plusSeconds(1))
                db.participants.join(recordingA.id, 42u, start.plusSeconds(2))
                val track = db.tracks.upsert(recordingA.id, 42u, 123u)
                val segment = ObjectKey(a.discordId, voiceA.discordId, recordingA.id, 42u, 1)
                db.segments.register(SegmentMetadata(recordingA.id, track.id, 1, segment.toString(), 1, 10, 0, 20))
                db.gaps.recordTrackGap(recordingA.id, track.id, 2_000, 2_100, "packet.loss")
                db.gaps.recordSessionGap(recordingA.id, 500, 1_500, "voice.disconnected")
                val keyA = ExportKey(a.discordId, voiceA.discordId, recordingA.id, "mix.ogg")
                val keyB = ExportKey(b.discordId, voiceB.discordId, recordingB.id, "mix.ogg")
                runBlocking { storage.put(keyA, expectedBytes) }
                val exportA = db.exports.register(recordingA.id, "ogg", keyA.toString(), expectedBytes.size.toLong())
                val exportB = db.exports.register(recordingB.id, "ogg", keyB.toString(), 1)

                val transcriptText = "a".repeat(60_000) + "末尾"
                val transcriptA = db.transcripts.save(
                    recordingA.id, "ja", "stt", transcriptText, 1.0, listOf(TranscriptSegment(10, 1000, "末尾")),
                )
                val transcriptB = db.transcripts.save(recordingB.id, null, "stt", "other", null, emptyList())
                val markdown = "## 決定事項\n- 記載なし"
                db.summaries.upsert(transcriptA, markdown, "llm")
                db.summaries.upsert(transcriptB, "other", "llm")

                val env = mapOf(
                    "VORELIS_MCP_GUILD_IDS" to a.discordId.toString(),
                    "VORELIS_DB_HOST" to database.host,
                    "VORELIS_DB_PORT" to database.port.toString(),
                    "VORELIS_DB_NAME" to database.databaseName,
                    "VORELIS_DB_USER" to "mcp_reader",
                    "VORELIS_DB_PASSWORD" to readerPassword,
                    "VORELIS_S3_BUCKET" to s3.bucket,
                    "VORELIS_S3_REGION" to s3.region,
                    "VORELIS_S3_ENDPOINT" to checkNotNull(s3.endpoint),
                    "AWS_ACCESS_KEY_ID" to "test",
                    "AWS_SECRET_ACCESS_KEY" to "test",
                    "AWS_SESSION_TOKEN" to "",
                )
                McpProcess("MainKt", env).use { server ->
                    server.initialize()
                    val list = server.call("list_recordings", """{"guildId":"101"}""").toolJson().jsonArray
                    val item = list.single().jsonObject
                    assertEquals(recordingA.id.toString(), item.getValue("id").jsonPrimitive.content)
                    assertEquals("voice-a", item.getValue("channel").jsonPrimitive.content)
                    assertEquals("IDLE", item.getValue("status").jsonPrimitive.content)
                    assertEquals(start.toString(), item.getValue("startedAt").jsonPrimitive.content)
                    assertEquals(start.plusSeconds(1).toString(), item.getValue("endedAt").jsonPrimitive.content)
                    assertEquals(1L, item.getValue("participantCount").jsonPrimitive.long)
                    assertToolError(server.call("list_recordings", """{"guildId":"102"}"""), "forbidden")
                    assertToolError(server.call("get_recording", recordingArgs(recordingB.id)), "not_found")
                    assertToolError(server.call("create_download_url", downloadArgs(recordingB.id, exportB.id)), "not_found")
                    assertToolError(server.call("create_download_url", downloadArgs(recordingA.id, exportB.id)), "not_found")

                    val detail = server.call("get_recording", recordingArgs(recordingA.id)).toolJson().jsonObject
                    assertEquals(2, detail.getValue("participants").jsonArray.size)
                    assertEquals(track.id.toString(), detail.getValue("tracks").jsonArray.single().jsonObject
                        .getValue("id").jsonPrimitive.content)
                    assertEquals(1L, detail.getValue("segmentCount").jsonPrimitive.long)
                    assertEquals(exportA.id.toString(), detail.getValue("exports").jsonArray.single().jsonObject
                        .getValue("id").jsonPrimitive.content)

                    val gaps = detail.getValue("gaps").jsonArray.map { it.jsonObject }
                    assertEquals(listOf(500L, 2_000L), gaps.map { it.getValue("startMillis").jsonPrimitive.long })
                    assertEquals(JsonNull, gaps[0].getValue("trackId"))
                    assertEquals(track.id.toString(), gaps[1].getValue("trackId").jsonPrimitive.content)
                    assertEquals(objectFrom("""{"count":2,"totalMillis":1100,"longestMillis":1000}"""),
                        detail.getValue("gapSummary"))

                    val uri = "vorelis://guilds/101/recordings/${recordingA.id}"
                    val resource = server.request("resources/list").getValue("resources").jsonArray.single().jsonObject
                    assertEquals(uri, resource.getValue("uri").jsonPrimitive.content)
                    val content = server.request("resources/read", """{"uri":"$uri"}""")
                        .getValue("contents").jsonArray.single().jsonObject
                    assertEquals(detail, objectFrom(content.getValue("text").jsonPrimitive.content))

                    val transcript = server.call("get_transcript", recordingArgs(recordingA.id)).toolJson().jsonObject
                    assertEquals(transcriptText, transcript.getValue("text").jsonPrimitive.content)
                    assertEquals(objectFrom("""{"startMillis":10,"endMillis":1000,"text":"末尾"}"""),
                        transcript.getValue("segments").jsonArray.single())
                    assertEquals(markdown, server.call("get_summary", recordingArgs(recordingA.id)).toolJson().jsonObject
                        .getValue("markdown").jsonPrimitive.content)
                    for (tool in listOf("get_transcript", "get_summary")) {
                        val absent = server.call(tool, recordingArgs(UUID.randomUUID()))
                        assertToolError(absent, "not_found")
                        assertEquals(absent, server.call(tool, recordingArgs(recordingB.id)))
                    }

                    val download = server.call("create_download_url", downloadArgs(recordingA.id, exportA.id))
                        .toolJson().jsonObject
                    assertEquals(300L, download.getValue("expiresInSeconds").jsonPrimitive.long)
                    val url = URI(download.getValue("url").jsonPrimitive.content)
                    assertTrue(url.rawQuery.split('&').contains("X-Amz-Expires=300"))
                    HttpClient.newHttpClient().use { client ->
                        val request = HttpRequest.newBuilder(url).timeout(Duration.ofSeconds(10)).build()
                        val response = client.send(request, HttpResponse.BodyHandlers.ofByteArray())
                        assertEquals(200, response.statusCode())
                        assertEquals("attachment", response.headers().firstValue("Content-Disposition").orElseThrow())
                        assertArrayEquals(expectedBytes, response.body())
                    }
                    val logs = server.finish()
                    assertTrue("create_download_url" in logs)
                    assertTrue("X-Amz-" !in logs && readerPassword !in logs)
                }
            }
        }
    }

    private fun recordingArgs(id: UUID) = """{"recordingId":"$id"}"""
    private fun downloadArgs(id: UUID, exportId: UUID) = """{"recordingId":"$id","exportId":"$exportId"}"""
    private fun assertToolError(result: JsonObject, code: String) {
        assertTrue(result.getValue("isError").jsonPrimitive.boolean)
        assertEquals(code, result.toolJson().jsonObject.getValue("error").jsonObject.getValue("code").jsonPrimitive.content)
    }
}
