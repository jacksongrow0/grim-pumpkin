package io.github.jacksongrow0.grimpumpkin;

import io.github.jacksongrow0.grimpumpkin.grim.GrimPumpkin;
import io.github.jacksongrow0.grimpumpkin.relay.PacketTap;
import io.github.jacksongrow0.grimpumpkin.relay.Relay;
import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.util.logging.Logger;

/**
 * Runs the relay with Grim: {@code grim-pumpkin --bind 0.0.0.0:25565 --backend 127.0.0.1:25566}. Point the proxy's
 * server entry at the bind address and Pumpkin's Java listener at the backend address. Grim keeps its files in
 * {@code --grim-folder} (default {@code ./grim}); {@code --pumpkin-folder} is Pumpkin's working folder, whose operators
 * get Grim's staff permissions; {@code --extensions} is a folder of extension jars
 * ({@link io.github.jacksongrow0.grimpumpkin.api.RelayExtension}); {@code --no-grim} relays without Grim.
 */
public final class Main {
    private static final Logger LOG = Logger.getLogger(Main.class.getName());

    /** The protocol Pumpkin 0.2.2 speaks: Minecraft 26.3. */
    static final int PUMPKIN_PROTOCOL = 777;

    private Main() {}

    public static void main(String[] args) throws Exception {
        String bind = null;
        String backend = null;
        String grimFolder = "grim";
        String pumpkinFolder = null;
        String extensions = null;
        boolean grim = true;
        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--bind" -> bind = value(args, ++i);
                case "--backend" -> backend = value(args, ++i);
                case "--grim-folder" -> grimFolder = value(args, ++i);
                case "--pumpkin-folder" -> pumpkinFolder = value(args, ++i);
                case "--extensions" -> extensions = value(args, ++i);
                case "--no-grim" -> grim = false;
                case "--help", "-h" -> {
                    usage();
                    return;
                }
                default -> {
                    usage();
                    System.exit(2);
                }
            }
        }
        if (bind == null || backend == null) {
            usage();
            System.exit(2);
        }
        if (!grim && extensions != null) {
            System.err.println("--extensions needs Grim: drop --no-grim");
            System.exit(2);
        }
        PacketTap tap = PacketTap.NONE;
        if (grim) {
            GrimPumpkin installed = GrimPumpkin.install(Path.of(grimFolder), PUMPKIN_PROTOCOL,
                    pumpkinFolder == null ? null : Path.of(pumpkinFolder));
            if (extensions != null) installed.loadExtensions(Path.of(extensions));
            tap = installed.tap();
        }
        Relay relay = Relay.start(address(bind), address(backend), tap, 0);
        LOG.info("Relaying " + bind + " -> " + backend + (grim ? " with Grim" : " without Grim"));
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            relay.close();
            GrimPumpkin.stop();
        }, "grim-pumpkin-shutdown"));
        Thread.currentThread().join();
    }

    private static String value(String[] args, int i) {
        if (i >= args.length) {
            usage();
            System.exit(2);
        }
        return args[i];
    }

    /** host:port; a bare port means all interfaces. */
    static InetSocketAddress address(String text) {
        int colon = text.lastIndexOf(':');
        if (colon < 0) return new InetSocketAddress(Integer.parseInt(text));
        String host = text.substring(0, colon);
        if (host.startsWith("[") && host.endsWith("]")) host = host.substring(1, host.length() - 1);
        return new InetSocketAddress(host, Integer.parseInt(text.substring(colon + 1)));
    }

    private static void usage() {
        System.err.println("Usage: grim-pumpkin --bind <host:port> --backend <host:port> [--grim-folder <dir>] [--pumpkin-folder <dir>] [--extensions <dir>] [--no-grim]");
    }
}
