package net.kigawa.vorelis.mcp

import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.UUID

class RecordingAccessTest {
    private val catalog = FakeRecordingCatalog()
    private var signedDuration: Duration? = null
    private val access = RecordingAccess(catalog, setOf(catalog.guild.discordId)) { key, duration, attachment ->
        assertEquals(catalog.key, key)
        assertTrue(attachment)
        signedDuration = duration
        "https://example.invalid/download"
    }

    @Test
    fun `allowlist is mandatory and accepts comma separated unsigned Discord IDs`() {
        assertEquals(setOf(101uL, ULong.MAX_VALUE), parseGuildAllowlist(" 101, ${ULong.MAX_VALUE}, 101 "))
        for (input in listOf(null, "", "  ", "101,", "0", "-1", "+1", "18446744073709551616")) {
            assertThrows(IllegalArgumentException::class.java) { parseGuildAllowlist(input) }
        }
    }

    @Test
    fun `list rejects guilds outside the allowlist and requires a string ID`() = runBlocking {
        assertEquals("forbidden", call("list_recordings", """{"guildId":"102"}""").errorCode())
        assertEquals("invalid_argument", call("list_recordings", """{"guildId":101}""").errorCode())
    }

    @Test
    fun `limit and offset enforce integer types and bounds`() = runBlocking {
        assertFalse(call("list_recordings", """{"guildId":"101"}""").isError == true)
        assertEquals(100 to 0L, catalog.lastList)
        assertFalse(call("list_recordings", """{"guildId":"101","limit":1,"offset":9223372036854775807}""").isError == true)
        assertEquals(1 to Long.MAX_VALUE, catalog.lastList)
        for (fields in listOf(
            """"limit":0""", """"limit":101""", """"limit":1.5""", """"limit":"2"""", """"limit":null""",
            """"offset":-1""", """"offset":9223372036854775808""", """"offset":true""",
        )) {
            assertEquals("invalid_argument", call("list_recordings", """{"guildId":"101",$fields}""").errorCode())
        }
    }

    @Test
    fun `search requires an allowed guild and a valid query and returns JSON text`() = runBlocking {
        assertEquals("forbidden", call("search_transcripts", """{"guildId":"102","query":"x"}""").errorCode())
        assertTrue(catalog.searchCalls.isEmpty())
        for (args in listOf(
            """{"guildId":"101"}""", """{"guildId":"101","query":""}""", """{"guildId":"101","query":"  "}""",
            "{\"guildId\":\"101\",\"query\":\"${"a".repeat(101)}\"}", """{"guildId":"101","query":5}""",
            """{"guildId":"101","query":"x","limit":0}""", """{"guildId":"101","query":"x","limit":101}""",
            """{"guildId":101,"query":"x"}""",
        )) {
            assertEquals("invalid_argument", call("search_transcripts", args).errorCode(), args)
        }
        assertTrue(catalog.searchCalls.isEmpty())
        val result = call("search_transcripts", """{"guildId":"101","query":" fixture "}""")
        assertFalse(result.isError == true)
        val body = Json.parseToJsonElement((result.content.single() as TextContent).text).jsonObject
        assertEquals("fixture", body["query"]!!.jsonPrimitive.content)
        assertEquals(catalog.session.id.toString(), (body["results"] as kotlinx.serialization.json.JsonArray).single().jsonObject["recordingId"]!!.jsonPrimitive.content)
        assertEquals(setOf(catalog.guild.id), catalog.searchCalls.single().guildIds)
        assertEquals(50, catalog.searchCalls.single().limit)
    }

    @Test
    fun `search_summaries requires an allowed guild and a valid query and returns excerpts`() = runBlocking {
        assertEquals("forbidden", call("search_summaries", """{"guildId":"102","query":"x"}""").errorCode())
        assertTrue(catalog.summarySearchCalls.isEmpty())
        for (args in listOf(
            """{"guildId":"101"}""", """{"guildId":"101","query":""}""", """{"guildId":"101","query":"  "}""",
            "{\"guildId\":\"101\",\"query\":\"${"a".repeat(101)}\"}", """{"guildId":"101","query":5}""",
            """{"guildId":"101","query":"x","limit":0}""", """{"guildId":"101","query":"x","limit":101}""",
            """{"guildId":101,"query":"x"}""",
        )) {
            assertEquals("invalid_argument", call("search_summaries", args).errorCode(), args)
        }
        assertTrue(catalog.summarySearchCalls.isEmpty())
        val result = call("search_summaries", """{"guildId":"101","query":" minutes "}""")
        assertFalse(result.isError == true)
        val body = Json.parseToJsonElement((result.content.single() as TextContent).text).jsonObject
        assertEquals("minutes", body["query"]!!.jsonPrimitive.content)
        val hit = (body["results"] as kotlinx.serialization.json.JsonArray).single().jsonObject
        assertEquals(catalog.session.id.toString(), hit["recordingId"]!!.jsonPrimitive.content)
        assertEquals("Fixture minutes excerpt", hit["excerpt"]!!.jsonPrimitive.content)
        assertEquals(setOf(catalog.guild.id), catalog.summarySearchCalls.single().guildIds)
        assertEquals(50, catalog.summarySearchCalls.single().limit)
    }

