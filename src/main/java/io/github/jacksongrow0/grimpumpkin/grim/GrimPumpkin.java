package io.github.jacksongrow0.grimpumpkin.grim;

import ac.grim.grimac.GrimAPI;
import ac.grim.grimac.manager.init.start.AbstractTickEndEvent;
import ac.grim.grimac.player.GrimPlayer;
import ac.grim.grimac.shaded.packetevents.PacketEvents;
import ac.grim.grimac.shaded.packetevents.manager.server.ServerVersion;
import io.github.jacksongrow0.grimpumpkin.protocol.Direction;
import io.github.jacksongrow0.grimpumpkin.protocol.PacketIds;
import io.github.jacksongrow0.grimpumpkin.protocol.ProtocolState;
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
import java.util.UUID;
import java.util.function.BiPredicate;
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

    private GrimPumpkin(RelayPacketEvents packets, RelayPlatform platform) {
        this.packets = packets;
        this.platform = platform;
    }

    /**
     * Loads and starts Grim. Its files (config.yml and the rest) live in {@code dataFolder}; a missing config.yml is
     * written from Grim's own, with the settings the relay needs (see {@link #writeConfig}).
     *
     * @param serverProtocol the Minecraft protocol Pumpkin speaks (777: 26.3)
     * @param permissions    (player, permission) -> granted, e.g. for Grim's alerts; the relay can't see Pumpkin's
     */
    public static synchronized GrimPumpkin install(Path dataFolder, int serverProtocol, BiPredicate<UUID, String> permissions) {
        if (installed != null) return installed;
        requireStartupFlags();
        ServerVersion version = ServerVersion.getById(serverProtocol);
        if (version == null || version.getProtocolVersion() != serverProtocol) {
            throw new IllegalArgumentException("Grim's PacketEvents doesn't know protocol " + serverProtocol);
        }
        writeConfig(dataFolder);
        RelayPacketEvents packets = new RelayPacketEvents(version);
        RelayPlatform platform = new RelayPlatform(packets, LOG, dataFolder.toFile(), permissions);
        GrimPumpkin grim = new GrimPumpkin(packets, platform);
        PacketEvents.setAPI(packets);
        GrimAPI.INSTANCE.load(platform, grim.new TickEnd());
        GrimAPI.INSTANCE.start();
        installed = grim;
        return grim;
    }

    /** Stops Grim and its threads. */
    public static synchronized void stop() {
        if (installed == null) return;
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
     * Writes config.yml from Grim's English default if there is none, with the relay's overrides:
     * <ul>
     *   <li>{@code disable-default-resync-handler: true}: Grim's block resync re-sends blocks from the server's world,
     *       which the relay can't read yet; it would send air.</li>
     *   <li>{@code check-for-updates: false}: grim-pumpkin pins the Grim release it was tested with.</li>
     * </ul>
     * An existing config.yml is the owner's and is left alone, except that the resync stays off regardless (see
     * {@link #tap}).
     */
    static void writeConfig(Path dataFolder) {
        Path config = dataFolder.resolve("config.yml");
        if (Files.exists(config)) return;
        try (InputStream in = GrimAPI.class.getClassLoader().getResourceAsStream("config/en.yml")) {
            if (in == null) throw new IllegalStateException("Grim's config/en.yml is missing from its jar");
            String text = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            text = replaceSetting(text, "disable-default-resync-handler", "true");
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

    /** The tap to give {@link io.github.jacksongrow0.grimpumpkin.relay.Relay#start}. */
    public PacketTap tap() {
        return this;
    }

    @Override
    public void opened(Session session) {
        GrimSession grim = new GrimSession(session);
        session.attachment(grim);
        grim.opened();
    }

    @Override
    public boolean packet(Session session, Direction direction, ProtocolState state, int id, ByteBuf packet) {
        if (!(session.attachment() instanceof GrimSession grim)) return true;
        try {
            if (direction == Direction.SERVERBOUND) {
                grim.received(packet);
                // The first finished configuration is the player joining, as Bukkit's join event.
                if (state == ProtocolState.CONFIGURATION && id == PacketIds.CONFIGURATION_FINISH_ACK && !grim.joined()) {
                    session.afterForward(() -> join(grim));
                }
            } else {
                grim.sending(packet);
            }
        } catch (Exception e) {
            LOG.log(Level.SEVERE, "Grim failed on a " + direction.name().toLowerCase() + " " + state + " packet 0x"
                    + Integer.toHexString(id) + " for " + grim.name(), e);
        }
        return true;
    }

    private void join(GrimSession grim) {
        platform.joined(grim);
        grim.join();
        GrimPlayer player = GrimAPI.INSTANCE.getPlayerDataManager().getPlayer(grim.user);
        // The relay can't read the world's blocks yet, so Grim must never resync them, whatever the config says.
        if (player != null) player.setResyncHandler(ac.grim.grimac.manager.player.handlers.NoOpResyncHandler.INSTANCE);
    }

    @Override
    public void closed(Session session) {
        if (!(session.attachment() instanceof GrimSession grim)) return;
        grim.closed();
        platform.left(grim);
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
