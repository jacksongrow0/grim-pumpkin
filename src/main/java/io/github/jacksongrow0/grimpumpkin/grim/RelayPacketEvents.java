package io.github.jacksongrow0.grimpumpkin.grim;

import ac.grim.grimac.GrimAPI;
import ac.grim.grimac.player.GrimPlayer;
import ac.grim.grimac.shaded.packetevents.PacketEventsAPI;
import ac.grim.grimac.shaded.packetevents.event.PacketListenerPriority;
import ac.grim.grimac.shaded.packetevents.injector.ChannelInjector;
import ac.grim.grimac.shaded.packetevents.manager.InternalPacketListener;
import ac.grim.grimac.shaded.packetevents.manager.player.PlayerManager;
import ac.grim.grimac.shaded.packetevents.manager.protocol.ProtocolManager;
import ac.grim.grimac.shaded.packetevents.manager.server.ServerManager;
import ac.grim.grimac.shaded.packetevents.manager.server.ServerVersion;
import ac.grim.grimac.shaded.packetevents.netty.NettyManager;
import ac.grim.grimac.shaded.packetevents.protocol.ProtocolVersion;
import ac.grim.grimac.shaded.packetevents.protocol.player.ClientVersion;
import ac.grim.grimac.shaded.packetevents.protocol.player.User;
import io.netty.buffer.ByteBuf;

/**
 * PacketEvents, hosted by the relay: its "channels" are the relay's proxy-side Netty channels and its "players" are
 * {@link GrimSession}s. Packets reach it from {@link GrimTap}; nothing is injected into a server.
 */
final class RelayPacketEvents extends PacketEventsAPI<String> {
    // Grim relocates PacketEvents' implementation into "packetevents-impl", which Java source cannot name.
    private final NettyManager netty = newNettyManager();
    final ServerVersion version;
    private boolean loaded, initialized, terminated;

    RelayPacketEvents(ServerVersion version) {
        this.version = version;
    }

    private static NettyManager newNettyManager() {
        try {
            return (NettyManager) Class.forName("ac.grim.grimac.shaded.packetevents-impl.netty.NettyManagerImpl")
                    .getDeclaredConstructor().newInstance();
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("Grim's PacketEvents NettyManagerImpl is missing", e);
        }
    }

    private static GrimSession session(Object channel) {
        GrimSession session = GrimSession.of(channel);
        if (session == null) throw new IllegalStateException("No relay session for " + channel);
        return session;
    }

    private final ProtocolManager protocol = new ProtocolManager() {
        @Override public ProtocolVersion getPlatformVersion() { return ProtocolVersion.UNKNOWN; }

        @Override public ClientVersion getClientVersion(Object channel) {
            User user = getUser(channel);
            return user != null && user.getClientVersion() != null ? user.getClientVersion() : version.toClientVersion();
        }

        @Override public void sendPacket(Object channel, Object buffer) { session(channel).writeFromGrim((ByteBuf) buffer, true); }
        @Override public void writePacket(Object channel, Object buffer) { session(channel).writeFromGrim((ByteBuf) buffer, true); }
        @Override public void sendPacketSilently(Object channel, Object buffer) { session(channel).writeFromGrim((ByteBuf) buffer, false); }
        @Override public void writePacketSilently(Object channel, Object buffer) { session(channel).writeFromGrim((ByteBuf) buffer, false); }
        @Override public void receivePacket(Object channel, Object buffer) { session(channel).receiveFromGrim((ByteBuf) buffer, true); }
        @Override public void receivePacketSilently(Object channel, Object buffer) { session(channel).receiveFromGrim((ByteBuf) buffer, false); }
    };

    private final ChannelInjector injector = new ChannelInjector() {
        @Override public void inject() {} // GrimTap creates each user when the relay accepts a connection.
        @Override public void uninject() {}
        @Override public void updateUser(Object channel, User user) {}
        @Override public void setPlayer(Object channel, Object player) {}
        @Override public boolean isPlayerSet(Object channel) {
            GrimSession session = GrimSession.of(channel);
            return session != null && session.joined();
        }
        @Override public boolean isProxy() { return false; }
    };

    private final PlayerManager players = new PlayerManager() {
        @Override public int getPing(Object player) {
            GrimPlayer grim = GrimAPI.INSTANCE.getPlayerDataManager().getPlayer(((GrimSession) player).user);
            return grim == null ? 0 : grim.getTransactionPing();
        }
        @Override public ClientVersion getClientVersion(Object player) { return protocol.getClientVersion(getChannel(player)); }
        @Override public Object getChannel(Object player) { return ((GrimSession) player).channel; }
        @Override public User getUser(Object player) { return ((GrimSession) player).user; }
    };

    @Override public void load() {
        if (loaded) return;
        super.load(); // Registers the post-Via internal listener.
        // As Grim's Spigot build does: a second internal listener keeps the pre-Via connection states in step.
        getEventManager().registerListener(new InternalPacketListener(PacketListenerPriority.LOWEST, true));
        loaded = true;
    }
    @Override public void init() { load(); initialized = true; }
    @Override public void terminate() { super.terminate(); terminated = true; initialized = false; }
    @Override public boolean isLoaded() { return loaded; }
    @Override public boolean isInitialized() { return initialized; }
    @Override public boolean isTerminated() { return terminated; }
    @Override public String getPlugin() { return "grim-pumpkin"; }
    @Override public ServerManager getServerManager() { return () -> version; }
    @Override public ProtocolManager getProtocolManager() { return protocol; }
    @Override public PlayerManager getPlayerManager() { return players; }
    @Override public NettyManager getNettyManager() { return netty; }
    @Override public ChannelInjector getInjector() { return injector; }
}
