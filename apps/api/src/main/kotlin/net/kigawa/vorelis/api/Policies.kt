package net.kigawa.vorelis.api

import io.ktor.http.HttpStatusCode
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import net.kigawa.vorelis.persistence.MariaDbPersistence
import net.kigawa.vorelis.persistence.RecordingPolicySettings
import net.kigawa.vorelis.persistence.StoredPolicies
import java.util.UUID

/** Storage seam for the policy editing API. */
internal interface PolicyStore {
    fun stored(guildId: UUID): StoredPolicies
    fun save(guildId: UUID, channelId: UUID?, settings: JsonObject)
    fun deleteOverride(guildId: UUID, channelId: UUID)

    object Unconfigured : PolicyStore {
        override fun stored(guildId: UUID) = throw ApiFailure(HttpStatusCode.NotFound, "not_found", "Resource not found")
        override fun save(guildId: UUID, channelId: UUID?, settings: JsonObject) = stored(guildId).let { }
        override fun deleteOverride(guildId: UUID, channelId: UUID) = stored(guildId).let { }
    }
}

internal class MariaDbPolicyStore(private val db: MariaDbPersistence) : PolicyStore {
    override fun stored(guildId: UUID) = db.recordingPolicies.listStored(guildId)
    override fun save(guildId: UUID, channelId: UUID?, settings: JsonObject) = db.recordingPolicies.upsert(guildId, channelId, settings)
    override fun deleteOverride(guildId: UUID, channelId: UUID) {
        db.recordingPolicies.deleteOverride(guildId, channelId)
    }
}

@Serializable
internal data class PolicySettingsResponse(
    val enabled: Boolean,
    val targetChannels: List<String>,
    val minimumMembers: Int,
    val startDelaySeconds: Long,
    val stopDelaySeconds: Long,
    val excludedChannels: List<String>,
    val excludedUsers: List<String>,
    val maximumDurationSeconds: Long?,
    val allowedRoleIds: List<String>,
) {
    constructor(s: RecordingPolicySettings) : this(
        s.enabled, s.targetChannels.sorted().map { it.toString() }, s.minimumMembers, s.startDelaySeconds,
        s.stopDelaySeconds, s.excludedChannels.sorted().map { it.toString() }, s.excludedUsers.sorted().map { it.toString() },
        s.maximumDurationSeconds, s.allowedRoleIds.sorted().map { it.toString() },
    )
}

@Serializable
internal data class PolicyOverrideResponse(
    val channelId: String,
    val discordChannelId: String,
    /** Only the keys this channel overrides. */
    val overrides: JsonObject,
    /** Default merged with the overrides. */
    val settings: PolicySettingsResponse,
)

@Serializable
internal data class PoliciesResponse(
    val guildId: String,
    /** False while nothing was saved for the guild, in which case [default] is the built-in default. */
    val configured: Boolean,
    val default: PolicySettingsResponse,
    val overrides: List<PolicyOverrideResponse>,
)

internal fun buildPoliciesResponse(guildId: UUID, stored: StoredPolicies, channels: List<net.kigawa.vorelis.persistence.Channel>): PoliciesResponse {
    val base = stored.default ?: JsonObject(emptyMap())
    val byId = channels.associateBy { it.id }
    val overrides = stored.overrides.mapNotNull { (channelId, raw) ->
        val channel = byId[channelId] ?: return@mapNotNull null
        PolicyOverrideResponse(
            channelId.toString(), channel.discordId.toString(), RecordingPolicySettings.sanitize(raw),
            PolicySettingsResponse(RecordingPolicySettings.fromJson(JsonObject(base + raw))),
        )
    }.sortedBy { it.discordChannelId.toULongOrNull() }
    return PoliciesResponse(
        guildId.toString(), stored.default != null, PolicySettingsResponse(RecordingPolicySettings.fromJson(base)), overrides,
    )
}

internal class PolicyUpdate(val channelId: UUID?, val settings: JsonObject)

private const val MAX_BODY_CHARS = 200_000

/**
 * Parses `{ "channelId"?: uuid, "settings": {...} }`. Every bad field is reported, keyed by name
 * (settings fields as "settings.<key>"). Unknown settings keys are rejected rather than silently dropped.
 */
internal fun parsePolicyUpdate(text: String): PolicyUpdate {
    val body = try {
        if (text.length > MAX_BODY_CHARS) throw badRequest()
        Json.parseToJsonElement(text) as? JsonObject ?: throw badRequest()
    } catch (_: kotlinx.serialization.SerializationException) {
        throw badRequest()
    }
    val errors = linkedMapOf<String, String>()
    var channelId: UUID? = null
    for (key in body.keys) if (key != "channelId" && key != "settings") errors[key] = "unknown field"
    when (val raw = body["channelId"]) {
        null, JsonNull -> {}
        else -> {
            val id = (raw as? JsonPrimitive)?.takeIf { it.isString }?.content.orEmpty()
            channelId = try {
                UUID.fromString(id).takeIf { it.toString() == id.lowercase() }
            } catch (_: IllegalArgumentException) {
                null
            }
            if (channelId == null) errors["channelId"] = "channelId must be an internal channel UUID"
        }
    }
    val settings = body["settings"] as? JsonObject
    if (settings == null) {
        errors["settings"] = "settings must be an object"
    } else {
        for ((key, value) in settings) {
            if (key !in RecordingPolicySettings.KEYS) {
                errors["settings.$key"] = "unknown setting"
                continue
            }
            try {
                RecordingPolicySettings.sanitize(JsonObject(mapOf(key to value)))
            } catch (failure: IllegalArgumentException) {
                errors["settings.$key"] = failure.message ?: "invalid value"
            }
        }
    }
    if (errors.isNotEmpty()) throw validationFailed(errors)
    return PolicyUpdate(channelId, RecordingPolicySettings.sanitize(settings!!))
}

internal fun validationFailed(fields: Map<String, String>) =
    ApiFailure(HttpStatusCode.BadRequest, "validation_failed", "Invalid policy: ${fields.keys.joinToString()}", fields = fields)
