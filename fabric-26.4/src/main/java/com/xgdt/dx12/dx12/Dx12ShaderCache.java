package com.xgdt.dx12.dx12;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicLong;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Shared on-disk cache for the Java-side HLSL cross-compilation results.
 *
 * <p>Each entry is a self-describing file:
 * <pre>
 *   int  magic            ('DX12JHC1' family marker, see MAGIC)
 *   int  schemaVersion
 *   int  payloadLength
 *   byte[32] sha256(payload)
 *   byte[payloadLength] payload
 * </pre>
 * Entries are written to a temporary file in the same directory and then
 * atomically replaced, so a crash or a concurrent reader never observes a
 * partially written entry. Corrupt/truncated entries are deleted and treated
 * as a cache miss (the shader is recompiled and the entry rewritten).
 *
 * <p>Concurrent requests for the same key are deduplicated in-process: one
 * leader checks/computes the value while followers wait on its result.
 */
public final class Dx12ShaderCache {
    private static final Logger LOGGER = LoggerFactory.getLogger("gl4dx12/shader-cache");

    public static final int SCHEMA_VERSION = 1;
    private static final int MAGIC = 0x444A4843; // "DJHC" (big-endian int)
    private static final int MAX_ENTRY_BYTES = 64 * 1024 * 1024;

    private static volatile boolean enabled = true;
    private static volatile Path cacheDir = defaultCacheDir();

    private static final AtomicLong hits = new AtomicLong();
    private static final AtomicLong misses = new AtomicLong();
    private static final AtomicLong writes = new AtomicLong();
    private static final AtomicLong corrupt = new AtomicLong();
    private static final AtomicLong errors = new AtomicLong();
    private static final AtomicLong dedup = new AtomicLong();
    private static final ConcurrentHashMap<String, CompletableFuture<Object>> inFlight =
        new ConcurrentHashMap<>();

    private Dx12ShaderCache() {
    }

    public static Path defaultCacheDir() {
        return Path.of(System.getProperty("user.dir"), "config", "gl4dx12", "shader-cache");
    }

    /** Called once by the DX12 device after the mod config has been loaded. */
    public static void configure(boolean cacheEnabled, String configuredDir) {
        enabled = cacheEnabled;
        Path dir;
        if (configuredDir == null || configuredDir.isBlank()) {
            dir = defaultCacheDir();
        } else {
            try {
                Path p = Path.of(configuredDir.trim());
                dir = p.isAbsolute() ? p
                    : Path.of(System.getProperty("user.dir")).resolve(p);
            } catch (Exception e) {
                LOGGER.warn("[dx12-shader-cache] invalid cache directory '{}', using default: {}",
                    configuredDir, e.getMessage());
                dir = defaultCacheDir();
            }
        }
        cacheDir = dir.toAbsolutePath().normalize();
    }

    public static boolean isEnabled() {
        return enabled;
    }

    public static Path directory() {
        return cacheDir;
    }

    public static String directoryString() {
        return cacheDir.toString();
    }

    public interface Codec<T> {
        byte[] encode(T value) throws Exception;

        T decode(byte[] payload) throws Exception;

        T compute() throws Exception;
    }

    /**
     * Returns the cached value for {@code key}, computing and storing it on a
     * miss. Concurrent callers for the same key share one computation.
     */
    @SuppressWarnings("unchecked")
    public static <T> T getOrCompute(String key, Codec<T> codec) throws Exception {
        if (!enabled) {
            misses.incrementAndGet();
            return codec.compute();
        }
        CompletableFuture<Object> created = new CompletableFuture<>();
        CompletableFuture<Object> existing = inFlight.putIfAbsent(key, created);
        if (existing != null) {
            dedup.incrementAndGet();
            try {
                return (T) existing.get();
            } catch (ExecutionException e) {
                Throwable cause = e.getCause();
                if (cause instanceof Exception ex) throw ex;
                if (cause instanceof Error err) throw err;
                throw new RuntimeException(cause);
            }
        }
        boolean success = false;
        try {
            T value = loadOrCompute(key, codec);
            created.complete(value);
            success = true;
            return value;
        } catch (Exception e) {
            created.completeExceptionally(e);
            throw e;
        } catch (Error e) {
            created.completeExceptionally(e);
            throw e;
        } finally {
            inFlight.remove(key, created);
            if (!success) {
                // Future completed exceptionally; callers still observe the failure.
            }
        }
    }

    private static <T> T loadOrCompute(String key, Codec<T> codec) throws Exception {
        T cached = readEntry(key, codec);
        if (cached != null) {
            hits.incrementAndGet();
            return cached;
        }
        misses.incrementAndGet();
        T value = codec.compute();
        try {
            byte[] payload = codec.encode(value);
            putEntry(key, payload);
            writes.incrementAndGet();
        } catch (Exception e) {
            errors.incrementAndGet();
            LOGGER.warn("[dx12-shader-cache] failed to write entry {}: {}", key, e.toString());
        }
        return value;
    }

