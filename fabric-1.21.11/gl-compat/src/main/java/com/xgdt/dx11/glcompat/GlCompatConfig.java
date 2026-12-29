package com.xgdt.dx11.glcompat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;

/**
 * Configuration for the GL compatibility layer.
 *
 * <p>Stored as a properties file under the name
 * {@code config/gl4dx11-glcompat.json.properties}, matching the performance
 * layer's config naming. Defaults enable the layer whenever the D3D11 backend
 * is active; everything here is inert otherwise.</p>
 */
public final class GlCompatConfig {
    /**
     * Master switch. When false the transformer hook never installs and every
     * shim forwards to real LWJGL (i.e. the game behaves exactly like without
     * this jar).
     */
    public static final String ENABLED_PROPERTY = "gl4dx11.glcompat";
    /** Verbose logging of every intercepted call (very noisy). */
    public static final String TRACE_PROPERTY = "gl4dx11.glcompat.trace";
    /** When true, unsupported GL calls raise instead of degrading quietly. */
    public static final String STRICT_PROPERTY = "gl4dx11.glcompat.strict";
    /**
     * Bounded rendering diagnostics: full-frame readbacks, pixel/depth
     * crosses, screenshots and per-program dumps. They are useful for
     * diagnosing rendering defects, but the full-target readbacks are
     * expensive and run periodically during presentation. Off by default so
     * normal play never pays for them; pass
     * {@code -Dgl4dx11.glcompat.probes=true} to collect them.
     */
    public static final String PROBES_PROPERTY = "gl4dx11.glcompat.probes";

    private static final Path CONFIG_PATH =
        Path.of("config", "gl4dx11-glcompat.json.properties");
    private static volatile boolean loaded;
    private static volatile boolean enabledFromFile = true;
    private static volatile boolean trace;
    private static volatile boolean strict;
    private static volatile boolean probesFromFile;

    private GlCompatConfig() {
    }

    public static void load() {
        if (loaded) {
            return;
        }
        loaded = true;
        trace = Boolean.getBoolean(TRACE_PROPERTY);
        strict = Boolean.getBoolean(STRICT_PROPERTY);
        Properties properties = new Properties();
        if (Files.isRegularFile(CONFIG_PATH)) {
            try (var input = Files.newInputStream(CONFIG_PATH)) {
                properties.load(input);
            } catch (IOException e) {
                GlCompatLog.warn("Could not read {}: {}", CONFIG_PATH, e.toString());
            }
        }
        String stored = properties.getProperty("enabled");
        if (stored != null) {
            enabledFromFile = stored.equalsIgnoreCase("true");
        } else {
            save("enabled", "true");
        }
        if (properties.getProperty("trace") != null) {
            trace = properties.getProperty("trace").equalsIgnoreCase("true");
        }
        if (properties.getProperty("strict") != null) {
            strict = properties.getProperty("strict").equalsIgnoreCase("true");
        }
        String storedProbes = properties.getProperty("probes");
        if (storedProbes != null) {
            probesFromFile = storedProbes.equalsIgnoreCase("true");
        }
        GlCompatLog.info(
            "config: enabled={} (file) trace={} strict={} probes={}",
            enabledFromFile, trace, strict, probes());
    }

    /**
     * Merges one key into the existing properties file instead of replacing
     * it, so unrelated settings are preserved.
     */
    public static synchronized void save(String key, String value) {
        save(CONFIG_PATH, key, value);
    }

    /** Visible for tests: merge one key into an arbitrary properties file. */
    static synchronized void save(Path path, String key, String value) {
        Properties properties = new Properties();
        if (Files.isRegularFile(path)) {
            try (var input = Files.newInputStream(path)) {
                properties.load(input);
            } catch (IOException e) {
                GlCompatLog.warn("Could not read {}: {}", path, e.toString());
            }
        }
        properties.setProperty(key, value);
        try {
            Files.createDirectories(path.getParent());
            try (var output = Files.newOutputStream(path)) {
                properties.store(output, "gl4dx11-glcompat");
            }
        } catch (IOException e) {
            GlCompatLog.warn("Could not write {}: {}", path, e.toString());
        }
    }

    /**
     * System property override wins over the config file, so
     * {@code -Dgl4dx11.glcompat=false} always disables the layer.
     */
    public static boolean enabled() {
        String property = System.getProperty(ENABLED_PROPERTY);
        if (property != null) {
            return Boolean.parseBoolean(property);
        }
        return enabledFromFile;
    }

    public static boolean trace() {
        return trace;
    }

    public static boolean strict() {
        return strict;
    }

    /** Whether the expensive bounded rendering probes are enabled. */
    public static boolean probes() {
        String property = System.getProperty(PROBES_PROPERTY);
        if (property != null) {
            return Boolean.parseBoolean(property);
        }
        return probesFromFile;
    }
}
