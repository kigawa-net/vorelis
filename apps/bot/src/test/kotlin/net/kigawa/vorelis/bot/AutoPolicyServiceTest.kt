package net.kigawa.vorelis.bot

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import net.dv8tion.jda.api.entities.channel.ChannelType
import net.dv8tion.jda.api.interactions.commands.OptionType
import net.kigawa.vorelis.persistence.GuildPolicies
import net.kigawa.vorelis.persistence.RecordingPolicySettings
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class AutoPolicyServiceTest {
    private class FakeStore : PolicyStore {
        var raw = JsonObject(emptyMap())
        override fun updateDefault(changes: JsonObject) { raw = JsonObject(raw + RecordingPolicySettings.sanitize(changes)) }
        override fun load() = GuildPolicies(RecordingPolicySettings.fromJson(raw), emptyMap())
    }

    private val store = FakeStore()
    private val reloads = mutableListOf<GuildPolicies>()
    private val audits = mutableListOf<Pair<String, ULong>>()
    private val service = AutoPolicyService(store, { reloads += it }) { a, u -> audits += a to u }
    private val handler = RecordCommandHandler(
        RecordingControl(kotlinx.coroutines.GlobalScope, 1u, ConsentService(FakeConsentStore()), { error("unused") }, { null }),
        ConsentService(FakeConsentStore()), service,
    )
    private val admin = Actor(1u, true)
    private val member = Actor(2u, false)

    @Test
    fun `auto subcommands need Manage Server and change nothing otherwise`() {
        for (sub in AutoSubcommand.entries) assertTrue(handler.handleAuto(sub, member).contains("サーバー管理権限"), sub.key)
        assertTrue(reloads.isEmpty())
        assertTrue(audits.isEmpty())
        assertFalse(store.load().default.enabled)
    }

    @Test
    fun `enable and disable change the guild default, reload the engine and audit`() {
        handler.handleAuto(AutoSubcommand.ENABLE, admin, 55u)
        assertTrue(store.load().default.enabled)
        assertEquals(setOf(55uL), store.load().default.targetChannels)
        assertEquals(1, reloads.size)
        handler.handleAuto(AutoSubcommand.DISABLE, admin)
        assertFalse(store.load().default.enabled)
        assertEquals(setOf(55uL), store.load().default.targetChannels)
        assertEquals(listOf("auto_record.enable" to 1uL, "auto_record.disable" to 1uL), audits)
    }

    @Test
    fun `status describes enabled, channels, minimum members and delays`() {
        val text = handler.handleAuto(AutoSubcommand.STATUS, admin)
        assertTrue(text.contains("無効"))
        handler.handleAuto(AutoSubcommand.ENABLE, admin, 55u)
        val enabled = handler.handleAuto(AutoSubcommand.STATUS, admin)
        for (part in listOf("有効", "<#55>", "最小人数: 1", "開始遅延: 10 秒", "停止遅延: 30 秒", "無制限")) assertTrue(enabled.contains(part), part)
    }

    @Test
    fun `command definition has an auto group with three subcommands and a voice channel option on enable`() {
        val data = recordCommandData()
        assertEquals(listOf("start", "stop", "status", "consent", "revoke"), data.subcommands.map { it.name })
        val group = data.subcommandGroups.single()
        assertEquals("auto", group.name)
        assertEquals(listOf("enable", "disable", "status"), group.subcommands.map { it.name })
        val option = group.subcommands.first().options.single()
        assertEquals(OptionType.CHANNEL, option.type)
        assertEquals(setOf(ChannelType.VOICE), option.channelTypes.toSet())
        assertTrue(group.subcommands.drop(1).all { it.options.isEmpty() })
        assertEquals(null, data.defaultPermissions.permissionsRaw)
        assertEquals(AutoSubcommand.ENABLE, AutoSubcommand.find("enable"))
    }
}
