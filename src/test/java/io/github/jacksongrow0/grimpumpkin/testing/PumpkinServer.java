package io.github.jacksongrow0.grimpumpkin.testing;

import java.io.IOException;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;

/**
 * A real Pumpkin server for live tests: the binary PUMPKIN_BIN names (the release this project targets:
 * 0.3.0+26.4-26.70, protocol 778), on localhost behind Velocity-style forwarding.
 */
public final class PumpkinServer implements AutoCloseable {
    public static final int PROTOCOL = 778;
    public static final String SECRET = "grim-pumpkin-test-secret";

    public final int port;
    private final Path log;
    /** Pumpkin itself (its CPU, for benchmarks). */
    public final Process process;

    /** The binary from PUMPKIN_BIN, or null when it isn't set (live tests are then skipped). */
    public static String binary() {
        String bin = System.getenv("PUMPKIN_BIN");
        return bin == null || bin.isBlank() ? null : bin;
    }

    public PumpkinServer(Path dir, boolean compression) throws Exception {
        this.port = freePort();
        Files.writeString(dir.resolve("pumpkin.toml"), config(port, compression));
        this.log = dir.resolve("pumpkin.out");
        this.process = new ProcessBuilder(Path.of(binary()).toAbsolutePath().toString())
                .directory(dir.toFile())
                .redirectErrorStream(true)
                .redirectOutput(log.toFile())
                .start();
        waitFor("Server is now running", 60);
    }

    public String log() throws IOException {
        return Files.exists(log) ? Files.readString(log) : "";
    }

    private void waitFor(String line, int seconds) throws Exception {
        long end = System.currentTimeMillis() + seconds * 1000L;
        while (System.currentTimeMillis() < end) {
            if (log().contains(line)) return;
            if (!process.isAlive()) break;
            Thread.sleep(200);
        }
        close();
        throw new AssertionError("Pumpkin didn't log \"" + line + "\" in " + seconds + "s:\n" + log());
    }

    private static String config(int port, boolean compression) {
        // allow_flight: Grim judges flying; Pumpkin would kick the bots that do.
        return """
                allow_flight = true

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

    @Override
    public void close() throws InterruptedException {
        process.destroy();
        if (!process.waitFor(10, TimeUnit.SECONDS)) process.destroyForcibly();
    }
}
