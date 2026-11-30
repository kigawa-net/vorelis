package net.kigawa.vorelis.bot

import net.dv8tion.jda.api.entities.Member
import net.dv8tion.jda.api.events.guild.member.GuildMemberRoleAddEvent
import net.dv8tion.jda.api.events.guild.member.GuildMemberRoleRemoveEvent
import net.dv8tion.jda.api.events.guild.voice.GuildVoiceUpdateEvent
import net.dv8tion.jda.api.hooks.ListenerAdapter

/** Role IDs of [member]; empty when the roles are unavailable. */
internal fun roleIdsOf(member: Member?): Set<ULong> =
    try {
        member?.roles?.map { it.idLong.toULong() }?.toSet().orEmpty()
    } catch (_: RuntimeException) {
        emptySet()
    }

/**
 * Thin JDA adapter: forwards joins, leaves and moves of the configured guild, with the member's role IDs, to the driver.
 * Role changes are only delivered by Discord when the GUILD_MEMBERS intent is enabled (see ADR 0027).
 */
internal class AutoRecordVoiceListener(
    private val guildId: Long,
    private val driver: AutoRecordDriver,
) : ListenerAdapter() {
    override fun onGuildVoiceUpdate(event: GuildVoiceUpdateEvent) {
        if (event.guild.idLong != guildId) return
        val user = event.member.idLong.toULong()
        val roles = roleIdsOf(event.member)
        event.channelLeft?.let { driver.voiceChanged(it.idLong.toULong(), user, joined = false) }
        event.channelJoined?.let { driver.voiceChanged(it.idLong.toULong(), user, joined = true, roleIds = roles) }
    }

    override fun onGuildMemberRoleAdd(event: GuildMemberRoleAddEvent) = rolesChanged(event.guild.idLong, event.member)

    override fun onGuildMemberRoleRemove(event: GuildMemberRoleRemoveEvent) = rolesChanged(event.guild.idLong, event.member)

    private fun rolesChanged(eventGuildId: Long, member: Member) {
        if (eventGuildId != guildId) return
        val channel = member.voiceState?.channel ?: return
        driver.rolesChanged(channel.idLong.toULong(), member.idLong.toULong(), roleIdsOf(member))
    }
}
