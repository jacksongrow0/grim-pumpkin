package io.github.jacksongrow0.grimpumpkin.grim;

import ac.grim.grimac.GrimAPI;
import ac.grim.grimac.api.GrimAPIProvider;
import ac.grim.grimac.api.plugin.BasicGrimPlugin;
import ac.grim.grimac.api.plugin.GrimPlugin;
import ac.grim.grimac.platform.api.PlatformLoader;
import ac.grim.grimac.platform.api.PlatformPlugin;
import ac.grim.grimac.platform.api.PlatformServer;
import ac.grim.grimac.platform.api.command.CommandService;
import ac.grim.grimac.platform.api.entity.GrimEntity;
import ac.grim.grimac.platform.api.manager.ItemResetHandler;
import ac.grim.grimac.platform.api.manager.MessagePlaceHolderManager;
import ac.grim.grimac.platform.api.manager.PermissionRegistrationManager;
import ac.grim.grimac.platform.api.manager.PlatformPluginManager;
import ac.grim.grimac.platform.api.player.AbstractPlatformPlayerFactory;
import ac.grim.grimac.platform.api.player.BlockTranslator;
import ac.grim.grimac.platform.api.player.OfflinePlatformPlayer;
import ac.grim.grimac.platform.api.player.PlatformInventory;
import ac.grim.grimac.platform.api.player.PlatformPlayer;
import ac.grim.grimac.platform.api.player.PlatformPlayerFactory;
import ac.grim.grimac.platform.api.scheduler.AsyncScheduler;
import ac.grim.grimac.platform.api.scheduler.EntityScheduler;
import ac.grim.grimac.platform.api.scheduler.GlobalRegionScheduler;
import ac.grim.grimac.platform.api.scheduler.PlatformScheduler;
import ac.grim.grimac.platform.api.scheduler.RegionScheduler;
import ac.grim.grimac.platform.api.scheduler.TaskHandle;
import ac.grim.grimac.platform.api.sender.Sender;
import ac.grim.grimac.platform.api.sender.SenderFactory;
import ac.grim.grimac.platform.api.world.PlatformChunk;
import ac.grim.grimac.platform.api.world.PlatformWorld;
import ac.grim.grimac.player.GrimPlayer;
import ac.grim.grimac.shaded.kyori.adventure.text.Component;
import ac.grim.grimac.shaded.packetevents.PacketEventsAPI;
import ac.grim.grimac.shaded.packetevents.protocol.item.ItemStack;
import ac.grim.grimac.shaded.packetevents.protocol.player.GameMode;
import ac.grim.grimac.shaded.packetevents.protocol.player.InteractionHand;
import ac.grim.grimac.shaded.packetevents.protocol.world.states.WrappedBlockState;
import ac.grim.grimac.shaded.packetevents.util.Vector3d;
import ac.grim.grimac.shaded.packetevents.wrapper.play.server.WrapperPlayServerPluginMessage;
import ac.grim.grimac.utils.math.Location;
import java.io.File;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.logging.Logger;

/**
 * Grim's platform services, implemented by the relay. The relay is not the server: what Bukkit would answer from the
 * server's own state comes from the packets Pumpkin sent ({@link ServerTracker}): the world's blocks, the player's
 * inventory. Permissions are Pumpkin's operators plus Grim's own file ({@link Permissions}); {@code /grim} runs in the
 * relay ({@link RelayCommands}).
 *
 * <p>Server actions the relay takes for Grim by sending Pumpkin what a client would: an inventory resend (a click
 * Pumpkin can't match) and a dismount (a sneak). Teleports and game mode changes it can't take; Grim's setbacks don't
 * need them (they are packets), but {@code /grim spectate} does, so it says so.
 */
final class RelayPlatform implements PlatformLoader {
    private final RelayPacketEvents packets;
    private final GrimPlugin plugin;
    private final Logger logger;
    private final Permissions permissions;
    private final Map<UUID, GrimSession> online = new ConcurrentHashMap<>();
    final RelayCommands commands;