    @Test
    fun `download defaults to 300 seconds and accepts only 1 through 3600`() = runBlocking {
        for ((expiry, expected) in listOf(null to 300L, "1" to 1L, "3600" to 3600L)) {
            val result = download(expiry)
            assertFalse(result.isError == true)
            assertEquals(expected.toString(), result.json().jsonObject.getValue("expiresInSeconds").jsonPrimitive.content)
            assertEquals(Duration.ofSeconds(expected), signedDuration)
        }
        for (expiry in listOf("0", "-1", "3601", "null", "\"300\"", "1.5")) {
            assertEquals("invalid_argument", download(expiry).errorCode())
        }
    }

    @Test
    fun `download_export writes the object to the download directory`() = runBlocking {
        val directory = Files.createTempDirectory("vorelis-mcp-download")
        val bytes = byteArrayOf(1, 2, 3, 4)
        val writer = RecordingAccess(
            catalog, setOf(catalog.guild.discordId),
            loadExport = { key -> assertEquals(catalog.key, key); bytes },
            downloadDir = directory,
            signDownload = { _, _, _ -> "https://example.invalid/download" },
        )
        val result = callTool(writer, "download_export", buildJsonObject {
            put("recordingId", catalog.session.id.toString())
            put("exportId", catalog.savedExport.id.toString())
        })
        assertFalse(result.isError == true)
        val body = result.json().jsonObject
        assertEquals("4", body.getValue("bytes").jsonPrimitive.content)
        val file = Path.of(body.getValue("path").jsonPrimitive.content)
        assertTrue(file.startsWith(directory))
        assertArrayEquals(bytes, Files.readAllBytes(file))
    }

    @Test
    fun `missing and forbidden recording IDs give identical errors`() = runBlocking {
        val absent = call("get_recording", """{"recordingId":"${UUID.randomUUID()}"}""")
        assertEquals("not_found", absent.errorCode())
        assertEquals(absent, call("get_recording", """{"recordingId":"${catalog.otherSession.id}"}"""))
        assertEquals("invalid_argument", call("get_recording", """{"recordingId":"1-1-1-1-1"}""").errorCode())
        assertEquals("not_found", download(exportId = UUID.randomUUID()).errorCode())
        assertEquals("not_found", download(recordingId = catalog.otherSession.id).errorCode())
        assertEquals(null, signedDuration)
    }

    @Test
    fun `resource list paginates allowed recordings and reads require a matching guild`() {
        repeat(100) { catalog.sessions += catalog.session.copy(id = UUID.randomUUID()) }
        val first = access.listResources(null)
        val second = access.listResources(checkNotNull(first.nextCursor))
        assertEquals(100, first.uris.size)
        assertEquals(1, second.uris.size)
        assertEquals(null, second.nextCursor)
        assertTrue(first.uris.toSet().intersect(second.uris.toSet()).isEmpty())
        assertEquals(access.detail(catalog.session.id), access.readResource(first.uris.first()))
        val wrongGuild = assertThrows(RequestFailure::class.java) {
            access.readResource("vorelis://guilds/102/recordings/${catalog.session.id}")
        }
        assertEquals("not_found", wrongGuild.code)
    }

    private suspend fun download(
        expiry: String? = null,
        recordingId: UUID = catalog.session.id,
        exportId: UUID = catalog.savedExport.id,
    ) = callTool(access, "create_download_url", buildJsonObject {
        put("recordingId", recordingId.toString())
        put("exportId", exportId.toString())
        expiry?.let { put("expiresInSeconds", Json.parseToJsonElement(it)) }
    })

    private suspend fun call(name: String, args: String) =
        callTool(access, name, Json.parseToJsonElement(args).jsonObject)

    private fun CallToolResult.json() = Json.parseToJsonElement((content.single() as TextContent).text)
    private fun CallToolResult.errorCode(): String {
        assertEquals(true, isError)
        return json().jsonObject.getValue("error").jsonObject.getValue("code").jsonPrimitive.content
    }
}
