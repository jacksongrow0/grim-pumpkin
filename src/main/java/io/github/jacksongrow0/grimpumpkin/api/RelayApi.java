package io.github.jacksongrow0.grimpumpkin.api;

import ac.grim.grimac.shaded.packetevents.event.PacketListener;
import ac.grim.grimac.shaded.packetevents.event.PacketListenerPriority;
import ac.grim.grimac.shaded.packetevents.protocol.packettype.PacketType;
import ac.grim.grimac.shaded.packetevents.protocol.packettype.PacketTypeCommon;
import ac.grim.grimac.shaded.packetevents.protocol.player.User;
import java.nio.file.Path;
import java.util.Collection;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.logging.Logger;

/** What the relay offers an extension. Safe to call from any thread unless a method says otherwise. */
public interface RelayApi {
    Logger logger();

    /** The extension's own folder (created on first use): {@code <extensions dir>/<name>}. */
    Path folder();

    /**
     * Listens to every player's packets, both ways, checked by Grim or not. Listeners run on the player's own event
     * loop, in order, so per-player state needs no locks. Cancelling a client packet keeps it from Pumpkin; cancelling
     * a server packet keeps it from the client. Grim's own listeners run at NORMAL.
     */
    void listen(PacketListener listener, PacketListenerPriority priority);

    /**
     * As {@link #listen(PacketListener, PacketListenerPriority)}, for a listener that reads only {@code types} (play
     * packets) of players Grim doesn't check; it still sees every packet of checked players, and every packet outside
     * play. The relay passes other play packets of unchecked players straight through, which saves most of its CPU on
     * a busy server: prefer this whenever the listener's packets are known.
     */
    void listen(PacketListener listener, PacketListenerPriority priority, Collection<? extends PacketTypeCommon> types);

    /**
     * Passes these server packets to {@code rewriter} on their way out, for every joined player. One rewriter a type:
     * the last call wins.
     */
    void rewrite(Collection<PacketType.Play.Server> types, OutboundRewriter rewriter);

    /** The player of a packet event's user; empty before the player has joined (login, configuration). */
    Optional<RelayPlayer> player(User user);

    Optional<RelayPlayer> player(UUID id);

    /** Joined players. */
    Collection<RelayPlayer> players();

    /** After a player has joined (finished configuration), on their event loop. */
    void onJoin(Consumer<RelayPlayer> listener);

    /** After a player has left, on their event loop. */
    void onQuit(Consumer<RelayPlayer> listener);

    /** Runs {@code task} 20 times a second on the relay's tick thread. */
    void everyTick(Runnable task);

    /**
     * Which players Grim checks from their join (every player by default); the rest go unchecked, costing Grim
     * nothing, until {@link #promote}d. The last call wins.
     */
    void checkOnJoin(Predicate<UUID> which);

    /**
     * Starts Grim on an online, unchecked player, without a world reload (the client sees at most a teleport to
     * where it already is). Completes true once Grim checks them, or already did; false if they're offline or Grim
     * exempts them.
     */
    CompletableFuture<Boolean> promote(UUID player);

    /**
     * As {@link #promote(UUID)}, placing the player at x y z rather than where they are: a setback for a player
     * caught cheating (Pumpkin, which doesn't check movement, then sees their next move from there).
     */
    CompletableFuture<Boolean> promote(UUID player, double x, double y, double z);

    boolean checked(UUID player);
}
