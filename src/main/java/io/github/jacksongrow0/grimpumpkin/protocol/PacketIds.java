package io.github.jacksongrow0.grimpumpkin.protocol;

import ac.grim.grimac.shaded.packetevents.protocol.packettype.PacketType;
import ac.grim.grimac.shaded.packetevents.protocol.player.ClientVersion;

/**
 * The packet ids the relay itself needs to follow the protocol state. Handshake, login and configuration ids have been
 * fixed since 1.20.2; play ids move between versions, so they come from Grim's PacketEvents registry.
 */
public record PacketIds(ClientVersion version, int playConfigurationAck, int playStartConfiguration) {
    /** Handshake: intention. */
    public static final int HANDSHAKE = 0x00;
    /** Login, clientbound. */
    public static final int LOGIN_SET_COMPRESSION = 0x03;
    /** Login, serverbound: the client accepted Login Success and moves to configuration. */
    public static final int LOGIN_ACKNOWLEDGED = 0x03;
    /** Configuration, serverbound: the client accepted Finish Configuration and moves to play. */
    public static final int CONFIGURATION_FINISH_ACK = 0x03;

    /** 1.20.2, the first version with the configuration phase. */
    public static final int MIN_PROTOCOL = 764;

    /** The ids for this protocol version, or null if PacketEvents doesn't know it or it predates configuration. */
    public static PacketIds of(int protocol) {
        if (protocol < MIN_PROTOCOL) return null;
        ClientVersion version = ClientVersion.getById(protocol);
        if (version == null || version == ClientVersion.UNKNOWN || version.getProtocolVersion() != protocol) return null;
        return new PacketIds(
                version,
                PacketType.Play.Client.CONFIGURATION_ACK.getId(version),
                PacketType.Play.Server.CONFIGURATION_START.getId(version));
    }
}
