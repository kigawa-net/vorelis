package net.kigawa.vorelis.api

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.HttpTimeout
import io.ktor.server.engine.connector
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import net.kigawa.vorelis.auth.DiscordAuthorization
import net.kigawa.vorelis.auth.DiscordHttpOAuthClient
import net.kigawa.vorelis.auth.SessionTokens
import net.kigawa.vorelis.metrics.newPrometheusRegistry
import net.kigawa.vorelis.observability.Tracing
import net.kigawa.vorelis.persistence.DatabaseConfig
import net.kigawa.vorelis.persistence.MariaDbPersistence
import net.kigawa.vorelis.storage.api.ExportKey
import net.kigawa.vorelis.storage.s3.S3SegmentStorage
import net.kigawa.vorelis.storage.s3.S3StorageConfig
import org.slf4j.LoggerFactory
import java.net.URI
import kotlin.system.exitProcess

fun main() {
    val logger = LoggerFactory.getLogger("net.kigawa.vorelis.api.Main")
    try {
        val config = ApiConfig.fromEnvironment(System.getenv())
        val authorization = DiscordAuthorization(config.secret, config.clientId, config.web.callbackUri)
        val tokens = SessionTokens(config.secret)
        Tracing.fromEnvironment("vorelis-api", SettingsResponse.currentVersion()).use { tracing ->
        MariaDbPersistence.open(config.database).use { db ->
            S3SegmentStorage.open(config.storage).use { storage ->
                HttpClient(CIO) {
                    followRedirects = false
                    // Discord のトークン交換が稀に 10 秒を超えるため余裕を持たせる（超えるとコードが消費済みになり再ログインが要る）。
                    install(HttpTimeout) { requestTimeoutMillis = 30_000 }
                }.use { http ->
                    val oauth = DiscordHttpOAuthClient(http, config.clientId, config.clientSecret)
                    embeddedServer(Netty, configure = {
                        connector { port = config.port }
                        maxHeaderSize = 16_384
                    }) {
                        val registry = newPrometheusRegistry()
                        val metrics = ApiMetrics(registry, config.metricsToken)
                        metrics.registerPendingJobs { db.jobs.countPending() }
                        apiModule(
                            config.web, authorization, tokens, oauth, MariaDbRecordingReads(db), metrics,
                            RepositoryAuditSink(db.auditLogs), RateLimiter(config.rateLimit), config.rateLimit.trustedProxyHops,
                            JobRecordingDeletionQueue(db.jobs), JobRecordingRequeue(db.jobs), MariaDbPolicyStore(db),
                            SettingsResponse.fromEnvironment(System.getenv(), SettingsResponse.currentVersion()),
                            tracer = tracing.tracer, signDownload = storage::presignedGetUrl, loadExport = storage::get,
                            exportRange = object : ExportRangeReader {
                                override suspend fun size(key: ExportKey): Long = storage.size(key)
                                override suspend fun read(key: ExportKey, firstByte: Long, lastByte: Long): ByteArray =
                                    storage.getRange(key, firstByte, lastByte)
                            },
                            exportStreamer = object : ExportStreamer {
                                override suspend fun stream(
                                    key: ExportKey,
                                    firstByte: Long,
                                    lastByte: Long,
                                    sink: suspend (ByteArray) -> Unit,
                                ) = storage.stream(key, firstByte, lastByte, sink = sink)
                            },
                        )
                    }.start(wait = true)
                }
            }
        }
        }
    } catch (failure: Exception) {
        logger.error("API stopped due to an error ({})", failure.javaClass.simpleName)
        exitProcess(1)
    }
}

private class ApiConfig(
    val port: Int,
    val web: WebConfig,
    val clientId: String,
    val clientSecret: String,
    val secret: ByteArray,
    val database: DatabaseConfig,
    val storage: S3StorageConfig,
    val metricsToken: String?,
    val rateLimit: RateLimitConfig,
) {
    companion object {
        fun fromEnvironment(env: Map<String, String>): ApiConfig {
            fun required(name: String) = requireNotNull(env[name]?.takeIf { it.isNotBlank() }) { "$name must be set" }

            val port = env["VORELIS_API_PORT"]?.let {
                requireNotNull(it.toIntOrNull()?.takeIf { port -> port in 1..65535 }) { "Invalid VORELIS_API_PORT" }
            } ?: 8080
            val uri = URI(required("VORELIS_PUBLIC_BASE_URL").trimEnd('/'))
            require(uri.scheme in setOf("http", "https") && uri.host != null && uri.rawUserInfo == null &&
                uri.rawPath.isEmpty() && uri.rawQuery == null && uri.rawFragment == null &&
                (uri.port == -1 || uri.port in 1..65535)) { "Invalid VORELIS_PUBLIC_BASE_URL" }
            val secure = env["VORELIS_API_SECURE_COOKIES"]?.let {
                requireNotNull(it.toBooleanStrictOrNull()) { "Invalid VORELIS_API_SECURE_COOKIES" }
            } ?: (uri.scheme == "https")
            val defaultPort = if (uri.scheme == "https") 443 else 80
            val origin = URI(uri.scheme, null, uri.host.lowercase(), uri.port.takeUnless { it == defaultPort } ?: -1,
                null, null, null).toASCIIString()
            return ApiConfig(
                port, WebConfig(origin, secure), required("VORELIS_DISCORD_CLIENT_ID"),
                required("VORELIS_DISCORD_CLIENT_SECRET"), required("VORELIS_SESSION_SECRET").encodeToByteArray(),
                DatabaseConfig.fromEnvironment(env), S3StorageConfig.fromEnvironment(env),
                env["VORELIS_METRICS_TOKEN"]?.takeIf { it.isNotBlank() },
                RateLimitConfig.fromEnvironment(env),
            )
        }
    }
}
