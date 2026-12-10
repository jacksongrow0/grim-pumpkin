package io.github.jacksongrow0.grimpumpkin.relay;

import io.github.jacksongrow0.grimpumpkin.protocol.CompressionCodec;
import io.github.jacksongrow0.grimpumpkin.protocol.FrameCodec;
import io.netty.bootstrap.Bootstrap;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.buffer.ByteBuf;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOption;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.ServerChannel;
import io.netty.channel.epoll.Epoll;
import io.netty.channel.epoll.EpollEventLoopGroup;
import io.netty.channel.epoll.EpollServerSocketChannel;
import io.netty.channel.epoll.EpollSocketChannel;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.channel.socket.nio.NioSocketChannel;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.util.concurrent.TimeUnit;
import java.util.logging.Logger;

/**
 * Listens where the proxy connects and opens a matching connection to Pumpkin for each one. Both connections of a
 * session share one event loop.
 */
public final class Relay implements AutoCloseable {
    private static final Logger LOG = Logger.getLogger(Relay.class.getName());

    private final EventLoopGroup boss;
    private final EventLoopGroup workers;
    private final Class<? extends SocketChannel> socketChannel;
    private final SocketAddress backend;
    private final PacketTap tap;
    private final Channel listener;

    private Relay(SocketAddress bind, SocketAddress backend, PacketTap tap, int threads) throws InterruptedException {
        this.backend = backend;
        this.tap = tap;
        boolean epoll = Epoll.isAvailable();
        this.boss = epoll ? new EpollEventLoopGroup(1) : new NioEventLoopGroup(1);
        this.workers = epoll ? new EpollEventLoopGroup(threads) : new NioEventLoopGroup(threads);
        this.socketChannel = epoll ? EpollSocketChannel.class : NioSocketChannel.class;
        Class<? extends ServerChannel> serverChannel = epoll ? EpollServerSocketChannel.class : NioServerSocketChannel.class;
        this.listener = new ServerBootstrap()
                .group(boss, workers)
                .channel(serverChannel)
                .childOption(ChannelOption.TCP_NODELAY, true)
                // Nothing is read from the proxy until Pumpkin's side is connected.
                .childOption(ChannelOption.AUTO_READ, false)
                .childHandler(new ChannelInitializer<SocketChannel>() {
                    @Override
                    protected void initChannel(SocketChannel ch) {
                        accept(ch);
                    }
                })
                .bind(bind).sync().channel();
    }

    /**
     * Starts listening on {@code bind} and relaying to {@code backend}.
     *
     * @param threads event loop threads (0: Netty's default, twice the cores)
     */
    public static Relay start(SocketAddress bind, SocketAddress backend, PacketTap tap, int threads)
            throws InterruptedException {
        return new Relay(bind, backend, tap, threads);
    }

    /** The port actually bound (useful after binding port 0). */
    public int port() {
        return ((InetSocketAddress) listener.localAddress()).getPort();
    }

    private void accept(SocketChannel client) {
        var clientCompression = new CompressionCodec();
        var session = new Session(client, clientCompression, tap);
        tap.opened(session);
        client.pipeline()
                .addLast("frames", new FrameCodec())
                .addLast("compression", clientCompression)
                .addLast("relay", new Side(session, true));

        var serverCompression = new CompressionCodec();
        ChannelFuture connect = new Bootstrap()
                .group(client.eventLoop())
                .channel(socketChannel)
                .option(ChannelOption.TCP_NODELAY, true)
                .handler(new ChannelInitializer<SocketChannel>() {
                    @Override
                    protected void initChannel(SocketChannel ch) {
                        ch.pipeline()
                                .addLast("frames", new FrameCodec())
                                .addLast("compression", serverCompression)
                                .addLast("relay", new Side(session, false));
                    }
                })
                .connect(backend);
        session.connected(connect.channel(), serverCompression);
        connect.addListener(f -> {
            if (f.isSuccess()) {
                client.config().setAutoRead(true);
            } else {
                LOG.warning("Can't reach Pumpkin at " + backend + ": " + f.cause());
                client.close();
            }
        });
    }

    @Override
    public void close() {
        // The listener is closed first, so no new work arrives: no quiet period is needed.
        listener.close().syncUninterruptibly();
        workers.shutdownGracefully(0, 5, TimeUnit.SECONDS).syncUninterruptibly();
        boss.shutdownGracefully(0, 5, TimeUnit.SECONDS).syncUninterruptibly();
    }

    /** One side of a session: hands packets to the session, flushes the other side, and couples their lifetimes. */
    private static final class Side extends ChannelInboundHandlerAdapter {
        private final Session session;
        private final boolean client;

        Side(Session session, boolean client) {
            this.session = session;
            this.client = client;
        }

        private Channel other() {
            return client ? session.server() : session.client();
        }

        @Override
        public void channelRead(ChannelHandlerContext ctx, Object msg) {
            ByteBuf packet = (ByteBuf) msg;
            if (client) session.fromClient(packet);
            else session.fromServer(packet);
        }

        @Override
        public void channelReadComplete(ChannelHandlerContext ctx) {
            if (client) session.flushServer();
            else session.flushClient();
        }

        // Backpressure: stop reading this side while the other can't keep up.
        @Override
        public void channelWritabilityChanged(ChannelHandlerContext ctx) {
            Channel other = other();
            if (other != null) other.config().setAutoRead(ctx.channel().isWritable());
            ctx.fireChannelWritabilityChanged();
        }

        @Override
        public void channelInactive(ChannelHandlerContext ctx) {
            session.channelClosed();
        }

        @Override
        public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
            session.failed(client ? "Proxy" : "Pumpkin", cause);
        }
    }
}
