package io.github.jacksongrow0.grimpumpkin.protocol;

import io.netty.buffer.ByteBuf;
import io.netty.channel.ChannelHandlerContext;
import io.netty.handler.codec.ByteToMessageCodec;
import io.netty.handler.codec.CorruptedFrameException;
import java.util.List;

/** Length-prefixed frames: each is a VarInt length, then that many bytes. Encryption never applies behind a proxy. */
public final class FrameCodec extends ByteToMessageCodec<ByteBuf> {
    /** Vanilla's limit: 2^21 - 1, the most a three-byte VarInt length can hold. */
    public static final int MAX_FRAME = (1 << 21) - 1;

    @Override
    protected void decode(ChannelHandlerContext ctx, ByteBuf in, List<Object> out) {
        while (in.isReadable()) {
            int start = in.readerIndex();
            int length = Wire.tryReadVarInt(in);
            if (length < 0) return;
            if (length > MAX_FRAME) throw new CorruptedFrameException("Frame of " + length + " bytes");
            if (in.readableBytes() < length) {
                in.readerIndex(start);
                return;
            }
            // A slice of the read buffer: the session copies it into a buffer of its own only for a tap that may
            // rewrite it (see PacketTap.wants).
            out.add(in.readRetainedSlice(length));
        }
    }

    @Override
    protected void encode(ChannelHandlerContext ctx, ByteBuf frame, ByteBuf out) {
        int length = frame.readableBytes();
        if (length > MAX_FRAME) throw new CorruptedFrameException("Frame of " + length + " bytes");
        out.ensureWritable(Wire.varIntSize(length) + length);
        Wire.writeVarInt(out, length);
        out.writeBytes(frame);
    }
}
