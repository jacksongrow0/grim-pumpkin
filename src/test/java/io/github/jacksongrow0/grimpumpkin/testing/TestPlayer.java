package io.github.jacksongrow0.grimpumpkin.testing;

import ac.grim.grimac.shaded.packetevents.protocol.packettype.PacketType;
import ac.grim.grimac.shaded.packetevents.protocol.player.ClientVersion;
import io.github.jacksongrow0.grimpumpkin.protocol.Wire;
import io.netty.buffer.ByteBuf;
import java.io.IOException;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * A headless player that logs in the way Velocity hands one to a backend (modern forwarding, signed with the shared
 * secret), finishes configuration, and answers what a vanilla client must in play: teleports, keep-alives, pings and
 * chunk batches.
 */
public final class TestPlayer implements AutoCloseable {
    public final String name;
    public final UUID id;
    private final ClientVersion version;
    private final Conn conn;

    public final AtomicInteger chunks = new AtomicInteger();
    public final AtomicInteger teleports = new AtomicInteger();
    /** Teleports with Grim's ids (its setbacks: the sign bit set; Pumpkin's count up from 0). */
    public final AtomicInteger setbacks = new AtomicInteger();
    public volatile boolean joined;
    public volatile int entityId;
    public volatile float health = 20;
    /** Absolute positions Pumpkin broadcast for other entities (Entity Position Sync: moves of 8+ blocks), by id. */
    public final Map<Integer, List<double[]>> syncs = new ConcurrentHashMap<>();
    public volatile String disconnect;
    public volatile double x, y, z;
    public volatile float yaw, pitch;
    /** Where the last setback (a teleport of Grim's, negative id) put the player, for diagnosis. */
    public volatile String lastSetback;
    /** System chat (as raw text: component NBT keeps plain strings readable), command trees and completions seen. */
    public final List<String> chat = new CopyOnWriteArrayList<>();
    public volatile String commandTree = "";
    public final List<String> completions = new CopyOnWriteArrayList<>();
    /** Full player-inventory contents received (Set Container Content for window 0). */
    public final AtomicInteger inventoryResends = new AtomicInteger();

    public TestPlayer(String host, int port, int protocol, String name, String secret) throws IOException {
        this.name = name;
        this.id = offlineId(name);
        this.version = ClientVersion.getById(protocol);
        this.conn = new Conn(new Socket(host, port));
        login(host, port, protocol, secret);
    }

    /** The UUID an offline-mode player of that name has (what the tests forward through Velocity's handshake). */
    public static UUID offlineId(String name) {
        return UUID.nameUUIDFromBytes(("OfflinePlayer:" + name).getBytes(StandardCharsets.UTF_8));
    }

    private int id(PacketType.Configuration.Server type) {
        return type.getId(version);
    }

    private int id(PacketType.Configuration.Client type) {
        return type.getId(version);
    }

    private int id(PacketType.Play.Server type) {
        return type.getId(version);
    }

    private int id(PacketType.Play.Client type) {
        return type.getId(version);
    }

    private void login(String host, int port, int protocol, String secret) throws IOException {
        ByteBuf handshake = Conn.buf();
        Wire.writeVarInt(handshake, protocol);
        Wire.writeString(handshake, host);
        handshake.writeShort(port);
        Wire.writeVarInt(handshake, 2);
        conn.send(0x00, handshake);
        ByteBuf start = Conn.buf();
        Wire.writeString(start, name);
        Wire.writeUuid(start, id);
        conn.send(0x00, start);

        while (true) {
            Conn.Packet p = conn.read();
            switch (p.id()) {
                case 0x00 -> throw new IOException("Disconnected during login: " + Wire.readString(p.body(), 262144));
                case 0x03 -> conn.threshold(Wire.readVarInt(p.body())); // Set Compression
                case 0x04 -> answerForwarding(p.body(), secret); // Login Plugin Request
                case 0x02 -> { // Login Success
                    conn.send(0x03); // Login Acknowledged
                    configure();
                    return;
                }
                default -> throw new IOException("Unexpected login packet " + p.id());
            }
        }
    }

