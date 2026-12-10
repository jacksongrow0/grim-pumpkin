package io.github.jacksongrow0.grimpumpkin.relay;

import io.github.jacksongrow0.grimpumpkin.protocol.Direction;
import io.github.jacksongrow0.grimpumpkin.protocol.ProtocolState;
import io.netty.buffer.ByteBuf;

/**
 * Sees every packet the relay forwards, in order, on the session's event loop. This is where Grim attaches.
 */
@FunctionalInterface
public interface PacketTap {
    /** Forwards everything untouched. */
    PacketTap NONE = (session, direction, state, id, packet) -> true;

    /**
     * @param packet the whole packet, id first; read it through a slice or {@code duplicate()}, never consume it
     * @return whether to forward the packet; false drops it
     */
    boolean packet(Session session, Direction direction, ProtocolState state, int id, ByteBuf packet);
}
