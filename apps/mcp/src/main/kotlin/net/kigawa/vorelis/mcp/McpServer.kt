package net.kigawa.vorelis.mcp

import io.modelcontextprotocol.kotlin.sdk.server.ServerOptions
import io.modelcontextprotocol.kotlin.sdk.server.ServerSession
import io.modelcontextprotocol.kotlin.sdk.server.StdioServerTransport
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequest
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.ListResourceTemplatesRequest
import io.modelcontextprotocol.kotlin.sdk.types.ListResourceTemplatesResult
import io.modelcontextprotocol.kotlin.sdk.types.ListResourcesRequest
import io.modelcontextprotocol.kotlin.sdk.types.ListResourcesResult
import io.modelcontextprotocol.kotlin.sdk.types.ListToolsRequest
import io.modelcontextprotocol.kotlin.sdk.types.ListToolsResult
import io.modelcontextprotocol.kotlin.sdk.types.McpException
import io.modelcontextprotocol.kotlin.sdk.types.Method.Defined
import io.modelcontextprotocol.kotlin.sdk.types.RPCError.ErrorCode
import io.modelcontextprotocol.kotlin.sdk.types.ReadResourceRequest
import io.modelcontextprotocol.kotlin.sdk.types.ReadResourceResult
import io.modelcontextprotocol.kotlin.sdk.types.Resource
import io.modelcontextprotocol.kotlin.sdk.types.ResourceTemplate
import io.modelcontextprotocol.kotlin.sdk.types.ServerCapabilities
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import io.modelcontextprotocol.kotlin.sdk.types.TextResourceContents
import io.modelcontextprotocol.kotlin.sdk.types.Tool
import io.modelcontextprotocol.kotlin.sdk.types.ToolAnnotations
import io.modelcontextprotocol.kotlin.sdk.types.ToolSchema
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.io.asSink
import kotlinx.io.asSource
import kotlinx.io.buffered
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import org.slf4j.LoggerFactory
import java.io.OutputStream

private const val LIST_RECORDINGS = "list_recordings"
private const val SEARCH_TRANSCRIPTS = "search_transcripts"
private const val SEARCH_SUMMARIES = "search_summaries"
private const val SEARCH_DEFAULT_LIMIT = 50L
private const val GET_RECORDING = "get_recording"
private const val GET_TRANSCRIPT = "get_transcript"
private const val GET_SUMMARY = "get_summary"
private const val GET_CHAT = "get_chat"
private const val CREATE_DOWNLOAD_URL = "create_download_url"
private const val DOWNLOAD_EXPORT = "download_export"
private const val JSON_MIME_TYPE = "application/json"
private val logger = LoggerFactory.getLogger("net.kigawa.vorelis.mcp")

private val recordingIdSchema = buildJsonObject {
    put("type", "string")
    put("format", "uuid")
}
private val tools = listOf(
    Tool(
        name = LIST_RECORDINGS,
        description = "List recording sessions in an allowed Discord guild.",
        inputSchema = ToolSchema(
            properties = buildJsonObject {
                put("guildId", buildJsonObject {
                    put("type", "string")
                    put("pattern", "^[0-9]+$")
                    put("description", "Discord Guild ID")
                })
                put("limit", integerSchema(1, DEFAULT_LIMIT.toLong(), DEFAULT_LIMIT.toLong()))
                put("offset", integerSchema(0, Long.MAX_VALUE, 0))
            },
            required = listOf("guildId"),
        ),
        annotations = ToolAnnotations(readOnlyHint = true),
    ),
    Tool(
        name = SEARCH_TRANSCRIPTS,
        description = "Search transcript segments in an allowed Discord guild by substring (no index; 1..100 characters).",
        inputSchema = ToolSchema(
            properties = buildJsonObject {
                put("guildId", buildJsonObject {
                    put("type", "string")
                    put("pattern", "^[0-9]+$")
                    put("description", "Discord Guild ID")
                })
                put("query", buildJsonObject {
                    put("type", "string")
                    put("minLength", 1)
                    put("maxLength", 100)
                })
                put("limit", integerSchema(1, 100, SEARCH_DEFAULT_LIMIT))
            },
            required = listOf("guildId", "query"),
        ),
        annotations = ToolAnnotations(readOnlyHint = true),
    ),
    Tool(
        name = SEARCH_SUMMARIES,
        description = "Search saved meeting minutes (summaries) in an allowed Discord guild by substring (no index; 1..100 characters). Returns excerpts with recording IDs; use get_summary for the full Markdown.",
        inputSchema = ToolSchema(
            properties = buildJsonObject {
                put("guildId", buildJsonObject {
                    put("type", "string")
                    put("pattern", "^[0-9]+$")
                    put("description", "Discord Guild ID")
                })
                put("query", buildJsonObject {
                    put("type", "string")
                    put("minLength", 1)
                    put("maxLength", 100)
                })
                put("limit", integerSchema(1, 100, SEARCH_DEFAULT_LIMIT))
            },
            required = listOf("guildId", "query"),
        ),
        annotations = ToolAnnotations(readOnlyHint = true),
    ),
    recordingTool(GET_RECORDING, "Get recording metadata, participants, tracks, segment count, exports and gaps (lost audio ranges with summary)."),
    recordingTool(GET_TRANSCRIPT, "Get the full recording transcript and timestamped segments."),
    recordingTool(GET_SUMMARY, "Get the recording's Markdown meeting summary."),
    recordingTool(GET_CHAT, "Get text chat posted to the recording voice channel while recording (offset millis from recording start)."),
    Tool(
        name = CREATE_DOWNLOAD_URL,
        description = "Sign a temporary download URL for a recording export (only useful when S3 is reachable from the client).",
        inputSchema = ToolSchema(
            properties = buildJsonObject {
                put("recordingId", recordingIdSchema)
                put("exportId", recordingIdSchema)
                put("expiresInSeconds", integerSchema(1, MAX_EXPIRY, DEFAULT_EXPIRY))
            },
            required = listOf("recordingId", "exportId"),
        ),
        annotations = ToolAnnotations(readOnlyHint = true),
    ),
    Tool(
        name = DOWNLOAD_EXPORT,
        description = "Download a recording export to a local file on the machine running this MCP server and return its path.",
        inputSchema = ToolSchema(
            properties = buildJsonObject {
                put("recordingId", recordingIdSchema)
                put("exportId", recordingIdSchema)
            },
            required = listOf("recordingId", "exportId"),
        ),
        // ローカルにファイルを書くので read-only ではない。
        annotations = ToolAnnotations(readOnlyHint = false, destructiveHint = false, idempotentHint = true),
    ),
)

