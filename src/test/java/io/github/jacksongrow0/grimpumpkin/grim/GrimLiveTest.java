package io.github.jacksongrow0.grimpumpkin.grim;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import ac.grim.grimac.GrimAPI;
import ac.grim.grimac.api.event.events.FlagEvent;
import ac.grim.grimac.api.event.events.GrimTransactionReceivedEvent;
import ac.grim.grimac.player.GrimPlayer;
import io.github.jacksongrow0.grimpumpkin.relay.PumpkinLiveTest;
import io.github.jacksongrow0.grimpumpkin.relay.Relay;
import io.github.jacksongrow0.grimpumpkin.testing.PumpkinServer;
import io.github.jacksongrow0.grimpumpkin.testing.TestPlayer;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Grim attached: players join a real Pumpkin through the relay while Grim watches every packet. Grim must learn each
 * player (entity id, version), round-trip its transactions through them, and cost them nothing visible: no kick, no
 * error on Pumpkin's side (Grim's own ping replies never reach it).
 */
class GrimLiveTest {
    @TempDir
    static Path grimFolder;

    private static GrimPumpkin grim;
    private static final List<String> flags = new CopyOnWriteArrayList<>();
    private static final Map<String, AtomicInteger> transactions = new ConcurrentHashMap<>();

    @BeforeAll
    static void installGrim() {
        if (PumpkinServer.binary() == null) return;
        grim = GrimPumpkin.install(grimFolder, PumpkinServer.PROTOCOL, (player, permission) -> false);
        var bus = GrimAPI.INSTANCE.getEventBus();
        var plugin = GrimAPI.INSTANCE.getGrimPlugin();
        bus.subscribe(plugin, FlagEvent.class, e -> flags.add(
                e.getUser().getName() + ": " + e.getCheck().getCheckName() + " " + e.getVerbose()));
        bus.get(GrimTransactionReceivedEvent.class).onTransactionReceived(plugin, (user, id, cancelled, nanos) ->
                transactions.computeIfAbsent(user.getName(), k -> new AtomicInteger()).incrementAndGet());
    }

    @AfterAll
    static void stopGrim() {
        GrimPumpkin.stop();
    }

    @Test
    void grimCatchesAnImpossibleRotation(@TempDir Path pumpkinDir) throws Exception {
        assumeTrue(PumpkinServer.binary() != null, "PUMPKIN_BIN is not set");
        try (PumpkinServer pumpkin = new PumpkinServer(pumpkinDir, true);
                Relay relay = Relay.start(new InetSocketAddress("127.0.0.1", 0),
                        new InetSocketAddress("127.0.0.1", pumpkin.port), grim.tap(), 2);
                TestPlayer cheater = new TestPlayer("127.0.0.1", relay.port(), PumpkinServer.PROTOCOL, "cheat_pitch", PumpkinServer.SECRET)) {
            Thread playing = Thread.ofVirtual().start(() -> {
                try {
                    cheater.play(6_000);
                } catch (java.io.IOException e) {
                    cheater.disconnect = e.toString();
                }
            });
            long until = System.currentTimeMillis() + 5_000;
            while (cheater.teleports.get() == 0 && System.currentTimeMillis() < until) Thread.sleep(50);
            Thread.sleep(1_000); // Settled in: Grim has seen the join and the first teleport's confirmation.
            cheater.look(0, 120); // Past straight down: impossible for a vanilla client.
            playing.join();

            List<String> caught = flags.stream().filter(f -> f.startsWith("cheat_pitch: BadPacketsD")).toList();
            assertTrue(!caught.isEmpty(), "Grim didn't flag a pitch of 120. Flags: " + flags);
            System.out.println("Caught: " + caught);
            // Grim cancels the packet, so Pumpkin never sees the impossible rotation.
            assertEquals(-1, pumpkin.log().indexOf("ERROR"), "Pumpkin logged an error:\n" + pumpkin.log());
        }
    }

    @Test
    void grimWatchesPlayersOnPumpkin(@TempDir Path pumpkinDir) throws Exception {
        assumeTrue(PumpkinServer.binary() != null, "PUMPKIN_BIN is not set");
        try (PumpkinServer pumpkin = new PumpkinServer(pumpkinDir, true);
                Relay relay = Relay.start(new InetSocketAddress("127.0.0.1", 0),
                        new InetSocketAddress("127.0.0.1", pumpkin.port), grim.tap(), 2)) {
            List<TestPlayer> players = PumpkinLiveTest.play(relay.port(), "grim_", 3, 10_000);
            String out = pumpkin.log();

            for (TestPlayer p : players) {
                assertNull(p.disconnect, p.name + " was disconnected. Pumpkin's log:\n" + out);
                assertTrue(p.joined && p.chunks.get() >= 25, p.name + " didn't load in");
                GrimPlayer state = GrimAPI.INSTANCE.getPlayerDataManager().getPlayer(p.id);
                assertNotNull(state, "Grim isn't checking " + p.name);
                assertNotEquals(0, state.entityID, "Grim never learned " + p.name + "'s entity id");
                int answered = transactions.getOrDefault(p.name, new AtomicInteger()).get();
                assertTrue(answered >= 10, p.name + " answered " + answered + " of Grim's transactions");
            }
            for (TestPlayer p : players) p.close();
            assertEquals(-1, out.indexOf("ERROR"), "Pumpkin logged an error:\n" + out);
            System.out.println("Transactions answered: " + transactions);
            List<String> ours = flags.stream().filter(f -> f.startsWith("grim_")).toList();
            assertTrue(ours.isEmpty(), "Grim flagged players who did nothing: " + ours);
        }
        assertTrue(Files.exists(grimFolder.resolve("config.yml")), "Grim's config wasn't written");
        assertTrue(Files.readString(grimFolder.resolve("config.yml")).contains("disable-default-resync-handler: true"));
    }
}
