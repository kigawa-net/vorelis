package net.kigawa.vorelis.bot

import net.dv8tion.jda.api.events.guild.voice.GuildVoiceUpdateEvent
import net.dv8tion.jda.api.hooks.ListenerAdapter

/** Thin JDA adapter: forwards joins, leaves and moves of the configured guild to the driver. */
internal class AutoRecordVoiceListener(
    private val guildId: Long,
    private val driver: AutoRecordDriver,
) : ListenerAdapter() {
    override fun onGuildVoiceUpdate(event: GuildVoiceUpdateEvent) {
        if (event.guild.idLong != guildId) return
        val user = event.member.idLong.toULong()
        event.channelLeft?.let { driver.voiceChanged(it.idLong.toULong(), user, joined = false) }
        event.channelJoined?.let { driver.voiceChanged(it.idLong.toULong(), user, joined = true) }
    }
}