private fun recordingTool(name: String, description: String) = Tool(
    name = name,
    description = description,
    inputSchema = ToolSchema(
        properties = buildJsonObject { put("recordingId", recordingIdSchema) },
        required = listOf("recordingId"),
    ),
    annotations = ToolAnnotations(readOnlyHint = true),
)

internal fun reserveProtocolOutput(): OutputStream = System.out.also {
    // Some dependencies print directly, bypassing SLF4J. Only the transport gets stdout.
    System.setOut(System.err)
}

internal suspend fun serveStdio(access: RecordingAccess, protocolOutput: OutputStream) {
    val session = ServerSession(
        Implementation(name = "vorelis-mcp", version = "0.1.0"),
        ServerOptions(capabilities = ServerCapabilities(
            tools = ServerCapabilities.Tools(),
            resources = ServerCapabilities.Resources(),
        )),
        instructions = null,
    )
    session.setRequestHandler<ListToolsRequest>(Defined.ToolsList) { _, _ -> ListToolsResult(tools) }
    session.setRequestHandler<CallToolRequest>(Defined.ToolsCall) { request, _ ->
        withContext(Dispatchers.IO) { callTool(access, request.params.name, request.params.arguments) }
    }
    session.setRequestHandler<ListResourceTemplatesRequest>(Defined.ResourcesTemplatesList) { _, _ ->
        ListResourceTemplatesResult(listOf(ResourceTemplate(
            uriTemplate = RECORDING_URI_TEMPLATE, name = "Recording metadata", mimeType = JSON_MIME_TYPE,
        )))
    }
    session.setRequestHandler<ListResourcesRequest>(Defined.ResourcesList) { request, _ ->
        resourceRequest {
            val page = access.listResources(request.params?.cursor)
            ListResourcesResult(
                resources = page.uris.map { uri ->
                    Resource(uri = uri, name = "Recording ${uri.substringAfterLast('/')}", mimeType = JSON_MIME_TYPE)
                },
                nextCursor = page.nextCursor,
            )
        }
    }
    session.setRequestHandler<ReadResourceRequest>(Defined.ResourcesRead) { request, _ ->
        resourceRequest {
            val uri = request.params.uri
            val text = access.readResource(uri).toString()
            ReadResourceResult(listOf(TextResourceContents(uri = uri, text = text, mimeType = JSON_MIME_TYPE)))
        }
    }

    val closed = CompletableDeferred<Unit>()
    session.onClose { closed.complete(Unit) }
    session.connect(StdioServerTransport(
        input = System.`in`.asSource().buffered(),
        output = protocolOutput.asSink().buffered(),
    ))
    closed.await()
}

