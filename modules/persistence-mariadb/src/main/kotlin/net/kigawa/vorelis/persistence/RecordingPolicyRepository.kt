package net.kigawa.vorelis.persistence

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.longOrNull
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.isNull
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update
import java.time.Instant
import java.util.UUID

/**
 * Automatic recording settings (design 7.2). Retention Period is not part of this model (the retention job handles it).
 *
 * An empty [targetChannels] means every voice channel that is not in [excludedChannels].
 * An empty [allowedRoleIds] means everyone counts; otherwise only members holding at least one of these Discord roles do.
 */
data class RecordingPolicySettings(
    val enabled: Boolean = false,
    val targetChannels: Set<ULong> = emptySet(),
    val minimumMembers: Int = 1,
    val startDelaySeconds: Long = 10,
    val stopDelaySeconds: Long = 30,
    val excludedChannels: Set<ULong> = emptySet(),
    val excludedUsers: Set<ULong> = emptySet(),
    /** Null means unlimited. */
    val maximumDurationSeconds: Long? = null,
    val allowedRoleIds: Set<ULong> = emptySet(),
) {
    companion object {
        const val MAX_SECONDS = 7L * 24 * 3600
        const val MAX_MEMBERS = 1000
        const val MAX_IDS = 1000
        val KEYS = setOf(
            "enabled", "targetChannels", "minimumMembers", "startDelaySeconds", "stopDelaySeconds",
            "excludedChannels", "excludedUsers", "maximumDurationSeconds", "allowedRoleIds",
        )

        /**
         * Validates a (possibly partial) settings object and returns it with only known keys, in a canonical form.
         * Unknown keys are dropped; a known key with a bad type or range throws [IllegalArgumentException].
         */
        fun sanitize(raw: JsonObject): JsonObject = buildJsonObject {
            for ((key, value) in raw) {
                if (key !in KEYS) continue
                when (key) {
                    "enabled" -> put(key, JsonPrimitive(bool(key, value)))
                    "minimumMembers" -> put(key, JsonPrimitive(long(key, value, 1, MAX_MEMBERS.toLong())))
                    "startDelaySeconds", "stopDelaySeconds" -> put(key, JsonPrimitive(long(key, value, 0, MAX_SECONDS)))
                    "maximumDurationSeconds" ->
                        put(key, if (value is JsonNull) JsonNull else JsonPrimitive(long(key, value, 1, MAX_SECONDS)))
                    else -> put(key, buildJsonArray { ids(key, value).sorted().forEach { add(JsonPrimitive(it.toString())) } })
                }
            }
        }

        /** Builds settings from a settings object; missing keys take their defaults. */
        fun fromJson(raw: JsonObject): RecordingPolicySettings {
            val s = sanitize(raw)
            val default = RecordingPolicySettings()
            return RecordingPolicySettings(
                enabled = s["enabled"]?.let { bool("enabled", it) } ?: default.enabled,
                targetChannels = s["targetChannels"]?.let { ids("targetChannels", it) } ?: default.targetChannels,
                minimumMembers = s["minimumMembers"]?.let { long("minimumMembers", it, 1, MAX_MEMBERS.toLong()).toInt() }
                    ?: default.minimumMembers,
                startDelaySeconds = s["startDelaySeconds"]?.let { long("startDelaySeconds", it, 0, MAX_SECONDS) }
                    ?: default.startDelaySeconds,
                stopDelaySeconds = s["stopDelaySeconds"]?.let { long("stopDelaySeconds", it, 0, MAX_SECONDS) }
                    ?: default.stopDelaySeconds,
                excludedChannels = s["excludedChannels"]?.let { ids("excludedChannels", it) } ?: default.excludedChannels,
                excludedUsers = s["excludedUsers"]?.let { ids("excludedUsers", it) } ?: default.excludedUsers,
                maximumDurationSeconds = if (s.containsKey("maximumDurationSeconds")) {
                    (s["maximumDurationSeconds"] as? JsonPrimitive)?.takeUnless { it is JsonNull }
                        ?.let { long("maximumDurationSeconds", it, 1, MAX_SECONDS) }
                } else default.maximumDurationSeconds,
                allowedRoleIds = s["allowedRoleIds"]?.let { ids("allowedRoleIds", it) } ?: default.allowedRoleIds,
            )
        }

        private fun bool(key: String, value: JsonElement): Boolean =
            requireNotNull((value as? JsonPrimitive)?.takeIf { !it.isString }?.booleanOrNull) { "$key must be a boolean" }

        private fun long(key: String, value: JsonElement, min: Long, max: Long): Long {
            val number = (value as? JsonPrimitive)?.takeIf { !it.isString }?.longOrNull
            require(number != null && number in min..max) { "$key must be an integer between $min and $max" }
            return number
        }

        private fun ids(key: String, value: JsonElement): Set<ULong> {
            require(value is JsonArray && value.size <= MAX_IDS) { "$key must be an array of at most $MAX_IDS Discord IDs" }
            return value.map { element ->
                val id = (element as? JsonPrimitive)?.takeUnless { it is JsonNull }?.content?.toULongOrNull()
                requireNotNull(id?.takeIf { it > 0u }) { "$key must contain Discord IDs" }
            }.toSet()
        }
    }
}

/** [channelId] is the internal channel ID; null is the guild default. [settings] is the effective result. */
data class RecordingPolicy(val guildId: UUID, val channelId: UUID?, val settings: RecordingPolicySettings)

/** Effective settings for one guild keyed by Discord channel ID; [default] applies to every other channel. */
data class GuildPolicies(val default: RecordingPolicySettings, val byChannel: Map<ULong, RecordingPolicySettings>) {
    fun forChannel(discordChannelId: ULong): RecordingPolicySettings = byChannel[discordChannelId] ?: default
}

