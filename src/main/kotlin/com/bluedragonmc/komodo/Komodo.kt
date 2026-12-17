package com.bluedragonmc.komodo

import com.bluedragonmc.api.grpc.*
import com.bluedragonmc.api.grpc.GetPlayersResponseKt.connectedPlayer
import com.bluedragonmc.komodo.command.AddServerCommand
import com.bluedragonmc.komodo.command.RemoveServerCommand
import com.google.inject.Inject
import com.google.protobuf.Empty
import com.velocitypowered.api.event.Subscribe
import com.velocitypowered.api.event.connection.DisconnectEvent
import com.velocitypowered.api.event.connection.PreLoginEvent
import com.velocitypowered.api.event.player.KickedFromServerEvent
import com.velocitypowered.api.event.player.ServerConnectedEvent
import com.velocitypowered.api.event.proxy.ProxyInitializeEvent
import com.velocitypowered.api.event.proxy.ProxyShutdownEvent
import com.velocitypowered.api.network.ProtocolVersion
import com.velocitypowered.api.plugin.Plugin
import com.velocitypowered.api.proxy.Player
import com.velocitypowered.api.proxy.ProxyServer
import com.velocitypowered.api.proxy.server.RegisteredServer
import com.velocitypowered.api.proxy.server.ServerInfo
import io.grpc.ManagedChannelBuilder
import io.grpc.Server
import io.grpc.ServerBuilder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.format.NamedTextColor
import org.slf4j.LoggerFactory
import java.net.InetSocketAddress
import java.time.Duration
import java.util.*
import java.util.concurrent.TimeUnit
import kotlin.jvm.optionals.getOrElse
import kotlin.jvm.optionals.getOrNull
import kotlin.system.exitProcess

@Plugin(
    id = "komodo",
    name = "Komodo",
    version = "0.0.3",
    description = "BlueDragon's Velocity plugin that handles coordination with our service",
    url = "https://bluedragonmc.com",
    authors = ["FluxCapacitor2"]
)
class Komodo {

    internal val logger = LoggerFactory.getLogger(Komodo::class.java)

    @Inject
    lateinit var proxyServer: ProxyServer

    private val lastFailover = mutableMapOf<Player, Long>()

    private val instanceRoutingHandler = InstanceRoutingHandler()

    /** Public, client-reachable proxy address used for transfer packets. */
    private val transferHost = System.getenv("KOMODO_TRANSFER_HOST")?.takeIf { it.isNotBlank() }
    private val transferPort = System.getenv("KOMODO_TRANSFER_PORT")?.toIntOrNull() ?: 25565

    private fun proxyPodName(): String = System.getenv("HOSTNAME") ?: ""

    private fun isDraining(): Boolean = ::lifecycle.isInitialized && lifecycle.isDraining()

    private lateinit var server: Server

    private lateinit var lifecycle: ProxyLifecycle

    companion object {
        lateinit var INSTANCE: Komodo

        val PROTOCOL_VERSION: ProtocolVersion = ProtocolVersion.MINECRAFT_26_4_1
    }

    @Subscribe
    fun onInit(event: ProxyInitializeEvent) {
        try {
            INSTANCE = this
            val port = System.getenv("KOMODO_GRPC_PORT")?.toIntOrNull() ?: 50051
            server = ServerBuilder.forPort(port).addService(PlayerHolderService()).build()
            server.start()

            // Initialize gRPC channel to Puffin
            runBlocking {
                Stubs.initialize()
            }

            // Subscribe to events
            proxyServer.eventManager.register(this, ServerListPingHandler())
            proxyServer.eventManager.register(this, instanceRoutingHandler)

            // Register commands
            proxyServer.commandManager.register(AddServerCommand.create(proxyServer))
            proxyServer.commandManager.register(RemoveServerCommand.create(proxyServer))

            // Unregister empty servers every hour
            proxyServer.scheduler.buildTask(this) { _ ->
                proxyServer.allServers.filter { it.playersConnected.isEmpty() }.forEach { server ->
                    proxyServer.unregisterServer(server.serverInfo)
                }
            }.repeat(Duration.ofHours(1)).schedule()

            lifecycle = ProxyLifecycle(this, proxyServer, logger)
            lifecycle.start()

            proxyServer.eventManager.register(
                this,
                ServerConnectedEvent::class.java,
            ) { event -> lifecycle.onServerConnected(event.player) }

        } catch (e: Throwable) {
            logger.error("There was an error initializing Komodo.", e)
            exitProcess(1)
        }
    }

