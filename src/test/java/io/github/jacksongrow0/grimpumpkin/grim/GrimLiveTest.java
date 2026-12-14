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
import java.nio.charset.StandardCharsets;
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
    private static final List<String> LATE = List.of("late_legit", "late_nofall", "late_ext");

    @TempDir
    static Path grimFolder;
    @TempDir
    static Path pumpkinFolder;

    private static GrimPumpkin grim;
    private static final Watcher watcher = new Watcher();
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
        // Players named late_ start unchecked, as a server checking only suspects would have them.
        grim.checkOnJoin(id -> LATE.stream().noneMatch(name -> TestPlayer.offlineId(name).equals(id)));
        grim.enable(watcher);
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
    void playersViaVersionTranslatesAreCheckedUnlessTooOld() throws Exception {
        assumeTrue(PumpkinServer.binary() != null, "PUMPKIN_BIN is not set");
        try (TestPlayer old = join("via_old"); TestPlayer same = join("via_same"); TestPlayer prev = join("via_prev")) {
            Thread a = playFor(old, 5_000);
            Thread b = playFor(same, 5_000);
            Thread c = playFor(prev, 5_000);
            settle(old);
            settle(same);
            settle(prev);
            prev.pluginMessage("vv:proxy_details", ("{\"version\":" + (PumpkinServer.PROTOCOL - 1) + "}").getBytes(StandardCharsets.UTF_8));
            // What ViaVersion on a Velocity proxy sends for each player: their real version. Grim's own handling kicks.
            old.pluginMessage("vv:proxy_details", "{\"version\":767,\"versionName\":\"1.21.1\"}".getBytes(StandardCharsets.UTF_8));
            same.pluginMessage("vv:proxy_details", ("{\"version\":" + PumpkinServer.PROTOCOL + ",\"versionName\":\"26.4\"}").getBytes(StandardCharsets.UTF_8));
            Thread.sleep(500);
            // The release just before the server's is checked as the server's; older ones aren't checked at all.
            for (int i = 0; i < 5; i++) {
                old.look(0, 120);
                same.look(0, 120);
                prev.look(0, 120);
                Thread.sleep(50);
            }
            a.join();
            b.join();
            c.join();
            assertNull(prev.disconnect, "Kicked for ViaVersion's message: " + prev.disconnect);
            assertTrue(flags.stream().anyMatch(f -> f.startsWith("via_prev: BadPacketsD")), "Grim skipped a 26.3 player: " + flags);
            assertNull(old.disconnect, "Kicked for ViaVersion's message: " + old.disconnect);
            assertNull(same.disconnect, "Kicked for ViaVersion's message: " + same.disconnect);
            assertTrue(flags.stream().noneMatch(f -> f.startsWith("via_old:")), "Grim checked a 1.21 player as 26.4: " + flags);
            assertTrue(flags.stream().anyMatch(f -> f.startsWith("via_same: BadPacketsD")), "Grim stopped checking: " + flags);
            noErrors();
        }
    }

    @Test
    void movesGrimRejectsNeverReachPumpkin() throws Exception {
        assumeTrue(PumpkinServer.binary() != null, "PUMPKIN_BIN is not set");
        try (TestPlayer staff = join(STAFF); TestPlayer cheater = join("cheat_blink")) {
            Thread watching = playFor(staff, 6_000);
            Thread playing = playFor(cheater, 5_000);
            settle(staff);
            settle(cheater);
            // A blink: 30 blocks in one move. Grim sets it back; Pumpkin, which checks no movement, mustn't see it.
            double targetX = cheater.x + 30;
            cheater.move(targetX, cheater.y, cheater.z, true);
            cheater.tickEnd();
            playing.join();
            watching.join();

            assertTrue(cheater.setbacks.get() > 0, "Grim didn't set the blink back. Flags: " + flags);
            assertNull(cheater.disconnect, "The cheater was disconnected: " + cheater.disconnect);
            List<double[]> seen = staff.syncs.getOrDefault(cheater.entityId, List.of());
            for (double[] at : seen) {
                assertTrue(Math.abs(at[0] - targetX) > 5, "Pumpkin moved the cheater to the blink: x=" + at[0]);
            }
            noErrors();
        }
    }

    @Test
    void fallsAreSimulatedAndNoFallStillHurts() throws Exception {
        assumeTrue(PumpkinServer.binary() != null, "PUMPKIN_BIN is not set");
        try (TestPlayer staff = join(STAFF); TestPlayer legit = join("fall_legit"); TestPlayer cheater = join("fall_nofall")) {
            Thread a = playFor(staff, 9_000);
            Thread b = playFor(legit, 8_000);
            Thread c = playFor(cheater, 8_000);
            settle(staff);
            settle(legit);
            settle(cheater);
            // A stone block each, high in the sky: a known landing whatever the world generated.
            int bx = (int) Math.floor(staff.x), bz = (int) Math.floor(staff.z), top = 150;
            ServerWorld world = session(staff).world();
            staff.command("setblock " + (bx + 3) + " " + top + " " + bz + " minecraft:stone");
            staff.command("setblock " + (bx - 3) + " " + top + " " + bz + " minecraft:stone");
            await("the platforms", () -> world.blockId(bx + 3, top, bz) != 0 && world.blockId(bx - 3, top, bz) != 0);
            double ground = top + 1;
            int legitTeleports = legit.teleports.get(), cheaterTeleports = cheater.teleports.get();
            // Ten blocks up: enough for fall damage. (Pumpkin's amount isn't always vanilla's, so the test compares the
            // cheater with the honest faller. Without Grim the cheater takes none: it claims the ground all the way.)
            staff.command("tp fall_legit " + (bx + 3.5) + " " + (ground + 10) + " " + (bz + 0.5));
            staff.command("tp fall_nofall " + (bx - 2.5) + " " + (ground + 10) + " " + (bz + 0.5));
            await("the teleports up", () -> legit.teleports.get() > legitTeleports && cheater.teleports.get() > cheaterTeleports);
            double legitGround = ground, cheaterGround = ground;
            Thread.sleep(500);
            Thread legitFall = Thread.ofVirtual().start(() -> fall(legit, legitGround, false));
            Thread cheaterFall = Thread.ofVirtual().start(() -> fall(cheater, cheaterGround, true));
            legitFall.join();
            cheaterFall.join();
            try {
                await("fall damage", () -> legit.health < 20 && cheater.health < 20);
            } catch (AssertionError e) {
                throw new AssertionError("No fall damage: legit " + legit.health + " at y=" + legit.y + " (ground " + legitGround
                        + "), cheater " + cheater.health + " at y=" + cheater.y + ", setbacks " + legit.setbacks + "/"
                        + cheater.setbacks + ". Flags: " + flags + "\nPumpkin:\n" + pumpkin.log(), e);
            }
            a.join();
            b.join();
            c.join();

            List<String> legitFlags = flags.stream().filter(f -> f.startsWith("fall_legit")).toList();
            assertTrue(legitFlags.isEmpty(), "Grim flagged a vanilla fall: " + legitFlags);
            assertTrue(flags.stream().anyMatch(f -> f.startsWith("fall_nofall: NoFall") || f.startsWith("fall_nofall: GroundSpoof")),
                    "Grim didn't flag NoFall. Flags: " + flags);
            assertEquals(legit.health, cheater.health, "The NoFall cheater took different damage");
            assertNull(legit.disconnect);
            assertNull(cheater.disconnect);
            noErrors();
        }
    }

    @Test
    void promotedPlayersAreCheckedAsIfFromTheirJoin() throws Exception {
        assumeTrue(PumpkinServer.binary() != null, "PUMPKIN_BIN is not set");
        try (TestPlayer staff = join(STAFF); TestPlayer legit = join("late_legit"); TestPlayer cheater = join("late_nofall")) {
            Thread a = playFor(staff, 14_000);
            Thread b = playFor(legit, 13_000);
            Thread c = playFor(cheater, 13_000);
            settle(staff);
            settle(legit);
            settle(cheater);
            assertNull(GrimAPI.INSTANCE.getPlayerDataManager().getPlayer(legit.id), "Grim checked a late_ player from join");
            assertFalse(grim.checked(legit.id));

            // Unchecked, they move about: Grim must start from where they are now, not where they joined.
            int bx = (int) Math.floor(staff.x), bz = (int) Math.floor(staff.z), top = 150;
            ServerWorld world = session(staff).world();
            staff.command("setblock " + (bx + 3) + " " + top + " " + bz + " minecraft:stone");
            staff.command("setblock " + (bx - 3) + " " + top + " " + bz + " minecraft:stone");
            await("the platforms", () -> world.blockId(bx + 3, top, bz) != 0 && world.blockId(bx - 3, top, bz) != 0);
            double ground = top + 1;
            int legitTeleports = legit.teleports.get(), cheaterTeleports = cheater.teleports.get();
            staff.command("tp late_legit " + (bx + 3.5) + " " + (ground + 10) + " " + (bz + 0.5));
            staff.command("tp late_nofall " + (bx - 2.5) + " " + (ground + 10) + " " + (bz + 0.5));
            await("the teleports up", () -> legit.teleports.get() > legitTeleports && cheater.teleports.get() > cheaterTeleports);

            int legitSetbacks = legit.setbacks.get();
            assertTrue(grim.promote(legit.id).get(6, java.util.concurrent.TimeUnit.SECONDS), "late_legit wasn't promoted");
            assertTrue(grim.promote(cheater.id).get(6, java.util.concurrent.TimeUnit.SECONDS), "late_nofall wasn't promoted");
            assertTrue(grim.checked(legit.id));
            Thread.sleep(1_000); // The client answers the placement and the transaction behind the replay.

            GrimPlayer state = GrimAPI.INSTANCE.getPlayerDataManager().getPlayer(legit.id);
            assertNotNull(state, "Grim has no state for the promoted player");
            assertEquals(legit.entityId, state.entityID, "Grim has the wrong entity id");
            assertEquals(legit.y, state.y, 0.01, "Grim doesn't have the player where they are");
            // Grim's blocks are Pumpkin's, as the relay copied them.
            ServerWorld ours = session(legit).world();
            int lx = (int) Math.floor(legit.x), ly = (int) Math.floor(legit.y), lz = (int) Math.floor(legit.z);
            int solid = 0;
            for (int x = lx - 12; x <= lx + 12; x += 3) {
                for (int z = lz - 12; z <= lz + 12; z += 3) {
                    for (int y = 40; y <= ly; y += 2) {
                        int expected = ours.blockId(x, y, z);
                        assertEquals(expected, state.compensatedWorld.getBlock(x, y, z).getGlobalId(), "Block at " + x + " " + y + " " + z);
                        if (expected != 0) solid++;
                    }
                }
            }
            assertTrue(solid > 50, "Only " + solid + " non-air blocks: is Grim's copy empty?");
            // Grim knows the other players, near where they are.
            var other = state.compensatedEntities.getEntity(staff.entityId);
            assertNotNull(other, "Grim doesn't know the staff player's entity");
            assertTrue(Math.abs(other.trackedServerPosition.getPos().getX() - staff.x) < 1, "Grim has the staff player at "
                    + other.trackedServerPosition.getPos() + ", not x=" + staff.x);

            Thread legitFall = Thread.ofVirtual().start(() -> fall(legit, ground, false));
            Thread cheaterFall = Thread.ofVirtual().start(() -> fall(cheater, ground, true));
            legitFall.join();
            cheaterFall.join();
            await("fall damage", () -> legit.health < 20 && cheater.health < 20);
            // The placement is the only teleport Grim sent the honest player.
            assertEquals(1, legit.setbacks.get() - legitSetbacks, "Grim set the honest player back. Flags: " + flags);

            Thread.sleep(500);
            List<String> legitFlags = flags.stream().filter(f -> f.startsWith("late_legit")).toList();
            // A blink, now that Grim checks them.
            int before = legit.setbacks.get();
            legit.move(legit.x + 30, legit.y, legit.z, true);
            legit.tickEnd();
            await("the blink's setback", () -> legit.setbacks.get() > before);
            a.join();
            b.join();
            c.join();

            assertTrue(legitFlags.isEmpty(), "Grim flagged the promoted player's honest fall: " + legitFlags);
            assertTrue(flags.stream().anyMatch(f -> f.startsWith("late_nofall: NoFall") || f.startsWith("late_nofall: GroundSpoof")),
                    "Grim didn't flag the promoted NoFall. Flags: " + flags);
            assertEquals(legit.health, cheater.health, "The promoted NoFall cheater took different damage");
            assertNull(legit.disconnect);
            assertNull(cheater.disconnect);
            noErrors();
        }
    }

    /** An extension that watches every player's moves, as Sentinel would. */
    static final class Watcher implements io.github.jacksongrow0.grimpumpkin.api.RelayExtension {
        volatile io.github.jacksongrow0.grimpumpkin.api.RelayApi api;
        final List<String> joins = new CopyOnWriteArrayList<>(), quits = new CopyOnWriteArrayList<>();
        final Map<String, AtomicInteger> moves = new ConcurrentHashMap<>();
        // A move seen in a listener, with where the view had the player then (before this move).
        final Map<String, double[]> lastMove = new ConcurrentHashMap<>();

        @Override
        public void enable(io.github.jacksongrow0.grimpumpkin.api.RelayApi relay) {
            this.api = relay;
            relay.onJoin(player -> joins.add(player.name()));
            relay.onQuit(player -> quits.add(player.name()));
            relay.listen(new ac.grim.grimac.shaded.packetevents.event.PacketListener() {
                @Override
                public void onPacketReceive(ac.grim.grimac.shaded.packetevents.event.PacketReceiveEvent event) {
                    var type = event.getPacketType();
                    if (type != ac.grim.grimac.shaded.packetevents.protocol.packettype.PacketType.Play.Client.PLAYER_POSITION
                            && type != ac.grim.grimac.shaded.packetevents.protocol.packettype.PacketType.Play.Client.PLAYER_POSITION_AND_ROTATION) return;
                    relay.player(event.getUser()).ifPresent(player -> {
                        var move = new ac.grim.grimac.shaded.packetevents.wrapper.play.client.WrapperPlayClientPlayerFlying(event);
                        moves.computeIfAbsent(player.name(), k -> new AtomicInteger()).incrementAndGet();
                        lastMove.put(player.name(), new double[] {move.getLocation().getX(), move.getLocation().getY(), move.getLocation().getZ()});
                    });
                }
            }, ac.grim.grimac.shaded.packetevents.event.PacketListenerPriority.LOW, List.of(
                    // Typed, so the whole suite runs with the relay skipping unchecked players' other packets.
                    ac.grim.grimac.shaded.packetevents.protocol.packettype.PacketType.Play.Client.PLAYER_POSITION,
                    ac.grim.grimac.shaded.packetevents.protocol.packettype.PacketType.Play.Client.PLAYER_POSITION_AND_ROTATION));
        }
    }

    @Test
    void extensionsSeeEveryPlayerAndCanPromote() throws Exception {
        assumeTrue(PumpkinServer.binary() != null, "PUMPKIN_BIN is not set");
        TestPlayer player = join("late_ext");
        Thread playing = playFor(player, 8_000);
        settle(player);
        await("the join hook", () -> watcher.joins.contains("late_ext"));
        var view = watcher.api.player(player.id).orElseThrow();
        assertEquals(view, watcher.api.player(session(player).user).orElseThrow());
        assertTrue(watcher.api.players().contains(view));
        assertFalse(view.checked(), "late_ext should start unchecked");

        // An unchecked player's packets still reach extensions.
        for (int i = 0; i < 10; i++) {
            player.move(player.x, player.y, player.z + 0.1, true);
            player.tickEnd();
            Thread.sleep(50);
        }
        await("the moves", () -> watcher.moves.getOrDefault("late_ext", new AtomicInteger()).get() >= 10);
        assertEquals(player.z, watcher.lastMove.get("late_ext")[2], 1e-9);
        // And the view has the player as the client and Pumpkin do.
        await("the view's position", () -> Math.abs(view.z() - player.z) < 1e-9);
        assertEquals(player.x, view.x(), 1e-9);
        assertEquals(player.y, view.y(), 1e-9);
        assertTrue(view.onGround());
        assertEquals(player.entityId, view.entityId());
        assertNotNull(view.gameMode());
        assertEquals(player.health, view.health(), 0.01);
        int bx = (int) Math.floor(view.x()), by = (int) Math.floor(view.y()) - 1, bz = (int) Math.floor(view.z());
        assertTrue(view.chunkLoaded(bx >> 4, bz >> 4));
        assertEquals(session(player).world().blockId(bx, by, bz), view.blockAt(bx, by, bz));
        // The test bot doesn't fall: it hovers where it spawned, a little above the ground.
        assertTrue(java.util.stream.IntStream.range(by - 8, by + 1).anyMatch(y -> view.blockAt(bx, y, bz) != 0),
                "No ground under the player in the view");
        // Pumpkin sends the player none of its attributes; a value would come from what it sent.
        assertTrue(view.attribute("movement_speed").isEmpty() || view.attribute("movement_speed").getAsDouble() > 0);

        assertTrue(watcher.api.promote(player.id).get(6, java.util.concurrent.TimeUnit.SECONDS));
        assertTrue(view.checked());
        playing.join();
        player.close();
        await("the quit hook", () -> watcher.quits.contains("late_ext"));
        assertTrue(watcher.api.player(player.id).isEmpty());
        assertNull(player.disconnect);
        noErrors();
    }

    private static void fall(TestPlayer player, double ground, boolean claimOnGround) {
        try {
            player.fall(ground, claimOnGround);
        } catch (IOException | InterruptedException e) {
            player.disconnect = e.toString();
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
            // Its argument's type: greedy_string, 20 in 26.4. An unknown type (-1) disconnects clients behind ViaBackwards.
            assertTrue(staff.commandTree.contains("\u0004args\u0014"), "/grim's argument has the wrong type");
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
