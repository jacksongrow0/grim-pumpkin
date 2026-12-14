package io.github.jacksongrow0.grimpumpkin.grim;

import ac.grim.grimac.GrimAPI;
import ac.grim.grimac.manager.init.start.AbstractTickEndEvent;
import ac.grim.grimac.player.GrimPlayer;
import ac.grim.grimac.shaded.packetevents.PacketEvents;
import ac.grim.grimac.shaded.packetevents.event.PacketListenerPriority;
import ac.grim.grimac.shaded.packetevents.protocol.packettype.PacketType;
import ac.grim.grimac.shaded.packetevents.protocol.packettype.PacketTypeCommon;
import ac.grim.grimac.shaded.packetevents.protocol.player.ClientVersion;
import ac.grim.grimac.shaded.packetevents.manager.server.ServerVersion;
import io.github.jacksongrow0.grimpumpkin.protocol.Direction;
import io.github.jacksongrow0.grimpumpkin.protocol.PacketIds;
import io.github.jacksongrow0.grimpumpkin.protocol.ProtocolState;
import io.github.jacksongrow0.grimpumpkin.protocol.Wire;
import io.github.jacksongrow0.grimpumpkin.relay.PacketTap;
import io.github.jacksongrow0.grimpumpkin.relay.Session;
import io.netty.buffer.ByteBuf;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collection;
import java.util.List;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * GrimAC, running in the relay. {@link #install} loads and starts Grim once per JVM (Grim is a singleton); {@link #tap}
 * is the {@link PacketTap} that shows it every relayed packet.
 *
 * <p>Grim runs from the official release jar, unchanged; its Bukkit entrypoint is never started.
 */
public final class GrimPumpkin implements PacketTap {
    private static final Logger LOG = Logger.getLogger("grim-pumpkin");
    private static GrimPumpkin installed;

    private final RelayPacketEvents packets;
    private final RelayPlatform platform;
    private volatile Extensions extensions;
    /** Protocols behind the server's still checked as the server's own: 26.3 (777) on a 26.4 (778) server. */
    private static final int CHECKED_VERSIONS_BEHIND = 1;
    private final int teleportConfirm;
    private final int configPluginMessage;
    private final int playPluginMessage;
    private final ClientVersion client;
    /**
     * The play packets, by id, that go through PacketEvents for players Grim doesn't check: what the relay's own
     * listeners read (the session's state, Grim's commands, PacketEvents' connection states) and what extensions asked
     * for. The rest (other entities' rotations, sounds, particles: most of a busy server's traffic) is relayed
     * untouched. Checked players' packets all go through, as Grim needs them.
     */
    private final boolean[] uncheckedClientbound = new boolean[256], uncheckedServerbound = new boolean[256];
    private volatile boolean uncheckedEverything;

    /** What an extension rewrites on its way to the client, by packet id. */
    private record Rewrite(PacketTypeCommon type, io.github.jacksongrow0.grimpumpkin.api.OutboundRewriter by) {}

    private volatile Rewrite[] rewrites = new Rewrite[256];

    private GrimPumpkin(RelayPacketEvents packets, RelayPlatform platform) {
        this.packets = packets;
        this.platform = platform;
        this.client = packets.version.toClientVersion();
        this.teleportConfirm = PacketType.Play.Client.TELEPORT_CONFIRM.getId(client);
        this.configPluginMessage = PacketType.Configuration.Client.PLUGIN_MESSAGE.getId(client);
        this.playPluginMessage = PacketType.Play.Client.PLUGIN_MESSAGE.getId(client);
        wantFromUnchecked(ServerTracker.TYPES);
        wantFromUnchecked(List.of(
                // Grim's commands (RelayCommands).
                PacketType.Play.Client.CHAT_COMMAND, PacketType.Play.Client.CHAT_COMMAND_UNSIGNED,
                PacketType.Play.Client.TAB_COMPLETE, PacketType.Play.Server.DECLARE_COMMANDS,
                // PacketEvents' connection states (InternalPacketListener).
                PacketType.Play.Server.JOIN_GAME, PacketType.Play.Server.RESPAWN,
                PacketType.Play.Server.CONFIGURATION_START, PacketType.Play.Client.CONFIGURATION_ACK,
                // ViaVersion's report of the player's real version (checkOrExemptTranslated).
                PacketType.Play.Client.PLUGIN_MESSAGE));
    }

    /** Has these play packets of unchecked players go through PacketEvents (see {@link #uncheckedClientbound}). */
    synchronized void wantFromUnchecked(Collection<? extends PacketTypeCommon> types) {
        for (PacketTypeCommon type : types) {
            boolean[] wanted;
            int id;
            if (type instanceof PacketType.Play.Server server) {
                wanted = uncheckedClientbound;
                id = server.getId(client);
            } else if (type instanceof PacketType.Play.Client player) {
                wanted = uncheckedServerbound;
                id = player.getId(client);
            } else {
                continue; // Other states always go through.
            }
            if (id >= 0 && id < wanted.length) wanted[id] = true;
        }
        uncheckedEverything = uncheckedEverything; // Publishes the arrays' writes (volatile write).
    }

    synchronized void rewrite(Collection<PacketType.Play.Server> types,
            io.github.jacksongrow0.grimpumpkin.api.OutboundRewriter rewriter) {
        Rewrite[] next = rewrites.clone();
        for (var type : types) next[type.getId(client)] = new Rewrite(type, rewriter);
        wantFromUnchecked(types); // Otherwise they'd be forwarded as slices of the read buffer.
        rewrites = next;
    }

    /** Hands a play packet (id first) that is about to go to the client to its rewriter, if it has one. */
    void rewriteOut(GrimSession grim, ByteBuf packet, java.util.function.Consumer<ByteBuf> after) {
        if (!grim.joined() || !packet.isReadable()) return;
        int start = packet.readerIndex();
        int id = Wire.readVarInt(packet);
        Rewrite rewrite = id >= 0 && id < rewrites.length ? rewrites[id] : null;
        try {
            if (rewrite != null) rewrite.by.rewrite(grim.view, rewrite.type, packet, after);
        } finally {
            packet.readerIndex(start);
        }
    }

    /** Has every packet of unchecked players go through PacketEvents: a listener that didn't say what it reads. */
    void wantEverythingFromUnchecked() {
        uncheckedEverything = true;
    }

    private boolean wantedFromUnchecked(Direction direction, int id) {
        if (uncheckedEverything) return true;
        boolean[] wanted = direction == Direction.SERVERBOUND ? uncheckedServerbound : uncheckedClientbound;
        return id < 0 || id >= wanted.length || wanted[id];
    }

    /**
     * Loads and starts Grim. Its files (config.yml, permissions.yml and the rest) live in {@code dataFolder}; a missing
     * config.yml is written from Grim's own (see {@link #writeConfig}).
     *
     * @param serverProtocol the Minecraft protocol Pumpkin speaks (778: 26.4)
     * @param pumpkinFolder  Pumpkin's working folder, for its operators (data/ops.json); null if unknown
     */
    public static synchronized GrimPumpkin install(Path dataFolder, int serverProtocol, Path pumpkinFolder) {
        if (installed != null) return installed;
        requireStartupFlags();
        ServerVersion version = ServerVersion.getById(serverProtocol);
        if (version == null || version.getProtocolVersion() != serverProtocol) {
            throw new IllegalArgumentException("Grim's PacketEvents doesn't know protocol " + serverProtocol);
        }
        writeConfig(dataFolder);
        RelayPacketEvents packets = new RelayPacketEvents(version);
        RelayPlatform platform = new RelayPlatform(packets, LOG, dataFolder.toFile(), new Permissions(dataFolder, pumpkinFolder));
        GrimPumpkin grim = new GrimPumpkin(packets, platform);
        PacketEvents.setAPI(packets);
        GrimAPI.INSTANCE.load(platform, grim.new TickEnd());
        var events = packets.getEventManager();
        events.registerListener(platform.commands, PacketListenerPriority.NORMAL);
        // Last, so it sees packets as they go through, after Grim's own listeners.
        events.registerListener(new ServerTracker(version.toClientVersion()), PacketListenerPriority.MONITOR);
        GrimAPI.INSTANCE.start();
        installed = grim;
        return grim;
    }

    /** Stops Grim and its threads. */
    public static synchronized void stop() {
        if (installed == null) return;
        if (installed.extensions != null) installed.extensions.disableAll();
        GrimAPI.INSTANCE.stop();
        installed.platform.shutdown();
        installed = null;
    }

    /**
     * Grim reads these when its classes load, from the JVM command line or the environment (never from System
     * properties): {@code GrimPlatformOverride=fabric} picks Grim's plain (non-Folia, non-Bukkit) scheduling path
     * without loading Fabric. The launcher script passes it.
     */
    private static void requireStartupFlags() {
        boolean onCommandLine = ManagementFactory.getRuntimeMXBean().getInputArguments().stream()
                .anyMatch(arg -> arg.equalsIgnoreCase("-DGrimPlatformOverride=fabric"));
        boolean inEnvironment = "fabric".equalsIgnoreCase(System.getenv("GRIMPLATFORMOVERRIDE"));
        if (!onCommandLine && !inEnvironment) {
            throw new IllegalStateException("Start the JVM with -DGrimPlatformOverride=fabric "
                    + "(or set GRIMPLATFORMOVERRIDE=fabric): Grim reads it before it can be set from code");
        }
    }

    /**
     * Writes config.yml from Grim's English default if there is none, with {@code check-for-updates: false}:
     * grim-pumpkin pins the Grim release it was tested with. An existing config.yml is the owner's and is left alone.
     */
    static void writeConfig(Path dataFolder) {
        Path config = dataFolder.resolve("config.yml");
        if (Files.exists(config)) return;
        try (InputStream in = GrimAPI.class.getClassLoader().getResourceAsStream("config/en.yml")) {
            if (in == null) throw new IllegalStateException("Grim's config/en.yml is missing from its jar");
            String text = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            text = replaceSetting(text, "check-for-updates", "false");
            Files.createDirectories(dataFolder);
            Files.writeString(config, text);
        } catch (IOException e) {
            throw new UncheckedIOException("Could not write Grim's config", e);
        }
    }

    private static String replaceSetting(String yaml, String key, String value) {
        String updated = yaml.replaceFirst("(?m)^" + key + ":.*$", key + ": " + value);
        if (updated.equals(yaml) && !yaml.contains(key + ": " + value)) {
            throw new IllegalStateException("Grim's default config has no top-level \"" + key + "\"");
        }
        return updated;
    }

    // ---- The tap ----------------------------------------------------------------------------------------------

    RelayPlatform platform() {
        return platform;
    }

    /** The tap to give {@link io.github.jacksongrow0.grimpumpkin.relay.Relay#start}. */
    public PacketTap tap() {
        return this;
    }

    @Override
    public void opened(Session session) {
        GrimSession grim = new GrimSession(session, this);
        session.attachment(grim);
        grim.opened();
    }

    @Override
    public boolean wants(Session session, Direction direction, ProtocolState state, int id) {
        if (state != ProtocolState.PLAY) return true;
        if (!(session.attachment() instanceof GrimSession grim)) return false;
        return grim.checked() || wantedFromUnchecked(direction, id);
    }

    @Override
    public boolean packet(Session session, Direction direction, ProtocolState state, int id, ByteBuf packet) {
        if (!(session.attachment() instanceof GrimSession grim)) return true;
        if (state == ProtocolState.PLAY && !grim.checked() && !wantedFromUnchecked(direction, id)) return true;
        try {
            if (direction == Direction.SERVERBOUND) {
                if ((state == ProtocolState.CONFIGURATION && id == configPluginMessage)
                        || (state == ProtocolState.PLAY && id == playPluginMessage)) {
                    checkOrExemptTranslated(grim, packet);
                }
                boolean grimTeleport = state == ProtocolState.PLAY && id == teleportConfirm && grim.confirmsGrimTeleport(packet);
                grim.received(packet);
                if (grimTeleport) return false; // Grim's setback, confirmed: Grim has seen it; Pumpkin mustn't.
                // The first finished configuration is the player joining, as Bukkit's join event.
                if (state == ProtocolState.CONFIGURATION && id == PacketIds.CONFIGURATION_FINISH_ACK && !grim.joined()) {
                    session.afterForward(() -> join(grim));
                }
            } else {
                grim.sending(packet);
                if (state == ProtocolState.PLAY) {
                    rewriteOut(grim, packet, next -> session.afterForward(() -> session.sendToClient(next, false)));
                }
            }
        } catch (Exception e) {
            LOG.log(Level.SEVERE, "Grim failed on a " + direction.name().toLowerCase() + " " + state + " packet 0x"
                    + Integer.toHexString(id) + " for " + grim.name(), e);
        }
        return true;
    }

    /**
     * ViaVersion on a proxy translates players on other Minecraft versions and reports each one's real version to the
     * server ("vv:proxy_details"). Grim can't simply be told that version: on Bukkit it sees a player's packets before
     * ViaVersion translates them and reads them in the client's format, but here they arrive already in the server's.
     * So Grim simulates every player as the server's version. That is close enough for the release just before the
     * server's (the same packets, nearly the same physics): those players are checked. Older ones, whose movement
     * differs enough to be flagged for nothing, are exempted.
     */
    private void checkOrExemptTranslated(GrimSession grim, ByteBuf packet) {
        var real = GrimSession.viaProxyClientVersion(packet);
        int server = packets.version.getProtocolVersion();
        if (real.isEmpty() || real.getAsInt() == server) return;
        if (real.getAsInt() >= server - CHECKED_VERSIONS_BEHIND) {
            LOG.info(grim.name() + " plays protocol " + real.getAsInt() + ", translated by ViaVersion to " + server
                    + ": checked as " + server);
            return;
        }
        var players = GrimAPI.INSTANCE.getPlayerDataManager();
        players.exemptUser(grim.user);
        players.remove(grim.user);
        LOG.info(grim.name() + " plays protocol " + real.getAsInt() + ", translated by ViaVersion to " + server
                + ": too old to check as " + server + ", not checked by Grim");
    }

    private void join(GrimSession grim) {
        platform.joined(grim);
        grim.join();
        if (!checkOnJoin.test(grim.uuid())) grim.detach();
        Extensions extensions = this.extensions;
        if (extensions != null) extensions.joined(grim);
    }

    // ---- Extensions --------------------------------------------------------------------------------------------

    /**
     * Enables the extensions in the jars of {@code folder} (see {@link io.github.jacksongrow0.grimpumpkin.api.RelayExtension});
     * their own folders go there too. Call before the relay starts.
     */
    public synchronized void loadExtensions(Path folder) throws Exception {
        Extensions extensions = extensions(folder);
        for (var extension : extensions.load()) extensions.enable(extension);
    }

    /** Enables one extension from code (embedding, tests). Its folder is {@code ./extensions/<name>}. */
    public synchronized void enable(io.github.jacksongrow0.grimpumpkin.api.RelayExtension extension) throws Exception {
        extensions(null).enable(extension);
    }

    private Extensions extensions(Path folder) {
        if (extensions == null) extensions = new Extensions(this, folder);
        return extensions;
    }

    RelayPacketEvents packetEvents() {
        return packets;
    }

    java.util.Optional<GrimSession> session(java.util.UUID id) {
        return platform.online().stream().filter(s -> id.equals(s.uuid())).findFirst();
    }

    java.util.Collection<GrimSession> sessions() {
        return platform.online();
    }

    // ---- Checked players ---------------------------------------------------------------------------------------

    private volatile java.util.function.Predicate<java.util.UUID> checkOnJoin = id -> true;

    /**
     * Which players Grim checks from their join; the rest go unchecked until {@link #promote}d. Every player by
     * default. A server can run cheaper checks of its own on everyone and promote only suspects: Grim costs about a
     * core per hundred players checked.
     */
    public void checkOnJoin(java.util.function.Predicate<java.util.UUID> which) {
        this.checkOnJoin = which;
    }

    /** Whether Grim checks this online player now. */
    public boolean checked(java.util.UUID player) {
        return platform.online().stream().anyMatch(s -> player.equals(s.uuid()) && s.checked());
    }

    /**
     * Starts checking an online, unchecked player, without a world reload: the client sees at most a teleport to where
     * it already is. Completes true once Grim checks them (or already did); false if they're not online or Grim chose
     * not to check them.
     */
    public java.util.concurrent.CompletableFuture<Boolean> promote(java.util.UUID player) {
        return promote(player, null);
    }

    /**
     * As {@link #promote(java.util.UUID)}, placing the player at {@code at} ({x, y, z}) rather than where they are: a
     * setback for a player promoted for cheating. Pumpkin sees their next move from there.
     */
    public java.util.concurrent.CompletableFuture<Boolean> promote(java.util.UUID player, double[] at) {
        return session(player).map(s -> s.attach(at))
                .orElse(java.util.concurrent.CompletableFuture.completedFuture(false));
    }

    @Override
    public void closed(Session session) {
        if (!(session.attachment() instanceof GrimSession grim)) return;
        grim.closed();
        platform.left(grim);
        Extensions extensions = this.extensions;
        if (extensions != null && grim.joined()) extensions.quit(grim);
    }

    /** Grim's optional end-of-tick reach handling ("Reach.enable-post-packet"), on the relay's tick. */
    private final class TickEnd extends AbstractTickEndEvent {
        @Override
        public void start() {
            if (!shouldInjectEndTick()) return;
            platform.everyTick(() -> {
                for (GrimPlayer player : GrimAPI.INSTANCE.getPlayerDataManager().getEntries()) {
                    if (!player.disableGrim) onEndOfTick(player, true);
                }
            });
        }
    }
}