/** Stored (not merged) settings: [default] is null until one is saved; [overrides] holds only the keys each channel overrides. */
data class StoredPolicies(val default: JsonObject?, val overrides: Map<UUID, JsonObject>)

/**
 * Guild default (channel_id NULL) plus optional per-channel rows. A channel row stores only the keys it overrides;
 * the effective settings are the default's keys overlaid with the channel's.
 */
class RecordingPolicyRepository internal constructor(private val database: Database) {
    /** Stores the validated settings for the guild default ([channelId] null) or one channel, replacing the row. */
    fun upsert(guildId: UUID, channelId: UUID?, settings: JsonObject): Unit = transaction(database) {
        val sanitized = RecordingPolicySettings.sanitize(settings)
        val encoded = Json.encodeToString(JsonObject.serializer(), sanitized)
        val now = Instant.now().toUtcDateTime()
        val match = { (RecordingPolicies.guildId eq guildId) and (channelId?.let { RecordingPolicies.channelId eq it } ?: RecordingPolicies.channelId.isNull()) }
        val updated = RecordingPolicies.update({ match() }) {
            it[RecordingPolicies.settings] = encoded
            it[updatedAt] = now
        }
        if (updated == 0) {
            RecordingPolicies.insert {
                it[id] = UUID.randomUUID()
                it[RecordingPolicies.guildId] = guildId
                it[RecordingPolicies.channelId] = channelId
                it[RecordingPolicies.settings] = encoded
                it[updatedAt] = now
            }
        }
        Unit
    }

    /** Merges [changes] into the stored object for that scope, so one flag can be changed without losing the rest. */
    fun update(guildId: UUID, channelId: UUID?, changes: JsonObject): Unit = transaction(database) {
        val stored = RecordingPolicies.selectAll().where {
            (RecordingPolicies.guildId eq guildId) and (channelId?.let { RecordingPolicies.channelId eq it } ?: RecordingPolicies.channelId.isNull())
        }.forUpdate().singleOrNull()?.get(RecordingPolicies.settings)?.let(::parseStored) ?: JsonObject(emptyMap())
        upsert(guildId, channelId, JsonObject(stored + RecordingPolicySettings.sanitize(changes)))
    }

    /** Stores [settings] as the guild default only if no default row exists yet. Returns true if it was stored. */
    fun insertDefaultIfAbsent(guildId: UUID, settings: JsonObject): Boolean = transaction(database) {
        val exists = RecordingPolicies.selectAll()
            .where { (RecordingPolicies.guildId eq guildId) and RecordingPolicies.channelId.isNull() }.forUpdate().any()
        if (!exists) upsert(guildId, null, settings)
        !exists
    }

    fun findEffective(guildId: UUID, channelId: UUID? = null): RecordingPolicy = transaction(database) {
        val rows = RecordingPolicies.selectAll().where { RecordingPolicies.guildId eq guildId }.toList()
        val guildRaw = rows.firstOrNull { it[RecordingPolicies.channelId] == null }?.let { parseStored(it[RecordingPolicies.settings]) }
        val channelRaw = channelId?.let { id ->
            rows.firstOrNull { it[RecordingPolicies.channelId] == id }?.let { parseStored(it[RecordingPolicies.settings]) }
        }
        RecordingPolicy(guildId, channelId, RecordingPolicySettings.fromJson(JsonObject((guildRaw ?: emptyMap()) + (channelRaw ?: emptyMap()))))
    }

    /** Raw stored rows for the guild, keyed by internal channel ID, for editing UIs. */
    fun listStored(guildId: UUID): StoredPolicies = transaction(database) {
        val rows = RecordingPolicies.selectAll().where { RecordingPolicies.guildId eq guildId }.toList()
        StoredPolicies(
            rows.firstOrNull { it[RecordingPolicies.channelId] == null }?.let { parseStored(it[RecordingPolicies.settings]) },
            rows.mapNotNull { row -> row[RecordingPolicies.channelId]?.let { it to parseStored(row[RecordingPolicies.settings]) } }.toMap(),
        )
    }

    /** Removes one channel's override so it follows the guild default again. Returns true if a row existed. */
    fun deleteOverride(guildId: UUID, channelId: UUID): Boolean = transaction(database) {
        RecordingPolicies.deleteWhere { (RecordingPolicies.guildId eq guildId) and (RecordingPolicies.channelId eq channelId) } > 0
    }

    /** The guild default and every channel override, resolved, with channels keyed by Discord ID. */
    fun resolveAll(guildId: UUID): GuildPolicies = transaction(database) {
        val rows = RecordingPolicies.selectAll().where { RecordingPolicies.guildId eq guildId }.toList()
        val guildRaw = rows.firstOrNull { it[RecordingPolicies.channelId] == null }
            ?.let { parseStored(it[RecordingPolicies.settings]) } ?: JsonObject(emptyMap())
        val discordIds = Channels.selectAll().where { Channels.guildId eq guildId }.associate { it[Channels.id] to it[Channels.discordId] }
        val overrides = rows.mapNotNull { row ->
            val channel = row[RecordingPolicies.channelId] ?: return@mapNotNull null
            val discordId = discordIds[channel] ?: return@mapNotNull null
            discordId to RecordingPolicySettings.fromJson(JsonObject(guildRaw + parseStored(row[RecordingPolicies.settings])))
        }.toMap()
        GuildPolicies(RecordingPolicySettings.fromJson(guildRaw), overrides)
    }

    private fun parseStored(text: String): JsonObject =
        Json.parseToJsonElement(text) as? JsonObject ?: throw IllegalArgumentException("Stored policy is not an object")
}
