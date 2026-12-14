package io.github.jacksongrow0.grimpumpkin.grim;

import ac.grim.grimac.GrimAPI;
import ac.grim.grimac.player.GrimPlayer;
import ac.grim.grimac.shaded.kyori.adventure.text.Component;
import ac.grim.grimac.shaded.packetevents.protocol.item.ItemStack;
import ac.grim.grimac.shaded.packetevents.protocol.packettype.PacketType;
import ac.grim.grimac.shaded.packetevents.protocol.player.GameMode;
import ac.grim.grimac.shaded.packetevents.protocol.world.chunk.BaseChunk;
import ac.grim.grimac.shaded.packetevents.wrapper.play.client.WrapperPlayClientPlayerInput;
import ac.grim.grimac.shaded.packetevents.wrapper.play.server.WrapperPlayServerWindowItems;
import ac.grim.grimac.shaded.packetevents.wrapper.PacketWrapper;
import ac.grim.grimac.shaded.packetevents.wrapper.play.server.WrapperPlayServerEntityMetadata;
import ac.grim.grimac.shaded.packetevents.wrapper.play.server.WrapperPlayServerPlayerPositionAndLook;
import ac.grim.grimac.shaded.packetevents.wrapper.play.server.WrapperPlayServerSetPassengers;
import ac.grim.grimac.shaded.packetevents.wrapper.play.server.WrapperPlayServerUpdateAttributes;
import ac.grim.grimac.shaded.packetevents.protocol.teleport.RelativeFlag;
import ac.grim.grimac.shaded.packetevents.util.Vector3d;
import ac.grim.grimac.utils.chunks.Column;
import io.github.jacksongrow0.grimpumpkin.protocol.Wire;
import ac.grim.grimac.shaded.packetevents.PacketEvents;
import ac.grim.grimac.shaded.packetevents.event.PacketSendEvent;
import ac.grim.grimac.shaded.packetevents.event.UserConnectEvent;
import ac.grim.grimac.shaded.packetevents.event.UserLoginEvent;
import ac.grim.grimac.shaded.packetevents.protocol.ConnectionState;
import ac.grim.grimac.shaded.packetevents.protocol.player.User;
import ac.grim.grimac.shaded.packetevents.protocol.player.UserProfile;
import ac.grim.grimac.shaded.packetevents.util.PacketEventsImplHelper;
import ac.grim.grimac.shaded.packetevents.wrapper.configuration.server.WrapperConfigServerDisconnect;
import ac.grim.grimac.shaded.packetevents.wrapper.login.server.WrapperLoginServerDisconnect;
import ac.grim.grimac.shaded.packetevents.wrapper.play.server.WrapperPlayServerDisconnect;
import io.github.jacksongrow0.grimpumpkin.relay.Session;
import io.netty.buffer.ByteBuf;
import io.netty.channel.Channel;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Grim's view of one relay session: its PacketEvents {@link User}, keyed by the proxy-side channel (a real Netty
 * channel, so PacketEvents' own channel helpers work on it), and the player object Grim's platform layer wraps.
 *
 * <p>Everything here runs on the session's event loop, as on a Bukkit server's Netty thread.
 */
final class GrimSession {
    private static final Logger LOG = Logger.getLogger(GrimSession.class.getName());

    final Session session;
    final Channel channel;
    final User user;
    // Set once the player finished configuration the first time (a Bukkit join): the native player from then on.
    private volatile boolean joined;

    /** What Pumpkin has told this player, for a promotion (see {@link SessionState}). */
    final SessionState state = new SessionState();
    private final GrimPumpkin owner;
    /** This player as extensions see it. */
    final PlayerView view = new PlayerView(this);
    // Whether Grim checks this player. Unchecked: Grim keeps no state for them, and its listeners pass them by.
    private volatile boolean checked = true;
    // While the relay replays state to Grim alone: the tracker must not record its own replay.
    volatile boolean replaying;

    /** The player's inventory as Pumpkin has it (see {@link ServerInventory}). */
    final ServerInventory inventory = new ServerInventory(this);
    // The world the player is in, and the columns they have loaded in it (event loop only).
    private volatile ServerWorld world;
    private final Set<Long> chunks = new HashSet<>();
    // Teleports Grim sent (its setbacks), by id: Pumpkin didn't send them, so it must not see their confirmations.
    private final Set<Integer> grimTeleports = ConcurrentHashMap.newKeySet();
    // The player's last movement input (Player Input flags), to restore after the relay dismounts them.
    private volatile WrapperPlayClientPlayerInput lastInput;

