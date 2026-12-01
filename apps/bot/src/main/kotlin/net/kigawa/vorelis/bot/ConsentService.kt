package net.kigawa.vorelis.bot

import net.kigawa.vorelis.persistence.ConsentRepository
import org.slf4j.LoggerFactory
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** Decides, per packet, whether a user's audio may be stored. */
internal fun interface ConsentGate {
    fun isAllowed(userId: ULong): Boolean

    companion object {
        val ALLOW_ALL = ConsentGate { true }
    }
}

/** Persistent consent for one guild. */
internal interface ConsentStore {
    fun setGranted(userId: ULong, granted: Boolean)
    fun listGranted(): Set<ULong>
    /** Users who explicitly refused. Only used when consent is granted by default. */
    fun listRevoked(): Set<ULong> = emptySet()
}

internal class RepositoryConsentStore(
    private val repository: ConsentRepository,
    private val guildId: UUID,
) : ConsentStore {
    override fun setGranted(userId: ULong, granted: Boolean) = repository.upsert(guildId, userId, granted)
    override fun listGranted(): Set<ULong> = repository.listGranted(guildId)
    override fun listRevoked(): Set<ULong> = repository.listRevoked(guildId)
}

/**
 * Standing consent for the single guild this process records. The in-memory set is the source for the
 * recording path and is updated in the same call that writes the store, so a revoke takes effect on the
 * very next packet. It assumes one bot process per guild; other processes would not see changes.
 */
internal class ConsentService(
    private val store: ConsentStore,
    /** true なら「全員同意」とみなし、明示的に拒否した人だけ除外する（オプトアウト）。 */
    val defaultGranted: Boolean = false,
    private val audit: (action: String, userId: ULong) -> Unit = { _, _ -> },
) : ConsentGate {
    private val log = LoggerFactory.getLogger(ConsentService::class.java)
    private val granted = ConcurrentHashMap.newKeySet<ULong>()
    private val revoked = ConcurrentHashMap.newKeySet<ULong>()

    init {
        reload()
    }

    /** Re-reads the store; call when a session starts. */
    @Synchronized
    fun reload() {
        val current = store.listGranted()
        granted.retainAll(current)
        granted.addAll(current)
        val refused = store.listRevoked()
        revoked.retainAll(refused)
        revoked.addAll(refused)
    }

    override fun isAllowed(userId: ULong) = if (defaultGranted) userId !in revoked else userId in granted

    val grantedCount: Int get() = granted.size
    val revokedCount: Int get() = revoked.size

    /** Returns true when the state changed. */
    @Synchronized
    fun grant(userId: ULong): Boolean = change(userId, true, "consent.grant")

    @Synchronized
    fun revoke(userId: ULong): Boolean = change(userId, false, "consent.revoke")

    private fun change(userId: ULong, value: Boolean, action: String): Boolean {
        val changed = isAllowed(userId) != value
        store.setGranted(userId, value)
        if (defaultGranted) {
            // オプトアウト: 拒否リストだけを管理する。
            if (value) revoked.remove(userId) else revoked.add(userId)
        } else {
            if (value) granted.add(userId) else granted.remove(userId)
        }
        // The decision is already effective; an audit failure must not undo or hide it.
        runCatching { audit(action, userId) }
            .onFailure { log.error("Could not audit {} ({})", action, it.javaClass.simpleName) }
        return changed
    }
}
