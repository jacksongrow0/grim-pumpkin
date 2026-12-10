package io.github.jacksongrow0.grimpumpkin.protocol;

import io.netty.buffer.ByteBuf;
import io.netty.handler.codec.CorruptedFrameException;
import java.nio.charset.StandardCharsets;
import java.util.UUID;

/** Minecraft's wire types: VarInts, strings and UUIDs on Netty buffers. */
public final class Wire {
    private Wire() {}

    /** Reads a VarInt, or throws if it runs past five bytes. */
    public static int readVarInt(ByteBuf in) {
        int value = 0;
        for (int i = 0; i < 5; i++) {
            byte b = in.readByte();
            value |= (b & 0x7F) << (i * 7);
            if ((b & 0x80) == 0) return value;
        }
        throw new CorruptedFrameException("VarInt longer than 5 bytes");
    }

    /**
     * Reads a VarInt if the buffer holds all of it: its value, or -1 with the reader index unchanged when more bytes
     * are needed. Only for non-negative values (lengths).
     */
    public static int tryReadVarInt(ByteBuf in) {
        int start = in.readerIndex();
        int value = 0;
        for (int i = 0; i < 5; i++) {
            if (!in.isReadable()) {
                in.readerIndex(start);
                return -1;
            }
            byte b = in.readByte();
            value |= (b & 0x7F) << (i * 7);
            if ((b & 0x80) == 0) return value;
        }
        throw new CorruptedFrameException("VarInt longer than 5 bytes");
    }

    public static void writeVarInt(ByteBuf out, int value) {
        while ((value & ~0x7F) != 0) {
            out.writeByte((value & 0x7F) | 0x80);
            value >>>= 7;
        }
        out.writeByte(value);
    }

    public static int varIntSize(int value) {
        int size = 1;
        while ((value & ~0x7F) != 0) {
            size++;
            value >>>= 7;
        }
        return size;
    }

    public static String readString(ByteBuf in, int maxChars) {
        int bytes = readVarInt(in);
        if (bytes < 0 || bytes > maxChars * 3) throw new CorruptedFrameException("String of " + bytes + " bytes");
        String s = in.readCharSequence(bytes, StandardCharsets.UTF_8).toString();
        if (s.length() > maxChars) throw new CorruptedFrameException("String longer than " + maxChars);
        return s;
    }

    public static void writeString(ByteBuf out, String s) {
        byte[] bytes = s.getBytes(StandardCharsets.UTF_8);
        writeVarInt(out, bytes.length);
        out.writeBytes(bytes);
    }

    public static UUID readUuid(ByteBuf in) {
        return new UUID(in.readLong(), in.readLong());
    }

    public static void writeUuid(ByteBuf out, UUID id) {
        out.writeLong(id.getMostSignificantBits());
        out.writeLong(id.getLeastSignificantBits());
    }
}
