package io.github.jacksongrow0.grimpumpkin.protocol;

/** Which way a packet travels. */
public enum Direction {
    /** From the player (through the proxy) to Pumpkin. */
    SERVERBOUND,
    /** From Pumpkin to the player. */
    CLIENTBOUND
}
