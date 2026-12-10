package io.github.jacksongrow0.grimpumpkin.protocol;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.github.jacksongrow0.grimpumpkin.testing.Conn;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.DecoderException;
import org.junit.jupiter.api.Test;

class CodecTest {
    @Test
    void varIntsRoundTrip() {
        for (int v : new int[] {0, 1, 127, 128, 255, 25565, 2097151, Integer.MAX_VALUE, -1, Integer.MIN_VALUE}) {
            ByteBuf buf = Unpooled.buffer();
            Wire.writeVarInt(buf, v);
            assertEquals(Wire.varIntSize(v), buf.readableBytes());
            assertEquals(v, Wire.readVarInt(buf));
        }
    }

    @Test
    void framesSplitAndJoinedAcrossReads() {
        EmbeddedChannel ch = new EmbeddedChannel(new FrameCodec());
        ByteBuf wire = Unpooled.buffer();
        for (int size : new int[] {0, 1, 300, 70_000}) {
            Wire.writeVarInt(wire, size);
            wire.writeBytes(Conn.bytes(size, size));
        }
        // One byte at a time: every split point, including inside a length.
        while (wire.isReadable()) ch.writeInbound(wire.readRetainedSlice(1));
        for (int size : new int[] {0, 1, 300, 70_000}) {
            ByteBuf frame = ch.readInbound();
            byte[] got = new byte[frame.readableBytes()];
            frame.readBytes(got);
            frame.release();
            assertArrayEquals(Conn.bytes(size, size), got);
        }
        assertNull(ch.readInbound());

        ch.writeOutbound(Unpooled.wrappedBuffer(new byte[300]));
        ByteBuf out = ch.readOutbound();
        assertEquals(300, Wire.readVarInt(out));
        assertEquals(300, out.readableBytes());
        out.release();
    }

    @Test
    void refusesOversizedFrames() {
        EmbeddedChannel ch = new EmbeddedChannel(new FrameCodec());
        ByteBuf wire = Unpooled.buffer();
        Wire.writeVarInt(wire, FrameCodec.MAX_FRAME + 1);
        assertThrows(DecoderException.class, () -> ch.writeInbound(wire));
    }

    @Test
    void compressionRoundTripsAroundTheThreshold() {
        CompressionCodec codec = new CompressionCodec();
        EmbeddedChannel ch = new EmbeddedChannel(codec);
        codec.threshold(256);
        for (int size : new int[] {1, 255, 256, 100_000}) {
            byte[] packet = Conn.bytes(size, size);
            ch.writeOutbound(Unpooled.wrappedBuffer(packet));
            ByteBuf frame = ch.readOutbound();
            int claimed = Wire.readVarInt(frame.duplicate());
            assertEquals(size < 256 ? 0 : size, claimed);
            ch.writeInbound(frame);
            ByteBuf back = ch.readInbound();
            byte[] got = new byte[back.readableBytes()];
            back.readBytes(got);
            back.release();
            assertArrayEquals(packet, got);
        }
        ch.finishAndReleaseAll();
    }
}
