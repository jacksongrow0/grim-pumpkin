package io.github.jacksongrow0.grimpumpkin.grim;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.jacksongrow0.grimpumpkin.api.RelayApi;
import io.github.jacksongrow0.grimpumpkin.api.RelayExtension;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ExtensionsTest {
    /** Listed in the test jar's service file. */
    public static final class Found implements RelayExtension {
        @Override
        public void enable(RelayApi relay) {}
    }

    @Test
    void findsExtensionsByTheirServiceFile(@TempDir Path folder) throws Exception {
        try (OutputStream file = Files.newOutputStream(folder.resolve("found.jar"));
                JarOutputStream jar = new JarOutputStream(file)) {
            jar.putNextEntry(new JarEntry("META-INF/services/" + RelayExtension.class.getName()));
            jar.write((Found.class.getName() + "\n").getBytes(StandardCharsets.UTF_8));
            jar.closeEntry();
        }
        Files.writeString(folder.resolve("notes.txt"), "not a jar");
        var found = new Extensions(null, folder).load();
        assertEquals(1, found.size());
        assertTrue(found.getFirst() instanceof Found);
        assertEquals("Found", found.getFirst().name());
    }

    @Test
    void noFolderNoExtensions(@TempDir Path folder) {
        assertTrue(new Extensions(null, folder.resolve("missing")).load().isEmpty());
        assertTrue(new Extensions(null, folder).load().isEmpty());
    }
}
