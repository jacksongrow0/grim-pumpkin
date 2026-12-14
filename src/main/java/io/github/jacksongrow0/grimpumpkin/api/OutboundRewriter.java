package io.github.jacksongrow0.grimpumpkin.api;

import ac.grim.grimac.shaded.packetevents.protocol.packettype.PacketTypeCommon;
import io.netty.buffer.ByteBuf;
import java.util.function.Consumer;

/**
 * Changes what a client is told without the relay or Grim knowing: it gets the packet's bytes last, after every
 * listener, so both keep the server's truth. For packets too big or too frequent to decode.
 */
@FunctionalInterface
public interface OutboundRewriter {
    /**
     * A play packet about to go to {@code player}, on their event loop. {@code packet}'s reader index is past the
     * packet id; edit it in place (its length may change). {@code after} takes packets (id first; ownership passes) to
     * send right behind this one.
     */
    void rewrite(RelayPlayer player, PacketTypeCommon type, ByteBuf packet, Consumer<ByteBuf> after);
}
