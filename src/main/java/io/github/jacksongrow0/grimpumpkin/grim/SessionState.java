package io.github.jacksongrow0.grimpumpkin.grim;

import ac.grim.grimac.shaded.packetevents.event.PacketReceiveEvent;
import ac.grim.grimac.shaded.packetevents.event.PacketSendEvent;
import ac.grim.grimac.shaded.packetevents.protocol.entity.data.EntityData;
import ac.grim.grimac.shaded.packetevents.protocol.packettype.PacketType;
import ac.grim.grimac.shaded.packetevents.protocol.potion.PotionType;
import ac.grim.grimac.shaded.packetevents.protocol.teleport.RelativeFlag;
import ac.grim.grimac.shaded.packetevents.util.Vector3d;
import ac.grim.grimac.shaded.packetevents.wrapper.PacketWrapper;
import ac.grim.grimac.shaded.packetevents.wrapper.play.client.WrapperPlayClientKeepAlive;
import ac.grim.grimac.shaded.packetevents.wrapper.play.client.WrapperPlayClientPlayerAbilities;
import ac.grim.grimac.shaded.packetevents.wrapper.play.client.WrapperPlayClientPlayerFlying;
import ac.grim.grimac.shaded.packetevents.wrapper.play.client.WrapperPlayClientTeleportConfirm;
import ac.grim.grimac.shaded.packetevents.wrapper.play.server.WrapperPlayServerChangeGameState;
import ac.grim.grimac.shaded.packetevents.wrapper.play.server.WrapperPlayServerDestroyEntities;
import ac.grim.grimac.shaded.packetevents.wrapper.play.server.WrapperPlayServerEntityEffect;
import ac.grim.grimac.shaded.packetevents.wrapper.play.server.WrapperPlayServerEntityMetadata;
import ac.grim.grimac.shaded.packetevents.wrapper.play.server.WrapperPlayServerEntityPositionSync;
import ac.grim.grimac.shaded.packetevents.wrapper.play.server.WrapperPlayServerEntityRelativeMove;
import ac.grim.grimac.shaded.packetevents.wrapper.play.server.WrapperPlayServerEntityRelativeMoveAndRotation;
import ac.grim.grimac.shaded.packetevents.wrapper.play.server.WrapperPlayServerEntityTeleport;
import ac.grim.grimac.shaded.packetevents.wrapper.play.server.WrapperPlayServerInitializeWorldBorder;
import ac.grim.grimac.shaded.packetevents.wrapper.play.server.WrapperPlayServerJoinGame;
import ac.grim.grimac.shaded.packetevents.wrapper.play.server.WrapperPlayServerKeepAlive;
import ac.grim.grimac.shaded.packetevents.wrapper.play.server.WrapperPlayServerPlayerAbilities;
import ac.grim.grimac.shaded.packetevents.wrapper.play.server.WrapperPlayServerPlayerPositionAndLook;
import ac.grim.grimac.shaded.packetevents.wrapper.play.server.WrapperPlayServerRemoveEntityEffect;
import ac.grim.grimac.shaded.packetevents.wrapper.play.server.WrapperPlayServerRespawn;
import ac.grim.grimac.shaded.packetevents.wrapper.play.server.WrapperPlayServerSetPassengers;
import ac.grim.grimac.shaded.packetevents.wrapper.play.server.WrapperPlayServerSpawnEntity;
import ac.grim.grimac.shaded.packetevents.wrapper.play.server.WrapperPlayServerUpdateAttributes;
import ac.grim.grimac.shaded.packetevents.wrapper.play.server.WrapperPlayServerUpdateHealth;
import ac.grim.grimac.shaded.packetevents.wrapper.play.server.WrapperPlayServerWorldBorderCenter;
import ac.grim.grimac.shaded.packetevents.wrapper.play.server.WrapperPlayServerWorldBorderSize;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * What Pumpkin has told one player, kept so Grim can start checking them mid-session (a promotion): the packets that
 * set lasting state (the join, abilities, health, effects, attributes, border), every entity they can see where it is
 * now, and where the client is. {@link GrimSession#attach} replays it to Grim alone; the client sees none of it.
 *
 * <p>Blocks come from {@link ServerWorld} and the inventory from Pumpkin (a resend), so neither is kept here.
 * Everything runs on the session's event loop.
 */
final class SessionState {
    /** An entity the player can see: how it was spawned (moved to where it is now) and its metadata, merged. */
    static final class Entity {
        final WrapperPlayServerSpawnEntity spawn;
        final Map<Integer, EntityData<?>> metadata = new LinkedHashMap<>();
        int[] passengers;

        Entity(WrapperPlayServerSpawnEntity spawn) {
            this.spawn = spawn;
        }
    }

    WrapperPlayServerJoinGame join;
    WrapperPlayServerRespawn respawn;
    WrapperPlayServerPlayerAbilities abilities;
    WrapperPlayServerUpdateHealth health;
    WrapperPlayServerChangeGameState gameMode;
    WrapperPlayServerInitializeWorldBorder border;
    final List<PacketWrapper<?>> borderChanges = new ArrayList<>();
    final Map<PotionType, WrapperPlayServerEntityEffect> effects = new LinkedHashMap<>();
    final Map<String, WrapperPlayServerUpdateAttributes.Property> attributes = new LinkedHashMap<>();
    final Map<Integer, Entity> entities = new LinkedHashMap<>();
    int[] ownPassengers;

    // Where the client is, from its moves and the teleports it confirmed.
    double x, y, z;
    float yaw, pitch;
    boolean onGround;
    /** The client's own flight toggle (it says when it starts or stops flying). */
    boolean clientFlying;
    /** The last keep-alive's round trip. */
    volatile long pingMillis;
    private final Map<Long, Long> keepAlives = new LinkedHashMap<>();
    /** Pumpkin's teleports the client hasn't confirmed yet: Grim must start after them. */
    final Set<Integer> pendingTeleports = new HashSet<>();
    private final Map<Integer, WrapperPlayServerPlayerPositionAndLook> teleports = new LinkedHashMap<>();

    private int self() {
        return join == null ? Integer.MIN_VALUE : join.getEntityId();
    }

    /** A packet Pumpkin sent (not one of Grim's). */
    void sent(PacketSendEvent event, PacketType.Play.Server type) {
        switch (type) {
            case JOIN_GAME -> {
                join = new WrapperPlayServerJoinGame(event);
                respawn = null;
                clearWorld();
            }
            case RESPAWN -> {
                respawn = new WrapperPlayServerRespawn(event);
                clearWorld();
            }
            case PLAYER_ABILITIES -> {
                abilities = new WrapperPlayServerPlayerAbilities(event);
                clientFlying = abilities.isFlying();
            }
            case KEEP_ALIVE -> {
                if (keepAlives.size() > 16) keepAlives.remove(keepAlives.keySet().iterator().next());
                keepAlives.put(new WrapperPlayServerKeepAlive(event).getId(), System.nanoTime());
            }
            case UPDATE_HEALTH -> health = new WrapperPlayServerUpdateHealth(event);
            case CHANGE_GAME_STATE -> {
                var change = new WrapperPlayServerChangeGameState(event);
                if (change.getReason() == WrapperPlayServerChangeGameState.Reason.CHANGE_GAME_MODE) gameMode = change;
            }
            case INITIALIZE_WORLD_BORDER -> {
                border = new WrapperPlayServerInitializeWorldBorder(event);
                borderChanges.clear();
            }
            case WORLD_BORDER_CENTER -> borderChanges.add(new WrapperPlayServerWorldBorderCenter(event));
            case WORLD_BORDER_SIZE -> borderChanges.add(new WrapperPlayServerWorldBorderSize(event));
            case ENTITY_EFFECT -> {
                var effect = new WrapperPlayServerEntityEffect(event);
                if (effect.getEntityId() == self()) effects.put(effect.getPotionType(), effect);
            }
            case REMOVE_ENTITY_EFFECT -> {
                var removed = new WrapperPlayServerRemoveEntityEffect(event);
                if (removed.getEntityId() == self()) effects.remove(removed.getPotionType());
            }
            case UPDATE_ATTRIBUTES -> {
                var update = new WrapperPlayServerUpdateAttributes(event);
                if (update.getEntityId() == self()) {
                    for (var property : update.getProperties()) attributes.put(property.getKey(), property);
                }
            }
            case SPAWN_ENTITY -> {
                var spawn = new WrapperPlayServerSpawnEntity(event);
                entities.put(spawn.getEntityId(), new Entity(spawn));
            }
            case ENTITY_RELATIVE_MOVE -> {
                var move = new WrapperPlayServerEntityRelativeMove(event);
                moveBy(move.getEntityId(), move.getDeltaX(), move.getDeltaY(), move.getDeltaZ());
            }
            case ENTITY_RELATIVE_MOVE_AND_ROTATION -> {
                var move = new WrapperPlayServerEntityRelativeMoveAndRotation(event);
                moveBy(move.getEntityId(), move.getDeltaX(), move.getDeltaY(), move.getDeltaZ());
            }
            case ENTITY_TELEPORT -> {
                var teleport = new WrapperPlayServerEntityTeleport(event);
                moveTo(teleport.getEntityId(), teleport.getPosition());
            }
            case ENTITY_POSITION_SYNC -> {
                var sync = new WrapperPlayServerEntityPositionSync(event);
                moveTo(sync.getId(), sync.getValues().getPosition());
            }
            case DESTROY_ENTITIES -> {
                for (int id : new WrapperPlayServerDestroyEntities(event).getEntityIds()) entities.remove(id);
            }
            case ENTITY_METADATA -> {
                var metadata = new WrapperPlayServerEntityMetadata(event);
                Entity entity = entities.get(metadata.getEntityId());
                if (entity != null) {
                    for (EntityData<?> data : metadata.getEntityMetadata()) entity.metadata.put(data.getIndex(), data);
                }
            }
            case SET_PASSENGERS -> {
                var passengers = new WrapperPlayServerSetPassengers(event);
                Entity entity = entities.get(passengers.getEntityId());
                if (entity != null) entity.passengers = passengers.getPassengers();
            }
            case PLAYER_POSITION_AND_LOOK -> {
                var teleport = new WrapperPlayServerPlayerPositionAndLook(event);
                pendingTeleports.add(teleport.getTeleportId());
                teleports.put(teleport.getTeleportId(), teleport);
            }
            default -> {}
        }
    }

    /** A packet the client sent that Pumpkin will see. */
    void received(PacketReceiveEvent event, PacketType.Play.Client type) {
        switch (type) {
            case PLAYER_POSITION, PLAYER_POSITION_AND_ROTATION, PLAYER_ROTATION, PLAYER_FLYING -> {
                var move = new WrapperPlayClientPlayerFlying(event);
                onGround = move.isOnGround();
                if (move.hasPositionChanged()) {
                    x = move.getLocation().getX();
                    y = move.getLocation().getY();
                    z = move.getLocation().getZ();
                }
                if (move.hasRotationChanged()) {
                    yaw = move.getLocation().getYaw();
                    pitch = move.getLocation().getPitch();
                }
            }
            case KEEP_ALIVE -> {
                Long sent = keepAlives.remove(new WrapperPlayClientKeepAlive(event).getId());
                if (sent != null) pingMillis = (System.nanoTime() - sent) / 1_000_000;
            }
            case PLAYER_ABILITIES -> clientFlying = new WrapperPlayClientPlayerAbilities(event).isFlying();
            case TELEPORT_CONFIRM -> {
                int id = new WrapperPlayClientTeleportConfirm(event).getTeleportId();
                pendingTeleports.remove(id);
                var teleport = teleports.remove(id);
                if (teleport != null) arrive(teleport);
            }
            default -> {}
        }
    }

    /** Where a confirmed teleport put the client. */
    private void arrive(WrapperPlayServerPlayerPositionAndLook teleport) {
        RelativeFlag flags = teleport.getRelativeFlags();
        x = flags.has(RelativeFlag.X) ? x + teleport.getX() : teleport.getX();
        y = flags.has(RelativeFlag.Y) ? y + teleport.getY() : teleport.getY();
        z = flags.has(RelativeFlag.Z) ? z + teleport.getZ() : teleport.getZ();
        yaw = flags.has(RelativeFlag.YAW) ? yaw + teleport.getYaw() : teleport.getYaw();
        pitch = flags.has(RelativeFlag.PITCH) ? pitch + teleport.getPitch() : teleport.getPitch();
    }

    private void moveBy(int id, double dx, double dy, double dz) {
        Entity entity = entities.get(id);
        if (entity == null) return;
        Vector3d at = entity.spawn.getPosition();
        entity.spawn.setPosition(new Vector3d(at.getX() + dx, at.getY() + dy, at.getZ() + dz));
    }

    private void moveTo(int id, Vector3d to) {
        Entity entity = entities.get(id);
        if (entity != null) entity.spawn.setPosition(to);
    }

    /** A join or respawn: the client drops its entities (and the server resends what it needs). */
    private void clearWorld() {
        entities.clear();
        effects.clear();
        attributes.clear();
        teleports.clear();
        pendingTeleports.clear();
    }
}