    RelayPlatform(RelayPacketEvents packets, Logger logger, File dataFolder, Permissions permissions) {
        this.packets = packets;
        this.logger = logger;
        this.permissions = permissions;
        this.plugin = new BasicGrimPlugin(logger, dataFolder, "grim-pumpkin", "GrimAC for Pumpkin", List.of("grim-pumpkin"));
        this.commands = new RelayCommands(senders::wrap, online::values, async);
    }

    Collection<GrimSession> online() {
        return online.values();
    }

    // ---- Players ---------------------------------------------------------------------------------------------

    /** The player joined (PacketEvents' login event follows). */
    void joined(GrimSession session) {
        online.put(session.uuid(), session);
        players.replaceNativePlayer(session.uuid(), session);
    }

    /** The player left: Grim's cached wrapper goes, as on Bukkit's quit. */
    void left(GrimSession session) {
        if (session.uuid() == null) return;
        online.remove(session.uuid(), session);
        players.invalidatePlayer(session.uuid());
    }

    private static GrimPlayer grim(GrimSession session) {
        return GrimAPI.INSTANCE.getPlayerDataManager().getPlayer(session.user);
    }

    private final AbstractPlatformPlayerFactory<GrimSession> players = new AbstractPlatformPlayerFactory<>() {
        @Override protected GrimSession getNativePlayer(UUID uuid) { return online.get(uuid); }

        @Override protected GrimSession getNativePlayer(String name) {
            for (GrimSession session : online.values()) if (name.equalsIgnoreCase(session.name())) return session;
            return null;
        }

        @Override protected PlatformPlayer createPlatformPlayer(GrimSession session) { return new RelayPlayer(session); }
        @Override protected UUID getPlayerUUID(GrimSession session) { return session.uuid(); }
        @Override protected Collection<GrimSession> getNativeOnlinePlayers() { return List.copyOf(online.values()); }

        @Override public OfflinePlatformPlayer getOfflineFromUUID(UUID uuid) {
            PlatformPlayer player = getFromUUID(uuid);
            return player != null ? player : new Offline(uuid, null);
        }

        @Override public OfflinePlatformPlayer getOfflineFromName(String name) { return getFromName(name); }
        @Override public Collection<OfflinePlatformPlayer> getOfflinePlayers() { return List.copyOf(getOnlinePlayers()); }
    };

    private record Offline(UUID getUniqueId, String getName) implements OfflinePlatformPlayer {
        @Override public boolean isOnline() { return false; }
    }

    private final class RelayPlayer implements PlatformPlayer {
        private volatile GrimSession session;

        RelayPlayer(GrimSession session) {
            this.session = session;
        }

        @Override public UUID getUniqueId() { return session.uuid(); }
        @Override public String getName() { return session.name(); }
        @Override public boolean isOnline() { return session.online(); }
        @Override public void kickPlayer(String reason) { session.kick(Component.text(reason)); }
        // Bukkit re-sends the player's own entity flags (sneaking, sprinting...); Pumpkin sends them as they change.
        @Override public void resyncSharedFlags() {}
        @Override public boolean hasPermission(String permission) { return permissions.has(getUniqueId(), getName(), permission); }

        @Override public boolean hasPermission(String permission, boolean defaultIfUnset) {
            return permissions.has(getUniqueId(), getName(), permission, defaultIfUnset);
        }

        @Override public void sendMessage(String message) { session.user.sendMessage(Component.text(message)); }
        @Override public void sendMessage(Component message) { session.user.sendMessage(message); }
        @Override public void updateInventory() { session.requestInventory(); }

        @Override public Vector3d getPosition() {
            GrimPlayer grim = grim(session);
            return grim == null ? new Vector3d(0, 0, 0) : new Vector3d(grim.x, grim.y, grim.z);
        }

        @Override public PlatformInventory getInventory() { return session.inventory; }

        @Override public GrimEntity getVehicle() {
            GrimPlayer grim = grim(session);
            if (grim == null || grim.compensatedEntities.self.getRiding() == null) return null;
            return new Vehicle(this, grim.compensatedEntities.self.getRiding().getUuid());
        }

