package io.github.jacksongrow0.grimpumpkin.testing;

import io.github.jacksongrow0.grimpumpkin.protocol.Wire;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.util.zip.DataFormatException;
import java.util.zip.Deflater;
import java.util.zip.Inflater;

/**
 * A blocking Minecraft connection for tests, on either end: frames and compression, written independently of the
 * relay's own codecs so the two check each other.
 */
public final class Conn implements AutoCloseable {
    private final Socket socket;
    private final DataInputStream in;
    private final OutputStream out;
    private int threshold = -1;

    public Conn(Socket socket) throws IOException {
        this.socket = socket;
        socket.setTcpNoDelay(true);
        socket.setSoTimeout(15_000);
        this.in = new DataInputStream(socket.getInputStream());
        this.out = socket.getOutputStream();
    }

    public void threshold(int threshold) {
        this.threshold = threshold;
    }

    /** A packet: id, then body. */
    public record Packet(int id, ByteBuf body) {
        public byte[] bytes() {
            ByteBuf copy = body.duplicate();
            byte[] b = new byte[copy.readableBytes()];
            copy.readBytes(b);
            return b;
        }
    }

    public static ByteBuf buf() {
        return Unpooled.buffer();
    }

    public void send(int id, ByteBuf body) throws IOException {
        ByteBuf packet = Unpooled.buffer();
        Wire.writeVarInt(packet, id);
        packet.writeBytes(body.duplicate());
        byte[] data = new byte[packet.readableBytes()];
        packet.readBytes(data);

        ByteBuf frame = Unpooled.buffer();
        if (threshold < 0) {
            frame.writeBytes(data);
        } else if (data.length < threshold) {
            Wire.writeVarInt(frame, 0);
            frame.writeBytes(data);
        } else {
            Wire.writeVarInt(frame, data.length);
            Deflater deflater = new Deflater();
            deflater.setInput(data);
            deflater.finish();
            byte[] chunk = new byte[8192];
            while (!deflater.finished()) frame.writeBytes(chunk, 0, deflater.deflate(chunk));
            deflater.end();
        }
        ByteBuf wire = Unpooled.buffer();
        Wire.writeVarInt(wire, frame.readableBytes());
        wire.writeBytes(frame);
        byte[] bytes = new byte[wire.readableBytes()];
        wire.readBytes(bytes);
        synchronized (out) {
            out.write(bytes);
            out.flush();
        }
    }

    public void send(int id) throws IOException {
        send(id, Unpooled.EMPTY_BUFFER);
    }

    /** The next packet; throws on timeout or close. */
    public Packet read() throws IOException {
        int length = readVarInt();
        byte[] frame = in.readNBytes(length);
        if (frame.length != length) throw new IOException("Connection closed mid-frame");
        ByteBuf data = Unpooled.wrappedBuffer(frame);
        if (threshold >= 0) {
            int size = Wire.readVarInt(data);
            if (size != 0) {
                byte[] compressed = new byte[data.readableBytes()];
                data.readBytes(compressed);
                Inflater inflater = new Inflater();
                inflater.setInput(compressed);
                byte[] plain = new byte[size];
                try {
                    if (inflater.inflate(plain) != size) throw new IOException("Bad compressed packet");
                } catch (DataFormatException e) {
                    throw new IOException(e);
                } finally {
                    inflater.end();
                }
                data = Unpooled.wrappedBuffer(plain);
            }
        }
        int id = Wire.readVarInt(data);
        return new Packet(id, data);
    }

    /** Whether the other end has closed the connection (waits up to the timeout). */
    public boolean closedWithin(int millis) throws IOException {
        socket.setSoTimeout(millis);
        try {
            return in.read() < 0;
        } catch (SocketTimeoutException e) {
            return false;
        } catch (IOException e) {
            return true;
        }
    }

    private int readVarInt() throws IOException {
        int value = 0;
        for (int i = 0; i < 5; i++) {
            int b = in.read();
            if (b < 0) throw new IOException("Connection closed");
            value |= (b & 0x7F) << (i * 7);
            if ((b & 0x80) == 0) return value;
        }
        throw new IOException("VarInt too long");
    }

    public static byte[] bytes(int size, int seed) {
        var out = new ByteArrayOutputStream(size);
        var random = new java.util.Random(seed);
        // Half random, half repeated: compressible but not trivially.
        for (int i = 0; i < size; i++) out.write(i % 2 == 0 ? random.nextInt(256) : 'x');
        return out.toByteArray();
    }

    @Override
    public void close() {
        try {
            socket.close();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
