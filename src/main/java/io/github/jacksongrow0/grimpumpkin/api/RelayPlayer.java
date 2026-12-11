package io.github.jacksongrow0.grimpumpkin.api;

import ac.grim.grimac.shaded.packetevents.protocol.player.GameMode;
import ac.grim.grimac.shaded.packetevents.protocol.player.User;
import ac.grim.grimac.shaded.packetevents.protocol.potion.PotionType;
import java.util.UUID;

/**
 * A joined player as the relay sees them: what the client last said (position, ground) and what Pumpkin last told it
 * (game mode, abilities, health, effects, blocks). Read it on the player's event loop (in a packet listener, or
 * {@link RelayApi#onJoin}); from other threads values may be a moment old.
 */
public interface RelayPlayer {
    UUID uuid();

    String name();

    /** PacketEvents' user: send packets with {@code user().sendPacket(...)}. */
    User user();

    int entityId();

    /** Where the client says it is: its last move, or the last teleport it confirmed. */
    double x();

    double y();

    double z();

    float yaw();

    float pitch();

    /** The client's on-ground flag from its last move. */
    boolean onGround();

    /** Pumpkin's teleports the client hasn't confirmed yet: moves until then may be from before them. */
    boolean teleportPending();

    GameMode gameMode();

    boolean flying();

    boolean mayFly();

    float health();

    int food();

    /** The effect's amplifier (0 is level I); -1 without it. */
    int effect(PotionType type);

    /**
     * The player's own attribute (e.g. "movement_speed", "minecraft:block_interaction_range") with its modifiers, as
     * Pumpkin last sent it; empty if it never did (Pumpkin sends few), when the client uses the player's vanilla base.
     */
    java.util.OptionalDouble attribute(String key);

    /** The round trip of the last keep-alive, in milliseconds; 0 before the first. */
    long pingMillis();

    /** The global block state id at x y z in the player's world, as Pumpkin sent it; 0 (air) where not loaded. */
    int blockAt(int x, int y, int z);

    /** Whether the client has this chunk column. */
    boolean chunkLoaded(int chunkX, int chunkZ);

    /** Whether Grim checks this player now. */
    boolean checked();

    /** Disconnects the player with this message. */
    void kick(String reason);
}
