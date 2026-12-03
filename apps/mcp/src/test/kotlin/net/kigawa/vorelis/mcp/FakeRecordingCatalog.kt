package net.kigawa.vorelis.mcp

import net.kigawa.vorelis.persistence.Channel
import net.kigawa.vorelis.persistence.Gap
import net.kigawa.vorelis.persistence.Guild
import net.kigawa.vorelis.persistence.RecordingExport
import net.kigawa.vorelis.persistence.RecordingParticipant
import net.kigawa.vorelis.persistence.RecordingSession
import net.kigawa.vorelis.persistence.RecordingStatus
import net.kigawa.vorelis.persistence.RecordingTrack
import net.kigawa.vorelis.persistence.SearchHit
import net.kigawa.vorelis.persistence.SummaryHit
import net.kigawa.vorelis.persistence.Summary
import net.kigawa.vorelis.persistence.Transcript
import net.kigawa.vorelis.persistence.TranscriptSegment
import net.kigawa.vorelis.storage.api.ExportKey
import java.time.Instant
import java.util.UUID

internal class FakeRecordingCatalog : RecordingCatalog {
    val guild = Guild(UUID.randomUUID(), 101u, "A")
    val otherGuild = Guild(UUID.randomUUID(), 102u, "B")
    private val voice = Channel(UUID.randomUUID(), guild.id, 201u, "voice-a")
    val session = session(UUID.fromString("672841ee-9c39-45ea-bb43-109d529b185e"), guild.id)
    val otherSession = session(UUID.randomUUID(), otherGuild.id)
    val key = ExportKey(guild.discordId, voice.discordId, session.id, "mix.ogg")
    val savedExport = RecordingExport(UUID.randomUUID(), session.id, null, "ogg", key.toString(), 4, Instant.EPOCH)
    private val transcript = Transcript(
        UUID.randomUUID(), session.id, "ja", "mock-stt", "fixture transcript", 1.0, Instant.EPOCH,
        listOf(TranscriptSegment(0, 1000, "fixture transcript")),
    )
    private val summary = Summary(UUID.randomUUID(), transcript.id, "## Fixture minutes", "mock-llm", Instant.EPOCH, Instant.EPOCH)
    val sessions = mutableListOf(session, otherSession)
    var lastList: Pair<Int, Long>? = null

    private fun session(id: UUID, guildId: UUID) =
        RecordingSession(id, guildId, voice.id, RecordingStatus.COMPLETED, Instant.EPOCH, null, null)

    override fun guilds(discordIds: Set<ULong>) = listOf(guild, otherGuild).filter { it.discordId in discordIds }
    override fun recordings(guildId: UUID, limit: Int, offset: Long): List<RecordingSession> {
        lastList = limit to offset
        val rows = sessions.filter { it.guildId == guildId }
        return rows.drop(offset.coerceAtMost(rows.size.toLong()).toInt()).take(limit)
    }
    override fun recording(id: UUID, guilds: Set<UUID>) = sessions.find { it.id == id && it.guildId in guilds }
    override fun channels(guildId: UUID) = listOf(voice).filter { it.guildId == guildId }
    override fun channel(id: UUID) = voice.takeIf { it.id == id }
    override fun participantCounts(ids: List<UUID>) = ids.associateWith { 0L }
    override fun participants(id: UUID) = emptyList<RecordingParticipant>()
    override fun tracks(id: UUID) = emptyList<RecordingTrack>()
    override fun segmentCount(id: UUID) = 0L
    override fun exports(id: UUID) = listOf(savedExport).filter { it.sessionId == id }
    val gap = Gap(UUID.fromString("11111111-1111-1111-1111-111111111111"), null, 1000, 3500, "voice.disconnected")
    override fun gaps(id: UUID) = listOf(gap).filter { id == session.id }
    class SearchCall(val guildIds: Set<UUID>, val query: String, val limit: Int)
    val searchCalls = mutableListOf<SearchCall>()
    override fun search(guildIds: Set<UUID>, query: String, limit: Int): List<SearchHit> {
        searchCalls += SearchCall(guildIds, query, limit)
        return listOf(SearchHit(session.id, transcript.id, UUID.randomUUID(), 0, 1000, "fixture transcript", null))
    }
    class SummarySearchCall(val guildIds: Set<UUID>, val query: String, val limit: Int)
    val summarySearchCalls = mutableListOf<SummarySearchCall>()
    override fun searchSummaries(guildIds: Set<UUID>, query: String, limit: Int): List<SummaryHit> {
        summarySearchCalls += SummarySearchCall(guildIds, query, limit)
        return listOf(SummaryHit(session.id, transcript.id, summary.id, "Fixture minutes excerpt", "mock-llm", Instant.EPOCH))
    }
    override fun transcript(id: UUID) = transcript.takeIf { id == session.id }
    override fun summary(id: UUID) = summary.takeIf { id == session.id }
    override fun export(id: UUID, exportId: UUID) = savedExport.takeIf { it.sessionId == id && it.id == exportId }
}
