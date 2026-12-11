package io.github.jacksongrow0.grimpumpkin.relay;

import io.github.jacksongrow0.grimpumpkin.protocol.CompressionCodec;
import io.github.jacksongrow0.grimpumpkin.protocol.Direction;
import io.github.jacksongrow0.grimpumpkin.protocol.PacketIds;
import io.github.jacksongrow0.grimpumpkin.protocol.ProtocolState;
import io.github.jacksongrow0.grimpumpkin.protocol.Wire;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.EventLoop;
import io.netty.handler.codec.CorruptedFrameException;
import io.netty.util.AttributeKey;
import java.util.ArrayList;
import java.util.List;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * One connection through the relay: the proxy's side ({@code client}) and Pumpkin's side ({@code server}), both on one
 * event loop, so packets are seen and forwarded strictly in order and nothing here needs a lock.
 *
 * <p>The relay follows the protocol state from the packets it forwards and mirrors Pumpkin's compression on both
 * links. A {@link PacketTap} sees every packet and may rewrite or drop it, and may write packets of its own.
 */
public final class Session {
    private static final Logger LOG = Logger.getLogger(Session.class.getName());
    private static final AttributeKey<Session> KEY = AttributeKey.valueOf("grim-pumpkin:session");

    private final Channel client;
    private final CompressionCodec clientCompression;
    private final PacketTap tap;
    private final Outbox toClient;
    private Channel server;
    private CompressionCodec serverCompression;
    private Outbox toServer;

    // Serverbound and clientbound states differ briefly: the client switches when it sends an acknowledgement, the
    // server when it reads it. Packets the server sent before that still arrive in the old state.
    private ProtocolState serverbound = ProtocolState.HANDSHAKE;
    private ProtocolState clientbound = ProtocolState.HANDSHAKE;
    private int protocol = -1;
    private PacketIds ids;
    private boolean closing;
    private boolean closedNotified;
    // Work a tap asked to run once the packet it is looking at has been forwarded.
    private final List<Runnable> afterForward = new ArrayList<>();
    // Whatever the tap keeps per session (Grim's user).
    private volatile Object attachment;

    Session(Channel client, CompressionCodec clientCompression, PacketTap tap) {
        this.client = client;
        this.clientCompression = clientCompression;
        this.tap = tap;
        this.toClient = new Outbox(client, clientCompression);
        client.attr(KEY).set(this);
    }

    /** The session a proxy-side channel belongs to, or null. */
    public static Session of(Channel client) {
        return client.attr(KEY).get();
    }

    void connected(Channel server, CompressionCodec serverCompression) {
        this.server = server;
        this.serverCompression = serverCompression;
        this.toServer = new Outbox(server, serverCompression);
    }

    public Channel client() {
        return client;
    }

    public Channel server() {
        return server;
    }

    public EventLoop eventLoop() {
        return client.eventLoop();
    }

    /** The protocol version from the handshake, or -1 before it. */
    public int protocol() {
        return protocol;
    }

    public ProtocolState state(Direction direction) {
        return direction == Direction.SERVERBOUND ? serverbound : clientbound;
    }

    public Object attachment() {
        return attachment;
    }

    public void attachment(Object attachment) {
        this.attachment = attachment;
    }

    /** While a tap handles a packet: runs {@code task} right after that packet is forwarded (or dropped). */
    public void afterForward(Runnable task) {
        afterForward.add(task);
    }

    /**
     * Writes a packet (id first) to the proxy, past the tap, as if Pumpkin had sent it. Takes ownership of
     * {@code packet}. Call on the event loop.
     */
    public void sendToClient(ByteBuf packet, boolean flush) {
        write(toClient, packet, flush);
    }

    /** Writes a packet (id first) to Pumpkin, past the tap, as if the player had sent it. Takes ownership. */
    public void sendToServer(ByteBuf packet, boolean flush) {
        write(toServer, packet, flush);
    }

    private static void write(Outbox outbox, ByteBuf packet, boolean flush) {
        if (outbox == null) {
            packet.release();
            return;
        }
        outbox.write(packet);
        if (flush) outbox.flush();
    }

    /** A packet from the proxy, on its way to Pumpkin. Takes ownership of {@code packet}. */
    void fromClient(ByteBuf packet) {
        int id;
        ProtocolState state = serverbound;
        try {
            id = peekId(packet);
            observeServerbound(state, id, packet);
        } catch (RuntimeException e) {
            packet.release();
            throw e;
        }
        if (!tap.wants(this, Direction.SERVERBOUND, state, id)) {
            toServer.write(packet);
            return;
        }
        packet = own(packet);
        try {
            boolean forward = tap.packet(this, Direction.SERVERBOUND, state, id, packet);
            if (forward && packet.isReadable()) toServer.write(packet.retain());
            runAfterForward();
        } finally {
            packet.release();
        }
    }

