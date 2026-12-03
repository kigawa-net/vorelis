package net.kigawa.vorelis.mcp

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import java.nio.file.Path
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class McpProtocolTest {
    @Test
    fun `stdio negotiates protocol then lists and calls tools with clean stdout`() {
        McpProcess("ProtocolFixtureKt").use { server ->
            server.initialize()
            val tools = server.request("tools/list").getValue("tools").jsonArray
            assertEquals(
                setOf("list_recordings", "search_transcripts", "search_summaries", "get_recording", "get_transcript", "get_summary", "get_chat", "create_download_url", "download_export"),
                tools.map { it.jsonObject.getValue("name").jsonPrimitive.content }.toSet(),
            )
            assertEquals(9, tools.size)

            val result = server.call("list_recordings", """{"guildId":"101"}""")
            val recording = result.toolJson().jsonArray.single().jsonObject
            assertEquals("voice-a", recording.getValue("channel").jsonPrimitive.content)
            val id = recording.getValue("id").jsonPrimitive.content

            val templates = server.request("resources/templates/list").getValue("resourceTemplates").jsonArray
            assertEquals(RECORDING_URI_TEMPLATE, templates.single().jsonObject.getValue("uriTemplate").jsonPrimitive.content)
            val resources = server.request("resources/list").getValue("resources").jsonArray
            val uri = resources.single().jsonObject.getValue("uri").jsonPrimitive.content
            assertEquals("vorelis://guilds/101/recordings/$id", uri)
            val read = server.request("resources/read", """{"uri":"$uri"}""").getValue("contents").jsonArray
            val detail = server.call("get_recording", """{"recordingId":"$id"}""").toolJson()
            assertEquals(
                objectFrom("""{"count":1,"totalMillis":2500,"longestMillis":2500}"""),
                detail.jsonObject.getValue("gapSummary"),
            )
            assertEquals(
                objectFrom("""{"id":"11111111-1111-1111-1111-111111111111","trackId":null,"startMillis":1000,"endMillis":3500,"reason":"voice.disconnected"}"""),
                detail.jsonObject.getValue("gaps").jsonArray.single(),
            )
            assertEquals(detail, Json.parseToJsonElement(read.single().jsonObject.getValue("text").jsonPrimitive.content))

            val recordingArgs = """{"recordingId":"$id"}"""
            assertEquals(
                objectFrom("""
                    {"language":"ja","model":"mock-stt","text":"fixture transcript","durationSeconds":1.0,
                     "segments":[{"startMillis":0,"endMillis":1000,"text":"fixture transcript"}]}
                """.trimIndent()),
                server.call("get_transcript", recordingArgs).toolJson(),
            )
            assertEquals(
                objectFrom("""{"model":"mock-llm","markdown":"## Fixture minutes","createdAt":"1970-01-01T00:00:00Z"}"""),
                server.call("get_summary", recordingArgs).toolJson(),
            )

            val stderr = server.finish()
            assertFalse("fixture transcript" in stderr || "Fixture minutes" in stderr)
            val logs = stderr.lineSequence().filter { it.startsWith("INFO {") }.map {
                Json.parseToJsonElement(it.substringAfter("INFO ")).jsonObject
            }.toList()
            assertEquals(
                listOf(
                    objectFrom("""{"event":"mcp_tool_call","tool":"list_recordings","guildId":"101"}"""),
                    objectFrom("""{"event":"mcp_tool_call","tool":"get_recording","recordingId":"$id","guildId":"101"}"""),
                    objectFrom("""{"event":"mcp_tool_call","tool":"get_transcript","recordingId":"$id","guildId":"101"}"""),
                    objectFrom("""{"event":"mcp_tool_call","tool":"get_summary","recordingId":"$id","guildId":"101"}"""),
                ),
                logs,
            )
        }
    }
}

internal class McpProcess(mainClass: String, env: Map<String, String> = emptyMap()) : AutoCloseable {
    private val process = ProcessBuilder(
        Path.of(System.getProperty("java.home"), "bin", "java").toString(),
        "-cp", System.getProperty("vorelis.mcp.testClasspath"), "net.kigawa.vorelis.mcp.$mainClass",
    ).apply { environment().putAll(env) }.start()
    private val executor = Executors.newFixedThreadPool(2)
    private val stderr = executor.submit<String> { process.errorReader().readText() }
    private val input = process.outputWriter()
    private val output = process.inputReader()
    private var requestId = 0

    fun initialize() {
        val result = request("initialize", """
            {"protocolVersion":"2025-11-25","capabilities":{},"clientInfo":{"name":"test-client","version":"1"}}
        """.trimIndent())
        assertEquals("2025-11-25", result.getValue("protocolVersion").jsonPrimitive.content)
        assertEquals(objectFrom("""{"name":"vorelis-mcp","version":"0.1.0"}"""), result.getValue("serverInfo"))
        assertEquals(setOf("tools", "resources"), result.getValue("capabilities").jsonObject.keys)
        send("""{"jsonrpc":"2.0","method":"notifications/initialized"}""")
    }

    fun call(name: String, args: String) = request("tools/call", """{"name":"$name","arguments":$args}""")

    fun request(method: String, params: String = "{}"): JsonObject {
        val id = ++requestId
        send(buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", id)
            put("method", method)
            put("params", objectFrom(params))
        }.toString())
        val line = executor.submit<String?> { output.readLine() }.get(15, TimeUnit.SECONDS)
        assertNotNull(line, "No stdout reply for $method")
        val response = objectFrom(checkNotNull(line))
        assertEquals("2.0", response.getValue("jsonrpc").jsonPrimitive.content)
        assertEquals(id.toString(), response.getValue("id").jsonPrimitive.content)
        return response.getValue("result").jsonObject
    }

    fun finish(): String {
        input.close()
        check(process.waitFor(15, TimeUnit.SECONDS)) { "Server did not exit after stdin closed" }
        val logs = stderr.get(5, TimeUnit.SECONDS)
        assertEquals(0, process.exitValue(), logs)
        assertNull(output.readLine(), "Unexpected stdout after the last JSON-RPC response")
        return logs
    }

    override fun close() {
        if (process.isAlive) {
            process.destroyForcibly()
            process.waitFor(5, TimeUnit.SECONDS)
        }
        executor.shutdownNow()
        output.close()
    }

    private fun send(message: String) {
        input.write(message)
        input.newLine()
        input.flush()
    }
}

internal fun objectFrom(json: String): JsonObject = Json.parseToJsonElement(json).jsonObject

internal fun JsonObject.toolJson(): JsonElement {
    val content = getValue("content").jsonArray.single().jsonObject
    assertEquals("text", content.getValue("type").jsonPrimitive.content)
    return Json.parseToJsonElement(content.getValue("text").jsonPrimitive.content)
}
