package net.kigawa.vorelis.bot

import club.minnced.discord.jdave.ffi.LibDave
import club.minnced.discord.jdave.interop.JDaveSessionFactory
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeout
import net.dv8tion.jda.api.JDA
import net.dv8tion.jda.api.JDABuilder
import net.dv8tion.jda.api.audio.AudioModuleConfig
import net.dv8tion.jda.api.audio.hooks.ConnectionListener
import net.dv8tion.jda.api.audio.hooks.ConnectionStatus
import net.dv8tion.jda.api.events.session.ReadyEvent
import net.dv8tion.jda.api.events.session.ShutdownEvent
import net.dv8tion.jda.api.hooks.ListenerAdapter
import net.dv8tion.jda.api.requests.GatewayIntent
import net.dv8tion.jda.api.utils.MemberCachePolicy
import net.dv8tion.jda.api.utils.cache.CacheFlag
import net.kigawa.vorelis.metrics.MetricsServer
import net.kigawa.vorelis.metrics.MetricsServerConfig
import net.kigawa.vorelis.metrics.newPrometheusRegistry
import net.kigawa.vorelis.persistence.MariaDbPersistence
import net.kigawa.vorelis.storage.local.LocalSpool
import org.slf4j.LoggerFactory
import java.util.concurrent.CountDownLatch
import kotlin.system.exitProcess

private val log = LoggerFactory.getLogger("net.kigawa.vorelis.bot")

fun main() {
    val stop = CompletableDeferred<Unit>()
    val finished = CountDownLatch(1)
    val hook = Thread({
        stop.complete(Unit)
        finished.await()
    }, "vorelis-shutdown")
    val runtime = Runtime.getRuntime()
    runtime.addShutdownHook(hook)
    val exitCode = try {
        val config = BotConfig.fromEnvironment()
        check(LibDave.getMaxSupportedProtocolVersion().toInt() > 0) { "DAVE native is unavailable" }
        MariaDbPersistence.open(config.database).use { persistence ->
            val spool = LocalSpool(config.spoolDir)
            val registry = newPrometheusRegistry()
            MetricsServerConfig.fromEnvironment()?.let { MetricsServer(registry, it.token, it.port) }.use {
                runBlocking(Dispatchers.IO) { runBot(config, persistence, spool, stop, BotMetrics(registry)) }
            }
        }
        0
    } catch (failure: Throwable) {
        log.error("Bot stopped with an error ({})", failure.javaClass.simpleName)
        1
    } finally {
        finished.countDown()
        runCatching { runtime.removeShutdownHook(hook) }
    }
    if (exitCode != 0) exitProcess(exitCode)
}

private suspend fun runBot(
    config: BotConfig,
    persistence: MariaDbPersistence,
    spool: LocalSpool,
    stop: CompletableDeferred<Unit>,
    metrics: BotMetrics,
) {
    if (stop.isCompleted) return

    val ready = CompletableDeferred<JDA>()
    val disconnected = CompletableDeferred<Unit>()
    val listener = object : ListenerAdapter() {
        override fun onReady(event: ReadyEvent) {
            ready.complete(event.jda)
        }

        override fun onShutdown(event: ShutdownEvent) {
            disconnected.complete(Unit)
        }
    }
    val jda = JDABuilder.createLight(config.token, GatewayIntent.GUILD_VOICE_STATES)
        .enableCache(CacheFlag.VOICE_STATE)
        .setMemberCachePolicy(MemberCachePolicy.VOICE)
        .setAudioModuleConfig(AudioModuleConfig().withDaveSessionFactory(JDaveSessionFactory()))
        .setEnableShutdownHook(false)
        .addEventListeners(listener)
        .build()

    try {
        val online = withTimeout(60_000) {
            select<JDA?> {
                stop.onAwait { null }
                disconnected.onAwait { error("Discord gateway shut down before recording") }
                ready.onAwait { it }
            }
        } ?: return
        val guild = requireNotNull(online.getGuildById(config.guildId.toString())) { "Configured guild is unavailable" }
        val channel = requireNotNull(guild.getVoiceChannelById(config.channelId.toString())) {
            "Configured voice channel is unavailable"
        }
        val recording = prepareRecording(
            persistence, spool, config.guildId, guild.name, config.channelId, channel.name, config.segmentMillis, metrics,
        )
        val manager = guild.audioManager
        val connected = CompletableDeferred<Unit>()
        try {
            recording.run(
                stop, connected, disconnected,
                connect = {
                    manager.setAutoReconnect(false)
                    manager.connectionListener = object : ConnectionListener {
                        override fun onStatusChange(status: ConnectionStatus) {
                            when (status) {
                                ConnectionStatus.CONNECTED -> connected.complete(Unit)
                                ConnectionStatus.CONNECTING_AWAITING_ENDPOINT,
                                ConnectionStatus.CONNECTING_AWAITING_WEBSOCKET_CONNECT,
                                ConnectionStatus.CONNECTING_AWAITING_AUTHENTICATION,
                                ConnectionStatus.CONNECTING_ATTEMPTING_UDP_DISCOVERY,
                                ConnectionStatus.CONNECTING_AWAITING_READY -> Unit
                                else -> disconnected.complete(Unit)
                            }
                        }
                    }
                    manager.openAudioConnection(channel)
                },
                setReceiver = { manager.receivingHandler = it },
            )
        } finally {
            manager.connectionListener = null
            manager.closeAudioConnection()
        }
    } finally {
        jda.shutdownNow()
    }
}
