package net.kigawa.vorelis.mcp

import kotlinx.coroutines.runBlocking
import net.kigawa.vorelis.persistence.DatabaseConfig
import net.kigawa.vorelis.persistence.MariaDbPersistence
import net.kigawa.vorelis.storage.s3.S3SegmentStorage
import net.kigawa.vorelis.storage.s3.S3StorageConfig
import org.slf4j.LoggerFactory
import kotlin.system.exitProcess

fun main() {
    val protocolOutput = reserveProtocolOutput()
    val logger = LoggerFactory.getLogger("net.kigawa.vorelis.mcp.Main")
    val env = System.getenv()
    val allowlist = try {
        parseGuildAllowlist(env["VORELIS_MCP_GUILD_IDS"])
    } catch (failure: IllegalArgumentException) {
        logger.error(failure.message)
        exitProcess(1)
    }
    try {
        val database = DatabaseConfig.fromEnvironment(env)
        val storage = S3StorageConfig.fromEnvironment(env)
        MariaDbPersistence.openReadOnly(database).use { db ->
            S3SegmentStorage.open(storage).use { s3 ->
                val downloadDir = java.nio.file.Path.of(env["VORELIS_MCP_DOWNLOAD_DIR"] ?: "./downloads")
                val access = RecordingAccess(
                    MariaDbRecordingCatalog(db), allowlist,
                    loadExport = s3::get, downloadDir = downloadDir, signDownload = s3::presignedGetUrl,
                )
                runBlocking { serveStdio(access, protocolOutput) }
            }
        }
    } catch (failure: Exception) {
        logger.error("MCP server stopped due to an error ({})", failure.javaClass.simpleName)
        exitProcess(1)
    }
}
