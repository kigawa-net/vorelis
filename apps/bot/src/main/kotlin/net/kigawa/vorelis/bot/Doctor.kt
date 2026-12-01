package net.kigawa.vorelis.bot

import moe.kyokobot.libdave.NativeDaveFactory
import kotlinx.coroutines.runBlocking
import net.kigawa.vorelis.persistence.DatabaseConfig
import net.kigawa.vorelis.persistence.DatabaseDoctor
import net.kigawa.vorelis.storage.s3.S3SegmentStorage
import net.kigawa.vorelis.storage.s3.S3StorageConfig
import java.io.PrintStream
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.WRITE
import java.time.Duration
import java.util.UUID

/** Self-diagnosis for `--check` (ADR 0029). Read-only; never connects to the Discord gateway. */
internal enum class CheckStatus { OK, WARN, FAIL, SKIP }

internal data class CheckResult(val status: CheckStatus, val detail: String = "") {
    companion object {
        fun ok(detail: String = "") = CheckResult(CheckStatus.OK, detail)
        fun warn(detail: String) = CheckResult(CheckStatus.WARN, detail)
        fun fail(detail: String) = CheckResult(CheckStatus.FAIL, detail)
        fun skip(detail: String) = CheckResult(CheckStatus.SKIP, detail)
    }
}

internal interface Check {
    val name: String
    fun run(): CheckResult
}

internal class Doctor(
    private val checks: List<Check>,
    private val out: PrintStream,
    secrets: Collection<String> = emptyList(),
) {
    private val secrets = secrets.filter { it.length >= 4 }

    /** Runs every check (a failing or throwing check never stops the rest) and returns the exit code. */
    fun run(): Int {
        val counts = CheckStatus.entries.associateWith { 0 }.toMutableMap()
        for (check in checks) {
            val result = try {
                check.run()
            } catch (failure: Throwable) {
                CheckResult.fail(describe(failure))
            }
            counts[result.status] = counts.getValue(result.status) + 1
            val detail = if (result.detail.isBlank()) "" else " - ${redact(result.detail)}"
            out.println("[${result.status}] ${check.name}$detail")
        }
        out.println(
            "OK ${counts.getValue(CheckStatus.OK)} / WARN ${counts.getValue(CheckStatus.WARN)} / " +
                "FAIL ${counts.getValue(CheckStatus.FAIL)} / SKIP ${counts.getValue(CheckStatus.SKIP)}",
        )
        return if (counts.getValue(CheckStatus.FAIL) > 0) 1 else 0
    }

    private fun redact(text: String): String {
        var result = text.replace(CREDENTIALS_IN_URL, "://***@")
        for (secret in secrets) result = result.replace(secret, "***")
        return result
    }

    private companion object {
        val CREDENTIALS_IN_URL = Regex("://[^/@\\s]+@")
    }
}

internal fun describe(failure: Throwable): String =
    "${failure.javaClass.simpleName}${failure.message?.let { ": ${it.lineSequence().first().take(200)}" } ?: ""}"

internal object DoctorChecks {
    private val SECRET_ENV = listOf("VORELIS_TOKEN", "VORELIS_DB_PASSWORD", "AWS_SECRET_ACCESS_KEY", "AWS_SESSION_TOKEN")

    fun secretsOf(env: Map<String, String>): List<String> = SECRET_ENV.mapNotNull { env[it] }

    fun standard(
        env: Map<String, String> = System.getenv(),
        discordProbe: (token: String) -> Int = ::fetchDiscordMe,
    ): List<Check> = listOf(
        check("config") {
            val config = BotConfig.fromEnvironment(env)
            CheckResult.ok("guild=${config.guildId ?: "all"} segment=${config.segmentMillis / 1000}s spool=${config.spoolDir}")
        },
        check("dave-native") {
            val version = NativeDaveFactory().maxSupportedProtocolVersion()
            if (version > 0) CheckResult.ok("max protocol version $version") else CheckResult.fail("DAVE native reports no protocol support")
        },
        check("database-migrations") { withDatabase(env) { database ->
            val report = database.migrations()
            when {
                report.failed.isNotEmpty() -> CheckResult.fail("failed migrations: ${report.failed.joinToString()}")
                report.pending.isNotEmpty() -> CheckResult.fail("pending migrations: ${report.pending.joinToString()} (apply them with the api/worker; not applied by --check)")
                else -> CheckResult.ok("${report.applied} applied, none pending")
            }
        } },
        check("s3-bucket") {
            if (env["VORELIS_S3_BUCKET"].isNullOrBlank()) return@check CheckResult.skip("VORELIS_S3_BUCKET is not set")
            val config = S3StorageConfig.fromEnvironment(env)
            S3SegmentStorage.open(config).use { runBlocking { it.checkBucket() } }
            CheckResult.ok("bucket ${config.bucket} is accessible")
        },
        check("spool-directory") { spoolRoundTrip(Path.of(env["VORELIS_SPOOL_DIR"] ?: "./spool")) },
        check("database-read") { withDatabase(env) { database ->
            DatabaseDoctor.READABLE_TABLES.sorted().forEach(database::canRead)
            CheckResult.ok("processing_jobs (jobs), audit_logs readable")
        } },
        check("discord-token") {
            if (env["VORELIS_CHECK_DISCORD"] != "1") return@check CheckResult.skip("set VORELIS_CHECK_DISCORD=1 to call GET /users/@me")
            val token = requireNotNull(env["VORELIS_TOKEN"]?.takeIf { it.isNotBlank() }) { "VORELIS_TOKEN must be set" }
            when (val status = discordProbe(token)) {
                200 -> CheckResult.ok("token accepted")
                401 -> CheckResult.fail("token rejected (HTTP 401)")
                else -> CheckResult.warn("unexpected HTTP $status")
            }
        },
    )

    private fun check(name: String, body: () -> CheckResult) = object : Check {
        override val name = name
        override fun run() = body()
    }

    private fun withDatabase(env: Map<String, String>, body: (DatabaseDoctor) -> CheckResult): CheckResult =
        DatabaseDoctor(DatabaseConfig.fromEnvironment(env)).use(body)

    /** Writes, fsyncs and deletes a small file under [root] (created if missing, as the bot would). */
    fun spoolRoundTrip(root: Path): CheckResult {
        Files.createDirectories(root)
        val probe = root.resolve(".vorelis-doctor-${UUID.randomUUID()}.tmp")
        try {
            FileChannel.open(probe, CREATE_NEW, WRITE).use { file ->
                val buffer = ByteBuffer.wrap("vorelis doctor".toByteArray())
                while (buffer.hasRemaining()) file.write(buffer)
                file.force(true)
            }
        } finally {
            Files.deleteIfExists(probe)
        }
        check(!Files.exists(probe)) { "Probe file was not removed" }
        return CheckResult.ok("write/fsync/delete succeeded in $root")
    }

    private fun fetchDiscordMe(token: String): Int {
        val request = HttpRequest.newBuilder(URI.create("https://discord.com/api/v10/users/@me"))
            .header("Authorization", "Bot $token")
            .timeout(Duration.ofSeconds(10))
            .GET()
            .build()
        return HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.discarding()).statusCode()
    }
}

internal fun runDoctor(env: Map<String, String> = System.getenv(), out: PrintStream = System.out): Int =
    Doctor(DoctorChecks.standard(env), out, DoctorChecks.secretsOf(env)).run()