    private static <T> T readEntry(String key, Codec<T> codec) {
        Path file = entryPath(key);
        if (!Files.isRegularFile(file)) {
            return null;
        }
        try {
            long size = Files.size(file);
            if (size < 16 + 32 || size > MAX_ENTRY_BYTES) {
                corrupt.incrementAndGet();
                deleteQuietly(file);
                return null;
            }
            byte[] all = Files.readAllBytes(file);
            ByteBuffer buf = ByteBuffer.wrap(all);
            if (buf.remaining() < 16 + 32) {
                corrupt.incrementAndGet();
                deleteQuietly(file);
                return null;
            }
            int magic = buf.getInt();
            int schema = buf.getInt();
            int length = buf.getInt();
            if (magic != MAGIC || schema != SCHEMA_VERSION
                || length < 0 || length > MAX_ENTRY_BYTES
                || buf.remaining() != 32 + length) {
                corrupt.incrementAndGet();
                deleteQuietly(file);
                return null;
            }
            byte[] expected = new byte[32];
            buf.get(expected);
            byte[] payload = new byte[length];
            buf.get(payload);
            if (!Arrays.equals(expected, sha256(payload))) {
                corrupt.incrementAndGet();
                deleteQuietly(file);
                return null;
            }
            try {
                return codec.decode(payload);
            } catch (Exception decodeError) {
                corrupt.incrementAndGet();
                deleteQuietly(file);
                return null;
            }
        } catch (IOException e) {
            errors.incrementAndGet();
            return null;
        }
    }

    private static void putEntry(String key, byte[] payload) throws IOException {
        if (payload.length > MAX_ENTRY_BYTES) {
            throw new IOException("payload too large: " + payload.length);
        }
        Path dir = cacheDir;
        Files.createDirectories(dir);
        Path target = entryPath(key);
        Path tmp = Files.createTempFile(dir, key + ".", ".tmp");
        boolean moved = false;
        try {
            try (var out = Files.newOutputStream(tmp)) {
                var dos = new DataOutputStream(out);
                dos.writeInt(MAGIC);
                dos.writeInt(SCHEMA_VERSION);
                dos.writeInt(payload.length);
                dos.write(sha256(payload));
                dos.write(payload);
                dos.flush();
            }
            try {
                Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
            }
            moved = true;
        } finally {
            if (!moved) {
                deleteQuietly(tmp);
            }
        }
    }

    private static Path entryPath(String key) {
        if (key == null || key.length() != 64 || !key.matches("[0-9a-f]+")) {
            throw new IllegalArgumentException("invalid shader cache key");
        }
        return cacheDir.resolve(key + ".bin");
    }

    private static void deleteQuietly(Path file) {
        try {
            Files.deleteIfExists(file);
        } catch (IOException ignored) {
        }
    }

    // -----------------------------------------------------------------------
    // Key construction
    // -----------------------------------------------------------------------

    /**
     * Length-delimited SHA-256 key builder. Includes the cache schema version
     * and a namespace so Java HLSL entries and different shader families can
     * never alias each other.
     */
    public static KeyBuilder key(String namespace) {
        return new KeyBuilder(namespace);
    }

    public static final class KeyBuilder {
        private final MessageDigest digest;

        private KeyBuilder(String namespace) {
            try {
                this.digest = MessageDigest.getInstance("SHA-256");
            } catch (NoSuchAlgorithmException e) {
                throw new IllegalStateException(e);
            }
            addInt(SCHEMA_VERSION);
            add(namespace);
        }

        public KeyBuilder add(String value) {
            if (value == null) {
                addRaw(new byte[] {-1}, 0, 1);
                return this;
            }
            byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
            byte[] len = ByteBuffer.allocate(4).putInt(bytes.length).array();
            addRaw(len, 0, 4);
            addRaw(bytes, 0, bytes.length);
            return this;
        }

        public KeyBuilder addInt(int value) {
            byte[] b = ByteBuffer.allocate(4).putInt(value).array();
            addRaw(b, 0, 4);
            return this;
        }

        public KeyBuilder addBoolean(boolean value) {
            addRaw(new byte[] {(byte) (value ? 1 : 0)}, 0, 1);
            return this;
        }

        public KeyBuilder addBytes(byte[] bytes) {
            if (bytes == null) {
                addRaw(new byte[] {-1}, 0, 1);
                return this;
            }
            addInt(bytes.length);
            addRaw(bytes, 0, bytes.length);
            return this;
        }

        public KeyBuilder addByteBuffer(ByteBuffer buffer) {
            if (buffer == null) {
                addRaw(new byte[] {-1}, 0, 1);
                return this;
            }
            ByteBuffer dup = buffer.duplicate();
            byte[] bytes = new byte[dup.remaining()];
            dup.get(bytes);
            return addBytes(bytes);
        }

