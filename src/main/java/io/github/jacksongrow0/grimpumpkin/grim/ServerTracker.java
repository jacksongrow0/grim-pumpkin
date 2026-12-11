package io.github.jacksongrow0.grimpumpkin.grim;

import ac.grim.grimac.shaded.packetevents.event.PacketListener;
import ac.grim.grimac.shaded.packetevents.event.PacketReceiveEvent;
import ac.grim.grimac.shaded.packetevents.event.PacketSendEvent;
import ac.grim.grimac.shaded.packetevents.protocol.packettype.PacketType;
import ac.grim.grimac.shaded.packetevents.protocol.packettype.PacketTypeCommon;
import ac.grim.grimac.shaded.packetevents.protocol.player.ClientVersion;
import ac.grim.grimac.shaded.packetevents.util.Vector3i;
import ac.grim.grimac.shaded.packetevents.wrapper.play.client.WrapperPlayClientCreativeInventoryAction;
import ac.grim.grimac.shaded.packetevents.wrapper.play.client.WrapperPlayClientHeldItemChange;
import ac.grim.grimac.shaded.packetevents.wrapper.play.client.WrapperPlayClientPlayerInput;
import ac.grim.grimac.shaded.packetevents.wrapper.play.server.WrapperPlayServerBlockChange;
import ac.grim.grimac.shaded.packetevents.wrapper.play.server.WrapperPlayServerChunkData;
import ac.grim.grimac.shaded.packetevents.wrapper.play.server.WrapperPlayServerHeldItemChange;
import ac.grim.grimac.shaded.packetevents.wrapper.play.server.WrapperPlayServerJoinGame;
import ac.grim.grimac.shaded.packetevents.wrapper.play.server.WrapperPlayServerMultiBlockChange;
import ac.grim.grimac.shaded.packetevents.wrapper.play.server.WrapperPlayServerOpenHorseWindow;
import ac.grim.grimac.shaded.packetevents.wrapper.play.server.WrapperPlayServerOpenWindow;
import ac.grim.grimac.shaded.packetevents.wrapper.play.server.WrapperPlayServerRespawn;
import ac.grim.grimac.shaded.packetevents.wrapper.play.server.WrapperPlayServerSetPlayerInventory;
import ac.grim.grimac.shaded.packetevents.wrapper.play.server.WrapperPlayServerSetSlot;
import ac.grim.grimac.shaded.packetevents.wrapper.play.server.WrapperPlayServerUnloadChunk;
import ac.grim.grimac.shaded.packetevents.wrapper.play.server.WrapperPlayServerWindowItems;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Keeps the server's side of what Grim asks a platform for, from the packets the relay carries: each world's blocks
 * ({@link ServerWorld}), each player's inventory ({@link ServerInventory}) and movement input. Runs last
 * (PacketEvents' MONITOR priority), after Grim, on packets that go through.
 */
final class ServerTracker implements PacketListener {
    private final ClientVersion version;
    private final Map<String, ServerWorld> worlds = new ConcurrentHashMap<>();

    ServerTracker(ClientVersion version) {
        this.version = version;
    }

    private ServerWorld world(GrimSession session, String name, int minY) {
        // One relay could front several Pumpkin servers: a world is Pumpkin's address and the world's name.
        String key = session.session.server().remoteAddress() + "|" + name;
        return worlds.computeIfAbsent(key, k -> new ServerWorld(k, name, minY, version));
    }

    @Override
    public void onPacketSend(PacketSendEvent event) {
        if (event.isCancelled()) return;
        PacketTypeCommon type = event.getPacketType();
        if (!(type instanceof PacketType.Play.Server server)) return;
        GrimSession session = GrimSession.of(event.getChannel());
        if (session == null || session.replaying) return;
        ServerInventory inventory = session.inventory;
        session.state.sent(event, server);
        switch (server) {
            case JOIN_GAME -> {
                WrapperPlayServerJoinGame join = new WrapperPlayServerJoinGame(event);
                session.enterWorld(world(session, join.getWorldName(), event.getUser().getMinWorldHeight()));
            }
            case RESPAWN -> {
                WrapperPlayServerRespawn respawn = new WrapperPlayServerRespawn(event);
                String name = respawn.getWorldName().orElse(null);
                ServerWorld current = session.world();
                if (name != null && (current == null || !current.getName().equals(name))) {
                    session.enterWorld(world(session, name, event.getUser().getMinWorldHeight()));
                }
            }
            case CHUNK_DATA -> {
                var column = new WrapperPlayServerChunkData(event).getColumn();
                event.setLastUsedWrapper(null); // Grim reads chunks itself; don't hand it this decode.
                session.chunkLoaded(column.getX(), column.getZ(), column.getChunks());
            }
            case UNLOAD_CHUNK -> {
                WrapperPlayServerUnloadChunk unload = new WrapperPlayServerUnloadChunk(event);
                session.chunkUnloaded(unload.getChunkX(), unload.getChunkZ());
            }
            case BLOCK_CHANGE -> {
                ServerWorld world = session.world();
                if (world == null) return;
                WrapperPlayServerBlockChange change = new WrapperPlayServerBlockChange(event);
                Vector3i at = change.getBlockPosition();
                world.setBlock(at.getX(), at.getY(), at.getZ(), change.getBlockId());
            }
            case MULTI_BLOCK_CHANGE -> {
                ServerWorld world = session.world();
                if (world == null) return;
                for (var block : new WrapperPlayServerMultiBlockChange(event).getBlocks()) {
                    world.setBlock(block.getX(), block.getY(), block.getZ(), block.getBlockId());
                }
            }
            case WINDOW_ITEMS -> {
                WrapperPlayServerWindowItems items = new WrapperPlayServerWindowItems(event);
                inventory.windowItems(items.getWindowId(), items.getStateId(), items.getItems());
            }
            case SET_SLOT -> {
                WrapperPlayServerSetSlot slot = new WrapperPlayServerSetSlot(event);
                inventory.setSlot(slot.getWindowId(), slot.getStateId(), slot.getSlot(), slot.getItem());
            }
            case SET_PLAYER_INVENTORY -> {
                WrapperPlayServerSetPlayerInventory slot = new WrapperPlayServerSetPlayerInventory(event);
                inventory.setInventorySlot(slot.getSlot(), slot.getStack());
            }
            case HELD_ITEM_CHANGE -> inventory.held(new WrapperPlayServerHeldItemChange(event).getSlot());
            case OPEN_WINDOW -> {
                WrapperPlayServerOpenWindow open = new WrapperPlayServerOpenWindow(event);
                inventory.opened(open.getContainerId(), open.getType());
            }
            case OPEN_HORSE_WINDOW -> inventory.opened(new WrapperPlayServerOpenHorseWindow(event).getWindowId(), -1);
            case CLOSE_WINDOW -> inventory.closed();
            default -> {}
        }
    }

    @Override
    public void onPacketReceive(PacketReceiveEvent event) {
        if (event.isCancelled()) return;
        if (!(event.getPacketType() instanceof PacketType.Play.Client client)) return;
        GrimSession session = GrimSession.of(event.getChannel());
        if (session == null) return;
        session.state.received(event, client);
        switch (client) {
            case HELD_ITEM_CHANGE -> session.inventory.held(new WrapperPlayClientHeldItemChange(event).getSlot());
            case CREATIVE_INVENTORY_ACTION -> {
                WrapperPlayClientCreativeInventoryAction set = new WrapperPlayClientCreativeInventoryAction(event);
                session.inventory.creativeSet(set.getSlot(), set.getItemStack());
            }
            case CLOSE_WINDOW -> session.inventory.closed();
            case PLAYER_INPUT -> session.input(new WrapperPlayClientPlayerInput(event));
            default -> {}
        }
    }
}
