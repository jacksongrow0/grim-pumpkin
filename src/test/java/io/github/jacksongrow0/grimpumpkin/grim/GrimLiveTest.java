package io.github.jacksongrow0.grimpumpkin.grim;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import ac.grim.grimac.GrimAPI;
import ac.grim.grimac.api.event.events.FlagEvent;
import ac.grim.grimac.api.event.events.GrimTransactionReceivedEvent;
import ac.grim.grimac.platform.api.player.PlatformPlayer;
import ac.grim.grimac.player.GrimPlayer;
import ac.grim.grimac.shaded.packetevents.protocol.item.ItemStack;
import ac.grim.grimac.shaded.packetevents.protocol.item.type.ItemTypes;
import io.github.jacksongrow0.grimpumpkin.relay.PumpkinLiveTest;
import io.github.jacksongrow0.grimpumpkin.relay.Relay;
import io.github.jacksongrow0.grimpumpkin.testing.PumpkinServer;
import io.github.jacksongrow0.grimpumpkin.testing.TestPlayer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Grim attached: players join a real Pumpkin through the relay while Grim watches every packet. One Pumpkin and one
 * relay serve the whole class (Grim is one per JVM). {@code staff} is one of Pumpkin's operators.
 */
class GrimLiveTest {
    private static final String STAFF = "staff";

    @TempDir
    static Path grimFolder;
    @TempDir
    static Path pumpkinFolder;

    private static GrimPumpkin grim;
    private static PumpkinServer pumpkin;
    private static Relay relay;
    private static final List<String> flags = new CopyOnWriteArrayList<>();
    private static final Map<String, AtomicInteger> transactions = new ConcurrentHashMap<>();

    @BeforeAll
    static void start() throws Exception {
        if (PumpkinServer.binary() == null) return;
        Files.createDirectories(pumpkinFolder.resolve("data"));
        Files.writeString(pumpkinFolder.resolve("data/ops.json"), """
                [{"uuid":"%s","name":"%s","level":4,"bypassesPlayerLimit":false}]
                """.formatted(TestPlayer.offlineId(STAFF), STAFF));
        pumpkin = new PumpkinServer(pumpkinFolder, true);
        grim = GrimPumpkin.install(grimFolder, PumpkinServer.PROTOCOL, pumpkinFolder);
        relay = Relay.start(new InetSocketAddress("127.0.0.1", 0), new InetSocketAddress("127.0.0.1", pumpkin.port), grim.tap(), 2);
        var bus = GrimAPI.INSTANCE.getEventBus();
        var plugin = GrimAPI.INSTANCE.getGrimPlugin();
        bus.subscribe(plugin, FlagEvent.class, e -> flags.add(
                e.getUser().getName() + ": " + e.getCheck().getCheckName() + " " + e.getVerbose()));
        bus.get(GrimTransactionReceivedEvent.class).onTransactionReceived(plugin, (user, id, cancelled, nanos) ->
                transactions.computeIfAbsent(user.getName(), k -> new AtomicInteger()).incrementAndGet());
    }

    @AfterAll
    static void stop() throws Exception {
        if (relay != null) relay.close();
        if (pumpkin != null) pumpkin.close();
        GrimPumpkin.stop();
    }

    private static TestPlayer join(String name) throws IOException {
        return new TestPlayer("127.0.0.1", relay.port(), PumpkinServer.PROTOCOL, name, PumpkinServer.SECRET);
    }

    /** Plays in the background until {@code millis} pass; join the returned thread to wait. */
    private static Thread playFor(TestPlayer player, long millis) {
        return Thread.ofVirtual().start(() -> {
            try {
                player.play(millis);
            } catch (IOException e) {
                player.disconnect = e.toString();
            }
        });
    }

    private static void await(String what, BooleanSupplier condition) throws InterruptedException {
        long end = System.currentTimeMillis() + 8_000;
        while (!condition.getAsBoolean()) {
            if (System.currentTimeMillis() > end) throw new AssertionError("Timed out waiting: " + what);
            Thread.sleep(50);
        }
    }

