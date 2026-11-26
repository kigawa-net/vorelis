package net.kigawa.vorelis.spike

import club.minnced.discord.jdave.ffi.LibDave
import club.minnced.discord.jdave.interop.JDaveSessionFactory
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import kotlin.system.exitProcess
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.selects.select
import net.dv8tion.jda.api.JDA
import net.dv8tion.jda.api.JDABuilder
import net.dv8tion.jda.api.audio.AudioModuleConfig
import net.dv8tion.jda.api.entities.channel.concrete.VoiceChannel
import net.dv8tion.jda.api.events.session.ReadyEvent
import net.dv8tion.jda.api.events.session.ShutdownEvent
import net.dv8tion.jda.api.hooks.ListenerAdapter
import net.dv8tion.jda.api.requests.GatewayIntent
import net.dv8tion.jda.api.utils.MemberCachePolicy
import net.dv8tion.jda.api.utils.cache.CacheFlag
import net.kigawa.vorelis.ffmpeg.FfmpegMixer
import net.kigawa.vorelis.ffmpeg.FfmpegUnavailableException
import org.slf4j.LoggerFactory

private val log = LoggerFactory.getLogger("net.kigawa.vorelis.spike")

fun main(args: Array<String>) {
    if ("--check-dave" in args) {
        println("DAVE native loaded (max protocol version: ${checkDaveNative()})")
        return
    }
    if (args.firstOrNull() == "--mux") {
        require(args.size == 3) { "Usage: --mux <session-dir> <output.ogg>" }
        val result = try {
            FfmpegMixer.mix(sessionPacks(Path.of(args[1])), Path.of(args[2]))
        } catch (failure: FfmpegUnavailableException) {
            System.err.println(failure.message)
            exitProcess(1)
        }
        println(
            "users=${result.users} packets=${result.packets} samples=${result.samples} " +
                "clipped=${result.clipped} silent=${result.silent}",
        )
        return
    }

    val token = System.getenv("VORELIS_TOKEN")?.takeIf { it.isNotBlank() }
    if (token == null) {
        println("Usage: Set VORELIS_TOKEN, VORELIS_GUILD_ID, and VORELIS_CHANNEL_ID to record.")
        println("Offline commands: --check-dave or --mux <session-dir> <output.ogg>")
        return
    }
    val guildId = requiredId("VORELIS_GUILD_ID")
    val channelId = requiredId("VORELIS_CHANNEL_ID")
    checkDaveNative()

    val stop = CompletableDeferred<Unit>()
    val finished = CountDownLatch(1)
    val hook = Thread({
        stop.complete(Unit)
        finished.await()
    }, "vorelis-shutdown")
    val runtime = Runtime.getRuntime()
    runtime.addShutdownHook(hook)
    try {
        runBlocking { runBot(token, guildId, channelId, stop) }
    } finally {
        finished.countDown()
        runCatching { runtime.removeShutdownHook(hook) }
    }
}

private fun sessionPacks(directory: Path): List<List<Path>> {
    val users = try {
        Files.list(directory).use { paths -> paths.filter { Files.isDirectory(it) }.sorted().toList() }
    } catch (_: java.nio.file.NoSuchFileException) {
        return emptyList()
    }
    return users.map { user ->
        Files.newDirectoryStream(user, "*.opuspack").use { paths -> paths.filter { Files.isRegularFile(it) }.sorted() }
    }.filter { it.isNotEmpty() }
}

private fun requiredId(name: String): String {
    val value = System.getenv(name)
    require(value?.toULongOrNull()?.let { it > 0uL } == true) { "$name must be a Discord ID." }
    return requireNotNull(value)
}

private fun checkDaveNative(): Int {
    val version = LibDave.getMaxSupportedProtocolVersion().toInt()
    check(version > 0) { "DAVE native returned unsupported protocol version $version." }
    return version
}

private suspend fun runBot(
    token: String,
    guildId: String,
    channelId: String,
    stop: CompletableDeferred<Unit>,
) {
    val ready = CompletableDeferred<JDA>()
    val listener = object : ListenerAdapter() {
        override fun onReady(event: ReadyEvent) {
            ready.complete(event.jda)
        }

        override fun onShutdown(event: ShutdownEvent) {
            stop.complete(Unit)
        }
    }
    val jda = JDABuilder.createLight(token, GatewayIntent.GUILD_VOICE_STATES)
        .enableCache(CacheFlag.VOICE_STATE)
        .setMemberCachePolicy(MemberCachePolicy.VOICE)
        .setAudioModuleConfig(AudioModuleConfig().withDaveSessionFactory(JDaveSessionFactory()))
        .setEnableShutdownHook(false)
        .addEventListeners(listener)
        .build()

    try {
        val online = select<JDA?> {
            stop.onAwait { null }
            ready.onAwait { it }
        } ?: return
        val guild = requireNotNull(online.getGuildById(guildId)) { "Guild $guildId is unavailable." }
        val channel = requireNotNull(guild.getVoiceChannelById(channelId)) {
            "Voice channel $channelId is unavailable in guild $guildId."
        }
        record(channel, stop)
    } finally {
        jda.shutdownNow()
    }
}

private suspend fun record(channel: VoiceChannel, stop: CompletableDeferred<Unit>) = coroutineScope {
    val root = Files.createDirectories(Path.of("recordings"))
    val directory = Files.createTempDirectory(root, "session-")
    val handler = RecordingReceiveHandler()
    val manager = channel.guild.audioManager
    val consumer = launch(Dispatchers.IO) {
        RotatingOpusPackWriter(directory).use { writer ->
            for (packet in handler.packets) {
                handler.countWritten(writer.append(packet))
            }
        }
    }
    val stats = launch {
        while (isActive) {
            delay(5_000)
            handler.logStats(log)
        }
    }
    try {
        manager.receivingHandler = handler
        manager.openAudioConnection(channel)
        log.info("Recording directory: {}", directory.toAbsolutePath())
        stop.await()
    } finally {
        try {
            manager.receivingHandler = null
            manager.closeAudioConnection()
        } finally {
            handler.close()
            stats.cancel()
        }
    }
    consumer.join()
    handler.logStats(log)
}
