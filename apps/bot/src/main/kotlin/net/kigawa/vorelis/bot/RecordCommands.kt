package net.kigawa.vorelis.bot

import net.dv8tion.jda.api.Permission
import net.dv8tion.jda.api.entities.channel.ChannelType
import net.dv8tion.jda.api.events.interaction.command.SlashCommandInteractionEvent
import net.dv8tion.jda.api.hooks.ListenerAdapter
import net.dv8tion.jda.api.interactions.InteractionContextType
import net.dv8tion.jda.api.interactions.commands.OptionType
import net.dv8tion.jda.api.interactions.commands.build.Commands
import net.dv8tion.jda.api.interactions.commands.build.OptionData
import net.dv8tion.jda.api.interactions.commands.build.SlashCommandData
import net.dv8tion.jda.api.interactions.commands.build.SubcommandData
import net.dv8tion.jda.api.interactions.commands.build.SubcommandGroupData
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import net.kigawa.vorelis.persistence.RecordingStatus
import org.slf4j.LoggerFactory

/** Who may run a subcommand. Discord cannot set permissions per subcommand, so this is enforced in code. */
internal enum class RecordSubcommand(val key: String, val description: String, val requiresManage: Boolean) {
    START("start", "録音を開始します", true),
    STOP("stop", "録音を停止します", true),
    STATUS("status", "録音の状態を表示します", true),
    CONSENT("consent", "自分の音声を録音・保存することに同意します", false),
    REVOKE("revoke", "録音への同意を取り消します", false),
    ;

    companion object {
        fun find(key: String?) = entries.firstOrNull { it.key == key }
    }
}

/** `/record auto <sub>`; the group exists so the three subcommands stay under one name. All need Manage Server. */
internal enum class AutoSubcommand(val key: String, val description: String) {
    ENABLE("enable", "自動録音を有効にします"),
    DISABLE("disable", "自動録音を無効にします"),
    STATUS("status", "自動録音の設定を表示します"),
    ;

    companion object {
        fun find(key: String?) = entries.firstOrNull { it.key == key }
    }
}

internal const val AUTO_GROUP = "auto"

/** Permission a caller needs to run the management subcommands. ADMINISTRATOR satisfies it in Discord. */
internal val MANAGE_PERMISSION = Permission.MANAGE_SERVER

internal const val RECORD_COMMAND = "record"
internal const val CHANNEL_OPTION = "channel"

/** Pure definition of the guild command; registered at startup and checked in tests. */
internal fun recordCommandData(): SlashCommandData =
    Commands.slash(RECORD_COMMAND, "Vorelis の録音を操作します")
        .setContexts(InteractionContextType.GUILD)
        .addSubcommands(
            SubcommandData(RecordSubcommand.START.key, RecordSubcommand.START.description)
                .addOptions(
                    OptionData(OptionType.CHANNEL, CHANNEL_OPTION, "録音するボイスチャンネル(省略時は既定)", false)
                        .setChannelTypes(ChannelType.VOICE),
                ),
            SubcommandData(RecordSubcommand.STOP.key, RecordSubcommand.STOP.description),
            SubcommandData(RecordSubcommand.STATUS.key, RecordSubcommand.STATUS.description),
            SubcommandData(RecordSubcommand.CONSENT.key, RecordSubcommand.CONSENT.description),
            SubcommandData(RecordSubcommand.REVOKE.key, RecordSubcommand.REVOKE.description),
        )
        .addSubcommandGroups(
            SubcommandGroupData(AUTO_GROUP, "自動録音ポリシーを操作します").addSubcommands(
                SubcommandData(AutoSubcommand.ENABLE.key, AutoSubcommand.ENABLE.description)
                    .addOptions(
                        OptionData(OptionType.CHANNEL, CHANNEL_OPTION, "対象にするボイスチャンネル(省略時は設定済みの対象)", false)
                            .setChannelTypes(ChannelType.VOICE),
                    ),
                SubcommandData(AutoSubcommand.DISABLE.key, AutoSubcommand.DISABLE.description),
                SubcommandData(AutoSubcommand.STATUS.key, AutoSubcommand.STATUS.description),
            ),
        )

