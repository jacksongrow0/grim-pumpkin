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
import io.netty.handler.codec.CorruptedFrameException;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * One connection through the relay: the proxy's side ({@code client}) and Pumpkin's side ({@code server}), both on one
 * event loop, so packets are seen and forwarded strictly in order and nothing here needs a lock.
 *
 * <p>The relay follows the protocol state from the packets it forwards and mirrors Pumpkin's compression on both
 * links. It never changes a packet; a {@link PacketTap} may drop one.
 */
public final class Session {
    private static final Logger LOG = Logger.getLogger(Session.class.getName());

    private final Channel client;
    private final CompressionCodec clientCompression;
    private final PacketTap tap;
    private Channel server;
    private CompressionCodec serverCompression;

    // Serverbound and clientbound states differ briefly: the client switches when it sends an acknowledgement, the
    // server when it reads it. Packets the server sent before that still arrive in the old state.
    private ProtocolState serverbound = ProtocolState.HANDSHAKE;
    private ProtocolState clientbound = ProtocolState.HANDSHAKE;
    private int protocol = -1;
    private PacketIds ids;
    private boolean closing;

    Session(Channel client, CompressionCodec clientCompression, PacketTap tap) {
        this.client = client;
        this.clientCompression = clientCompression;
        this.tap = tap;
    }

    void connected(Channel server, CompressionCodec serverCompression) {
        this.server = server;
        this.serverCompression = serverCompression;
    }

    public Channel client() {
        return client;
    }

    public Channel server() {
        return server;
    }

    /** The protocol version from the handshake, or -1 before it. */
    public int protocol() {
        return protocol;
    }

    public ProtocolState state(Direction direction) {
        return direction == Direction.SERVERBOUND ? serverbound : clientbound;
    }

    /** A packet from the proxy, on its way to Pumpkin. Takes ownership of {@code packet}. */
    void fromClient(ByteBuf packet) {
        try {
            int id = peekId(packet);
            ProtocolState state = serverbound;
            boolean forward = tap.packet(this, Direction.SERVERBOUND, state, id, packet);
            observeServerbound(state, id, packet);
            if (forward && server.isActive()) server.write(packet.retain(), server.voidPromise());
        } finally {
            packet.release();
        }
    }

    /** A packet from Pumpkin, on its way to the proxy. Takes ownership of {@code packet}. */
    void fromServer(ByteBuf packet) {
        try {
            int id = peekId(packet);
            ProtocolState state = clientbound;
            boolean forward = tap.packet(this, Direction.CLIENTBOUND, state, id, packet);
            if (state == ProtocolState.LOGIN && id == PacketIds.LOGIN_SET_COMPRESSION) {
                // Pumpkin compresses from its next packet on and expects the same of us; the proxy does once it has
                // read this one, which goes out uncompressed.
                int threshold = Wire.readVarInt(packet.duplicate().skipBytes(1));
                serverCompression.threshold(threshold);
                if (client.isActive()) client.write(packet.retain(), client.voidPromise());
                clientCompression.threshold(threshold);
                return;
            }
            if (state == ProtocolState.PLAY && ids != null && id == ids.playStartConfiguration()) {
                // The server stops sending play packets here and waits for the client's acknowledgement.
                clientbound = ProtocolState.CONFIGURATION;
            }
            if (forward && client.isActive()) client.write(packet.retain(), client.voidPromise());
        } finally {
            packet.release();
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
        if (server != null) server.flush();
    }

    void flushClient() {
        client.flush();
    }

    /** Closes both sides once what's queued has been written. */
    void close() {
        if (closing) return;
        closing = true;
        flushAndClose(client);
        if (server != null) flushAndClose(server);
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
