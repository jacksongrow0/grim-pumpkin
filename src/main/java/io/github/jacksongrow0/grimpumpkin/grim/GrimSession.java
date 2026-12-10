package io.github.jacksongrow0.grimpumpkin.grim;

import ac.grim.grimac.shaded.kyori.adventure.text.Component;
import ac.grim.grimac.shaded.packetevents.PacketEvents;
import ac.grim.grimac.shaded.packetevents.event.PacketSendEvent;
import ac.grim.grimac.shaded.packetevents.event.UserConnectEvent;
import ac.grim.grimac.shaded.packetevents.event.UserLoginEvent;
import ac.grim.grimac.shaded.packetevents.protocol.ConnectionState;
import ac.grim.grimac.shaded.packetevents.protocol.player.User;
import ac.grim.grimac.shaded.packetevents.protocol.player.UserProfile;
import ac.grim.grimac.shaded.packetevents.util.PacketEventsImplHelper;
import ac.grim.grimac.shaded.packetevents.wrapper.configuration.server.WrapperConfigServerDisconnect;
import ac.grim.grimac.shaded.packetevents.wrapper.login.server.WrapperLoginServerDisconnect;
import ac.grim.grimac.shaded.packetevents.wrapper.play.server.WrapperPlayServerDisconnect;
import io.github.jacksongrow0.grimpumpkin.relay.Session;
import io.netty.buffer.ByteBuf;
import io.netty.channel.Channel;
import java.util.UUID;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Grim's view of one relay session: its PacketEvents {@link User}, keyed by the proxy-side channel (a real Netty
 * channel, so PacketEvents' own channel helpers work on it), and the player object Grim's platform layer wraps.
 *
 * <p>Everything here runs on the session's event loop, as on a Bukkit server's Netty thread.
 */
final class GrimSession {
    private static final Logger LOG = Logger.getLogger(GrimSession.class.getName());

    final Session session;
    final Channel channel;
    final User user;
    // Set once the player finished configuration the first time (a Bukkit join): the native player from then on.
    private volatile boolean joined;

    GrimSession(Session session) {
        this.session = session;
        this.channel = session.client();
        this.user = new User(channel, ConnectionState.HANDSHAKING, null, new UserProfile(null, null));
    }

    static GrimSession of(Object channel) {
        Session session = channel instanceof Channel netty ? Session.of(netty) : null;
        return session != null && session.attachment() instanceof GrimSession grim ? grim : null;
    }

    UUID uuid() {
        return user.getUUID();
    }

    String name() {
        return user.getProfile().getName();
    }

    boolean joined() {
        return joined;
    }

    boolean online() {
        return channel.isActive();
    }

    /** What PacketEvents hands listeners as the player: this session once it has joined, as Bukkit's Player. */
    Object player() {
        return joined ? this : null;
    }

    void opened() {
        PacketEvents.getAPI().getProtocolManager().setUser(channel, user);
        UserConnectEvent event = new UserConnectEvent(user);
        PacketEvents.getAPI().getEventManager().callEvent(event);
        if (event.isCancelled()) session.close();
    }

    /** The player is in the world: PacketEvents' Bukkit join hook. Grim starts checking from here. */
    void join() {
        if (joined) return;
        joined = true;
        PacketEvents.getAPI().getEventManager().callEvent(new UserLoginEvent(user, this));
    }

    void closed() {
        PacketEventsImplHelper.handleDisconnection(channel, user.getUUID());
    }

    // ---- Packets through Grim ---------------------------------------------------------------------------------
    // Grim's PacketEvents splits listeners into "pre-Via" (client protocol) and "post-Via" (server protocol) passes;
    // the helper's flag picks the post-Via pass when true. With no ViaVersion between the relay and Pumpkin both
    // passes see the same bytes, in the order PacketEvents' own Netty injector uses. A cancel in the first pass
    // empties the buffer, and the helper then skips the second.

    /** Inbound: client side (pre-Via) first, then server side (post-Via). Leaves {@code packet} empty if cancelled. */
    void received(ByteBuf packet) throws Exception {
        PacketEventsImplHelper.handleServerBoundPacket(channel, user, player(), packet, false);
        PacketEventsImplHelper.handleServerBoundPacket(channel, user, player(), packet, true);
    }

    /** Outbound: server side first, then client side. Leaves {@code packet} empty if cancelled. */
    void sending(ByteBuf packet) throws Exception {
        PacketSendEvent post = PacketEventsImplHelper.handleClientBoundPacket(channel, user, player(), packet, true);
        PacketSendEvent pre = PacketEventsImplHelper.handleClientBoundPacket(channel, user, player(), packet, false);
        afterSend(post);
        afterSend(pre);
    }

    private void afterSend(PacketSendEvent event) {
        if (event != null && event.hasTasksAfterSend()) {
            for (Runnable task : event.getTasksAfterSend()) session.afterForward(task);
        }
    }

    // ---- Packets from Grim ------------------------------------------------------------------------------------

    /** A packet Grim writes to the player (transactions, setbacks, messages). Takes ownership of {@code buffer}. */
    void writeFromGrim(ByteBuf buffer, boolean withEvents) {
        if (!session.eventLoop().inEventLoop()) {
            session.eventLoop().execute(() -> writeFromGrim(buffer, withEvents));
            return;
        }
        try {
            if (withEvents) {
                PacketSendEvent post = PacketEventsImplHelper.handleClientBoundPacket(channel, user, player(), buffer, true);
                PacketSendEvent pre = PacketEventsImplHelper.handleClientBoundPacket(channel, user, player(), buffer, false);
                if (!buffer.isReadable()) {
                    buffer.release();
                    return;
                }
                session.sendToClient(buffer, true);
                runAfterSend(post);
                runAfterSend(pre);
            } else {
                session.sendToClient(buffer, true);
            }
        } catch (Exception e) {
            LOG.log(Level.SEVERE, "Could not send a Grim packet to " + name(), e);
            if (buffer.refCnt() > 0) buffer.release();
        }
    }

    private static void runAfterSend(PacketSendEvent event) {
        if (event != null && event.hasTasksAfterSend()) event.getTasksAfterSend().forEach(Runnable::run);
    }

    /** A packet Grim injects as if the player had sent it. Takes ownership of {@code buffer}. */
    void receiveFromGrim(ByteBuf buffer, boolean withEvents) {
        if (!session.eventLoop().inEventLoop()) {
            session.eventLoop().execute(() -> receiveFromGrim(buffer, withEvents));
            return;
        }
        try {
            if (withEvents) {
                received(buffer);
                if (!buffer.isReadable()) {
                    buffer.release();
                    return;
                }
            }
            session.sendToServer(buffer, true);
        } catch (Exception e) {
            LOG.log(Level.SEVERE, "Could not inject a Grim packet for " + name(), e);
            if (buffer.refCnt() > 0) buffer.release();
        }
    }

    /** Disconnects the player with {@code reason}, in whatever state the connection is in. */
    void kick(Component reason) {
        if (!session.eventLoop().inEventLoop()) {
            session.eventLoop().execute(() -> kick(reason));
            return;
        }
        switch (user.getEncoderState()) {
            case PLAY -> user.sendPacket(new WrapperPlayServerDisconnect(reason));
            case CONFIGURATION -> user.sendPacket(new WrapperConfigServerDisconnect(reason));
            case LOGIN -> user.sendPacket(new WrapperLoginServerDisconnect(reason));
            default -> {}
        }
        session.close();
    }
}