        @Override public GameMode getGameMode() {
            GrimPlayer grim = grim(session);
            return grim == null || grim.gamemode == null ? GameMode.SURVIVAL : grim.gamemode;
        }

        @Override public void setGameMode(GameMode mode) {
            logger.warning("Grim asked to set " + getName() + "'s game mode to " + mode + "; the relay can't");
            sendMessage(Component.text("Grim can't change game modes on Pumpkin yet (/grim spectate is unavailable).",
                    ac.grim.grimac.shaded.kyori.adventure.text.format.NamedTextColor.RED));
        }

        @Override public boolean isExternalPlayer() { return false; }

        @Override public void sendPluginMessage(String channel, byte[] data) {
            session.user.sendPacket(new WrapperPlayServerPluginMessage(channel, data));
        }

        @Override public Sender getSender() { return senders.wrap(session); }
        @Override public void replaceNativePlayer(Object nativePlayer) { this.session = (GrimSession) nativePlayer; }
        @Override public BlockTranslator getBlockTranslator() { return BlockTranslator.IDENTITY; }
        @Override public boolean eject() { return false; }
        @Override public CompletableFuture<Boolean> teleportAsync(Location location) { return CompletableFuture.completedFuture(false); }
        @Override public Object getNative() { return session; }
        @Override public boolean isDead() { return false; }
        @Override public PlatformWorld getWorld() {
            ServerWorld world = session.world();
            return world != null ? world : NO_WORLD;
        }

        @Override public Location getLocation() {
            GrimPlayer grim = grim(session);
            return grim == null ? new Location(getWorld(), 0, 0, 0, 0, 0)
                    : new Location(getWorld(), grim.x, grim.y, grim.z, grim.yaw, grim.pitch);
        }

        @Override public double distanceSquared(double x, double y, double z) {
            Vector3d at = getPosition();
            double dx = at.getX() - x, dy = at.getY() - y, dz = at.getZ() - z;
            return dx * dx + dy * dy + dz * dz;
        }
    }

    /** The vehicle a player rides, as Grim tracks it; ejecting dismounts the player on Pumpkin. */
    private record Vehicle(RelayPlayer rider, UUID id) implements GrimEntity {
        @Override public UUID getUniqueId() { return id; }
        @Override public boolean eject() {
            ((GrimSession) rider.getNative()).dismount();
            return true;
        }
        @Override public CompletableFuture<Boolean> teleportAsync(Location location) { return CompletableFuture.completedFuture(false); }
        @Override public Object getNative() { return id; }
        @Override public boolean isDead() { return false; }
        @Override public PlatformWorld getWorld() { return rider.getWorld(); }
        @Override public Location getLocation() { return rider.getLocation(); }
        @Override public double distanceSquared(double x, double y, double z) { return rider.distanceSquared(x, y, z); }
    }

    /** Before the player's first world: nothing loaded. */
    private static final PlatformWorld NO_WORLD = new PlatformWorld() {
        private final UUID id = new UUID(0, 0);
        @Override public boolean isChunkLoaded(int chunkX, int chunkZ) { return false; }
        @Override public WrappedBlockState getBlockAt(int x, int y, int z) {
            return WrappedBlockState.getByGlobalId(ac.grim.grimac.shaded.packetevents.PacketEvents.getAPI()
                    .getServerManager().getVersion().toClientVersion(), 0);
        }
        @Override public String getName() { return "none"; }
        @Override public UUID getUID() { return id; }
        @Override public PlatformChunk getChunkAt(int chunkX, int chunkZ) { return (x, y, z) -> 0; }
        @Override public boolean isLoaded() { return false; }
    };

    // ---- Scheduling ------------------------------------------------------------------------------------------
    // The relay has no server tick, so "sync" tasks run on one thread at 20 ticks a second, like Bukkit's main thread
    // relative to its Netty threads. Async tasks have a pool of their own.

