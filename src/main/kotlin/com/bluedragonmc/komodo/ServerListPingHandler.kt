package com.bluedragonmc.komodo

import com.bluedragonmc.api.grpc.ServerTracking
import com.velocitypowered.api.event.Subscribe
import com.velocitypowered.api.event.proxy.ProxyPingEvent
import com.velocitypowered.api.proxy.server.ServerPing.SamplePlayer
import com.velocitypowered.api.proxy.server.ServerPing.Version
import com.velocitypowered.api.util.Favicon
import io.grpc.Deadline
import kotlinx.coroutines.*
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.minimessage.MiniMessage
import org.slf4j.LoggerFactory
import java.io.File
import java.nio.charset.Charset
import java.nio.file.FileSystems
import java.nio.file.Paths
import java.nio.file.StandardWatchEventKinds.*
import java.util.*
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.TimeUnit
import kotlin.coroutines.CoroutineContext
import kotlin.io.path.inputStream

class ServerListPingHandler {

    private val logger = LoggerFactory.getLogger(ServerListPingHandler::class.java)

    private val configDir = Paths.get("/proxy/config/")

    private fun watchConfig() {
        val watcher = FileSystems.getDefault().newWatchService()
        configDir.register(watcher, ENTRY_MODIFY, ENTRY_CREATE, ENTRY_DELETE)
        while (true) {
            val key = watcher.take()
            for (event in key.pollEvents()) {
                reloadConfig()
                Komodo.INSTANCE.logger.info("Updated MOTD configuration (File changed on disk)")
            }
            if (!key.reset()) break
        }
        watcher.close()
    }

    private fun reloadConfig() {
        val props = Properties().apply {
            load(configDir.resolve("proxy-config.properties").inputStream())
        }
        val lines = (1..2).map { i ->
            val text = props.getProperty("motd.line_$i.text")
            val center = props.getProperty("motd.line_$i.center").lowercase() == "true"
            if (center) {
                (Component.empty() + MiniMessage.miniMessage().deserialize(text)).center(92)
            } else {
                MiniMessage.miniMessage().deserialize(text)
            }
        }
        motd = lines[0] + Component.newline() + lines[1]
    }

    @Volatile
    private var motd: Component = Component.empty()

    private var favicon = Favicon("data:image/png;base64," + runCatching {
        String(Base64.getEncoder().encode(File("favicon_64.png").readBytes()), Charset.forName("UTF-8"))
    }.getOrElse { "" })


    // Limit player count refreshes to 5 requests in a 5-second window
    private val playerCountRefreshTimes = ConcurrentLinkedQueue<Long>()
    private val rateLimitPeriod = 5_000
    private val rateLimit = 5

    // When the rate limit is exceeded, the previous value is used
    private var lastOnlinePlayerCount = 0

    @Subscribe
    fun onPing(event: ProxyPingEvent) {
        try {
            val samplePlayers = Komodo.INSTANCE.proxyServer.allPlayers
                .shuffled()
                .take(5)
                .map { SamplePlayer(it.username, it.uniqueId) }

            playerCountRefreshTimes.removeAll { it < System.currentTimeMillis() - rateLimitPeriod }
            if (playerCountRefreshTimes.size < rateLimit) {
                playerCountRefreshTimes.add(System.currentTimeMillis())
                try {
                    lastOnlinePlayerCount = runBlocking(Dispatchers.IO) {
                        Stubs.instanceSvc
                            .withDeadline(Deadline.after(3, TimeUnit.SECONDS))
                            .getTotalPlayerCount(ServerTracking.PlayerCountRequest.getDefaultInstance()).totalPlayers
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    RpcErrors.log("Failed to fetch total player count", e, Komodo.INSTANCE.logger)
                    // Keep the previous lastOnlinePlayerCount on gRPC failure
                }
            }

            val v = Komodo.PROTOCOL_VERSION
            val versionString =
                if (v.mostRecentSupportedVersion == v.versionIntroducedIn) v.versionIntroducedIn else "${v.versionIntroducedIn}-${v.mostRecentSupportedVersion}"

            event.ping = event.ping.asBuilder()
                .favicon(favicon)
                .description(motd)
                .onlinePlayers(lastOnlinePlayerCount)
                .version(Version(Komodo.PROTOCOL_VERSION.protocol, versionString))
                .samplePlayers(*samplePlayers.toTypedArray())
                .build()
        } catch (t: Throwable) {
            Komodo.INSTANCE.logger.error("Error in onPing handler", t)
            throw t
        }
    }

    private val pool = object : CoroutineScope {
        override val coroutineContext: CoroutineContext =
            Dispatchers.IO + SupervisorJob() + CoroutineName("File I/O") +
                    RpcErrors.handler("File I/O", logger)
    }

    init {
        pool.launch {
            reloadConfig() // Initially load the config
            while (true) {
                watchConfig() // Watch the config for changes, updating the MOTD as necessary
            }
        }
    }
}
