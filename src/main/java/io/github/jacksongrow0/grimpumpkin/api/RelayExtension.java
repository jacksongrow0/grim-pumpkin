package io.github.jacksongrow0.grimpumpkin.api;

/**
 * Code a server adds to the relay: its own checks, a policy for whom Grim checks, logging. Found with
 * {@link java.util.ServiceLoader} in the jars of {@code --extensions <dir>} (list the class in
 * {@code META-INF/services/io.github.jacksongrow0.grimpumpkin.api.RelayExtension}), or enabled from code with
 * {@code GrimPumpkin.enable}.
 *
 * <p>Extensions see packets through PacketEvents, Grim's shaded copy ({@code ac.grim.grimac.shaded.packetevents}):
 * compile against the Grim jar grim-pumpkin ships, and don't bundle it.
 */
public interface RelayExtension {
    /** Also the name of the extension's folder. */
    default String name() {
        return getClass().getSimpleName();
    }

    /** Called once, before any player connects. Throwing stops the relay from starting. */
    void enable(RelayApi relay) throws Exception;

    /** Called once at shutdown. */
    default void disable() {}
}