    GrimSession(Session session, GrimPumpkin owner) {
        this.owner = owner;
        this.session = session;
        this.channel = session.client();
        this.user = new User(channel, ConnectionState.HANDSHAKING, null, new UserProfile(null, null));
    }

    static GrimSession of(Object channel) {
        Session session = channel instanceof Channel netty ? Session.of(netty) : null;
        return session != null && session.attachment() instanceof GrimSession grim ? grim : null;
    }

    UUID uuid() {
        return user.getUUID();
    }

    String name() {
        return user.getProfile().getName();
    }

    boolean joined() {
        return joined;
    }

    /** Grim's state for this player, once it is checking them. */
    GrimPlayer grimPlayer() {
        return GrimAPI.INSTANCE.getPlayerDataManager().getPlayer(user);
    }

    // ---- The server's world, as the relay saw it -----------------------------------------------------------------

    ServerWorld world() {
        return world;
    }

    /** The player is now in {@code next} (join or respawn into another world): the old world's columns are dropped. */
    void enterWorld(ServerWorld next) {
        releaseChunks();
        world = next;
    }

    void chunkLoaded(int chunkX, int chunkZ, BaseChunk[] sections) {
        ServerWorld world = this.world;
        if (world == null) return;
        world.load(chunkX, chunkZ, sections, chunks.add(key(chunkX, chunkZ)));
    }

    void chunkUnloaded(int chunkX, int chunkZ) {
        ServerWorld world = this.world;
        if (world != null && chunks.remove(key(chunkX, chunkZ))) world.release(chunkX, chunkZ);
    }

    private void releaseChunks() {
        ServerWorld world = this.world;
        if (world != null) {
            for (long key : chunks) world.release((int) (key >> 32), (int) key);
        }
        chunks.clear();
    }

    /** Whether the client has this chunk column. */
    boolean hasChunk(int chunkX, int chunkZ) {
        return chunks.contains(key(chunkX, chunkZ));
    }

    private static long key(int chunkX, int chunkZ) {
        return ((long) chunkX << 32) | (chunkZ & 0xFFFFFFFFL);
    }

    // ---- Server actions the relay takes as the player -------------------------------------------------------------

    void input(WrapperPlayClientPlayerInput input) {
        lastInput = input;
    }

    /**
     * Gets the player off their vehicle on Pumpkin, as Bukkit's eject: a sneak press (Pumpkin dismounts on it), then
     * the player's own input again. Grim doesn't see either.
     */
    void dismount() {
        WrapperPlayClientPlayerInput last = lastInput;
        user.receivePacketSilently(new WrapperPlayClientPlayerInput(false, false, false, false, false, true, false));
        user.receivePacketSilently(last != null
                ? new WrapperPlayClientPlayerInput(last.isForward(), last.isBackward(), last.isLeft(), last.isRight(),
                        last.isJump(), last.isShift(), last.isSprint())
                : new WrapperPlayClientPlayerInput(false, false, false, false, false, false, false));
    }

    /**
     * Has Pumpkin resend the whole open inventory, as Bukkit's updateInventory: a click Pumpkin treats as a no-op
     * outside creative (a middle click on slot 0), sent with a revision it can't match, which makes it resend
     * everything. In creative, where a middle click copies an item, the relay sends its own copy of the inventory.
     */
    void requestInventory() {
        GrimPlayer grim = grimPlayer();
        if (grim != null && grim.gamemode == GameMode.CREATIVE) {
            if (inventory.containerId() == 0) {
                ItemStack[] contents = new ItemStack[46];
                for (int i = 0; i < contents.length; i++) contents[i] = inventory.getStack(-1, i);
                user.sendPacket(new WrapperPlayServerWindowItems(0, inventory.stateId(), List.of(contents), ItemStack.EMPTY));
            }
            return;
        }
        ByteBuf click = session.client().alloc().buffer();
        Wire.writeVarInt(click, PacketType.Play.Client.CLICK_WINDOW.getId(user.getClientVersion()));
        Wire.writeVarInt(click, inventory.containerId());
        Wire.writeVarInt(click, inventory.stateId() + 1_000_000); // A revision Pumpkin can't have.
        click.writeShort(0); // Slot 0: the crafting result, or a container's first slot.
        click.writeByte(2); // Middle button.
        Wire.writeVarInt(click, 3); // Clone.
        Wire.writeVarInt(click, 0); // No slots changed.
        click.writeBoolean(false); // Nothing on the cursor.
        receiveFromGrim(click, false);
    }

    boolean online() {
        return channel.isActive();
    }

    /** What PacketEvents hands listeners as the player: this session once it has joined, as Bukkit's Player. */
    Object player() {
        return joined ? this : null;
    }

