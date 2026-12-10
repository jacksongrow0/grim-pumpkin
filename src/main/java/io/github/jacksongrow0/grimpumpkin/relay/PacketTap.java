package io.github.jacksongrow0.grimpumpkin.relay;

import io.github.jacksongrow0.grimpumpkin.protocol.Direction;
import io.github.jacksongrow0.grimpumpkin.protocol.ProtocolState;
import io.netty.buffer.ByteBuf;

/**
 * Sees every packet the relay forwards, in order, on the session's event loop. This is where Grim attaches.
 */
public interface PacketTap {
    /** Forwards everything untouched. */
    PacketTap NONE = (session, direction, state, id, packet) -> true;

    /**
     * A packet on its way through. The tap may rewrite {@code packet} in place (it is a buffer of its own, id first,
     * and can grow); a packet left with nothing readable is dropped, as is one the tap returns false for.
     *
     * @param id the packet's id as it arrived, before any rewrite
     * @return whether to forward the packet
     */
    boolean packet(Session session, Direction direction, ProtocolState state, int id, ByteBuf packet);

    /** A proxy connection was accepted; called on its event loop before any packet. */
    default void opened(Session session) {}

    /** Both sides are closed; called once, on the session's event loop. */
    default void closed(Session session) {}
}
