package io.github.jacksongrow0.grimpumpkin.protocol;

import io.netty.buffer.ByteBuf;
import io.netty.channel.ChannelHandlerContext;
import io.netty.handler.codec.CorruptedFrameException;
import io.netty.handler.codec.MessageToMessageCodec;
import java.util.List;
import java.util.zip.DataFormatException;
import java.util.zip.Deflater;
import java.util.zip.Inflater;

/**
 * Minecraft's packet compression, between frames and packets. Off (threshold -1) until the server's Set Compression;
 * then every frame starts with the uncompressed length, or 0 for a packet sent as is (shorter than the threshold).
 * One instance per channel: the threshold changes per connection, and the zlib state isn't shareable.
 */
public final class CompressionCodec extends MessageToMessageCodec<ByteBuf, ByteBuf> {
    /** Vanilla refuses a compressed packet that claims more than this uncompressed. */
    private static final int MAX_UNCOMPRESSED = 8 * 1024 * 1024;

    private int threshold = -1;
    private final Inflater inflater = new Inflater();
    private final Deflater deflater = new Deflater();

    /** -1 turns compression off. Takes effect for the next packet in each direction. */
    public void threshold(int threshold) {
        this.threshold = threshold;
    }

    public int threshold() {
        return threshold;
    }

    @Override
    protected void decode(ChannelHandlerContext ctx, ByteBuf frame, List<Object> out) throws DataFormatException {
        if (threshold < 0) {
            out.add(frame.retain());
            return;
        }
        int size = Wire.readVarInt(frame);
        if (size == 0) {
            // Copied rather than passed on with its reader index past the length: a listener may rewrite it whole.
            out.add(ctx.alloc().buffer(frame.readableBytes()).writeBytes(frame));
            return;
        }
        if (size > MAX_UNCOMPRESSED) throw new CorruptedFrameException("Compressed packet claims " + size + " bytes");
        byte[] input = new byte[frame.readableBytes()];
        frame.readBytes(input);
        inflater.setInput(input);
        ByteBuf packet = ctx.alloc().heapBuffer(size);
        try {
            int n = inflater.inflate(packet.array(), packet.arrayOffset(), size);
            if (n != size || !inflater.finished()) {
                throw new CorruptedFrameException("Compressed packet inflated to " + n + " bytes, not " + size);
            }
            packet.writerIndex(size);
            out.add(packet.retain());
        } finally {
            packet.release();
            inflater.reset();
        }
    }

    @Override
    protected void encode(ChannelHandlerContext ctx, ByteBuf packet, List<Object> out) {
        if (threshold < 0) {
            out.add(packet.retain());
            return;
        }
        int size = packet.readableBytes();
        if (size < threshold) {
            ByteBuf frame = ctx.alloc().buffer(1 + size);
            Wire.writeVarInt(frame, 0);
            frame.writeBytes(packet);
            out.add(frame);
            return;
        }
        byte[] input = new byte[size];
        packet.readBytes(input);
        deflater.setInput(input);
        deflater.finish();
        ByteBuf frame = ctx.alloc().buffer(Wire.varIntSize(size) + size / 2 + 64);
        Wire.writeVarInt(frame, size);
        byte[] chunk = new byte[8192];
        while (!deflater.finished()) {
            int n = deflater.deflate(chunk);
            frame.writeBytes(chunk, 0, n);
        }
        deflater.reset();
        out.add(frame);
    }

    @Override
    public void handlerRemoved(ChannelHandlerContext ctx) {
        inflater.end();
        deflater.end();
    }
}
