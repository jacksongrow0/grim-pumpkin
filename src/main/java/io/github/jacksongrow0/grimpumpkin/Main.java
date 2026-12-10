package io.github.jacksongrow0.grimpumpkin;

import io.github.jacksongrow0.grimpumpkin.relay.PacketTap;
import io.github.jacksongrow0.grimpumpkin.relay.Relay;
import java.net.InetSocketAddress;
import java.util.logging.Logger;

/**
 * Runs the relay on its own: {@code grim-pumpkin --bind 0.0.0.0:25565 --backend 127.0.0.1:25566}. Point the proxy's
 * server entry at the bind address and Pumpkin's Java listener at the backend address.
 */
public final class Main {
    private static final Logger LOG = Logger.getLogger(Main.class.getName());

    private Main() {}

    public static void main(String[] args) throws Exception {
        String bind = null;
        String backend = null;
        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--bind" -> bind = value(args, ++i);
                case "--backend" -> backend = value(args, ++i);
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
        Relay relay = Relay.start(address(bind), address(backend), PacketTap.NONE, 0);
        LOG.info("Relaying " + bind + " -> " + backend);
        Runtime.getRuntime().addShutdownHook(new Thread(relay::close, "grim-pumpkin-shutdown"));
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
        System.err.println("Usage: grim-pumpkin --bind <host:port> --backend <host:port>");
    }
}
