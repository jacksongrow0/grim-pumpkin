package io.github.jacksongrow0.grimpumpkin.protocol;

/** The connection's protocol phase. Packet ids mean different things in each. */
public enum ProtocolState {
    HANDSHAKE,
    STATUS,
    LOGIN,
    CONFIGURATION,
    PLAY
}
