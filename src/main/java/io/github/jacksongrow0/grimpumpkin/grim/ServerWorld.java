package io.github.jacksongrow0.grimpumpkin.grim;

import ac.grim.grimac.platform.api.world.PlatformChunk;
import ac.grim.grimac.platform.api.world.PlatformWorld;
import ac.grim.grimac.shaded.packetevents.protocol.player.ClientVersion;
import ac.grim.grimac.shaded.packetevents.protocol.world.chunk.BaseChunk;
import ac.grim.grimac.shaded.packetevents.protocol.stream.NetStreamInput;
import ac.grim.grimac.shaded.packetevents.protocol.stream.NetStreamOutput;
import ac.grim.grimac.shaded.packetevents.protocol.world.chunk.impl.v_1_18.Chunk_v1_18;
import ac.grim.grimac.shaded.packetevents.protocol.world.chunk.palette.DataPalette;
import ac.grim.grimac.shaded.packetevents.protocol.world.chunk.palette.PaletteType;
import ac.grim.grimac.shaded.packetevents.protocol.world.states.WrappedBlockState;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Pumpkin's blocks for one world, as Pumpkin sent them: chunks, block updates, unloads. Pumpkin sends every change to
 * everyone viewing the chunk, the player who made it included, so this is the server's world wherever a player can
 * see. Grim reads it (as Bukkit's world) to resync blocks a client got wrong.
 *
 * <p>Shared by everyone in the world: a column stays while at least one player has it loaded. Written from the
 * sessions' event loops, read from Grim's threads; each column is its own lock.
 */
final class ServerWorld implements PlatformWorld {
    private static final class Column {
        BaseChunk[] sections;
        int viewers;
    }

    private final String name;
    private final UUID id;
    private final ClientVersion version;
    private final int minSection;
    private final Map<Long, Column> columns = new ConcurrentHashMap<>();

    ServerWorld(String key, String name, int minY, ClientVersion version) {
        this.name = name;
        this.id = UUID.nameUUIDFromBytes(("grim-pumpkin:" + key).getBytes(StandardCharsets.UTF_8));
        this.version = version;
        this.minSection = minY >> 4;
    }

    private static long key(int chunkX, int chunkZ) {
        return ((long) chunkX << 32) | (chunkZ & 0xFFFFFFFFL);
    }

    /** A player got (or got again) the column at chunkX, chunkZ. {@code newViewer} if they didn't have it loaded. */
    void load(int chunkX, int chunkZ, BaseChunk[] sections, boolean newViewer) {
        BaseChunk[] stored = new BaseChunk[sections.length];
        for (int i = 0; i < sections.length; i++) {
            // Blocks only, as Grim keeps them: biomes aren't needed and cost memory.
            if (sections[i] instanceof Chunk_v1_18 section) {
                stored[i] = new Chunk_v1_18(section.getBlockCount(), section.getFluidCount(), section.getChunkData(), null);
            } else {
                stored[i] = sections[i];
            }
        }
        columns.compute(key(chunkX, chunkZ), (k, column) -> {
            if (column == null) column = new Column();
            synchronized (column) {
                column.sections = stored;
                if (newViewer) column.viewers++;
            }
            return column;
        });
    }

    /** A player unloaded the column (or left the world); the last one out drops it. */
    void release(int chunkX, int chunkZ) {
        columns.computeIfPresent(key(chunkX, chunkZ), (k, column) -> {
            synchronized (column) {
                return --column.viewers <= 0 ? null : column;
            }
        });
    }

    void setBlock(int x, int y, int z, int blockId) {
        Column column = columns.get(key(x >> 4, z >> 4));
        if (column == null) return;
        synchronized (column) {
            int section = (y >> 4) - minSection;
            if (section < 0 || section >= column.sections.length) return;
            BaseChunk chunk = column.sections[section];
            if (chunk == null) {
                if (blockId == 0) return;
                chunk = column.sections[section] = new Chunk_v1_18();
            }
            chunk.set(x & 15, y & 15, z & 15, blockId);
        }
    }

    /** The global block state id at x, y, z; 0 (air) where nothing is loaded. */
    int blockId(int x, int y, int z) {
        Column column = columns.get(key(x >> 4, z >> 4));
        if (column == null) return 0;
        synchronized (column) {
            int section = (y >> 4) - minSection;
            if (section < 0 || section >= column.sections.length || column.sections[section] == null) return 0;
            return column.sections[section].getBlockId(x & 15, y & 15, z & 15);
        }
    }

    /**
     * A copy of the column's sections Grim may keep and change (its own world copy, for a promotion); null if the
     * relay doesn't hold the column. Empty sections stay null.
     */
    BaseChunk[] copyColumn(int chunkX, int chunkZ) {
        Column column = columns.get(key(chunkX, chunkZ));
        if (column == null) return null;
        synchronized (column) {
            BaseChunk[] copy = new BaseChunk[column.sections.length];
            for (int i = 0; i < copy.length; i++) {
                if (column.sections[i] instanceof Chunk_v1_18 section && !section.isEmpty()) copy[i] = copy(section);
            }
            return copy;
        }
    }

    /** Through PacketEvents' own palette format, so the copy shares nothing. */
    private static Chunk_v1_18 copy(Chunk_v1_18 section) {
        var bytes = new java.io.ByteArrayOutputStream();
        DataPalette.write(new NetStreamOutput(bytes), section.getChunkData());
        DataPalette blocks = DataPalette.read(new NetStreamInput(new java.io.ByteArrayInputStream(bytes.toByteArray())),
                PaletteType.CHUNK);
        return new Chunk_v1_18(section.getBlockCount(), section.getFluidCount(), blocks, null);
    }

    int loadedColumns() {
        return columns.size();
    }

    @Override public boolean isChunkLoaded(int chunkX, int chunkZ) { return columns.containsKey(key(chunkX, chunkZ)); }
    @Override public WrappedBlockState getBlockAt(int x, int y, int z) { return WrappedBlockState.getByGlobalId(version, blockId(x, y, z)); }
    @Override public String getName() { return name; }
    @Override public UUID getUID() { return id; }
    @Override public boolean isLoaded() { return true; }

    /** Grim passes x and z within the chunk and y as the world's. */
    @Override
    public PlatformChunk getChunkAt(int chunkX, int chunkZ) {
        return (x, y, z) -> blockId((chunkX << 4) | (x & 15), y, (chunkZ << 4) | (z & 15));
    }
}
