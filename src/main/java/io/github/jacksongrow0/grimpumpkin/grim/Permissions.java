package io.github.jacksongrow0.grimpumpkin.grim;

import ac.grim.grimac.GrimAPI;
import ac.grim.grimac.platform.api.permissions.PermissionDefaultValue;
import com.google.gson.JsonElement;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.io.InputStream;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Level;
import java.util.logging.Logger;
import org.yaml.snakeyaml.Yaml;

/**
 * Grim's permissions, decided as Bukkit would without a permissions plugin:
 * <ol>
 *   <li>an explicit grant or denial in {@code permissions.yml} (Grim's folder), by player name or UUID, or {@code "*"}
 *       for everyone;</li>
 *   <li>otherwise the permission's default: Grim's {@code plugin.yml} (alerts and staff commands are for operators),
 *       or what Grim registers at runtime; unknown permissions are for operators, as on Bukkit.</li>
 * </ol>
 * Operators are Pumpkin's: its {@code data/ops.json}, when the relay knows Pumpkin's folder. Both files are re-read
 * when they change.
 */
final class Permissions {
    private static final Logger LOG = Logger.getLogger("grim-pumpkin");
    private static final long RECHECK_NANOS = 2_000_000_000L;

    private static final String TEMPLATE = """
            # Grim permissions for players on Pumpkin, by player name or UUID ("*": everyone).
            # A permission ending in ".*" covers everything under it; a leading "-" denies.
            # Pumpkin's operators (its data/ops.json) already have Grim's operator permissions: alerts and /grim.
            # "op" makes a player an operator to Grim, as on Bukkit: every permission whose default is op, and none of
            # the ones that switch Grim off for them (grim.exempt, grim.disabled, grim.nosetback). "grim.*" grants
            # those too, so it is no way to make staff: they would never be checked.
            #
            # Notch:
            #   - op
            #
            # Steve:
            #   - grim.alerts
            #   - grim.alerts.enable-on-join
            # "*":
            #   - -grim.brand
            """;

    private final Map<String, PermissionDefaultValue> defaults = new ConcurrentHashMap<>();
    private final Path opsFile; // Null: Pumpkin's folder unknown, nobody is an operator.
    private final Path grantsFile;

    private volatile Set<UUID> ops = Set.of();
    private volatile Map<String, List<String>> grants = Map.of();
    private FileTime opsSeen, grantsSeen;
    private long checkedAt = System.nanoTime() - RECHECK_NANOS;

    Permissions(Path grimFolder, Path pumpkinFolder) {
        this.grantsFile = grimFolder.resolve("permissions.yml");
        this.opsFile = pumpkinFolder == null ? null : pumpkinFolder.resolve("data").resolve("ops.json");
        loadPluginDefaults();
        try {
            if (!Files.exists(grantsFile)) {
                Files.createDirectories(grimFolder);
                Files.writeString(grantsFile, TEMPLATE);
            }
        } catch (IOException e) {
            LOG.log(Level.WARNING, "Could not write " + grantsFile, e);
        }
        if (opsFile == null) {
            LOG.warning("Pumpkin's folder isn't set (--pumpkin-folder): no player is an operator to Grim");
        }
        reloadIfChanged();
    }

    /** Grim's plugin.yml: the defaults Bukkit would apply (alerts and staff commands: operators). */
    @SuppressWarnings("unchecked")
    private void loadPluginDefaults() {
        try (InputStream in = GrimAPI.class.getClassLoader().getResourceAsStream("plugin.yml")) {
            if (in == null) return;
            Map<String, Object> yaml = new Yaml().load(in);
            Map<String, Map<String, Object>> permissions = (Map<String, Map<String, Object>>) yaml.get("permissions");
            if (permissions == null) return;
            permissions.forEach((name, spec) -> defaults.put(name.toLowerCase(Locale.ROOT), parseDefault(spec.get("default"))));
        } catch (IOException | RuntimeException e) {
            LOG.log(Level.WARNING, "Could not read Grim's permission defaults", e);
        }
    }

    private static PermissionDefaultValue parseDefault(Object value) {
        String text = String.valueOf(value).toLowerCase(Locale.ROOT).replace('_', ' ').replace('-', ' ');
        return switch (text) {
            case "true" -> PermissionDefaultValue.TRUE;
            case "false" -> PermissionDefaultValue.FALSE;
            case "not op", "!op", "notop" -> PermissionDefaultValue.NOT_OP;
            default -> PermissionDefaultValue.OP;
        };
    }

    /** Grim registering a permission at runtime (its checks' exemptions). */
    void register(String permission, PermissionDefaultValue value) {
        defaults.putIfAbsent(permission.toLowerCase(Locale.ROOT), value);
    }

    boolean has(UUID player, String name, String permission) {
        return has(player, name, permission, null);
    }