        public String build() {
            MessageDigest copy;
            try {
                copy = (MessageDigest) digest.clone();
            } catch (CloneNotSupportedException e) {
                throw new IllegalStateException(e);
            }
            return toHex(copy.digest());
        }

        private void addRaw(byte[] bytes, int off, int len) {
            digest.update(bytes, off, len);
        }
    }

    private static byte[] sha256(byte[] data) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(data);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String toHex(byte[] bytes) {
        char[] out = new char[bytes.length * 2];
        final char[] hex = "0123456789abcdef".toCharArray();
        for (int i = 0; i < bytes.length; i++) {
            int v = bytes[i] & 0xFF;
            out[i * 2] = hex[v >>> 4];
            out[i * 2 + 1] = hex[v & 0xF];
        }
        return new String(out);
    }

    // -----------------------------------------------------------------------
    // Payload helpers
    // -----------------------------------------------------------------------

    public static byte[] encodeStrings(String... values) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream(1024);
        DataOutputStream out = new DataOutputStream(bytes);
        out.writeInt(values.length);
        for (String value : values) {
            if (value == null) {
                out.writeInt(-1);
            } else {
                byte[] utf8 = value.getBytes(StandardCharsets.UTF_8);
                out.writeInt(utf8.length);
                out.write(utf8);
            }
        }
        out.flush();
        return bytes.toByteArray();
    }

    public static String[] decodeStrings(byte[] payload, int expectedCount) throws IOException {
        DataInputStream in = new DataInputStream(new ByteArrayInputStream(payload));
        int count = in.readInt();
        if (count != expectedCount) {
            throw new IOException("unexpected string count " + count);
        }
        String[] values = new String[count];
        for (int i = 0; i < count; i++) {
            int len = in.readInt();
            if (len == -1) {
                values[i] = null;
            } else {
                if (len < 0 || len > payload.length) {
                    throw new IOException("bad string length " + len);
                }
                byte[] utf8 = new byte[len];
                in.readFully(utf8);
                values[i] = new String(utf8, StandardCharsets.UTF_8);
            }
        }
        if (in.read() != -1) {
            throw new IOException("trailing payload bytes");
        }
        return values;
    }

    public static byte[] encodeIntsAndStrings(int[] ints, String... values) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream(1024);
        DataOutputStream out = new DataOutputStream(bytes);
        out.writeInt(ints.length);
        for (int v : ints) out.writeInt(v);
        out.writeInt(values.length);
        for (String value : values) {
            if (value == null) {
                out.writeInt(-1);
            } else {
                byte[] utf8 = value.getBytes(StandardCharsets.UTF_8);
                out.writeInt(utf8.length);
                out.write(utf8);
            }
        }
        out.flush();
        return bytes.toByteArray();
    }

    public record IntsAndStrings(int[] ints, String[] strings) {
    }

    public static IntsAndStrings decodeIntsAndStrings(byte[] payload) throws IOException {
        DataInputStream in = new DataInputStream(new ByteArrayInputStream(payload));
        int ni = in.readInt();
        if (ni < 0 || ni > 64) throw new IOException("bad int count " + ni);
        int[] ints = new int[ni];
        for (int i = 0; i < ni; i++) ints[i] = in.readInt();
        int ns = in.readInt();
        if (ns < 0 || ns > 16) throw new IOException("bad string count " + ns);
        String[] strings = new String[ns];
        for (int i = 0; i < ns; i++) {
            int len = in.readInt();
            if (len == -1) {
                strings[i] = null;
            } else {
                if (len < 0 || len > payload.length) throw new IOException("bad string length " + len);
                byte[] utf8 = new byte[len];
                in.readFully(utf8);
                strings[i] = new String(utf8, StandardCharsets.UTF_8);
            }
        }
        if (in.read() != -1) throw new IOException("trailing payload bytes");
        return new IntsAndStrings(ints, strings);
    }

    // -----------------------------------------------------------------------
    // Stats
    // -----------------------------------------------------------------------

    public static String summary() {
        return "enabled=" + enabled
            + " dir=" + cacheDir
            + " hits=" + hits.get()
            + " misses=" + misses.get()
            + " writes=" + writes.get()
            + " corrupt=" + corrupt.get()
            + " errors=" + errors.get()
            + " dedup=" + dedup.get()
            + " files=" + countEntries();
    }

    private static long countEntries() {
        try {
            if (!Files.isDirectory(cacheDir)) return 0;
            try (var stream = Files.list(cacheDir)) {
                return stream.filter(p -> p.getFileName().toString().endsWith(".bin")).count();
            }
        } catch (IOException e) {
            return -1;
        }
    }

    public static void logSummary(String phase) {
        LOGGER.info("[dx12-shader-cache] {} {}", phase, summary());
    }
}
