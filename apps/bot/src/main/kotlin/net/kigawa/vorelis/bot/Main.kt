package net.kigawa.vorelis.bot

import moe.kyokobot.libdave.NativeDaveFactory
import moe.kyokobot.libdave.jda.LDJDADaveSessionFactory
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import net.dv8tion.jda.api.JDA
import net.dv8tion.jda.api.JDABuilder
import net.dv8tion.jda.api.audio.AudioModuleConfig
import net.dv8tion.jda.api.audio.hooks.ConnectionListener
import net.dv8tion.jda.api.audio.hooks.ConnectionStatus
import net.dv8tion.jda.api.events.guild.GuildJoinEvent
import net.dv8tion.jda.api.events.guild.GuildLeaveEvent
import net.dv8tion.jda.api.events.session.ReadyEvent
import net.dv8tion.jda.api.events.session.ShutdownEvent
import net.dv8tion.jda.api.hooks.ListenerAdapter
import net.dv8tion.jda.api.requests.GatewayIntent
import net.dv8tion.jda.api.utils.MemberCachePolicy
import net.dv8tion.jda.api.utils.cache.CacheFlag
import net.kigawa.vorelis.metrics.MetricsServer
import net.kigawa.vorelis.observability.Tracing
import net.kigawa.vorelis.metrics.MetricsServerConfig
import net.kigawa.vorelis.metrics.newPrometheusRegistry
import net.kigawa.vorelis.persistence.GuildPolicies
import net.kigawa.vorelis.persistence.MariaDbPersistence
import net.kigawa.vorelis.persistence.RecordingPolicySettings
import net.kigawa.vorelis.storage.local.LocalSpool
import org.slf4j.LoggerFactory
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicLong
import kotlin.system.exitProcess

private val log = LoggerFactory.getLogger("net.kigawa.vorelis.bot")

/** Native DAVE warnings are per packet; keep one per source line every 30 seconds. */
private fun installDaveLogSink() {
    val lastLogged = ConcurrentHashMap<String, AtomicLong>()
    val intervalNanos = 30_000_000_000L
    NativeDaveFactory.setLogSink { severity, file, line, message ->
        if (severity < 2) return@setLogSink
        val key = "$file:$line"
        val now = System.nanoTime()
        val stamp = lastLogged.computeIfAbsent(key) { AtomicLong(0) }
        if (now - stamp.get() < intervalNanos) return@setLogSink
        stamp.set(now)
        val text = message.take(200)
        if (severity >= 3) log.error("DAVE native {}:{}: {}", file, line, text)
        else log.warn("DAVE native {}:{}: {}", file, line, text)
    }
}

