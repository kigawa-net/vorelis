package net.kigawa.vorelis.mcp

import net.kigawa.vorelis.persistence.Channel
import net.kigawa.vorelis.persistence.ChatMessage
import net.kigawa.vorelis.persistence.Gap
import net.kigawa.vorelis.persistence.Guild
import net.kigawa.vorelis.persistence.MariaDbPersistence
import net.kigawa.vorelis.persistence.RecordingExport
import net.kigawa.vorelis.persistence.RecordingParticipant
import net.kigawa.vorelis.persistence.RecordingSession
import net.kigawa.vorelis.persistence.RecordingTrack
import net.kigawa.vorelis.persistence.SearchHit
import net.kigawa.vorelis.persistence.Summary
import net.kigawa.vorelis.persistence.SummaryHit
import net.kigawa.vorelis.persistence.Transcript
import java.util.UUID

internal interface RecordingCatalog {
    fun guilds(discordIds: Set<ULong>): List<Guild>
    fun recordings(guildId: UUID, limit: Int, offset: Long): List<RecordingSession>
    fun recording(id: UUID, guilds: Set<UUID>): RecordingSession?
    fun channels(guildId: UUID): List<Channel>
    fun channel(id: UUID): Channel?
    fun participantCounts(ids: List<UUID>): Map<UUID, Long>
    fun participants(id: UUID): List<RecordingParticipant>
    fun tracks(id: UUID): List<RecordingTrack>
    fun segmentCount(id: UUID): Long
    fun exports(id: UUID): List<RecordingExport>
    fun gaps(id: UUID): List<Gap>
    fun transcript(id: UUID): Transcript?
    fun summary(id: UUID): Summary?
    fun chatMessages(id: UUID): List<ChatMessage> = emptyList()
    fun export(id: UUID, exportId: UUID): RecordingExport?
    fun search(guildIds: Set<UUID>, query: String, limit: Int): List<SearchHit>
    fun searchSummaries(guildIds: Set<UUID>, query: String, limit: Int): List<SummaryHit>
}

internal class MariaDbRecordingCatalog(private val db: MariaDbPersistence) : RecordingCatalog {
    override fun guilds(discordIds: Set<ULong>) = db.guilds.listByDiscordIds(discordIds)
    override fun recordings(guildId: UUID, limit: Int, offset: Long) = db.sessions.listByGuild(guildId, limit, offset)
    override fun recording(id: UUID, guilds: Set<UUID>) = db.sessions.findByGuilds(id, guilds)
    override fun channels(guildId: UUID) = db.channels.listByGuild(guildId)
    override fun channel(id: UUID) = db.channels.find(id)
    override fun participantCounts(ids: List<UUID>) = db.participants.countUsersBySession(ids)
    override fun participants(id: UUID) = db.participants.listBySession(id)
    override fun tracks(id: UUID) = db.tracks.listBySession(id)
    override fun segmentCount(id: UUID) = db.segments.countBySession(id)
    override fun exports(id: UUID) = db.exports.listBySession(id)
    override fun gaps(id: UUID) = db.gaps.listBySession(id)
    override fun transcript(id: UUID) = db.transcripts.findBySession(id)
    override fun summary(id: UUID) = db.summaries.findBySession(id)
    override fun chatMessages(id: UUID) = db.chatMessages.listBySession(id)
    override fun export(id: UUID, exportId: UUID) = db.exports.findBySession(id, exportId)
    override fun search(guildIds: Set<UUID>, query: String, limit: Int) = db.search.search(guildIds, query, limit, 0).hits
    override fun searchSummaries(guildIds: Set<UUID>, query: String, limit: Int) =
        db.search.searchSummaries(guildIds, query, limit, 0).hits
}
