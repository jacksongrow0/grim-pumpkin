package io.github.jacksongrow0.grimpumpkin.grim;

import ac.grim.grimac.shaded.kyori.adventure.text.Component;
import ac.grim.grimac.shaded.packetevents.protocol.player.GameMode;
import ac.grim.grimac.shaded.packetevents.protocol.player.User;
import ac.grim.grimac.shaded.packetevents.protocol.potion.PotionType;
import io.github.jacksongrow0.grimpumpkin.api.RelayPlayer;
import java.util.UUID;

/** A {@link GrimSession} as extensions see it: read from its {@link SessionState} and {@link ServerWorld}. */
final class PlayerView implements RelayPlayer {
    private final GrimSession session;

    PlayerView(GrimSession session) {
        this.session = session;
    }

    private SessionState state() {
        return session.state;
    }

    @Override public UUID uuid() { return session.uuid(); }
    @Override public String name() { return session.name(); }
    @Override public User user() { return session.user; }
    @Override public int entityId() { return state().join == null ? -1 : state().join.getEntityId(); }
    @Override public double x() { return state().x; }
    @Override public double y() { return state().y; }
    @Override public double z() { return state().z; }
    @Override public float yaw() { return state().yaw; }
    @Override public float pitch() { return state().pitch; }
    @Override public boolean onGround() { return state().onGround; }
    @Override public boolean teleportPending() { return !state().pendingTeleports.isEmpty(); }

    @Override
    public GameMode gameMode() {
        SessionState s = state();
        if (s.gameMode != null) return GameMode.getById((int) s.gameMode.getValue());
        if (s.respawn != null) return s.respawn.getGameMode();
        return s.join == null ? GameMode.SURVIVAL : s.join.getGameMode();
    }

    @Override
    public boolean flying() {
        return mayFly() && state().clientFlying;
    }

    @Override
    public boolean mayFly() {
        var abilities = state().abilities;
        return abilities != null && abilities.isFlightAllowed();
    }

    @Override
    public float health() {
        var health = state().health;
        return health == null ? 20 : health.getHealth();
    }

    @Override
    public int food() {
        var health = state().health;
        return health == null ? 20 : health.getFood();
    }

    @Override
    public int effect(PotionType type) {
        var effect = state().effects.get(type);
        return effect == null ? -1 : effect.getEffectAmplifier();
    }

    @Override
    public java.util.OptionalDouble attribute(String key) {
        String full = key.contains(":") ? key : "minecraft:" + key;
        var property = state().attributes.get(full);
        if (property == null) property = state().attributes.get(key);
        return property == null ? java.util.OptionalDouble.empty() : java.util.OptionalDouble.of(property.calcValue());
    }

    @Override public long pingMillis() { return state().pingMillis; }

    @Override
    public int blockAt(int x, int y, int z) {
        ServerWorld world = session.world();
        return world == null ? 0 : world.blockId(x, y, z);
    }

    @Override public boolean chunkLoaded(int chunkX, int chunkZ) { return session.hasChunk(chunkX, chunkZ); }
    @Override public boolean checked() { return session.checked(); }
    @Override public void kick(String reason) { session.kick(Component.text(reason)); }

    @Override
    public String toString() {
        return "RelayPlayer[" + name() + "]";
    }
}
