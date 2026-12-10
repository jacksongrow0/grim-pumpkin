package io.github.jacksongrow0.grimpumpkin.relay;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.github.jacksongrow0.grimpumpkin.testing.PumpkinServer;
import io.github.jacksongrow0.grimpumpkin.testing.TestPlayer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Players join a real Pumpkin server through the bare relay (no Grim), as they would from Velocity. */
public class PumpkinLiveTest {
    @TempDir
    Path dir;

    @ParameterizedTest(name = "Pumpkin compression {0}")
    @ValueSource(booleans = {true, false})
    void playersJoinAndPlayThroughTheRelay(boolean compression) throws Exception {
        assumeTrue(PumpkinServer.binary() != null, "PUMPKIN_BIN is not set");
        try (PumpkinServer pumpkin = new PumpkinServer(dir, compression);
                Relay relay = Relay.start(new InetSocketAddress("127.0.0.1", 0),
                        new InetSocketAddress("127.0.0.1", pumpkin.port), PacketTap.NONE, 2)) {
            List<TestPlayer> players = play(relay.port(), "relay_", 3, 8_000);
            String out = pumpkin.log();
            for (TestPlayer p : players) {
                assertNull(p.disconnect, p.name + " was disconnected. Pumpkin's log:\n" + out);
                assertTrue(p.joined, p.name + " never got Join Game");
                assertTrue(p.teleports.get() >= 1, p.name + " was never placed");
                assertTrue(p.chunks.get() >= 25, p.name + " got " + p.chunks.get() + " chunks");
                assertTrue(out.contains(p.name), "Pumpkin never saw " + p.name + ":\n" + out);
                p.close();
            }
            assertEquals(-1, out.indexOf("ERROR"), "Pumpkin logged an error:\n" + out);
        }
    }

    /** {@code count} players join through the relay on {@code port} and play for {@code millis}, side by side. */
    public static List<TestPlayer> play(int port, String prefix, int count, long millis) throws Exception {
        List<TestPlayer> players = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            players.add(new TestPlayer("127.0.0.1", port, PumpkinServer.PROTOCOL, prefix + i, PumpkinServer.SECRET));
        }
        var threads = players.stream().map(p -> Thread.ofVirtual().start(() -> {
            try {
                p.play(millis);
            } catch (IOException e) {
                p.disconnect = e.toString();
            }
        })).toList();
        for (Thread t : threads) t.join();
        return players;
    }
}