    void opened() {
        PacketEvents.getAPI().getProtocolManager().setUser(channel, user);
        UserConnectEvent event = new UserConnectEvent(user);
        PacketEvents.getAPI().getEventManager().callEvent(event);
        if (event.isCancelled()) session.close();
    }

    /** The player is in the world: PacketEvents' Bukkit join hook. Grim starts checking from here. */
    void join() {
        if (joined) return;
        joined = true;
        PacketEvents.getAPI().getEventManager().callEvent(new UserLoginEvent(user, this));
    }

    // ---- Checked or not ------------------------------------------------------------------------------------------

    boolean checked() {
        return checked;
    }

    /** Stops checking this player: Grim's state for them is dropped. On the event loop. */
    void detach() {
        if (!checked) return;
        checked = false;
        GrimAPI.INSTANCE.getPlayerDataManager().remove(user);
    }

    /** How long a promotion waits for the client to confirm Pumpkin's teleports before going ahead anyway. */
    private static final long SETTLE_NANOS = java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
    /** Ids of the teleports that place a promoted player for Grim: far from Pumpkin's (counting up) and Grim's. */
    private static final java.util.concurrent.atomic.AtomicInteger PLACEMENTS =
            new java.util.concurrent.atomic.AtomicInteger(-1_500_000_000);

    /**
     * Starts checking an unchecked player mid-session, without the client noticing: fresh Grim state, built from what
     * Pumpkin has told the client ({@link SessionState}, {@link ServerWorld}), then a teleport to where the player
     * already is (or to {@code at}, {x, y, z}, when not null), which Grim sees confirmed. Completes true once Grim checks them; false if it can't (gone, or Grim
     * chose not to).
     */
    java.util.concurrent.CompletableFuture<Boolean> attach(double[] at) {
        var done = new java.util.concurrent.CompletableFuture<Boolean>();
        session.eventLoop().execute(() -> attachWhenSettled(done, System.nanoTime() + SETTLE_NANOS, at));
        return done;
    }

    // Grim must start after the client answered every teleport Pumpkin sent before: an answer to one Grim never saw
    // would read as a move across the map.
    private void attachWhenSettled(java.util.concurrent.CompletableFuture<Boolean> done, long deadline, double[] at) {
        if (checked || !joined || !online()) {
            done.complete(checked);
            return;
        }
        if (!state.pendingTeleports.isEmpty() && System.nanoTime() < deadline) {
            session.eventLoop().schedule(() -> attachWhenSettled(done, deadline, at), 50, java.util.concurrent.TimeUnit.MILLISECONDS);
            return;
        }
        try {
            done.complete(seed(at));
        } catch (Throwable error) {
            LOG.log(Level.SEVERE, "Could not start Grim for " + name(), error);
            GrimAPI.INSTANCE.getPlayerDataManager().remove(user);
            checked = false;
            done.completeExceptionally(error);
        }
    }

    private boolean seed(double[] at) throws Exception {
        var players = GrimAPI.INSTANCE.getPlayerDataManager();
        players.addUser(user);
        GrimPlayer grim = players.getPlayer(user);
        if (grim == null) return false; // Grim won't check them (exempt).
        checked = true;
        PacketEvents.getAPI().getEventManager().callEvent(new UserLoginEvent(user, this));
        SessionState s = state;
        replaying = true;
        try {
            // The world and the player as the client has them.
            if (s.join != null) replay(s.join);
            if (s.respawn != null) replay(s.respawn);
            if (s.gameMode != null) replay(s.gameMode);
            if (s.abilities != null) replay(s.abilities);
            if (s.health != null) replay(s.health);
            if (s.border != null) replay(s.border);
            for (var change : s.borderChanges) replay(change);
            if (s.join != null && !s.attributes.isEmpty()) {
                replay(new WrapperPlayServerUpdateAttributes(s.join.getEntityId(), new java.util.ArrayList<>(s.attributes.values())));
            }
            for (var effect : s.effects.values()) replay(effect);
            // Blocks: Grim's own copy of each column the client has, from the relay's.
            ServerWorld world = this.world;
            if (world != null) {
                for (long key : chunks) {
                    int cx = (int) (key >> 32), cz = (int) key;
                    BaseChunk[] sections = world.copyColumn(cx, cz);
                    if (sections == null) continue;
                    grim.compensatedWorld.addToCache(new Column(cx, cz, sections, new long[sections.length],
                            grim.lastTransactionSent.get()), cx, cz, null);
                }
            }
            // Entities, where they are now.
            for (var entity : s.entities.values()) {
                replay(entity.spawn);
                if (!entity.metadata.isEmpty()) {
                    replay(new WrapperPlayServerEntityMetadata(entity.spawn.getEntityId(), new java.util.ArrayList<>(entity.metadata.values())));
                }
            }
            for (var entity : s.entities.values()) {
                if (entity.passengers != null) replay(new WrapperPlayServerSetPassengers(entity.spawn.getEntityId(), entity.passengers));
            }
        } finally {
            replaying = false;
        }
        // All of it applies once the client answers this transaction, as for packets that really went out.
        grim.sendTransaction();
        // Grim learns the held slot only from the client's changes.
        int slot = inventory.held();
        grim.packetStateData.lastSlotSelected = slot;
        grim.inventory.inventory.setSelected(slot);
        // The inventory: Pumpkin resends it, for real (the client already has it).
        requestInventory();
        // Where the player is (or {@code at}, a setback): a teleport there, which Grim sees the client confirm.
        user.sendPacket(new WrapperPlayServerPlayerPositionAndLook(PLACEMENTS.getAndIncrement(),
                at == null ? new Vector3d(s.x, s.y, s.z) : new Vector3d(at[0], at[1], at[2]), new Vector3d(0, 0, 0),
                s.yaw, s.pitch, RelativeFlag.NONE));
        return true;
    }