fun main(args: Array<String>) {
    if ("--check" in args) exitProcess(runDoctor())
    installDaveLogSink()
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
        check(NativeDaveFactory().maxSupportedProtocolVersion() > 0) { "DAVE native is unavailable" }
        Tracing.fromEnvironment("vorelis-bot").use { tracing ->
        MariaDbPersistence.open(config.database).use { persistence ->
            val spool = LocalSpool(config.spoolDir)
            val registry = newPrometheusRegistry()
            MetricsServerConfig.fromEnvironment()?.let { MetricsServer(registry, it.token, it.port) }.use {
                runBlocking(Dispatchers.IO) { runBot(config, persistence, spool, stop, BotMetrics(registry), tracing.tracer) }
            }
        }
        }
        0
    } catch (failure: Throwable) {
        // 起動時の失敗は設定ミスが多く、メッセージがないと切り分けできない（トークン等は含まれない）。
        log.error("Bot stopped with an error ({}): {}", failure.javaClass.simpleName, failure.message)
        log.debug("Bot start failure", failure)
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
    tracer: io.opentelemetry.api.trace.Tracer,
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
    val intents = buildList {
        add(GatewayIntent.GUILD_VOICE_STATES)
        if (config.messageContentIntent) {
            // 録音中の VC チャットの投稿を議事録に含めるため。Developer Portal で Message Content Intent も有効にすること。
            add(GatewayIntent.GUILD_MESSAGES)
            add(GatewayIntent.MESSAGE_CONTENT)
        }
    }
    val jda = JDABuilder.createLight(config.token, intents)
        .enableCache(CacheFlag.VOICE_STATE)
        .setMemberCachePolicy(MemberCachePolicy.VOICE)
        .setAudioModuleConfig(AudioModuleConfig().withDaveSessionFactory(LDJDADaveSessionFactory(NativeDaveFactory())))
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
        val targets = online.guilds.filter { config.guildId == null || it.idLong.toULong() == config.guildId }
        if (targets.isEmpty()) {
            error("No guild to serve (invite the bot, or set VORELIS_GUILD_ID to one of its guilds)")
        }
        val runtimes = ConcurrentHashMap<Long, GuildRuntime>()
        val lifecycle = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        suspend fun startIfWanted(guild: net.dv8tion.jda.api.entities.Guild): GuildRuntime? =
            if (config.guildId != null && guild.idLong.toULong() != config.guildId) null else startGuild(
                online, guild, config, persistence, spool, metrics, tracer, disconnected,
            )

        for (guild in targets) {
            try {
                startIfWanted(guild)?.let { runtimes[guild.idLong] = it }
            } catch (failure: Exception) {
                log.error("Guild {} could not be initialised ({})", guild.id, failure.javaClass.simpleName)
                log.debug("Guild initialisation failure", failure)
            }
        }
        if (runtimes.isEmpty()) error("No guild could be initialised")
        log.info("Serving {} guild(s)", runtimes.size)

        // 招待されたら再起動なしで扱い始める（外されたら片付ける）。
        online.addEventListener(object : ListenerAdapter() {
            override fun onGuildJoin(event: GuildJoinEvent) {
                lifecycle.launch {
                    runCatching { startIfWanted(event.guild) }
                        .onSuccess { runtime ->
                            if (runtime != null) {
                                runtimes[event.guild.idLong] = runtime
                                log.info("Now serving guild {} ({} guild(s))", event.guild.id, runtimes.size)
                            }
                        }
                        .onFailure { failure ->
                            log.error("Guild {} could not be initialised ({})", event.guild.id, failure.javaClass.simpleName)
                            log.debug("Guild initialisation failure", failure)
                        }
                }
            }

            override fun onGuildLeave(event: GuildLeaveEvent) {
                lifecycle.launch {
                    runtimes.remove(event.guild.idLong)?.let {
                        runCatching { it.close() }
                        log.info("Stopped serving guild {} ({} guild(s))", event.guild.id, runtimes.size)
                    }
                }
            }
        })

        select<Unit> {
            stop.onAwait { }
            disconnected.onAwait { }
        }
        runtimes.values.forEach { runCatching { it.close() } }
        lifecycle.cancel()
    } finally {
        jda.shutdownNow()
    }
}

/** Everything the bot runs for one guild: consent, one recording at a time, auto-record, commands. */
private class GuildRuntime(
    private val driver: AutoRecordDriver,
    private val control: RecordingControl,
    private val scope: CoroutineScope,
) {
    suspend fun close() {
        driver.close()
        runCatching { control.shutdown() }
        scope.cancel()
    }
}