    /** A packet from Pumpkin, on its way to the proxy. Takes ownership of {@code packet}. */
    void fromServer(ByteBuf packet) {
        int id;
        try {
            id = peekId(packet);
        } catch (RuntimeException e) {
            packet.release();
            throw e;
        }
        ProtocolState state = clientbound;
        if (state == ProtocolState.PLAY && !tap.wants(this, Direction.CLIENTBOUND, state, id)
                && (ids == null || id != ids.playStartConfiguration())) {
            toClient.write(packet);
            return;
        }
        packet = own(packet);
        try {
            if (state == ProtocolState.LOGIN && id == PacketIds.LOGIN_SET_COMPRESSION) {
                // Pumpkin compresses from its next packet on and expects the same of us; the proxy does once it has
                // read this one, which goes out uncompressed. It is never the tap's to drop.
                int threshold = Wire.readVarInt(packet.duplicate().skipBytes(1));
                tap.packet(this, Direction.CLIENTBOUND, state, id, packet.duplicate());
                serverCompression.threshold(threshold);
                toClient.write(packet.retain());
                clientCompression.threshold(threshold);
                runAfterForward();
                return;
            }
            if (state == ProtocolState.PLAY && ids != null && id == ids.playStartConfiguration()) {
                // The server stops sending play packets here and waits for the client's acknowledgement.
                clientbound = ProtocolState.CONFIGURATION;
            }
            boolean forward = tap.packet(this, Direction.CLIENTBOUND, state, id, packet);
            if (forward && packet.isReadable()) toClient.write(packet.retain());
            runAfterForward();
        } finally {
            packet.release();
        }
    }

    /** A packet in a buffer of its own, which a tap may rewrite (and grow); releases {@code packet}. */
    private static ByteBuf own(ByteBuf packet) {
        try {
            return packet.alloc().buffer(packet.readableBytes()).writeBytes(packet);
        } finally {
            packet.release();
        }
    }

    private void runAfterForward() {
        if (afterForward.isEmpty()) return;
        List<Runnable> tasks = List.copyOf(afterForward);
        afterForward.clear();
        for (Runnable task : tasks) {
            try {
                task.run();
            } catch (RuntimeException e) {
                LOG.log(Level.SEVERE, "A packet tap's follow-up task failed", e);
            }
        }
    }

    private void observeServerbound(ProtocolState state, int id, ByteBuf packet) {
        switch (state) {
            case HANDSHAKE -> {
                if (id != PacketIds.HANDSHAKE) throw new CorruptedFrameException("Expected a handshake, got " + id);
                ByteBuf in = packet.duplicate().skipBytes(1);
                protocol = Wire.readVarInt(in);
                Wire.readString(in, 255);
                in.readUnsignedShort();
                int next = Wire.readVarInt(in);
                ProtocolState to = switch (next) {
                    case 1 -> ProtocolState.STATUS;
                    case 2, 3 -> ProtocolState.LOGIN; // 3: a transfer, which logs in the same way.
                    default -> throw new CorruptedFrameException("Unknown next state " + next);
                };
                if (to == ProtocolState.LOGIN) {
                    ids = PacketIds.of(protocol);
                    if (ids == null) LOG.warning("Protocol " + protocol + " is unknown to PacketEvents or older than "
                            + "1.20.2: relaying it blind (state tracking stops at login)");
                }
                serverbound = clientbound = to;
            }
            case LOGIN -> {
                if (id == PacketIds.LOGIN_ACKNOWLEDGED && ids != null) serverbound = clientbound = ProtocolState.CONFIGURATION;
            }
            case CONFIGURATION -> {
                if (id == PacketIds.CONFIGURATION_FINISH_ACK) serverbound = clientbound = ProtocolState.PLAY;
            }
            case PLAY -> {
                if (ids != null && id == ids.playConfigurationAck()) serverbound = clientbound = ProtocolState.CONFIGURATION;
            }
            case STATUS -> {}
        }
    }

    private static int peekId(ByteBuf packet) {
        return Wire.readVarInt(packet.duplicate());
    }

    void flushServer() {
        if (toServer != null) toServer.flush();
    }

    void flushClient() {
        toClient.flush();
    }

    /** Closes both sides once what's queued has been written. Safe from any thread. */
    public void close() {
        if (!eventLoop().inEventLoop()) {
            eventLoop().execute(this::close);
            return;
        }
        if (!closing) {
            closing = true;
            toClient.drain();
            flushAndClose(client);
            if (server != null) {
                toServer.drain();
                flushAndClose(server);
            }
        }
        notifyClosedWhenDone();
    }

    // The tap hears about the close once both channels are down, exactly once.
    private void notifyClosedWhenDone() {
        if (closedNotified) return;
        boolean clientDown = !client.isOpen();
        boolean serverDown = server == null || !server.isOpen();
        if (!clientDown || !serverDown) return;
        closedNotified = true;
        try {
            tap.closed(this);
        } catch (RuntimeException e) {
            LOG.log(Level.SEVERE, "A packet tap failed on close", e);
        }
    }

    void channelClosed() {
        close();
    }

    void failed(String side, Throwable cause) {
        if (!closing) LOG.log(Level.FINE, side + " side failed; closing " + client.remoteAddress(), cause);
        close();
    }

    private static void flushAndClose(Channel channel) {
        if (!channel.isActive()) return;
        // An empty write from the head of the pipeline (past the codecs, which would frame it) completes once
        // everything queued before it is on the wire.
        channel.pipeline().firstContext().writeAndFlush(Unpooled.EMPTY_BUFFER).addListener(ChannelFutureListener.CLOSE);
    }
}