/** Discord-independent command logic; every reply is plain text meant to be shown ephemerally. */
internal class RecordCommandHandler(
    private val control: RecordingControl,
    private val consent: ConsentService,
    private val autoPolicy: AutoPolicyService? = null,
) {
    fun handleAuto(subcommand: AutoSubcommand, actor: Actor, channelId: ULong? = null): String {
        if (!actor.canManage) return DENIED
        val service = autoPolicy ?: return "自動録音は利用できません。"
        return when (subcommand) {
            AutoSubcommand.ENABLE -> service.enable(actor.userId, channelId)
            AutoSubcommand.DISABLE -> service.disable(actor.userId)
            AutoSubcommand.STATUS -> service.status()
        }
    }

    private fun consentSummary(granted: Int): String =
        if (consent.defaultGranted) "同意: 全員（拒否 ${consent.revokedCount} 人）" else "同意済みユーザー: $granted 人"

    private fun consentNote(): String =
        if (consent.defaultGranted) "同意した音声と、拒否していないユーザーの音声を保存します。" else "同意したユーザーの音声のみ保存されます。"

    suspend fun handle(
        subcommand: RecordSubcommand,
        actor: Actor,
        channelId: ULong? = null,
        memberChannelId: ULong? = null,
        /** 公開チャンネルへの通知（開始・停止）。テストや自動録音では省略される。 */
        notify: ((String) -> Unit)? = null,
    ): String = when (subcommand) {
        // consent and revoke take no user argument: they only ever act on the caller.
        RecordSubcommand.CONSENT ->
            if (consent.grant(actor.userId)) "録音への同意を保存しました。以後あなたの音声が録音されます。" else "すでに同意済みです。"
        RecordSubcommand.REVOKE ->
            if (consent.revoke(actor.userId)) "同意を取り消しました。これ以降あなたの音声は保存されません。" else "同意していません。"
        RecordSubcommand.START -> when (val result = control.start(actor, channelId, memberChannelId)) {
            is StartResult.Started -> {
                notify?.invoke(
                    "🔴 <#${result.channelId}> で録音を開始しました。このチャンネルの音声は保存されます。" +
                        "拒否する場合は `/record revoke` を実行してください。",
                )
                "録音を開始します(<#${result.channelId}>)。${consentNote()}"
            }
            is StartResult.AlreadyRecording -> "すでに録音中です(<#${result.channelId}>、状態: ${statusName(result.status)})。"
            StartResult.Denied -> DENIED
            StartResult.NoChannel -> "ボイスチャンネルに参加してから実行してください（または channel を指定してください）。"
            StartResult.InvalidChannel -> "指定されたボイスチャンネルを利用できません。"
            StartResult.LeasedElsewhere -> "このボイスチャンネルは他のインスタンスが録音中です。"
            StartResult.Failed -> "録音を開始できませんでした。"
        }
        RecordSubcommand.STOP -> when (val result = control.requestStop(actor, memberChannelId)) {
            is StopResult.Stopped -> {
                notify?.invoke("⏹ 録音を停止しました。処理が終わると録音一覧に表示されます。")
                "停止を要求しました。確定処理はバックグラウンドで継続しています。"
            }
            StopResult.NotRecording -> "録音していません。"
            StopResult.Denied -> DENIED
        }
        RecordSubcommand.STATUS -> when (val result = control.status(actor)) {
            is StatusResult.Idle -> "録音していません。${consentSummary(result.consentedUsers)}"
            is StatusResult.Active ->
                "録音中(<#${result.channelId}>、状態: ${statusName(result.status)})。${consentSummary(result.consentedUsers)}"
            StatusResult.Denied -> DENIED
        }
    }

    private fun statusName(status: RecordingStatus?) = status?.name ?: "不明"

    private companion object {
        const val DENIED = "このコマンドにはサーバー管理権限が必要です。"
    }
}

/** Thin JDA adapter: maps an interaction to [RecordCommandHandler] and replies ephemerally. */
internal class RecordCommandListener(
    private val guildId: Long,
    private val handler: RecordCommandHandler,
    private val scope: CoroutineScope,
) : ListenerAdapter() {
    private val log = LoggerFactory.getLogger(RecordCommandListener::class.java)

    override fun onSlashCommandInteraction(event: SlashCommandInteractionEvent) {
        if (event.name != RECORD_COMMAND) return
        val auto = if (event.subcommandGroup == AUTO_GROUP) AutoSubcommand.find(event.subcommandName) else null
        val subcommand = if (event.subcommandGroup == null) RecordSubcommand.find(event.subcommandName) else null
        // Guild ごとにリスナーを登録しているので、他 Guild のイベントは黙って無視する
        // （reply すると別 Guild のリスナーが先に応答して "already acknowledged" になる）。
        if (event.guild?.idLong != guildId) return
        if (subcommand == null && auto == null) {
            event.reply("このコマンドは利用できません。").setEphemeral(true).queue()
            return
        }
        val commandKey = auto?.key ?: checkNotNull(subcommand).key
        val actor = Actor(event.user.idLong.toULong(), event.member?.hasPermission(MANAGE_PERMISSION) == true)
        val channelId = event.getOption(CHANNEL_OPTION)?.asChannel?.idLong?.toULong()
        // オプション未指定なら、コマンドを打った人が今入っている VC を使う。
        val memberChannelId = event.member?.voiceState?.channel?.idLong?.toULong()
        val startedAt = System.nanoTime()
        event.deferReply(true).queue()
        scope.launch {
            val message = try {
                if (auto != null) {
                    handler.handleAuto(auto, actor, channelId)
                } else {
                    handler.handle(checkNotNull(subcommand), actor, channelId, memberChannelId) { notice ->
                        // 公開チャンネル（コマンドを打った場所）へ通知する。
                        event.channel.sendMessage(notice).queue()
                    }
                }
            } catch (failure: Exception) {
                log.error("Command {} failed ({})", commandKey, failure.javaClass.simpleName)
                "コマンドの実行に失敗しました。"
            }
            event.hook.editOriginal(message).queue()
            log.info("Command {} replied in {} ms", commandKey, (System.nanoTime() - startedAt) / 1_000_000)
        }
    }
}