    private final ScheduledExecutorService sync = Executors.newSingleThreadScheduledExecutor(
            Thread.ofPlatform().daemon().name("grim-tick").factory());
    private final ScheduledExecutorService async = Executors.newScheduledThreadPool(
            2, Thread.ofPlatform().daemon().name("grim-async-", 0).factory());
    private final Set<TaskHandle> live = ConcurrentHashMap.newKeySet();

    /** Runs {@code task} every tick on the sync thread (Grim's optional end-of-tick work). */
    void everyTick(Runnable task) {
        sync.scheduleAtFixedRate(task, 50, 50, TimeUnit.MILLISECONDS);
    }

    private TaskHandle handle(ScheduledFuture<?> future, boolean isSync) {
        TaskHandle handle = new TaskHandle() {
            @Override public boolean isSync() { return isSync; }
            @Override public boolean isCancelled() { return future.isCancelled(); }
            @Override public void cancel() {
                future.cancel(false);
                live.remove(this);
            }
        };
        live.add(handle);
        return handle;
    }

    private TaskHandle onSync(Runnable task, long delayTicks, long periodTicks) {
        Runnable guarded = guard(task);
        ScheduledFuture<?> future = periodTicks > 0
                ? sync.scheduleAtFixedRate(guarded, Math.max(0, delayTicks) * 50, periodTicks * 50, TimeUnit.MILLISECONDS)
                : sync.schedule(guarded, Math.max(0, delayTicks) * 50, TimeUnit.MILLISECONDS);
        return handle(future, true);
    }

    private TaskHandle onAsync(Runnable task, long delay, long period, TimeUnit unit) {
        Runnable guarded = guard(task);
        ScheduledFuture<?> future = period > 0
                ? async.scheduleAtFixedRate(guarded, delay, period, unit)
                : async.schedule(guarded, delay, unit);
        return handle(future, false);
    }

    // A periodic task that throws would stop repeating silently; log it instead.
    private Runnable guard(Runnable task) {
        return () -> {
            try {
                task.run();
            } catch (Throwable error) {
                logger.log(java.util.logging.Level.SEVERE, "A Grim task failed", error);
            }
        };
    }

    private TaskHandle onEntity(GrimEntity entity, Runnable task, Runnable retired, long delay, long period) {
        return onSync(() -> {
            if (entity.getNative() instanceof GrimSession session && !session.online()) {
                if (retired != null) retired.run();
            } else {
                task.run();
            }
        }, delay, period);
    }

    void shutdown() {
        live.forEach(TaskHandle::cancel);
        sync.shutdownNow();
        async.shutdownNow();
    }

