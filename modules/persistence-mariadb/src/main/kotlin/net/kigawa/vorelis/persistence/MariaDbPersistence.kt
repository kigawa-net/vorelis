package net.kigawa.vorelis.persistence

import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import org.flywaydb.core.Flyway
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager

class DatabaseConfig(
    val host: String,
    val port: Int,
    val databaseName: String,
    val user: String,
    private val password: String,
) {
    init {
        require(host.matches(Regex("[A-Za-z0-9.-]+|\\[[0-9A-Fa-f:]+\\]"))) { "Invalid VORELIS_DB_HOST" }
        require(port in 1..65535) { "Invalid VORELIS_DB_PORT" }
        require(databaseName.matches(Regex("[A-Za-z0-9_-]+"))) { "Invalid VORELIS_DB_NAME" }
        require(user.isNotBlank()) { "VORELIS_DB_USER must be set" }
    }

    internal fun hikariConfig() = HikariConfig().apply {
        jdbcUrl = "jdbc:mariadb://${this@DatabaseConfig.host}:${this@DatabaseConfig.port}/$databaseName"
        username = user
        password = this@DatabaseConfig.password
        connectionInitSql = "SET SESSION time_zone = '+00:00'"
        transactionIsolation = "TRANSACTION_READ_COMMITTED"
    }

    companion object {
        fun fromEnvironment(environment: Map<String, String> = System.getenv()): DatabaseConfig {
            fun required(name: String): String =
                requireNotNull(environment[name]) { "$name must be set" }

            val port = environment["VORELIS_DB_PORT"]?.let {
                requireNotNull(it.toIntOrNull()) { "Invalid VORELIS_DB_PORT" }
            } ?: 3306

            return DatabaseConfig(
                host = environment["VORELIS_DB_HOST"] ?: "localhost",
                port = port,
                databaseName = required("VORELIS_DB_NAME"),
                user = required("VORELIS_DB_USER"),
                password = required("VORELIS_DB_PASSWORD"),
            )
        }
    }
}

class MariaDbPersistence private constructor(
    private val pool: HikariDataSource,
    private val database: Database,
) : AutoCloseable {
    val guilds = GuildRepository(database)
    val channels = ChannelRepository(database)
    val sessions = RecordingSessionRepository(database)
    val participants = ParticipantRepository(database)
    val tracks = TrackRepository(database)
    val segments = SegmentRepository(database)
    val exports = ExportRepository(database)
    val gaps = GapRepository(database)
    val jobs = JobQueue(database)

    override fun close() {
        TransactionManager.closeAndUnregister(database)
        pool.close()
    }

    companion object {
        fun open(config: DatabaseConfig = DatabaseConfig.fromEnvironment()): MariaDbPersistence {
            val pool = HikariDataSource(config.hikariConfig())
            try {
                Flyway.configure().dataSource(pool).load().migrate()
                return MariaDbPersistence(pool, Database.connect(pool))
            } catch (failure: Throwable) {
                pool.close()
                throw failure
            }
        }
    }
}