    /** A packet to Grim alone, as if Pumpkin had just sent it: Grim's listeners see it; the client doesn't. */
    private void replay(PacketWrapper<?> wrapper) throws Exception {
        for (Object out : PacketEvents.getAPI().getProtocolManager().transformWrappers(wrapper, channel, true)) {
            ByteBuf buffer = (ByteBuf) out;
            try {
                PacketSendEvent post = PacketEventsImplHelper.handleClientBoundPacket(channel, user, player(), buffer, true);
                PacketSendEvent pre = PacketEventsImplHelper.handleClientBoundPacket(channel, user, player(), buffer, false);
                runAfterSend(post);
                runAfterSend(pre);
            } finally {
                if (buffer.refCnt() > 0) buffer.release();
            }
        }
    }

    void closed() {
        releaseChunks();
        PacketEventsImplHelper.handleDisconnection(channel, user.getUUID());
    }

    // ---- Packets through Grim ---------------------------------------------------------------------------------
    // Grim's PacketEvents splits listeners into "pre-Via" (client protocol) and "post-Via" (server protocol) passes;
    // the helper's flag picks the post-Via pass when true. With no ViaVersion between the relay and Pumpkin both
    // passes see the same bytes, in the order PacketEvents' own Netty injector uses. A cancel in the first pass
    // empties the buffer, and the helper then skips the second.

    /** Inbound: client side (pre-Via) first, then server side (post-Via). Leaves {@code packet} empty if cancelled. */
    void received(ByteBuf packet) throws Exception {
        PacketEventsImplHelper.handleServerBoundPacket(channel, user, player(), packet, false);
        PacketEventsImplHelper.handleServerBoundPacket(channel, user, player(), packet, true);
    }

    /** Outbound: server side first, then client side. Leaves {@code packet} empty if cancelled. */
    void sending(ByteBuf packet) throws Exception {
        PacketSendEvent post = PacketEventsImplHelper.handleClientBoundPacket(channel, user, player(), packet, true);
        PacketSendEvent pre = PacketEventsImplHelper.handleClientBoundPacket(channel, user, player(), packet, false);
        afterSend(post);
        afterSend(pre);
    }

    private void afterSend(PacketSendEvent event) {
        if (event != null && event.hasTasksAfterSend()) {
            for (Runnable task : event.getTasksAfterSend()) session.afterForward(task);
        }
    }

    // ---- Packets from Grim ------------------------------------------------------------------------------------

    /** A packet Grim writes to the player (transactions, setbacks, messages). Takes ownership of {@code buffer}. */
    void writeFromGrim(ByteBuf buffer, boolean withEvents) {
        if (!session.eventLoop().inEventLoop()) {
            session.eventLoop().execute(() -> writeFromGrim(buffer, withEvents));
            return;
        }
        noteTeleport(buffer);
        try {
            if (withEvents) {
                PacketSendEvent post = PacketEventsImplHelper.handleClientBoundPacket(channel, user, player(), buffer, true);
                PacketSendEvent pre = PacketEventsImplHelper.handleClientBoundPacket(channel, user, player(), buffer, false);
                if (!buffer.isReadable()) {
                    buffer.release();
                    return;
                }
                toClient(buffer);
                runAfterSend(post);
                runAfterSend(pre);
            } else {
                toClient(buffer);
            }
        } catch (Exception e) {
            LOG.log(Level.SEVERE, "Could not send a Grim packet to " + name(), e);
            if (buffer.refCnt() > 0) buffer.release();
        }
    }