    private static GrimSession session(TestPlayer player) {
        return grim.platform().online().stream().filter(s -> player.name.equals(s.name())).findFirst().orElse(null);
    }

    private static void settle(TestPlayer player) throws InterruptedException {
        await(player.name + " to be placed", () -> player.teleports.get() > 0 && session(player) != null);
        Thread.sleep(1_000); // Grim has seen the join and the first teleport's confirmation.
    }

    private static void noErrors() throws IOException {
        String out = pumpkin.log();
        assertEquals(-1, out.indexOf("ERROR"), "Pumpkin logged an error:\n" + out);
        // What the relay's own packets (the resend click, Grim's setbacks) would cause if Pumpkin objected to them.
        for (String complaint : List.of("Closing connection", "invalid slot", "invalid menu", "Wrong teleport")) {
            assertFalse(out.contains(complaint), "Pumpkin complained (" + complaint + "):\n" + out);
        }
    }

    @Test
    void legitPlayersAreUnflaggedAndTheBlockCopyMatches() throws Exception {
        assumeTrue(PumpkinServer.binary() != null, "PUMPKIN_BIN is not set");
        List<TestPlayer> players = PumpkinLiveTest.play(relay.port(), "legit_", 3, 10_000);
        String out = pumpkin.log();
        ServerWorld world = null;
        for (TestPlayer p : players) {
            assertNull(p.disconnect, p.name + " was disconnected. Pumpkin's log:\n" + out);
            assertTrue(p.joined && p.chunks.get() >= 25, p.name + " didn't load in");
            GrimPlayer state = GrimAPI.INSTANCE.getPlayerDataManager().getPlayer(p.id);
            assertNotNull(state, "Grim isn't checking " + p.name);
            assertNotEquals(0, state.entityID, "Grim never learned " + p.name + "'s entity id");
            int answered = transactions.getOrDefault(p.name, new AtomicInteger()).get();
            assertTrue(answered >= 10, p.name + " answered " + answered + " of Grim's transactions");

            // The relay's copy of Pumpkin's blocks agrees with what Grim knows the client has, block for block.
            world = session(p).world();
            assertNotNull(world, "The relay never saw " + p.name + "'s world");
            assertTrue(world.loadedColumns() >= 25, "The relay holds " + world.loadedColumns() + " columns");
            int solid = 0;
            int bx = (int) Math.floor(p.x), by = (int) Math.floor(p.y), bz = (int) Math.floor(p.z);
            for (int x = bx - 16; x <= bx + 16; x += 2) {
                for (int z = bz - 16; z <= bz + 16; z += 2) {
                    for (int y = by - 8; y <= by + 4; y++) {
                        int ours = world.blockId(x, y, z);
                        int grims = state.compensatedWorld.getBlock(x, y, z).getGlobalId();
                        assertEquals(grims, ours, "Block at " + x + " " + y + " " + z);
                        if (ours != 0) solid++;
                    }
                }
            }
            assertTrue(solid > 100, "Only " + solid + " non-air blocks around " + p.name + ": is the copy empty?");
        }
        for (TestPlayer p : players) p.close();
        ServerWorld left = world;
        await("the last player's columns to be dropped", () -> left.loadedColumns() == 0);
        List<String> ours = flags.stream().filter(f -> f.startsWith("legit_")).toList();
        assertTrue(ours.isEmpty(), "Grim flagged players who did nothing: " + ours);
        noErrors();
    }

