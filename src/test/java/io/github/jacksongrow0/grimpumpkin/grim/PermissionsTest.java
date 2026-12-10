package io.github.jacksongrow0.grimpumpkin.grim;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class PermissionsTest {
    private static final UUID ID = UUID.randomUUID();

    @Test
    void opGetsStaffPermissionsButIsStillChecked(@TempDir Path dir) throws IOException {
        Files.writeString(dir.resolve("permissions.yml"), """
                Staff:
                  - op
                Everything:
                  - grim.*
                """);
        var permissions = new Permissions(dir, null);
        for (String staff : new String[] {"grim.alerts", "grim.alerts.enable-on-join", "grim.verbose", "grim.profile"}) {
            assertTrue(permissions.has(ID, "Staff", staff), staff);
        }
        // What switches Grim off for a player: never an operator's (Bukkit's defaults for these are false).
        for (String off : new String[] {"grim.exempt", "grim.disabled", "grim.nosetback", "grim.nomodifypacket"}) {
            assertFalse(permissions.has(ID, "Staff", off), off);
            assertTrue(permissions.has(ID, "Everything", off), "grim.* grants " + off + ": it is no way to make staff");
        }
        assertFalse(permissions.has(ID, "Player", "grim.alerts"));
    }
}
