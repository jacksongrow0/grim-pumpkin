package io.github.jacksongrow0.grimpumpkin.grim;

import ac.grim.grimac.shaded.packetevents.event.PacketListener;
import ac.grim.grimac.shaded.packetevents.event.PacketListenerPriority;
import ac.grim.grimac.shaded.packetevents.protocol.packettype.PacketType;
import ac.grim.grimac.shaded.packetevents.protocol.packettype.PacketTypeCommon;
import ac.grim.grimac.shaded.packetevents.protocol.player.User;
import io.github.jacksongrow0.grimpumpkin.api.OutboundRewriter;
import io.github.jacksongrow0.grimpumpkin.api.RelayApi;
import io.github.jacksongrow0.grimpumpkin.api.RelayExtension;
import io.github.jacksongrow0.grimpumpkin.api.RelayPlayer;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.ServiceLoader;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.logging.Level;
import java.util.logging.Logger;

/** The extensions enabled in this relay, and the {@link RelayApi} each one gets. */
final class Extensions {
    private static final Logger LOG = Logger.getLogger("grim-pumpkin");

    private final GrimPumpkin grim;
    private final Path folder;
    private final List<RelayExtension> enabled = new CopyOnWriteArrayList<>();
    private final List<Consumer<RelayPlayer>> joins = new CopyOnWriteArrayList<>();
    private final List<Consumer<RelayPlayer>> quits = new CopyOnWriteArrayList<>();

    Extensions(GrimPumpkin grim, Path folder) {
        this.grim = grim;
        this.folder = folder;
    }

    /** Loads every extension in the jars of {@link #folder}. */
    List<RelayExtension> load() {
        if (folder == null || !Files.isDirectory(folder)) return List.of();
        List<URL> jars = new ArrayList<>();
        try (var files = Files.list(folder)) {
            for (Path jar : files.filter(f -> f.toString().endsWith(".jar")).sorted().toList()) jars.add(jar.toUri().toURL());
        } catch (IOException e) {
            throw new UncheckedIOException("Could not list the extensions in " + folder, e);
        }
        if (jars.isEmpty()) return List.of();
        var loader = new URLClassLoader("grim-pumpkin-extensions", jars.toArray(URL[]::new), GrimPumpkin.class.getClassLoader());
        List<RelayExtension> found = new ArrayList<>();
        ServiceLoader.load(RelayExtension.class, loader).forEach(found::add);
        return found;
    }

    void enable(RelayExtension extension) throws Exception {
        extension.enable(new Api(extension));
        enabled.add(extension);
        LOG.info("Enabled extension " + extension.name());
    }

    void disableAll() {
        for (RelayExtension extension : enabled) {
            try {
                extension.disable();
            } catch (Throwable e) {
                LOG.log(Level.WARNING, "Extension " + extension.name() + " failed to stop", e);
            }
        }
        enabled.clear();
    }

    void joined(GrimSession session) {
        fire(joins, session.view);
    }

    void quit(GrimSession session) {
        fire(quits, session.view);
    }

    private static void fire(List<Consumer<RelayPlayer>> listeners, RelayPlayer player) {
        for (var listener : listeners) {
            try {
                listener.accept(player);
            } catch (Throwable e) {
                LOG.log(Level.WARNING, "An extension failed on " + player.name(), e);
            }
        }
    }

    private final class Api implements RelayApi {
        private final RelayExtension extension;
        private final Logger logger;

        Api(RelayExtension extension) {
            this.extension = extension;
            this.logger = Logger.getLogger("grim-pumpkin." + extension.name());
        }

        @Override public Logger logger() { return logger; }

        @Override
        public Path folder() {
            Path own = (folder == null ? Path.of("extensions") : folder).resolve(extension.name());
            try {
                Files.createDirectories(own);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
            return own;
        }

        @Override
        public void listen(PacketListener listener, PacketListenerPriority priority) {
            grim.wantEverythingFromUnchecked();
            grim.packetEvents().getEventManager().registerListener(listener, priority);
        }

        @Override
        public void listen(PacketListener listener, PacketListenerPriority priority,
                Collection<? extends PacketTypeCommon> types) {
            grim.wantFromUnchecked(types);
            grim.packetEvents().getEventManager().registerListener(listener, priority);
        }

        @Override
        public void rewrite(Collection<PacketType.Play.Server> types, OutboundRewriter rewriter) {
            grim.rewrite(types, rewriter);
        }

        @Override
        public Optional<RelayPlayer> player(User user) {
            GrimSession session = GrimSession.of(user.getChannel());
            return session != null && session.joined() ? Optional.of(session.view) : Optional.empty();
        }

        @Override
        public Optional<RelayPlayer> player(UUID id) {
            return grim.session(id).map(s -> s.view);
        }

        @Override
        public Collection<RelayPlayer> players() {
            return grim.sessions().stream().<RelayPlayer>map(s -> s.view).toList();
        }

        @Override public void onJoin(Consumer<RelayPlayer> listener) { joins.add(listener); }
        @Override public void onQuit(Consumer<RelayPlayer> listener) { quits.add(listener); }
        @Override public void everyTick(Runnable task) { grim.platform().everyTick(task); }
        @Override public void checkOnJoin(Predicate<UUID> which) { grim.checkOnJoin(which); }
        @Override public CompletableFuture<Boolean> promote(UUID player) { return grim.promote(player); }
        @Override public CompletableFuture<Boolean> promote(UUID player, double x, double y, double z) {
            return grim.promote(player, new double[] {x, y, z});
        }
        @Override public boolean checked(UUID player) { return grim.checked(player); }
    }
}
