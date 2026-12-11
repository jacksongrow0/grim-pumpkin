package io.github.jacksongrow0.grimpumpkin.relay;

import io.github.jacksongrow0.grimpumpkin.protocol.CompressionCodec;
import io.github.jacksongrow0.grimpumpkin.protocol.FrameCodec;
import io.github.jacksongrow0.grimpumpkin.protocol.Wire;
import io.netty.buffer.ByteBuf;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.handler.codec.CorruptedFrameException;

/**
 * The packets on their way to one channel. Uncompressed, they are framed straight into one buffer and written once a
 * read batch is done, rather than one Netty write (and frame encode) each: on a busy server the relay forwards a
 * couple of hundred thousand small packets a second (every player's view of every other player's movement), and
 * writing them one by one was most of its CPU. Compressed, each still goes through the pipeline's codecs. On the
 * session's event loop only.
 */
final class Outbox {
    /** A batch is written once it reaches this size, so one long read doesn't hold everything back. */
    private static final int BATCH_MAX = 64 * 1024;

    private final Channel channel;
    private final CompressionCodec compression;
    private ByteBuf batch;

    Outbox(Channel channel, CompressionCodec compression) {
        this.channel = channel;
        this.compression = compression;
    }

    /** Queues a packet (id first). Takes ownership of {@code packet}. */
    void write(ByteBuf packet) {
        if (!channel.isActive()) {
            packet.release();
            return;
        }
        if (compression.threshold() >= 0) {
            drain();
            channel.write(packet, channel.voidPromise());
            return;
        }
        try {
            int length = packet.readableBytes();
            if (length > FrameCodec.MAX_FRAME) throw new CorruptedFrameException("Frame of " + length + " bytes");
            if (batch == null) batch = channel.alloc().directBuffer(Math.max(1024, length + 3));
            Wire.writeVarInt(batch, length);
            batch.writeBytes(packet);
        } finally {
            packet.release();
        }
        if (batch.readableBytes() >= BATCH_MAX) drain();
    }

    /** Hands the batch to the channel, past the frame and compression codecs (it is framed already). */
    void drain() {
        if (batch == null) return;
        ByteBuf framed = batch;
        batch = null;
        ChannelHandlerContext frames = channel.pipeline().context("frames");
        if (frames == null || !channel.isActive()) {
            framed.release();
            return;
        }
        frames.write(framed, channel.voidPromise());
    }

    /** Writes everything queued to the network. */
    void flush() {
        drain();
        channel.flush();
    }
}