    /** Velocity's modern forwarding, version 1: HMAC-SHA256 over address, profile and properties. */
    private void answerForwarding(ByteBuf request, String secret) throws IOException {
        int message = Wire.readVarInt(request);
        String channel = Wire.readString(request, 32767);
        ByteBuf response = Conn.buf();
        Wire.writeVarInt(response, message);
        if (!channel.equals("velocity:player_info")) {
            response.writeBoolean(false);
            conn.send(0x02, response);
            return;
        }
        ByteBuf data = Conn.buf();
        Wire.writeVarInt(data, 1);
        Wire.writeString(data, "127.0.0.1");
        Wire.writeUuid(data, id);
        Wire.writeString(data, name);
        Wire.writeVarInt(data, 0); // No skin properties.
        byte[] payload = new byte[data.readableBytes()];
        data.readBytes(payload);
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            response.writeBoolean(true);
            response.writeBytes(mac.doFinal(payload));
            response.writeBytes(payload);
        } catch (java.security.GeneralSecurityException e) {
            throw new IOException(e);
        }
        conn.send(0x02, response);
    }

    private void configure() throws IOException {
        while (true) {
            Conn.Packet p = conn.read();
            int id = p.id();
            if (id == id(PacketType.Configuration.Server.SELECT_KNOWN_PACKS)) {
                ByteBuf none = Conn.buf();
                Wire.writeVarInt(none, 0); // Know no packs: the server sends every registry in full.
                conn.send(id(PacketType.Configuration.Client.SELECT_KNOWN_PACKS), none);
            } else if (id == id(PacketType.Configuration.Server.KEEP_ALIVE)) {
                ByteBuf back = Conn.buf();
                back.writeLong(p.body().readLong());
                conn.send(id(PacketType.Configuration.Client.KEEP_ALIVE), back);
            } else if (id == id(PacketType.Configuration.Server.PING)) {
                ByteBuf back = Conn.buf();
                back.writeInt(p.body().readInt());
                conn.send(id(PacketType.Configuration.Client.PONG), back);
            } else if (id == id(PacketType.Configuration.Server.CODE_OF_CONDUCT)) {
                conn.send(id(PacketType.Configuration.Client.ACCEPT_CODE_OF_CONDUCT));
            } else if (id == id(PacketType.Configuration.Server.DISCONNECT)) {
                throw new IOException("Disconnected during configuration");
            } else if (id == id(PacketType.Configuration.Server.CONFIGURATION_END)) {
                conn.send(id(PacketType.Configuration.Client.CONFIGURATION_END_ACK));
                return;
            }
        }
    }

    /**
     * Turns the head (a rotation-only movement packet). Any pitch goes out as given, including ones a vanilla client
     * can't send (beyond ±90). Safe to call while {@link #play} runs on another thread.
     */
    public void look(float yaw, float pitch) throws IOException {
        look(yaw, pitch, false);
    }

    /** As {@link #look(float, float)}, saying whether the player is on the ground (a player standing still is). */
    public void look(float yaw, float pitch, boolean onGround) throws IOException {
        ByteBuf rotation = Conn.buf();
        rotation.writeFloat(yaw).writeFloat(pitch);
        rotation.writeByte(onGround ? 1 : 0); // No horizontal collision.
        conn.send(id(PacketType.Play.Client.PLAYER_ROTATION), rotation);
        this.yaw = yaw;
        this.pitch = pitch;
    }

    /** Moves to x, y, z (a position-only movement packet), as fast as asked: nothing checks it here. */
    public void move(double x, double y, double z, boolean onGround) throws IOException {
        ByteBuf move = Conn.buf();
        move.writeDouble(x).writeDouble(y).writeDouble(z);
        move.writeByte(onGround ? 1 : 0);
        conn.send(id(PacketType.Play.Client.PLAYER_POSITION), move);
        this.x = x;
        this.y = y;
        this.z = z;
    }

    /**
     * Falls straight down to {@code groundY} as a vanilla client does, a tick every 50 ms: move by the velocity, then
     * gravity (0.08) and drag (0.98f); a position packet whenever the position changed, and the tick's end.
     * {@code claimOnGround}: say "on the ground" all the way down (a NoFall cheat) instead of only on landing.
     */
    public void fall(double groundY, boolean claimOnGround) throws IOException, InterruptedException {
        double vy = 0;
        while (true) {
            if (Math.abs(vy) < 0.003) vy = 0;
            double next = y + vy;
            boolean landed = next <= groundY;
            if (landed) {
                next = groundY;
                vy = 0; // Landing stops the fall.
            }
            boolean moved = Math.abs(next - y) > 2.0E-4;
            vy = (vy - 0.08) * (double) 0.98F;
            if (moved) move(x, next, z, landed || claimOnGround);
            tickEnd();
            Thread.sleep(50);
            if (landed) return;
        }
    }

    /** The end of a client tick (sent every tick since 1.21.2), which Grim counts ticks by. */
    public void tickEnd() throws IOException {
        conn.send(id(PacketType.Play.Client.CLIENT_TICK_END));
    }

    /** Runs a command, as typed after the slash (an unsigned command: no signed arguments). */
    /** A plugin message on {@code channel}, as a proxy's plugin would send for the player. */
    public void pluginMessage(String channel, byte[] data) throws IOException {
        ByteBuf body = Conn.buf();
        Wire.writeString(body, channel);
        body.writeBytes(data);
        conn.send(id(PacketType.Play.Client.PLUGIN_MESSAGE), body);
    }

    public void command(String line) throws IOException {
        ByteBuf body = Conn.buf();
        Wire.writeString(body, line);
        conn.send(id(PacketType.Play.Client.CHAT_COMMAND_UNSIGNED), body);
    }

    /** Asks for completions of {@code text} (with its slash); they arrive in {@link #completions}. */
    public void complete(String text) throws IOException {
        ByteBuf body = Conn.buf();
        Wire.writeVarInt(body, 1); // Transaction id.
        Wire.writeString(body, text);
        conn.send(id(PacketType.Play.Client.TAB_COMPLETE), body);
    }

    public boolean saw(String text) {
        return chat.stream().anyMatch(line -> line.contains(text));
    }

    private static String raw(ByteBuf body) {
        return body.toString(StandardCharsets.ISO_8859_1);
    }

    /** Plays for {@code millis}: answers the server until then, or until it disconnects the player. */
    public void play(long millis) throws IOException {
        long end = System.currentTimeMillis() + millis;
        while (System.currentTimeMillis() < end && disconnect == null) {
            Conn.Packet p;
            try {
                p = conn.read();
            } catch (java.net.SocketTimeoutException e) {
                continue;
            }
            int id = p.id();
            if (id == id(PacketType.Play.Server.JOIN_GAME)) {
                entityId = p.body().readInt();
                joined = true;
            } else if (id == id(PacketType.Play.Server.ENTITY_POSITION_SYNC)) {
                ByteBuf in = p.body();
                int entity = Wire.readVarInt(in);
                syncs.computeIfAbsent(entity, k -> new CopyOnWriteArrayList<>())
                        .add(new double[] {in.readDouble(), in.readDouble(), in.readDouble()});
            } else if (id == id(PacketType.Play.Server.UPDATE_HEALTH)) {
                health = p.body().readFloat();
            } else if (id == id(PacketType.Play.Server.PLAYER_POSITION_AND_LOOK)) {
                ByteBuf in = p.body();
                int teleport = Wire.readVarInt(in);
                if (teleport < 0) setbacks.incrementAndGet();
                double x = in.readDouble(), y = in.readDouble(), z = in.readDouble();
                in.skipBytes(3 * Double.BYTES); // Velocity.
                float yaw = in.readFloat(), pitch = in.readFloat();
                int relative = in.readInt();
                this.x = (relative & 0x01) != 0 ? this.x + x : x;
                this.y = (relative & 0x02) != 0 ? this.y + y : y;
                this.z = (relative & 0x04) != 0 ? this.z + z : z;
                this.yaw = (relative & 0x08) != 0 ? this.yaw + yaw : yaw;
                this.pitch = (relative & 0x10) != 0 ? this.pitch + pitch : pitch;
                if (teleport < 0) lastSetback = "%.2f %.2f %.2f (relative %d)".formatted(this.x, this.y, this.z, relative);
                // Since 26.3 the confirmation carries where the client ended up.
                ByteBuf confirm = Conn.buf();
                Wire.writeVarInt(confirm, teleport);
                confirm.writeDouble(this.x).writeDouble(this.y).writeDouble(this.z);
                confirm.writeFloat(this.yaw).writeFloat(this.pitch);
                conn.send(id(PacketType.Play.Client.TELEPORT_CONFIRM), confirm);
                if (teleports.getAndIncrement() == 0) conn.send(id(PacketType.Play.Client.PLAYER_LOADED));
            } else if (id == id(PacketType.Play.Server.KEEP_ALIVE)) {
                ByteBuf back = Conn.buf();
                back.writeLong(p.body().readLong());
                conn.send(id(PacketType.Play.Client.KEEP_ALIVE), back);
            } else if (id == id(PacketType.Play.Server.PING)) {
                ByteBuf back = Conn.buf();
                back.writeInt(p.body().readInt());
                conn.send(id(PacketType.Play.Client.PONG), back);
            } else if (id == id(PacketType.Play.Server.CHUNK_DATA)) {
                chunks.incrementAndGet();
            } else if (id == id(PacketType.Play.Server.CHUNK_BATCH_END)) {
                ByteBuf ack = Conn.buf();
                ack.writeFloat(25f); // Chunks per tick the client could take.
                conn.send(id(PacketType.Play.Client.CHUNK_BATCH_ACK), ack);
            } else if (id == id(PacketType.Play.Server.SYSTEM_CHAT_MESSAGE)) {
                chat.add(raw(p.body()));
            } else if (id == id(PacketType.Play.Server.DECLARE_COMMANDS)) {
                commandTree = raw(p.body());
            } else if (id == id(PacketType.Play.Server.TAB_COMPLETE)) {
                completions.add(raw(p.body()));
            } else if (id == id(PacketType.Play.Server.WINDOW_ITEMS)) {
                if (Wire.readVarInt(p.body()) == 0) inventoryResends.incrementAndGet();
            } else if (id == id(PacketType.Play.Server.DISCONNECT)) {
                disconnect = "kicked: " + raw(p.body());
            }
        }
    }

    @Override
    public void close() {
        conn.close();
    }
}
