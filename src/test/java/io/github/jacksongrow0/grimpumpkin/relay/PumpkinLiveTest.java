package io.github.jacksongrow0.grimpumpkin.relay;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.github.jacksongrow0.grimpumpkin.testing.TestPlayer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Players join a real Pumpkin server through the relay, as they would from Velocity. Runs only when PUMPKIN_BIN
 * names a Pumpkin binary (the release this project targets: 0.2.2+26.3-26.60, protocol 777).
 */
class PumpkinLiveTest {
    private static final int PROTOCOL = 777;
    private static final String SECRET = "grim-pumpkin-test-secret";

    @TempDir
    Path dir;

    @ParameterizedTest(name = "Pumpkin compression {0}")
    @ValueSource(booleans = {true, false})
    void playersJoinAndPlayThroughTheRelay(boolean compression) throws Exception {
        String bin = System.getenv("PUMPKIN_BIN");
        assumeTrue(bin != null && !bin.isBlank(), "PUMPKIN_BIN is not set");

        int pumpkinPort = freePort();
        Files.writeString(dir.resolve("pumpkin.toml"), config(pumpkinPort, compression));
        Path log = dir.resolve("pumpkin.out");
        Process pumpkin = new ProcessBuilder(Path.of(bin).toAbsolutePath().toString())
                .directory(dir.toFile())
                .redirectErrorStream(true)
                .redirectOutput(log.toFile())
                .start();
        try (Relay relay = Relay.start(new InetSocketAddress("127.0.0.1", 0),
                new InetSocketAddress("127.0.0.1", pumpkinPort), PacketTap.NONE, 2)) {
            waitFor(log, "Server is now running", 60);

            List<TestPlayer> players = new ArrayList<>();
            for (int i = 0; i < 3; i++) players.add(new TestPlayer("127.0.0.1", relay.port(), PROTOCOL, "relay_" + i, SECRET));
            var threads = players.stream().map(p -> Thread.ofVirtual().start(() -> {
                try {
                    p.play(8_000);
                } catch (IOException e) {
                    p.disconnect = e.toString();
                }
            })).toList();
            for (Thread t : threads) t.join();

            String out = Files.readString(log);
            for (TestPlayer p : players) {
                assertNull(p.disconnect, p.name + " was disconnected. Pumpkin's log:\n" + out);
                assertTrue(p.joined, p.name + " never got Join Game");
                assertTrue(p.teleports.get() >= 1, p.name + " was never placed");
                assertTrue(p.chunks.get() >= 25, p.name + " got " + p.chunks.get() + " chunks");
                p.close();
            }
            assertEquals(-1, out.indexOf("ERROR"), "Pumpkin logged an error:\n" + out);
            for (TestPlayer p : players) assertTrue(out.contains(p.name), "Pumpkin never saw " + p.name + ":\n" + out);
        } finally {
            pumpkin.destroy();
            if (!pumpkin.waitFor(10, TimeUnit.SECONDS)) pumpkin.destroyForcibly();
        }
    }

    private static String config(int port, boolean compression) {
        return """
                [networking.java]
                enabled = true
                address = "127.0.0.1:%d"
                online_mode = false
                encryption = false

                [networking.java.compression]
                enabled = %s

                [networking.bedrock]
                enabled = false

                [networking.lan_broadcast]
                enabled = false

                [networking.proxy]
                enabled = true

                [networking.proxy.velocity]
                enabled = true
                secret = "%s"

                [commands]
                use_tty = false

                [logging]
                color = false

                [update_checker]
                enabled = false

                [telemetry]
                enabled = false
                """.formatted(port, compression, SECRET);
    }

    private static int freePort() throws IOException {
        try (ServerSocket s = new ServerSocket(0)) {
            return s.getLocalPort();
        }
    }

    private static void waitFor(Path log, String line, int seconds) throws Exception {
        long end = System.currentTimeMillis() + seconds * 1000L;
        while (System.currentTimeMillis() < end) {
            if (Files.exists(log) && Files.readString(log).contains(line)) return;
            Thread.sleep(200);
        }
        throw new AssertionError("Pumpkin didn't log \"" + line + "\" in " + seconds + "s:\n"
                + (Files.exists(log) ? Files.readString(log) : "(no output)"));
    }
}
