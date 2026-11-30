package net.kigawa.vorelis.persistence

import com.zaxxer.hikari.HikariDataSource
import org.flywaydb.core.Flyway

/** Flyway migration state of a database, read without applying anything. */
data class MigrationReport(val applied: Int, val pending: List<String>, val failed: List<String>) {
    val upToDate: Boolean get() = pending.isEmpty() && failed.isEmpty()
}

/**
 * Read-only diagnostics for `--check` (ADR 0029). Opens a read-only pool, never runs `migrate`
 * and never writes.
 */
class DatabaseDoctor(config: DatabaseConfig) : AutoCloseable {
    private val pool = HikariDataSource(
        config.hikariConfig().apply {
            isReadOnly = true
            connectionTimeout = 5_000
            maximumPoolSize = 1
        },
    )

    fun migrations(): MigrationReport {
        val all = Flyway.configure().dataSource(pool).load().info().all()
        return MigrationReport(
            applied = all.count { it.state.isApplied },
            pending = all.filter { it.state.name == "PENDING" || it.state.name == "ABOVE_TARGET" }
                .map { it.version?.toString() ?: it.description },
            failed = all.filter { it.state.isFailed }.map { it.version?.toString() ?: it.description },
        )
    }

    /** Runs `SELECT 1 FROM <table> LIMIT 1`; [table] must be one of [READABLE_TABLES]. */
    fun canRead(table: String) {
        require(table in READABLE_TABLES) { "Unsupported table" }
        pool.connection.use { connection ->
            connection.createStatement().use { it.executeQuery("SELECT 1 FROM $table LIMIT 1").close() }
        }
    }

    override fun close() = pool.close()

    companion object {
        val READABLE_TABLES = setOf("processing_jobs", "audit_logs")
    }
}
