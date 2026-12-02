package net.kigawa.vorelis.bot

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import net.dv8tion.jda.api.entities.channel.ChannelType
import net.dv8tion.jda.api.interactions.InteractionContextType
import net.dv8tion.jda.api.interactions.commands.OptionType
import net.kigawa.vorelis.persistence.RecordingStatus
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.UUID

class RecordCommandsTest {
    @Test
    fun `command definition has the five subcommands in a guild-only command`() {
        val data = recordCommandData()
        assertEquals("record", data.name)
        assertEquals(setOf(InteractionContextType.GUILD), data.contexts)
        assertEquals(listOf("start", "stop", "status", "consent", "revoke"), data.subcommands.map { it.name })
        assertTrue(data.options.isEmpty())
        // Discord applies default permissions per top-level command, so none may be set or consent would be blocked.
        assertEquals(null, data.defaultPermissions.permissionsRaw)
    }

    @Test
    fun `only start takes an optional voice channel option and nobody can target another user`() {
        val subs = recordCommandData().subcommands.associateBy { it.name }
        val option = subs.getValue("start").options.single()
        assertEquals("channel", option.name)
        assertEquals(OptionType.CHANNEL, option.type)
        assertFalse(option.isRequired)
        assertEquals(setOf(ChannelType.VOICE), option.channelTypes.toSet())
        for (name in listOf("stop", "status", "consent", "revoke")) assertTrue(subs.getValue(name).options.isEmpty(), name)
        assertTrue(subs.values.none { s -> s.options.any { it.type == OptionType.USER } })
    }

    @Test
    fun `management subcommands require Manage Server and consent commands do not`() {
        assertEquals(
            mapOf("start" to true, "stop" to true, "status" to true, "consent" to false, "revoke" to false),
            RecordSubcommand.entries.associate { it.key to it.requiresManage },
        )
        assertEquals(net.dv8tion.jda.api.Permission.MANAGE_SERVER, MANAGE_PERMISSION)
        assertEquals(RecordSubcommand.STATUS, RecordSubcommand.find("status"))
        assertNull(RecordSubcommand.find("nope"))
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val store = FakeConsentStore()
    private val consent = ConsentService(store)
    private val control = RecordingControl(
        scope, 55u, consent,
        { PreparedRecording(UUID.randomUUID(), it) { stop -> stop.await() } },
        { RecordingStatus.RECORDING },
    )
    private val handler = RecordCommandHandler(control, consent)
    private val admin = Actor(1u, true)
    private val member = Actor(2u, false)

    @Test
    fun `consent and revoke act only on the caller and need no permission`() = runBlocking {
        handler.handle(RecordSubcommand.CONSENT, member)
        assertEquals(setOf(2uL), store.granted)
        handler.handle(RecordSubcommand.CONSENT, admin, channelId = 99u)
        assertEquals(setOf(1uL, 2uL), store.granted)
        handler.handle(RecordSubcommand.REVOKE, member)
        assertEquals(setOf(1uL), store.granted)
        assertTrue(handler.handle(RecordSubcommand.REVOKE, member).contains("していません"))
    }

    @Test
    fun `management commands are refused for members and work for managers`() = runBlocking {
        for (sub in listOf(RecordSubcommand.START, RecordSubcommand.STOP, RecordSubcommand.STATUS)) {
            assertTrue(handler.handle(sub, member).contains("サーバー管理権限"), sub.key)
        }
        assertTrue(handler.handle(RecordSubcommand.STOP, admin).contains("録音していません"))
        assertTrue(handler.handle(RecordSubcommand.START, admin).contains("録音を開始"))
        assertTrue(handler.handle(RecordSubcommand.START, admin).contains("すでに録音中"))
        assertTrue(handler.handle(RecordSubcommand.STATUS, admin).contains("録音中"))
        assertTrue(handler.handle(RecordSubcommand.STOP, admin).contains("停止を要求しました"))
    }
}
