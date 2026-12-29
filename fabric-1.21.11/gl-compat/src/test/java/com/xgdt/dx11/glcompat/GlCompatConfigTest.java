package com.xgdt.dx11.glcompat;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Config merge semantics and the opt-in rendering probes flag. */
class GlCompatConfigTest {
    @Test
    void saveMergesInsteadOfReplacingUnrelatedKeys(@TempDir Path directory) throws IOException {
        Path file = directory.resolve("gl4dx11-glcompat.json.properties");
        Files.writeString(file, "enabled=true\nkeep=me\n");

        GlCompatConfig.save(file, "probes", "true");

        Properties properties = new Properties();
        try (var input = Files.newInputStream(file)) {
            properties.load(input);
        }
        assertEquals("true", properties.getProperty("enabled"));
        assertEquals("me", properties.getProperty("keep"));
        assertEquals("true", properties.getProperty("probes"));
    }

    @Test
    void probesAreOffByDefaultAndTheSystemPropertyWins() {
        String original = System.getProperty(GlCompatConfig.PROBES_PROPERTY);
        try {
            System.clearProperty(GlCompatConfig.PROBES_PROPERTY);
            assertFalse(GlCompatConfig.probes(), "expensive probes must be opt-in");

            System.setProperty(GlCompatConfig.PROBES_PROPERTY, "true");
            assertTrue(GlCompatConfig.probes());

            System.setProperty(GlCompatConfig.PROBES_PROPERTY, "false");
            assertFalse(GlCompatConfig.probes());
        } finally {
            if (original == null) {
                System.clearProperty(GlCompatConfig.PROBES_PROPERTY);
            } else {
                System.setProperty(GlCompatConfig.PROBES_PROPERTY, original);
            }
        }
    }
}