    private final PlatformScheduler scheduler = new PlatformScheduler() {
        private final AsyncScheduler asyncScheduler = new AsyncScheduler() {
            @Override public TaskHandle runNow(GrimPlugin plugin, Runnable task) { return onAsync(task, 0, 0, TimeUnit.MILLISECONDS); }
            @Override public TaskHandle runDelayed(GrimPlugin plugin, Runnable task, long delay, TimeUnit unit) { return onAsync(task, delay, 0, unit); }
            @Override public TaskHandle runAtFixedRate(GrimPlugin plugin, Runnable task, long delay, long period, TimeUnit unit) {
                return onAsync(task, delay, period, unit);
            }
            @Override public TaskHandle runAtFixedRate(GrimPlugin plugin, Runnable task, long delayTicks, long periodTicks) {
                return onAsync(task, delayTicks * 50, periodTicks * 50, TimeUnit.MILLISECONDS);
            }
            @Override public void cancel(GrimPlugin plugin) { live.stream().filter(h -> !h.isSync()).forEach(TaskHandle::cancel); }
        };
        private final GlobalRegionScheduler globalScheduler = new GlobalRegionScheduler() {
            @Override public void execute(GrimPlugin plugin, Runnable task) { onSync(task, 0, 0); }
            @Override public TaskHandle run(GrimPlugin plugin, Runnable task) { return onSync(task, 0, 0); }
            @Override public TaskHandle runDelayed(GrimPlugin plugin, Runnable task, long delay) { return onSync(task, delay, 0); }
            @Override public TaskHandle runAtFixedRate(GrimPlugin plugin, Runnable task, long delay, long period) { return onSync(task, delay, period); }
            @Override public void cancel(GrimPlugin plugin) { live.stream().filter(TaskHandle::isSync).forEach(TaskHandle::cancel); }
        };
        private final EntityScheduler entityScheduler = new EntityScheduler() {
            @Override public void execute(GrimEntity entity, GrimPlugin plugin, Runnable task, Runnable retired, long delay) {
                onEntity(entity, task, retired, delay, 0);
            }
            @Override public TaskHandle run(GrimEntity entity, GrimPlugin plugin, Runnable task, Runnable retired) {
                return onEntity(entity, task, retired, 0, 0);
            }
            @Override public TaskHandle runDelayed(GrimEntity entity, GrimPlugin plugin, Runnable task, Runnable retired, long delay) {
                return onEntity(entity, task, retired, delay, 0);
            }
            @Override public TaskHandle runAtFixedRate(GrimEntity entity, GrimPlugin plugin, Runnable task, Runnable retired, long delay, long period) {
                return onEntity(entity, task, retired, delay, period);
            }
        };
        // No regions: like Bukkit, region tasks run on the one sync thread.
        private final RegionScheduler regionScheduler = new RegionScheduler() {
            @Override public void execute(GrimPlugin plugin, PlatformWorld world, int chunkX, int chunkZ, Runnable task) { onSync(task, 0, 0); }
            @Override public void execute(GrimPlugin plugin, Location location, Runnable task) { onSync(task, 0, 0); }
            @Override public TaskHandle run(GrimPlugin plugin, PlatformWorld world, int chunkX, int chunkZ, Runnable task) { return onSync(task, 0, 0); }
            @Override public TaskHandle run(GrimPlugin plugin, Location location, Runnable task) { return onSync(task, 0, 0); }
            @Override public TaskHandle runDelayed(GrimPlugin plugin, PlatformWorld world, int chunkX, int chunkZ, Runnable task, long delay) {
                return onSync(task, delay, 0);
            }
            @Override public TaskHandle runDelayed(GrimPlugin plugin, Location location, Runnable task, long delay) { return onSync(task, delay, 0); }
            @Override public TaskHandle runAtFixedRate(GrimPlugin plugin, PlatformWorld world, int chunkX, int chunkZ, Runnable task, long delay, long period) {
                return onSync(task, delay, period);
            }
            @Override public TaskHandle runAtFixedRate(GrimPlugin plugin, Location location, Runnable task, long delay, long period) {
                return onSync(task, delay, period);
            }
        };

        @Override public AsyncScheduler getAsyncScheduler() { return asyncScheduler; }
        @Override public GlobalRegionScheduler getGlobalRegionScheduler() { return globalScheduler; }
        @Override public EntityScheduler getEntityScheduler() { return entityScheduler; }
        @Override public RegionScheduler getRegionScheduler() { return regionScheduler; }
    };

    // ---- Senders, server, misc -------------------------------------------------------------------------------

    private static final Object CONSOLE = new Object();

    private final SenderFactory<Object> senders = new SenderFactory<>() {
        @Override protected UUID getUniqueId(Object sender) {
            return sender instanceof GrimSession s ? s.uuid() : Sender.CONSOLE_UUID;
        }
        @Override protected String getName(Object sender) {
            return sender instanceof GrimSession s ? s.name() : Sender.CONSOLE_NAME;
        }
        @Override protected void sendMessage(Object sender, String message) {
            if (sender instanceof GrimSession s) s.user.sendMessage(Component.text(message));
            else logger.info(message);
        }
        @Override protected void sendMessage(Object sender, Component message) {
            if (sender instanceof GrimSession s) s.user.sendMessage(message);
            else logger.info(ac.grim.grimac.shaded.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer.legacySection().serialize(message));
        }
        @Override protected boolean hasPermission(Object sender, String permission) {
            return !(sender instanceof GrimSession s) || permissions.has(s.uuid(), s.name(), permission);
        }
        @Override protected boolean hasPermission(Object sender, String permission, boolean defaultIfUnset) {
            return !(sender instanceof GrimSession s) || permissions.has(s.uuid(), s.name(), permission, defaultIfUnset);
        }
        @Override protected void performCommand(Object sender, String command) {
            dispatch(wrap(sender), command);
        }
        @Override protected boolean isConsole(Object sender) { return !(sender instanceof GrimSession); }
        @Override protected boolean isPlayer(Object sender) { return sender instanceof GrimSession; }
    };

