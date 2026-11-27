package net.kigawa.vorelis.mcp

import kotlinx.coroutines.runBlocking

fun main() {
    val protocolOutput = reserveProtocolOutput()
    val catalog = FakeRecordingCatalog()
    val access = RecordingAccess(catalog, setOf(catalog.guild.discordId)) { _, _, _ ->
        error("Unexpected download URL request")
    }
    runBlocking { serveStdio(access, protocolOutput) }
}