private suspend fun startGuild(
    online: JDA,
    guild: net.dv8tion.jda.api.entities.Guild,
    config: BotConfig,
    persistence: MariaDbPersistence,
    spool: LocalSpool,
    metrics: BotMetrics,
    tracer: io.opentelemetry.api.trace.Tracer,
    disconnected: CompletableDeferred<Unit>,
): GuildRuntime {
    val guildId = guild.idLong.toULong()
    val guildRecord = persistence.guilds.upsert(guildId, guild.name)
    val consent = ConsentService(RepositoryConsentStore(persistence.consents, guildRecord.id), config.consentDefaultGranted) { action, userId ->
        persistence.auditLogs.record(guildRecord.id, userId, action, buildJsonObject { put("source", "discord-command") })
    }
    val manager = guild.audioManager

    fun prepare(channelId: ULong): PreparedRecording {
        val channel = guild.getVoiceChannelById(channelId.toString())
            ?: throw InvalidChannelException("Voice channel is unavailable")
        val recording = prepareRecording(
            persistence, spool, guildId, guild.name, channelId, channel.name, config.segmentMillis, consent, metrics,
            ReconnectPolicy(config.reconnectAttempts, config.reconnectInitialMillis),
            config.gapMinMillis, config.sinkCapacity, tracer,
            // 話者名は録音時点のスナップショット。VOICE キャッシュに載っている VC 参加者から引く。
            displayNameFor = { userId -> guild.getMemberById(userId.toString())?.effectiveName },
        )
        return PreparedRecording(
            recording.sessionId, channelId,
            discard = { persistence.recordingDeletions.deleteSession(recording.sessionId) },
        ) { stopSignal ->
            val connected = CompletableDeferred<Unit>()
            val voiceLost = CompletableDeferred<Unit>()
            disconnected.invokeOnCompletion { voiceLost.complete(Unit) }
            try {
                recording.run(
                    stopSignal, connected, voiceLost,
                    connect = {
                        manager.setAutoReconnect(false)
                        manager.connectionListener = voiceListener(connected, voiceLost, requireConnecting = false)
                        manager.openAudioConnection(channel)
                    },
                    setReceiver = { manager.receivingHandler = it },
                    reconnect = {
                        val attemptConnected = CompletableDeferred<Unit>()
                        val attemptLost = CompletableDeferred<Unit>()
                        disconnected.invokeOnCompletion { attemptLost.complete(Unit) }
                        manager.connectionListener = null
                        manager.closeAudioConnection()
                        manager.connectionListener = voiceListener(attemptConnected, attemptLost, requireConnecting = true)
                        manager.openAudioConnection(channel)
                        val joined = withTimeoutOrNull(30_000) {
                            select<Boolean> {
                                stopSignal.onAwait { false }
                                attemptLost.onAwait { false }
                                attemptConnected.onAwait { true }
                            }
                        } ?: false
                        if (joined) attemptLost else null
                    },
                )
            } finally {
                manager.connectionListener = null
                manager.closeAudioConnection()
            }
        }
    }

    val controlScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val control = RecordingControl(
        controlScope, config.channelId, consent, ::prepare,
        { persistence.sessions.find(it)?.status },
        leases = PersistenceLeaseGate(persistence, config.instanceId, Duration.ofSeconds(config.leaseTtlSeconds)),
        onLeaseRenewFailed = { metrics.leaseRenewFailed() },
    )
    val policyRepo = persistence.recordingPolicies
    if (config.autoStart) {
        val seeded = policyRepo.insertDefaultIfAbsent(
            guildRecord.id,
            buildJsonObject {
                put("enabled", true)
                val channel = config.channelId
                if (channel != null) put("targetChannels", JsonArray(listOf(JsonPrimitive(channel.toString()))))
            },
        )
        if (seeded) log.info("VORELIS_AUTO_START seeded an enabled auto-record policy for guild {}", guildId)
    }
    fun loadPolicies(): GuildPolicies = try {
        policyRepo.resolveAll(guildRecord.id)
    } catch (failure: Exception) {
        log.error("Could not load the auto-record policy; auto-record stays off ({})", failure.javaClass.simpleName)
        GuildPolicies(RecordingPolicySettings(), emptyMap())
    }
    val engine = AutoRecordEngine(online.selfUser.idLong.toULong(), loadPolicies())
    val driver = AutoRecordDriver(controlScope, engine, ControlTarget(control))
    val policyService = AutoPolicyService(
        object : PolicyStore {
            override fun updateDefault(changes: JsonObject) = policyRepo.update(guildRecord.id, null, changes)
            override fun load() = policyRepo.resolveAll(guildRecord.id)
        },
        driver::setPolicies,
    ) { action, userId ->
        persistence.auditLogs.record(guildRecord.id, userId, action, buildJsonObject { put("source", "discord-command") })
    }
    online.addEventListener(
        RecordCommandListener(guild.idLong, RecordCommandHandler(control, consent, policyService), controlScope),
    )
    online.addEventListener(AutoRecordVoiceListener(guild.idLong, driver))
    if (config.messageContentIntent) online.addEventListener(ChatMessageListener(control, consent, persistence))
    guild.updateCommands().addCommands(recordCommandData()).complete()
    driver.snapshot(
        guild.voiceChannels.associate { it.idLong.toULong() to it.members.map { member -> member.idLong.toULong() } },
        guild.voiceChannels.flatMap { it.members }.associate { it.idLong.toULong() to roleIdsOf(it) },
    )
    return GuildRuntime(driver, control, controlScope)
}

/**
 * Maps JDA voice status changes to "connected" and "lost" signals. With [requireConnecting], terminal statuses
 * reported before a new connection attempt has started (leftovers of closing the previous one) are ignored.
 */
private fun voiceListener(
    connected: CompletableDeferred<Unit>,
    lost: CompletableDeferred<Unit>,
    requireConnecting: Boolean,
) = object : ConnectionListener {
    @Volatile
    private var armed = !requireConnecting

    override fun onStatusChange(status: ConnectionStatus) {
        log.info("Voice connection status: {}", status)
        when (status) {
            ConnectionStatus.CONNECTED -> connected.complete(Unit)
            ConnectionStatus.CONNECTING_AWAITING_ENDPOINT,
            ConnectionStatus.CONNECTING_AWAITING_WEBSOCKET_CONNECT,
            ConnectionStatus.CONNECTING_AWAITING_AUTHENTICATION,
            ConnectionStatus.CONNECTING_ATTEMPTING_UDP_DISCOVERY,
            ConnectionStatus.CONNECTING_AWAITING_READY -> armed = true
            else -> if (armed) lost.complete(Unit)
        }
    }
}