    private final PlatformServer server = new PlatformServer() {
        @Override public String getPlatformImplementationString() { return "Pumpkin (grim-pumpkin relay)"; }
        @Override public void dispatchCommand(Sender sender, String command) { dispatch(sender, command); }
        @Override public Sender getConsoleSender() { return senders.wrap(CONSOLE); }
        @Override public void registerOutgoingPluginChannel(String name) {}
        @Override public double getTPS() { return 20; }
    };

    /**
     * A command Grim runs: its own ({@code /grim ...}) in the relay; {@code kick <player> [reason]} (the usual
     * punishment) by the relay closing the connection. Pumpkin has no remote console, so anything else is logged and
     * skipped.
     */
    void dispatch(Sender sender, String command) {
        String line = command.startsWith("/") ? command.substring(1) : command;
        if (commands.isGrimCommand(line)) {
            commands.execute(sender, line);
            return;
        }
        String[] words = line.strip().split("\\s+", 3);
        if (words[0].equalsIgnoreCase("kick") && words.length >= 2) {
            for (GrimSession session : online.values()) {
                if (words[1].equalsIgnoreCase(session.name())) {
                    session.kick(Component.text(words.length == 3 ? words[2] : "Kicked by an operator."));
                    return;
                }
            }
            return;
        }
        logger.warning("Grim asked to run \"" + line + "\" on Pumpkin; the relay can only run /grim and kick");
    }

    /**
     * Item use as the server sees it: Grim's packet tracking (a vanilla server agrees with it). Grim resets the
     * server's item use only as workarounds for older servers' bugs, which Pumpkin (26.3) doesn't have.
     */
    private final ItemResetHandler itemReset = new ItemResetHandler() {
        @Override public void resetItemUsage(PlatformPlayer player) {}

        @Override public InteractionHand getItemUsageHand(PlatformPlayer player) {
            GrimPlayer grim = player.getNative() instanceof GrimSession s ? grim(s) : null;
            return grim != null && grim.packetStateData.isSlowedByUsingItem() ? grim.packetStateData.itemInUseHand : null;
        }

        @Override public boolean isUsingItem(PlatformPlayer player) { return getItemUsageHand(player) != null; }
    };

    @Override public PlatformScheduler getScheduler() { return scheduler; }
    @Override public PlatformPlayerFactory getPlatformPlayerFactory() { return players; }
    @Override public PacketEventsAPI<?> getPacketEvents() { return packets; }
    @Override public ItemResetHandler getItemResetHandler() { return itemReset; }
    @Override public CommandService getCommandService() { return commands::register; }
    @Override public SenderFactory<?> getSenderFactory() { return senders; }
    @Override public GrimPlugin getPlugin() { return plugin; }

    @Override public PlatformPluginManager getPluginManager() {
        return new PlatformPluginManager() {
            @Override public PlatformPlugin[] getPlugins() { return new PlatformPlugin[0]; }
            @Override public PlatformPlugin getPlugin(String name) { return null; }
        };
    }

    @Override public PlatformServer getPlatformServer() { return server; }
    @Override public void registerAPIService() { GrimAPIProvider.init(GrimAPI.INSTANCE.getExternalAPI()); }
    @Override public MessagePlaceHolderManager getMessagePlaceHolderManager() { return (player, message) -> message; }
    @Override public PermissionRegistrationManager getPermissionManager() { return permissions::register; }
}