    @Test
    void cheatersAreFlaggedAndStaffAlerted() throws Exception {
        assumeTrue(PumpkinServer.binary() != null, "PUMPKIN_BIN is not set");
        try (TestPlayer staff = join(STAFF); TestPlayer cheater = join("cheat_pitch")) {
            Thread watching = playFor(staff, 7_000);
            Thread playing = playFor(cheater, 6_000);
            settle(staff);
            settle(cheater);
            // Past straight down: impossible for a vanilla client. Grim alerts staff from the 20th BadPackets violation.
            for (int i = 0; i < 25; i++) {
                try {
                    cheater.look(0, 120);
                } catch (IOException e) {
                    throw new AssertionError("The cheater was disconnected after " + i + " rotations (" + cheater.disconnect
                            + "). Flags: " + flags + "\nPumpkin's log:\n" + pumpkin.log(), e);
                }
                Thread.sleep(50);
            }
            playing.join();
            watching.join();

            assertTrue(flags.stream().anyMatch(f -> f.startsWith("cheat_pitch: BadPacketsD")),
                    "Grim didn't flag a pitch of 120. Flags: " + flags);
            // Pumpkin's operators get Grim's alerts (grim.alerts, on by default for operators).
            assertTrue(staff.saw("BadPacketsD"), "The operator got no alert. Their chat: " + staff.chat);
            assertFalse(cheater.saw("BadPacketsD"), "A player without grim.alerts got an alert");
            // Grim set the cheater back, and the relay kept the confirmation from Pumpkin, which would have kicked.
            assertTrue(cheater.setbacks.get() > 0, "Grim never set the cheater back. Flags: " + flags);
            assertNull(cheater.disconnect, "The cheater was disconnected: " + cheater.disconnect);
            noErrors();
        }
    }

    @Test
    void grimCommandsRunInTheRelay() throws Exception {
        assumeTrue(PumpkinServer.binary() != null, "PUMPKIN_BIN is not set");
        try (TestPlayer staff = join(STAFF); TestPlayer player = join("not_staff")) {
            Thread a = playFor(staff, 5_000);
            Thread b = playFor(player, 5_000);
            settle(staff);
            settle(player);
            // /grim is in the command tree of those who may use it, completed by the relay.
            assertTrue(staff.commandTree.contains("grimac"), "/grim isn't in the operator's command tree");
            assertFalse(player.commandTree.contains("grimac"), "/grim is in a non-operator's command tree");
            staff.command("grim alerts");
            player.command("grim alerts");
            staff.complete("/grim al");
            await("the operator's alerts to turn off", () -> staff.saw("Alerts disabled"));
            staff.command("grim alerts"); // Back on: Grim remembers the setting for the other tests.
            await("the operator's alerts to turn back on", () -> staff.saw("Alerts enabled"));
            await("the refusal", () -> player.saw("permission"));
            await("completions", () -> staff.completions.stream().anyMatch(c -> c.contains("alerts")));
            a.join();
            b.join();
            assertNull(staff.disconnect);
            assertFalse(pumpkin.log().contains("grim alerts"), "Pumpkin saw /grim:\n" + pumpkin.log());
            noErrors();
        }
    }

    @Test
    void theInventoryFollowsPumpkin() throws Exception {
        assumeTrue(PumpkinServer.binary() != null, "PUMPKIN_BIN is not set");
        try (TestPlayer staff = join(STAFF)) {
            Thread playing = playFor(staff, 8_000);
            settle(staff);
            GrimSession session = session(staff);
            staff.command("give " + STAFF + " minecraft:diamond 5");
            await("the diamonds in the relay's copy", () -> holdsDiamonds(session.inventory.serverCopy()));
            PlatformPlayer player = grim.platform().getPlatformPlayerFactory().getFromUUID(staff.id);
            assertTrue(holdsDiamonds(player.getInventory().getContents()), "Grim's server view lacks the diamonds");

            // Bukkit's updateInventory: Pumpkin resends the whole inventory.
            int before = staff.inventoryResends.get();
            player.updateInventory();
            await("Pumpkin to resend the inventory", () -> staff.inventoryResends.get() > before);
            assertTrue(holdsDiamonds(session.inventory.serverCopy()), "The diamonds went missing in the resend");
            playing.join();
            assertNull(staff.disconnect, "Kicked: " + staff.disconnect);
            noErrors();
        }
    }

    private static boolean holdsDiamonds(ItemStack[] items) {
        return Arrays.stream(items).anyMatch(i -> i != null && i.getType() == ItemTypes.DIAMOND && i.getAmount() == 5);
    }
}
