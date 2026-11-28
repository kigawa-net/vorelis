package net.kigawa.vorelis.bot

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import net.kigawa.vorelis.persistence.GuildPolicies
import net.kigawa.vorelis.persistence.RecordingPolicySettings

/** Storage seen by the commands; the guild default is the only scope the commands touch. */
internal interface PolicyStore {
    fun updateDefault(changes: JsonObject)
    fun load(): GuildPolicies
}

/** /record auto enable | disable | status. Callers have already been checked for the management permission. */
internal class AutoPolicyService(
    private val store: PolicyStore,
    private val onChange: (GuildPolicies) -> Unit,
    private val audit: (action: String, userId: ULong) -> Unit = { _, _ -> },
) {
    fun enable(userId: ULong, channelId: ULong?): String {
        store.updateDefault(
            buildJsonObject {
                put("enabled", true)
                if (channelId != null) put("targetChannels", JsonArray(listOf(JsonPrimitive(channelId.toString()))))
            },
        )
        changed("auto_record.enable", userId)
        return "自動録音を有効にしました。" + if (channelId != null) "対象: <#$channelId>" else "対象: 設定済みの対象チャンネル(未設定なら全ボイスチャンネル)"
    }

    fun disable(userId: ULong): String {
        store.updateDefault(buildJsonObject { put("enabled", false) })
        changed("auto_record.disable", userId)
        return "自動録音を無効にしました。"
    }

    fun status(): String = describe(store.load().default)

    private fun changed(action: String, userId: ULong) {
        onChange(store.load())
        runCatching { audit(action, userId) }
    }

    internal fun describe(s: RecordingPolicySettings): String {
        return buildString {
            appendLine("自動録音: ${if (s.enabled) "有効" else "無効"}")
            appendLine("対象チャンネル: ${if (s.targetChannels.isEmpty()) "すべて" else s.targetChannels.sorted().joinToString(", ") { "<#$it>" }}")
            appendLine("最小人数: ${s.minimumMembers}")
            appendLine("開始遅延: ${s.startDelaySeconds} 秒 / 停止遅延: ${s.stopDelaySeconds} 秒")
            append("最大録音時間: ${s.maximumDurationSeconds?.let { "$it 秒" } ?: "無制限"}")
        }
    }
}