internal suspend fun callTool(access: RecordingAccess, name: String, args: JsonObject?): CallToolResult {
    val audit = buildJsonObject {
        put("event", "mcp_tool_call")
        put("tool", tools.firstOrNull { it.name == name }?.name ?: "unknown")
    }.toMutableMap()
    fun recordGuild(guildId: ULong) {
        audit["guildId"] = JsonPrimitive(guildId.toString())
    }

    return try {
        val result = when (name) {
            LIST_RECORDINGS -> {
                val guildId = parseDiscordId(args.requiredString("guildId")) ?: invalidArgument("Invalid guildId")
                recordGuild(guildId)
                val limit = args.integer("limit", DEFAULT_LIMIT.toLong(), 1..DEFAULT_LIMIT.toLong())
                val offset = args.integer("offset", 0, 0..Long.MAX_VALUE)
                access.list(guildId, limit.toInt(), offset)
            }
            SEARCH_TRANSCRIPTS -> {
                val guildId = parseDiscordId(args.requiredString("guildId")) ?: invalidArgument("Invalid guildId")
                recordGuild(guildId)
                val query = args.requiredString("query")
                val limit = args.integer("limit", SEARCH_DEFAULT_LIMIT, 1..100L)
                access.search(guildId, query, limit.toInt())
            }
            SEARCH_SUMMARIES -> {
                val guildId = parseDiscordId(args.requiredString("guildId")) ?: invalidArgument("Invalid guildId")
                recordGuild(guildId)
                val query = args.requiredString("query")
                val limit = args.integer("limit", SEARCH_DEFAULT_LIMIT, 1..100L)
                access.searchSummaries(guildId, query, limit.toInt())
            }
            GET_RECORDING, GET_TRANSCRIPT, GET_SUMMARY, GET_CHAT, CREATE_DOWNLOAD_URL, DOWNLOAD_EXPORT -> {
                val id = parseRecordingId(args.requiredString("recordingId")) ?: invalidArgument("Invalid recordingId")
                audit["recordingId"] = JsonPrimitive(id.toString())
                when (name) {
                    GET_RECORDING -> access.detail(id, onGuild = ::recordGuild)
                    GET_TRANSCRIPT -> access.transcript(id, ::recordGuild)
                    GET_SUMMARY -> access.summary(id, ::recordGuild)
                    GET_CHAT -> toolResult(access.chat(id, ::recordGuild))
                    DOWNLOAD_EXPORT -> {
                        val exportId = parseRecordingId(args.requiredString("exportId")) ?: invalidArgument("Invalid exportId")
                        access.saveExport(id, exportId, ::recordGuild)
                    }
                    else -> {
                        val exportId = parseRecordingId(args.requiredString("exportId")) ?: invalidArgument("Invalid exportId")
                        val expiry = args.integer("expiresInSeconds", DEFAULT_EXPIRY, 1..MAX_EXPIRY)
                        access.download(id, exportId, expiry, ::recordGuild)
                    }
                }
            }
            else -> throw RequestFailure("unknown_tool", "Unknown tool")
        }
        when (result) {
            is CallToolResult -> result
            is JsonElement -> toolResult(result)
            else -> throw IllegalStateException("Unexpected tool result type")
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: RequestFailure) {
        toolError(failure.code, failure.message)
    } catch (_: Exception) {
        toolError("internal_error", "Recording request failed")
    } finally {
        logger.info("{}", JsonObject(audit))
    }
}

private suspend fun <T> resourceRequest(action: () -> T): T = withContext(Dispatchers.IO) {
    try {
        action()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: RequestFailure) {
        if (failure.code == "not_found") {
            throw McpException(ErrorCode.RESOURCE_NOT_FOUND, "Resource not found")
        }
        throw McpException(ErrorCode.INVALID_PARAMS, failure.message)
    } catch (_: Exception) {
        throw McpException(ErrorCode.INTERNAL_ERROR, "Recording resource request failed")
    }
}

private fun JsonObject?.requiredString(name: String): String =
    (this?.get(name) as? JsonPrimitive)?.takeIf { it.isString }?.content ?: invalidArgument("$name must be a string")

private fun JsonObject?.integer(name: String, default: Long, range: LongRange): Long {
    val element = this?.get(name) ?: return default
    return (element as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull?.takeIf { it in range }
        ?: invalidArgument("$name must be an integer between ${range.first} and ${range.last}")
}

private fun integerSchema(minimum: Long, maximum: Long, default: Long): JsonObject = buildJsonObject {
    put("type", "integer")
    put("minimum", minimum)
    put("maximum", maximum)
    put("default", default)
}

private fun toolResult(json: JsonElement, isError: Boolean = false): CallToolResult =
    CallToolResult(content = listOf(TextContent(json.toString())), isError = isError)

private fun toolError(code: String, message: String): CallToolResult = toolResult(buildJsonObject {
    put("error", buildJsonObject {
        put("code", code)
        put("message", message)
    })
}, isError = true)
