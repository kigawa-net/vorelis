package net.kigawa.vorelis.persistence

import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.upsert
import java.util.UUID

data class Guild(val id: UUID, val discordId: ULong, val name: String)

class GuildRepository internal constructor(private val database: Database) {
    fun upsert(discordId: ULong, name: String): Guild = transaction(database) {
        Guilds.upsert(onUpdate = { it[Guilds.nameValue] = name }) {
            it[id] = UUID.randomUUID()
            it[Guilds.discordId] = discordId
            it[nameValue] = name
        }
        Guilds.selectAll().where { Guilds.discordId eq discordId }.single().toGuild()
    }

    fun find(id: UUID): Guild? = transaction(database) {
        Guilds.selectAll().where { Guilds.id eq id }.singleOrNull()?.toGuild()
    }

    fun findByDiscordId(discordId: ULong): Guild? = transaction(database) {
        Guilds.selectAll().where { Guilds.discordId eq discordId }.singleOrNull()?.toGuild()
    }

    fun listByDiscordIds(discordIds: Set<ULong>): List<Guild> = transaction(database) {
        Guilds.selectAll().where { Guilds.discordId inList discordIds }.map { it.toGuild() }
    }

    fun listByIds(ids: Set<UUID>): List<Guild> = transaction(database) {
        Guilds.selectAll().where { Guilds.id inList ids }
            .orderBy(Guilds.nameValue to SortOrder.ASC, Guilds.id to SortOrder.ASC)
            .map { it.toGuild() }
    }

    private fun ResultRow.toGuild() = Guild(this[Guilds.id], this[Guilds.discordId], this[Guilds.nameValue])
}

data class Channel(val id: UUID, val guildId: UUID, val discordId: ULong, val name: String)

class ChannelRepository internal constructor(private val database: Database) {
    fun upsert(guildId: UUID, discordId: ULong, name: String): Channel = transaction(database) {
        Channels.upsert(onUpdate = { it[Channels.nameValue] = name }) {
            it[id] = UUID.randomUUID()
            it[Channels.guildId] = guildId
            it[Channels.discordId] = discordId
            it[nameValue] = name
        }
        val channel = Channels.selectAll().where { Channels.discordId eq discordId }.single().toChannel()
        require(channel.guildId == guildId) { "Discord channel belongs to a different guild" }
        channel
    }

    fun find(id: UUID): Channel? = transaction(database) {
        Channels.selectAll().where { Channels.id eq id }.singleOrNull()?.toChannel()
    }

    fun findByDiscordId(discordId: ULong): Channel? = transaction(database) {
        Channels.selectAll().where { Channels.discordId eq discordId }.singleOrNull()?.toChannel()
    }

    fun listByGuild(guildId: UUID): List<Channel> = transaction(database) {
        Channels.selectAll().where { Channels.guildId eq guildId }
            .orderBy(Channels.nameValue to SortOrder.ASC, Channels.id to SortOrder.ASC)
            .map { it.toChannel() }
    }

    private fun ResultRow.toChannel() =
        Channel(this[Channels.id], this[Channels.guildId], this[Channels.discordId], this[Channels.nameValue])
}
