package net.kigawa.vorelis.mcp

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import net.kigawa.vorelis.persistence.summarize
import net.kigawa.vorelis.persistence.RecordingSession
import net.kigawa.vorelis.persistence.SearchRepository
import net.kigawa.vorelis.storage.api.ExportKey
import java.time.Duration
import java.util.UUID

internal const val DEFAULT_LIMIT = 100
internal const val DEFAULT_EXPIRY = 300L
internal const val MAX_EXPIRY = 3600L
internal const val RECORDING_URI_TEMPLATE = "vorelis://guilds/{discordGuildId}/recordings/{recordingId}"
private val recordingUriPattern = Regex("vorelis://guilds/([0-9]+)/recordings/([0-9a-fA-F-]+)")

internal fun parseDiscordId(value: String): ULong? =
    value.takeIf { it.isNotEmpty() && it.all { char -> char in '0'..'9' } }
        ?.toULongOrNull()?.takeIf { it != 0uL }

internal fun parseRecordingId(value: String): UUID? =
    runCatching { UUID.fromString(value) }.getOrNull()
        ?.takeIf { it.toString().equals(value, ignoreCase = true) }

internal fun parseGuildAllowlist(value: String?): Set<ULong> {
    require(!value.isNullOrBlank()) { "VORELIS_MCP_GUILD_IDS is required" }
    return value.split(',').mapTo(mutableSetOf()) { token ->
        requireNotNull(parseDiscordId(token.trim())) { "Invalid VORELIS_MCP_GUILD_IDS" }
    }
}

internal class RequestFailure(val code: String, override val message: String) : RuntimeException(message)
internal fun notFound(): Nothing = throw RequestFailure("not_found", "Recording or export not found")
internal fun invalidArgument(message: String): Nothing = throw RequestFailure("invalid_argument", message)

