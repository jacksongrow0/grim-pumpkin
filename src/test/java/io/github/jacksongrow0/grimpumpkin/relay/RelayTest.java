package io.github.jacksongrow0.grimpumpkin.relay;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.jacksongrow0.grimpumpkin.protocol.Direction;
import io.github.jacksongrow0.grimpumpkin.protocol.PacketIds;
import io.github.jacksongrow0.grimpumpkin.protocol.ProtocolState;
import io.github.jacksongrow0.grimpumpkin.protocol.Wire;
import io.github.jacksongrow0.grimpumpkin.testing.Conn;
import io.netty.buffer.ByteBuf;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** The relay against a scripted server: bytes arrive unchanged both ways, through every state and compression. */
class RelayTest {
    private static final int PROTOCOL = 777; // 26.3
    private static final PacketIds IDS = PacketIds.of(PROTOCOL);
    /** A serverbound play id the test's tap drops. */
    private static final int DROPPED = 0x30;

    record Seen(Direction direction, ProtocolState state, int id) {}

    @ParameterizedTest(name = "compression threshold {0}")
    @ValueSource(ints = {-1, 0, 64, 256})
    void relaysEveryStateUnchanged(int threshold) throws Exception {
        List<Seen> seen = new CopyOnWriteArrayList<>();
        PacketTap tap = (session, direction, state, id, packet) -> {
            seen.add(new Seen(direction, state, id));
            return !(direction == Direction.SERVERBOUND && state == ProtocolState.PLAY && id == DROPPED);
        };
        byte[] bigConfig = Conn.bytes(10_000, 1);
        byte[] chunk = Conn.bytes(300_000, 2);
        byte[] bigMove = Conn.bytes(5_000, 3);

        try (ServerSocket pumpkin = new ServerSocket(0);
                Relay relay = Relay.start(new InetSocketAddress("127.0.0.1", 0), pumpkin.getLocalSocketAddress(), tap, 1)) {
            CompletableFuture<Void> server = CompletableFuture.runAsync(() -> {
                try (Conn s = new Conn(pumpkin.accept())) {
                    assertEquals(PacketIds.HANDSHAKE, s.read().id());
                    assertEquals(0x00, s.read().id()); // Login Start
                    if (threshold >= 0) {
                        ByteBuf body = Conn.buf();
                        Wire.writeVarInt(body, threshold);
                        s.send(PacketIds.LOGIN_SET_COMPRESSION, body);
                        s.threshold(threshold);
                    }
                    ByteBuf success = Conn.buf();
                    Wire.writeUuid(success, UUID.randomUUID());
                    Wire.writeString(success, "Steve");
                    Wire.writeVarInt(success, 0);
                    s.send(0x02, success);
                    assertEquals(PacketIds.LOGIN_ACKNOWLEDGED, s.read().id());

                    s.send(0x01, wrap(bigConfig)); // Configuration: plugin message
                    s.send(0x03); // Finish Configuration
                    assertEquals(PacketIds.CONFIGURATION_FINISH_ACK, s.read().id());

                    s.send(0x27, wrap(chunk)); // Play: something chunk-sized
                    Conn.Packet move = s.read();
                    assertEquals(0x1D, move.id());
                    assertArrayEquals(bigMove, move.bytes());
                    assertEquals(0x1E, s.read().id(), "the dropped packet must not arrive");
                    s.send(IDS.playStartConfiguration());
                    assertEquals(IDS.playConfigurationAck(), s.read().id());
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            });

            try (Conn c = new Conn(new Socket("127.0.0.1", relay.port()))) {
                ByteBuf handshake = Conn.buf();
                Wire.writeVarInt(handshake, PROTOCOL);
                Wire.writeString(handshake, "localhost");
                handshake.writeShort(25565);
                Wire.writeVarInt(handshake, 2);
                c.send(PacketIds.HANDSHAKE, handshake);
                ByteBuf start = Conn.buf();
                Wire.writeString(start, "Steve");
                Wire.writeUuid(start, UUID.randomUUID());
                c.send(0x00, start);

                Conn.Packet first = c.read();
                if (threshold >= 0) {
                    assertEquals(PacketIds.LOGIN_SET_COMPRESSION, first.id());
                    assertEquals(threshold, Wire.readVarInt(first.body()));
                    c.threshold(threshold);
                    first = c.read();
                }
                assertEquals(0x02, first.id());
                c.send(PacketIds.LOGIN_ACKNOWLEDGED);

                Conn.Packet config = c.read();
                assertEquals(0x01, config.id());
                assertArrayEquals(bigConfig, config.bytes());
                assertEquals(0x03, c.read().id());
                c.send(PacketIds.CONFIGURATION_FINISH_ACK);

                Conn.Packet play = c.read();
                assertEquals(0x27, play.id());
                assertArrayEquals(chunk, play.bytes());
                c.send(0x1D, wrap(bigMove));
                c.send(DROPPED, wrap(new byte[] {1, 2, 3}));
                c.send(0x1E);
                assertEquals(IDS.playStartConfiguration(), c.read().id());
                c.send(IDS.playConfigurationAck());

                server.get(15, TimeUnit.SECONDS);
                assertTrue(c.closedWithin(5_000), "closing Pumpkin's side closes the proxy's");
            }
        }

        List<Seen> serverbound = seen.stream().filter(s -> s.direction() == Direction.SERVERBOUND).toList();
        assertEquals(List.of(
                new Seen(Direction.SERVERBOUND, ProtocolState.HANDSHAKE, 0x00),
                new Seen(Direction.SERVERBOUND, ProtocolState.LOGIN, 0x00),
                new Seen(Direction.SERVERBOUND, ProtocolState.LOGIN, PacketIds.LOGIN_ACKNOWLEDGED),
                new Seen(Direction.SERVERBOUND, ProtocolState.CONFIGURATION, PacketIds.CONFIGURATION_FINISH_ACK),
                new Seen(Direction.SERVERBOUND, ProtocolState.PLAY, 0x1D),
                new Seen(Direction.SERVERBOUND, ProtocolState.PLAY, DROPPED),
                new Seen(Direction.SERVERBOUND, ProtocolState.PLAY, 0x1E),
                new Seen(Direction.SERVERBOUND, ProtocolState.PLAY, IDS.playConfigurationAck())), serverbound);
        assertTrue(seen.contains(new Seen(Direction.CLIENTBOUND, ProtocolState.CONFIGURATION, 0x01)));
        assertTrue(seen.contains(new Seen(Direction.CLIENTBOUND, ProtocolState.PLAY, 0x27)));
    }

    @Test
    void closesTheProxySideWhenPumpkinIsDown() throws Exception {
        int unused;
        try (ServerSocket s = new ServerSocket(0)) {
            unused = s.getLocalPort();
        }
        try (Relay relay = Relay.start(new InetSocketAddress("127.0.0.1", 0), new InetSocketAddress("127.0.0.1", unused), PacketTap.NONE, 1);
                Conn c = new Conn(new Socket("127.0.0.1", relay.port()))) {
            assertTrue(c.closedWithin(5_000));
        }
    }

    private static ByteBuf wrap(byte[] bytes) {
        return io.netty.buffer.Unpooled.wrappedBuffer(bytes);
    }
}