    /** {@code defaultIfUnset}: what an unregistered permission resolves to, or null for Bukkit's (operators). */
    boolean has(UUID player, String name, String permission, Boolean defaultIfUnset) {
        reloadIfChanged();
        String perm = permission.toLowerCase(Locale.ROOT);
        Boolean explicit = explicit(player, name, perm);
        if (explicit != null) return explicit;
        PermissionDefaultValue fallback = defaults.get(perm);
        if (fallback == null) {
            if (defaultIfUnset != null) return defaultIfUnset;
            fallback = PermissionDefaultValue.OP;
        }
        boolean op = (player != null && ops.contains(player)) || listedAsOp(player, name);
        return switch (fallback) {
            case TRUE -> true;
            case FALSE -> false;
            case OP -> op;
            case NOT_OP -> !op;
        };
    }

    boolean isOp(UUID player) {
        reloadIfChanged();
        return ops.contains(player);
    }

    /** "op" in a player's own entry (not "*"): an operator to Grim. */
    private boolean listedAsOp(UUID player, String name) {
        Map<String, List<String>> grants = this.grants;
        for (String who : new String[] {name == null ? null : name.toLowerCase(Locale.ROOT), player == null ? null : player.toString()}) {
            if (who == null) continue;
            List<String> list = grants.get(who);
            if (list != null && list.stream().anyMatch(e -> e.trim().equalsIgnoreCase("op"))) return true;
        }
        return false;
    }

    private Boolean explicit(UUID player, String name, String perm) {
        Map<String, List<String>> grants = this.grants;
        Boolean result = null;
        // Everyone's first, so a player's own entry wins.
        for (String who : new String[] {"*", name == null ? null : name.toLowerCase(Locale.ROOT), player == null ? null : player.toString()}) {
            if (who == null) continue;
            List<String> list = grants.get(who);
            if (list == null) continue;
            Boolean own = match(list, perm);
            if (own != null) result = own;
        }
        return result;
    }

    /** The most specific entry wins: an exact name over "a.b.*" over "a.*" over "*". */
    private static Boolean match(List<String> entries, String perm) {
        Boolean result = null;
        int best = -1;
        for (String raw : entries) {
            String entry = raw.trim().toLowerCase(Locale.ROOT);
            boolean deny = entry.startsWith("-");
            if (deny) entry = entry.substring(1);
            int specificity;
            if (entry.equals(perm)) {
                specificity = Integer.MAX_VALUE;
            } else if (entry.equals("*")) {
                specificity = 0;
            } else if (entry.endsWith(".*") && perm.startsWith(entry.substring(0, entry.length() - 1))) {
                specificity = entry.length();
            } else {
                continue;
            }
            if (specificity >= best) {
                best = specificity;
                result = !deny;
            }
        }
        return result;
    }

    private synchronized void reloadIfChanged() {
        long now = System.nanoTime();
        if (now - checkedAt < RECHECK_NANOS) return;
        checkedAt = now;
        FileTime grantsTime = modified(grantsFile);
        if (grantsTime != null && !grantsTime.equals(grantsSeen)) {
            grantsSeen = grantsTime;
            grants = readGrants();
        }
        if (opsFile != null) {
            FileTime opsTime = modified(opsFile);
            if (opsTime == null ? opsSeen != null : !opsTime.equals(opsSeen)) {
                opsSeen = opsTime;
                ops = opsTime == null ? Set.of() : readOps();
            }
        }
    }

    private static FileTime modified(Path file) {
        try {
            return Files.getLastModifiedTime(file);
        } catch (IOException e) {
            return null;
        }
    }

    @SuppressWarnings("unchecked")
    private Map<String, List<String>> readGrants() {
        try (Reader in = Files.newBufferedReader(grantsFile, StandardCharsets.UTF_8)) {
            Object yaml = new Yaml().load(in);
            Map<String, List<String>> read = new HashMap<>();
            if (yaml instanceof Map<?, ?> map) {
                map.forEach((who, list) -> {
                    if (list instanceof List<?> perms) {
                        read.put(String.valueOf(who).toLowerCase(Locale.ROOT), perms.stream().map(String::valueOf).toList());
                    }
                });
            }
            return read;
        } catch (IOException | RuntimeException e) {
            LOG.log(Level.WARNING, "Could not read " + grantsFile + "; keeping the previous permissions", e);
            return grants;
        }
    }

    private Set<UUID> readOps() {
        try (Reader in = Files.newBufferedReader(opsFile, StandardCharsets.UTF_8)) {
            Set<UUID> read = new HashSet<>();
            for (JsonElement entry : JsonParser.parseReader(in).getAsJsonArray()) {
                read.add(UUID.fromString(entry.getAsJsonObject().get("uuid").getAsString()));
            }
            return Set.copyOf(read);
        } catch (IOException | RuntimeException e) {
            LOG.log(Level.WARNING, "Could not read Pumpkin's " + opsFile + "; keeping the previous operators", e);
            return ops;
        }
    }
}