internal class RecordingAccess(
    private val catalog: RecordingCatalog,
    private val allowlist: Set<ULong>,
    /** 署名付き URL が使えない環境（クラスタ内 S3）向けに、MCP 自身が取得して保存する。 */
    private val loadExport: suspend (ExportKey) -> ByteArray = { ByteArray(0) },
    private val downloadDir: java.nio.file.Path = java.nio.file.Path.of("downloads"),
    // 末尾に置くことで、既存の `RecordingAccess(catalog, allowlist) { ... }` がそのまま動く。
    private val signDownload: suspend (ExportKey, Duration, Boolean) -> String = { _, _, _ -> "" },
) {
    fun list(guildId: ULong, limit: Int, offset: Long): JsonArray {
        if (guildId !in allowlist) throw RequestFailure("forbidden", "Guild is not allowed")
        val guild = catalog.guilds(setOf(guildId)).singleOrNull() ?: return JsonArray(emptyList())
        val sessions = catalog.recordings(guild.id, limit, offset)
        val channels = catalog.channels(guild.id).associateBy { it.id }
        val counts = catalog.participantCounts(sessions.map { it.id })
        return JsonArray(sessions.map { session ->
            buildJsonObject {
                putSession(session)
                put("channel", channels[session.channelId]?.name)
                put("participantCount", counts[session.id] ?: 0L)
            }
        })
    }

    fun search(guildId: ULong, query: String, limit: Int): JsonObject {
        if (guildId !in allowlist) throw RequestFailure("forbidden", "Guild is not allowed")
        val term = query.trim()
        if (term.codePointCount(0, term.length) !in SearchRepository.MIN_QUERY_LENGTH..SearchRepository.MAX_QUERY_LENGTH) {
            invalidArgument("query must be ${SearchRepository.MIN_QUERY_LENGTH}..${SearchRepository.MAX_QUERY_LENGTH} characters")
        }
        val guild = catalog.guilds(setOf(guildId)).singleOrNull()
        val hits = if (guild == null) emptyList() else catalog.search(setOf(guild.id), term, limit)
        return buildJsonObject {
            put("query", term)
            put("results", JsonArray(hits.map { hit ->
                buildJsonObject {
                    put("recordingId", hit.recordingId.toString())
                    put("transcriptId", hit.transcriptId.toString())
                    put("segmentId", hit.segmentId.toString())
                    put("startMillis", hit.startMillis)
                    put("endMillis", hit.endMillis)
                    put("text", hit.text)
                    put("userId", hit.userId?.toString())
                }
            }))
        }
    }

    fun searchSummaries(guildId: ULong, query: String, limit: Int): JsonObject {
        if (guildId !in allowlist) throw RequestFailure("forbidden", "Guild is not allowed")
        val term = query.trim()
        if (term.codePointCount(0, term.length) !in SearchRepository.MIN_QUERY_LENGTH..SearchRepository.MAX_QUERY_LENGTH) {
            invalidArgument("query must be ${SearchRepository.MIN_QUERY_LENGTH}..${SearchRepository.MAX_QUERY_LENGTH} characters")
        }
        val guild = catalog.guilds(setOf(guildId)).singleOrNull()
        val hits = if (guild == null) emptyList() else catalog.searchSummaries(setOf(guild.id), term, limit)
        return buildJsonObject {
            put("query", term)
            put("results", JsonArray(hits.map { hit ->
                buildJsonObject {
                    put("recordingId", hit.recordingId.toString())
                    put("transcriptId", hit.transcriptId.toString())
                    put("summaryId", hit.summaryId.toString())
                    put("excerpt", hit.excerpt)
                    put("model", hit.model)
                    put("createdAt", hit.createdAt.toString())
                }
            }))
        }
    }

    fun detail(id: UUID, guildId: ULong? = null, onGuild: (ULong) -> Unit = {}): JsonObject {
        val (recording, _) = authorizedRecording(id, guildId, onGuild)
        val channel = catalog.channel(recording.channelId)?.takeIf { it.guildId == recording.guildId } ?: notFound()
        return buildJsonObject {
            putSession(recording)
            put("channel", buildJsonObject {
                put("id", channel.id.toString())
                put("discordId", channel.discordId.toString())
                put("name", channel.name)
            })
            put("participants", JsonArray(catalog.participants(id).map { participant ->
                buildJsonObject {
                    put("id", participant.id.toString())
                    put("userId", participant.userId.toString())
                    put("joinedAt", participant.joinedAt.toString())
                    put("leftAt", participant.leftAt?.toString())
                }
            }))
            put("tracks", JsonArray(catalog.tracks(id).map { track ->
                buildJsonObject {
                    put("id", track.id.toString())
                    put("userId", track.userId.toString())
                    put("ssrc", track.ssrc.toLong())
                    put("lastSeqNo", track.lastSeqNo)
                }
            }))
            put("segmentCount", catalog.segmentCount(id))
            put("exports", JsonArray(catalog.exports(id).map { export ->
                buildJsonObject {
                    put("id", export.id.toString())
                    put("trackId", export.trackId?.toString())
                    put("format", export.format)
                    put("bytes", export.bytes)
                    put("createdAt", export.createdAt.toString())
                }
            }))
            val gaps = catalog.gaps(id)
            put("gaps", JsonArray(gaps.map { gap ->
                buildJsonObject {
                    put("id", gap.id.toString())
                    put("trackId", gap.trackId?.toString())
                    put("startMillis", gap.startMillis)
                    put("endMillis", gap.endMillis)
                    put("reason", gap.reason)
                }
            }))
            val summary = gaps.summarize()
            put("gapSummary", buildJsonObject {
                put("count", summary.count)
                put("totalMillis", summary.totalMillis)
                put("longestMillis", summary.longestMillis)
            })
        }
    }

    fun transcript(id: UUID, onGuild: (ULong) -> Unit): JsonObject {
        authorizedRecording(id, onGuild = onGuild)
        val transcript = catalog.transcript(id) ?: notFound()
        return buildJsonObject {
            put("language", transcript.language)
            put("model", transcript.model)
            put("text", transcript.text)
            put("durationSeconds", transcript.durationSeconds)
            put("segments", JsonArray(transcript.segments.map { segment ->
                buildJsonObject {
                    put("startMillis", segment.startMillis)
                    put("endMillis", segment.endMillis)
                    put("text", segment.text)
                }
            }))
        }
    }

    fun summary(id: UUID, onGuild: (ULong) -> Unit): JsonObject {
        authorizedRecording(id, onGuild = onGuild)
        val summary = catalog.summary(id) ?: notFound()
        return buildJsonObject {
            put("model", summary.model)
            put("markdown", summary.markdown)
            put("createdAt", summary.createdAt.toString())
        }
    }

    fun chat(id: UUID, onGuild: (ULong) -> Unit): JsonArray {
        authorizedRecording(id, onGuild = onGuild)
        val messages = catalog.chatMessages(id)
        return JsonArray(messages.map { message ->
            buildJsonObject {
                put("id", message.id.toString())
                put("messageId", message.messageId.toString())
                put("userId", message.userId.toString())
                put("displayName", message.displayName)
                put("offsetMillis", message.offsetMillis)
                put("text", message.text)
                put("createdAt", message.createdAt.toString())
            }
        })
    }

    suspend fun download(id: UUID, exportId: UUID, expiry: Long, onGuild: (ULong) -> Unit): JsonObject {
        val key = exportKey(id, exportId, onGuild)
        val url = signDownload(key, Duration.ofSeconds(expiry), true)
        return buildJsonObject {
            put("url", url)
            put("expiresInSeconds", expiry)
        }
    }

    /** エクスポートを取得してローカルに保存する。署名付き URL がブラウザ/エージェントから届かない構成向け。 */
    suspend fun saveExport(id: UUID, exportId: UUID, onGuild: (ULong) -> Unit): JsonObject {
        val key = exportKey(id, exportId, onGuild)
        val bytes = loadExport(key)
        java.nio.file.Files.createDirectories(downloadDir)
        val file = downloadDir.resolve("$id-$exportId-${key.path}").normalize()
        require(file.startsWith(downloadDir.normalize())) { "Invalid download path" }
        java.nio.file.Files.write(file, bytes)
        return buildJsonObject {
            put("path", file.toAbsolutePath().toString())
            put("bytes", bytes.size)
            put("format", key.path.substringAfterLast('.', ""))
        }
    }

    private suspend fun exportKey(id: UUID, exportId: UUID, onGuild: (ULong) -> Unit): ExportKey {
        val (recording, guildId) = authorizedRecording(id, onGuild = onGuild)
        val export = catalog.export(id, exportId) ?: notFound()
        val channel = catalog.channel(recording.channelId)?.takeIf { it.guildId == recording.guildId } ?: notFound()
        return runCatching { ExportKey.parse(export.objectKey) }.getOrNull()
            ?.takeIf { it.guildId == guildId && it.channelId == channel.discordId && it.sessionId == id }
            ?: notFound()
    }

    fun readResource(uri: String): JsonObject {
        val match = recordingUriPattern.matchEntire(uri) ?: notFound()
        val guildId = parseDiscordId(match.groupValues[1]) ?: notFound()
        val recordingId = parseRecordingId(match.groupValues[2]) ?: notFound()
        return detail(recordingId, guildId)
    }

    fun listResources(cursor: String?): RecordingResourcePage {
        val guilds = catalog.guilds(allowlist).sortedBy { it.discordId }
        val position = cursor?.let {
            val (guild, offset) = it.split(':', limit = 2).takeIf { parts -> parts.size == 2 }
                ?: invalidArgument("Invalid resource cursor")
            val guildId = parseDiscordId(guild)?.takeIf { id -> id in allowlist }
                ?: invalidArgument("Invalid resource cursor")
            val row = offset.toLongOrNull()?.takeIf { it in 0..Long.MAX_VALUE - DEFAULT_LIMIT }
                ?: invalidArgument("Invalid resource cursor")
            guildId to row
        }
        val uris = mutableListOf<String>()
        for (guild in guilds) {
            if (position != null && guild.discordId < position.first) continue
            val offset = position?.takeIf { it.first == guild.discordId }?.second ?: 0L
            val remaining = DEFAULT_LIMIT - uris.size
            val rows = catalog.recordings(guild.id, remaining + 1, offset)
            uris += rows.take(remaining).map { "vorelis://guilds/${guild.discordId}/recordings/${it.id}" }
            if (rows.size > remaining) return RecordingResourcePage(uris, "${guild.discordId}:${offset + remaining}")
        }
        return RecordingResourcePage(uris, null)
    }

    private fun authorizedRecording(
        id: UUID,
        requestedGuild: ULong? = null,
        onGuild: (ULong) -> Unit,
    ): Pair<RecordingSession, ULong> {
        if (requestedGuild != null && requestedGuild !in allowlist) notFound()
        val guilds = catalog.guilds(requestedGuild?.let(::setOf) ?: allowlist).associateBy { it.id }
        if (guilds.isEmpty()) notFound()
        val recording = catalog.recording(id, guilds.keys) ?: notFound()
        val guildId = guilds[recording.guildId]?.discordId ?: notFound()
        onGuild(guildId)
        return recording to guildId
    }
}

internal data class RecordingResourcePage(val uris: List<String>, val nextCursor: String?)

private fun JsonObjectBuilder.putSession(session: RecordingSession) {
    put("id", session.id.toString())
    put("status", session.status.name)
    put("startedAt", session.startedAt?.toString())
    put("endedAt", session.endedAt?.toString())
}