    /** Grim's packets are rewritten too: the blocks it resends are the server's. */
    private void toClient(ByteBuf buffer) {
        List<ByteBuf> after = new java.util.ArrayList<>(0);
        if (user.getEncoderState() == ConnectionState.PLAY) owner.rewriteOut(this, buffer, after::add);
        session.sendToClient(buffer, after.isEmpty());
        for (int i = 0; i < after.size(); i++) session.sendToClient(after.get(i), i == after.size() - 1);
    }

    private static void runAfterSend(PacketSendEvent event) {
        if (event != null && event.hasTasksAfterSend()) event.getTasksAfterSend().forEach(Runnable::run);
    }

    /** Remembers the id of a teleport Grim sends (Synchronize Player Position: packet id, then the teleport id). */
    private void noteTeleport(ByteBuf packet) {
        int at = packet.readerIndex();
        try {
            if (Wire.readVarInt(packet) == PacketType.Play.Server.PLAYER_POSITION_AND_LOOK.getId(user.getClientVersion())) {
                grimTeleports.add(Wire.readVarInt(packet));
            }
        } catch (IndexOutOfBoundsException | io.netty.handler.codec.CorruptedFrameException ignored) {
            // Not a whole teleport; nothing to remember.
        } finally {
            packet.readerIndex(at);
        }
    }

    /**
     * Whether {@code packet} (a serverbound Confirm Teleportation, from its packet id) confirms one of Grim's
     * teleports. Pumpkin would kick the player for it ("Send Teleport confirm, but we did not teleport"), so the
     * relay lets Grim see it and drops it.
     */
    private static final java.util.regex.Pattern VIA_VERSION = java.util.regex.Pattern.compile("\"version\"\\s*:\\s*(-?\\d+)");

    /** The client's real protocol from a ViaVersion proxy's "vv:proxy_details" plugin message (JSON), if it is one. */
    static java.util.OptionalInt viaProxyClientVersion(ByteBuf packet) {
        int at = packet.readerIndex();
        try {
            Wire.readVarInt(packet);
            if (!"vv:proxy_details".equals(Wire.readString(packet, 32767))) return java.util.OptionalInt.empty();
            String json = packet.toString(packet.readerIndex(), packet.readableBytes(), java.nio.charset.StandardCharsets.UTF_8);
            var match = VIA_VERSION.matcher(json);
            return match.find() ? java.util.OptionalInt.of(Integer.parseInt(match.group(1))) : java.util.OptionalInt.empty();
        } catch (RuntimeException malformed) {
            return java.util.OptionalInt.empty();
        } finally {
            packet.readerIndex(at);
        }
    }

    boolean confirmsGrimTeleport(ByteBuf packet) {
        if (grimTeleports.isEmpty()) return false;
        int at = packet.readerIndex();
        try {
            Wire.readVarInt(packet);
            return grimTeleports.remove(Wire.readVarInt(packet));
        } catch (IndexOutOfBoundsException | io.netty.handler.codec.CorruptedFrameException malformed) {
            return false; // Pumpkin can judge it.
        } finally {
            packet.readerIndex(at);
        }
    }

    /** A packet Grim injects as if the player had sent it. Takes ownership of {@code buffer}. */
    void receiveFromGrim(ByteBuf buffer, boolean withEvents) {
        if (!session.eventLoop().inEventLoop()) {
            session.eventLoop().execute(() -> receiveFromGrim(buffer, withEvents));
            return;
        }
        try {
            if (withEvents) {
                received(buffer);
                if (!buffer.isReadable()) {
                    buffer.release();
                    return;
                }
            }
            session.sendToServer(buffer, true);
        } catch (Exception e) {
            LOG.log(Level.SEVERE, "Could not inject a Grim packet for " + name(), e);
            if (buffer.refCnt() > 0) buffer.release();
        }
    }

    /** Disconnects the player with {@code reason}, in whatever state the connection is in. */
    void kick(Component reason) {
        if (!session.eventLoop().inEventLoop()) {
            session.eventLoop().execute(() -> kick(reason));
            return;
        }
        switch (user.getEncoderState()) {
            case PLAY -> user.sendPacket(new WrapperPlayServerDisconnect(reason));
            case CONFIGURATION -> user.sendPacket(new WrapperConfigServerDisconnect(reason));
            case LOGIN -> user.sendPacket(new WrapperLoginServerDisconnect(reason));
            default -> {}
        }
        session.close();
    }
}
