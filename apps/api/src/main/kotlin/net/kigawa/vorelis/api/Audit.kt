package net.kigawa.vorelis.api

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import net.kigawa.vorelis.persistence.AuditLogRepository
import org.slf4j.Logger
import java.util.UUID

internal object AuditActions {
    const val LOGIN = "auth.login"
    const val EXPORT_DOWNLOAD = "export.download"
    const val RECORDING_DELETE_REQUESTED = "recording.delete_requested"
    const val RECORDING_REQUEUED = "recording.requeued"
    const val RECORDING_FINISH_REQUESTED = "recording.finish_requested"
    const val POLICY_UPDATE = "policy.update"
    const val ACCESS_DENIED = "access.denied"
}

internal fun interface AuditSink {
    suspend fun record(guildId: UUID?, actorUserId: ULong?, action: String, details: JsonObject)

    companion object {
        val None = AuditSink { _, _, _, _ -> }
    }
}

internal class RepositoryAuditSink(private val repository: AuditLogRepository) : AuditSink {
    override suspend fun record(guildId: UUID?, actorUserId: ULong?, action: String, details: JsonObject) {
        withContext(Dispatchers.IO) { repository.record(guildId, actorUserId, action, details) }
    }
}

/** Audit write failures must never fail the request: only the exception type is logged (no details). */
internal class SafeAuditSink(private val delegate: AuditSink, private val logger: Logger) {
    suspend fun record(guildId: UUID?, actorUserId: ULong?, action: String, details: JsonObject) {
        try {
            delegate.record(guildId, actorUserId, action, details)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            logger.warn("Audit log write failed for {} ({})", action, failure.javaClass.simpleName)
        }
    }

    suspend fun denied(session: net.kigawa.vorelis.auth.SessionClaims, route: String, denial: Denial) {
        record(denial.guildId, session.userId.toULongOrNull(), AuditActions.ACCESS_DENIED, buildJsonObject {
            put("path", route)
            put("reason", denial.reason)
            denial.recordingId?.let { put("recordingId", it.toString()) }
        })
    }
}

/** Why a request was refused for permission reasons; carried by [ApiFailure] so the route can audit it. */
internal class Denial(val reason: String, val guildId: UUID? = null, val recordingId: UUID? = null)