    inner class PlayerHolderService : PlayerHolderGrpcKt.PlayerHolderCoroutineImplBase() {
        override suspend fun sendPlayer(request: PlayerHolderOuterClass.SendPlayerRequest): PlayerHolderOuterClass.SendPlayerResponse {
            val uuid = UUID.fromString(request.playerUuid)
            val player = proxyServer.getPlayer(uuid).getOrNull()
                ?: return sendPlayerResponse { playerFound = false }

            // If this proxy is draining, send the player to a replacement proxy instead of transferring them within this proxy
            if (isDraining() && transferHost != null) {
                val prepared = try {
                    Stubs.playerTransfer.withDeadlineAfter(5, TimeUnit.SECONDS)
                        .prepareTransfer(prepareTransferRequest {
                            playerUuid = request.playerUuid
                            proxyPodName = proxyPodName()
                            serverName = request.serverName
                            gameId = request.instanceId
                        })
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    LogContext.with(LogContext.player(player.uniqueId, player.username)) {
                        RpcErrors.log("Could not prepare a proxy transfer for ${player.username}", e, logger)
                    }
                    null
                }

                if (prepared?.accepted == true) {
                    try {
                        player.transferToHost(InetSocketAddress(transferHost, transferPort))
                        LogContext.with(
                            LogContext.player(player.uniqueId, player.username) +
                                    LogContext.game(
                                        request.instanceId,
                                        server = request.serverName,
                                        proxy = proxyPodName(),
                                    )
                        ) {
                            logger.info(
                                "Transferring ${player.username} to $transferHost:$transferPort " +
                                        "for server ${request.serverName} / instance ${request.instanceId}"
                            )
                        }
                        return sendPlayerResponse {
                            playerFound = true
                            successes += PlayerHolderOuterClass.SendPlayerResponse.SuccessFlags.SET_SERVER
                            successes += PlayerHolderOuterClass.SendPlayerResponse.SuccessFlags.SET_INSTANCE
                            successes += PlayerHolderOuterClass.SendPlayerResponse.SuccessFlags.TRANSFERRED
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        LogContext.with(LogContext.player(player.uniqueId, player.username)) {
                            logger.warn("Could not transfer ${player.username} to the replacement proxy", e)
                        }
                    }
                } else if (prepared != null) {
                    LogContext.with(LogContext.player(player.uniqueId, player.username)) {
                        logger.info(
                            "Proxy transfer for ${player.username} was rejected: ${prepared.rejectionReason}"
                        )
                    }
                }
            }

            val registeredServer = proxyServer.getServer(request.serverName).getOrNull() ?: run {
                LogContext.with(
                    LogContext.player(player.uniqueId, player.username) +
                            LogContext.game(request.instanceId, server = request.serverName, proxy = proxyPodName())
                ) {
                    logger.info("Registering server ${request.serverName} at ${request.gameServerIp}:${request.gameServerPort} to send player $player to it.")
                }
                proxyServer.registerServer(
                    ServerInfo(request.serverName, InetSocketAddress(request.gameServerIp, request.gameServerPort))
                )
            }

            // If the player is already on the target server, Puffin normally
            // sends the request to the game server directly. If it reached the
            // proxy instead (for example because Puffin briefly saw this proxy
            // as draining), forward it so the instance change still happens.
            if (player.currentServer.getOrNull()?.serverInfo?.name == registeredServer.serverInfo.name) {
                val forwarded = forwardToGameServer(request)
                if (forwarded != null) return forwarded
                return sendPlayerResponse {
                    playerFound = true
                    successes += PlayerHolderOuterClass.SendPlayerResponse.SuccessFlags.SET_SERVER
                }
            }

            try {
                instanceRoutingHandler.route(player, request.instanceId.toString())
                player.createConnectionRequest(registeredServer).fireAndForget()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                LogContext.with(LogContext.player(player.uniqueId, player.username)) {
                    logger.warn("Error sending player ${player.username} to server $registeredServer!", e)
                }
            }
            LogContext.with(
                LogContext.player(player.uniqueId, player.username) +
                        LogContext.game(request.instanceId, server = request.serverName, proxy = proxyPodName())
            ) {
                logger.info("Sending player $player to server $registeredServer and instance ${request.instanceId}")
            }
            return sendPlayerResponse {
                playerFound = true
                successes += PlayerHolderOuterClass.SendPlayerResponse.SuccessFlags.SET_SERVER
                successes += PlayerHolderOuterClass.SendPlayerResponse.SuccessFlags.SET_INSTANCE
            }
        }

        private suspend fun forwardToGameServer(
            request: PlayerHolderOuterClass.SendPlayerRequest
        ): PlayerHolderOuterClass.SendPlayerResponse? {
            val address = request.gameServerIp
            if (address.isBlank()) return null
            val port = request.gameServerGrpcPort
            return try {
                val channel = ManagedChannelBuilder.forAddress(address, port)
                    .usePlaintext()
                    .build()
                try {
                    PlayerHolderGrpcKt.PlayerHolderCoroutineStub(channel)
                        .withDeadlineAfter(5, TimeUnit.SECONDS)
                        .sendPlayer(request)
                } finally {
                    channel.shutdown()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                LogContext.with(LogContext.player(request.playerUuid)) {
                    RpcErrors.log(
                        "Could not forward player ${request.playerUuid} to game server $address:$port", e, logger
                    )
                }
                null
            }
        }

        override suspend fun getPlayers(request: Empty): PlayerHolderOuterClass.GetPlayersResponse {
            return getPlayersResponse {
                proxyServer.allPlayers.forEach { player ->
                    this.players += connectedPlayer {
                        this.uuid = player.uniqueId.toString()
                        this.username = player.username
                        if (player.currentServer.isPresent) {
                            this.serverName = player.currentServer.get().serverInfo.name
                        }
                    }
                }
            }
        }
    }

    @Subscribe
    fun onPreLogin(event: PreLoginEvent) {
        // Reject clients who are joining using the wrong version.
        val version = event.connection.protocolVersion
        if (version == PROTOCOL_VERSION) return

        logger.info(
            "Rejecting {}: client version {} != expected version {}.",
            event.username, version.mostRecentSupportedVersion, PROTOCOL_VERSION.mostRecentSupportedVersion
        )
        event.result = PreLoginEvent.PreLoginComponentResult.denied(
            Component.text(
                "Unsupported Minecraft version. Please reconnect using Minecraft ${PROTOCOL_VERSION.mostRecentSupportedVersion}.",
                NamedTextColor.RED
            )
        )
    }

    @Subscribe
    fun onPlayerLeave(event: DisconnectEvent) {
        lastFailover.remove(event.player)
        runBlocking {
            Stubs.playerTracking.withDeadlineAfter(3, TimeUnit.SECONDS).playerLogout(playerLogoutRequest {
                username = event.player.username
                uuid = event.player.uniqueId.toString()
                proxyPodName = proxyPodName()
            })
        }
    }

    @Subscribe
    fun onPlayerKick(event: KickedFromServerEvent) {
        if (event.kickedDuringServerConnect() || ((lastFailover[event.player]
                ?: 0L) + 10000 > System.currentTimeMillis())
        ) {
            return
        }

        // Kick messages with a non-breaking space (U+00A0) should not trigger failover
        // This is a way of differentiating intentional vs. accidental kicks that remains invisible to the end user
        val kickWasIntentional = event.serverKickReason.getOrNull()?.toPlainText()?.contains("\u00A0")
        if (kickWasIntentional == true) {
            val extraInfo = if (event.kickedDuringServerConnect()) {
                Component.text(
                    "You were kicked while trying to join " + event.server.serverInfo.name + ".",
                    NamedTextColor.DARK_GRAY
                )
            } else {
                Component.text(
                    "You were kicked from " + event.server.serverInfo.name + ".",
                    NamedTextColor.DARK_GRAY
                )
            }
            event.result =
                KickedFromServerEvent.DisconnectPlayer.create(extraInfo + Component.newline() + event.serverKickReason.get())
            return
        }

        lastFailover[event.player] = System.currentTimeMillis()

        val (registeredServer, lobbyInstance) = getLobby(excluding = event.server.serverInfo.name)
        val msg = Component.text("You were kicked from ${event.server.serverInfo.name}: ", NamedTextColor.RED)
            .append(event.serverKickReason.orElse(Component.text("No reason specified", NamedTextColor.DARK_GRAY)))
        if (registeredServer != null && lobbyInstance != null) {
            event.result = KickedFromServerEvent.RedirectPlayer.create(registeredServer, msg)
            instanceRoutingHandler.route(event.player, lobbyInstance)
        } else {
            event.result = KickedFromServerEvent.DisconnectPlayer.create(msg)
        }
    }

    fun getLobby(serverName: String? = null, excluding: String? = null): Pair<RegisteredServer?, String?> =
        runBlocking {
            val response = Stubs.discovery.withDeadlineAfter(5, TimeUnit.SECONDS).findLobby(findLobbyRequest {
                this.requestId = UUID.randomUUID().toString()
                if (serverName != null)
                    this.includeServerNames += serverName
                if (excluding != null)
                    this.excludeServerNames += excluding
            })

            if (!response.found) return@runBlocking null to null // :( no lobby was found

            return@runBlocking proxyServer.getServer(response.serverName).getOrElse {
                logger.info("Registering server ${response.serverName} at address ${response.ip}:${response.port}")
                proxyServer.registerServer(
                    ServerInfo(response.serverName, InetSocketAddress(response.ip, response.port))
                )
            } to response.instanceUuid
        }

    @Subscribe
    fun onStop(event: ProxyShutdownEvent) {
        for (player in proxyServer.allPlayers) {
            runBlocking {
                Stubs.playerTracking.withDeadlineAfter(3, TimeUnit.SECONDS).playerLogout(playerLogoutRequest {
                    username = player.username
                    uuid = player.uniqueId.toString()
                    proxyPodName = proxyPodName()
                })
            }
        }
        if (::server.isInitialized && !server.isShutdown) {
            server.shutdown()
            server.awaitTermination(10, TimeUnit.SECONDS)
        }
        Stubs.shutdown()
        if (::lifecycle.isInitialized) {
            lifecycle.stop()
        }
    }
}