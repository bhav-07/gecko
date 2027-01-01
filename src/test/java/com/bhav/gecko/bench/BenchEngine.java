package com.bhav.gecko.bench;

import ch.qos.logback.classic.Level;
import com.bhav.gecko.store.diskstore.DiskStoreServiceImpl;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Opens a DiskStoreServiceImpl outside Spring with explicit settings, so a benchmark
 * or crash test measures the storage engine and nothing else (no HTTP, no JSON, no
 * Spring logging config).
 */
final class BenchEngine implements AutoCloseable {

    record Config(Path dataDir, int memtableBytes, long syncIntervalMs,
                  boolean cacheEnabled, int cacheCapacity, int compactionThreshold) {

        String describe() {
            return "memtable=" + memtableBytes + "B sync=" + (syncIntervalMs == 0 ? "per-write" : syncIntervalMs + "ms")
                    + " cache=" + (cacheEnabled ? cacheCapacity : "off")
                    + " compaction=" + (compactionThreshold >= 1_000_000 ? "off" : compactionThreshold);
        }
    }

    final DiskStoreServiceImpl store;
    final SimpleMeterRegistry registry;

    private BenchEngine(DiskStoreServiceImpl store, SimpleMeterRegistry registry) {
        this.store = store;
        this.registry = registry;
    }

    static BenchEngine open(Config c) {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        DiskStoreServiceImpl store = new DiskStoreServiceImpl(registry);
        set(store, "SST_DIR", c.dataDir().resolve("sst").toString());
        set(store, "WAL_DIR", c.dataDir().resolve("wal").toString());
        set(store, "walSyncIntervalMs", c.syncIntervalMs());
        set(store, "MEMTABLE_FLUSH_THRESHOLD", c.memtableBytes());
        set(store, "CACHE_ENABLED", c.cacheEnabled());
        set(store, "CACHE_CAPACITY", c.cacheCapacity());
        set(store, "COMPACTION_THRESHOLD", c.compactionThreshold());
        store.initialize();
        return new BenchEngine(store, registry);
    }

    /** Frozen memtables waiting for the flush thread. Growth means writes outpace flushing. */
    int pendingMemtables() {
        return ((List<?>) get(store, "immutableMemtables")).size();
    }

    int sstableCount() {
        return ((List<?>) get(store, "sstables")).size();
    }

    long flushCount() {
        Timer t = registry.find("gecko.flush.duration").timer();
        return t == null ? 0 : t.count();
    }

    /** Waits until every frozen memtable has been written out. Returns the wait in ms. */
    long awaitFlushBacklog(long timeoutMs) throws InterruptedException {
        long start = System.nanoTime();
        while (pendingMemtables() > 0) {
            if ((System.nanoTime() - start) / 1_000_000 > timeoutMs) {
                throw new IllegalStateException("flush backlog did not drain in " + timeoutMs + " ms");
            }
            Thread.sleep(5);
        }
        return (System.nanoTime() - start) / 1_000_000;
    }

    /**
     * Waits until no flush or compaction is running or queued. Flushes and compactions
     * share one single-threaded executor, and a flush enqueues its compaction just
     * before it finishes, so two barrier tasks in a row are enough: the first runs after
     * every queued flush, the second after any compaction those flushes enqueued.
     */
    void quiesce(long timeoutMs) throws Exception {
        awaitFlushBacklog(timeoutMs);
        ExecutorService ex = (ExecutorService) get(store, "flushExecutor");
        for (int i = 0; i < 2; i++) {
            ex.submit(() -> { }).get(timeoutMs, TimeUnit.MILLISECONDS);
        }
    }

    /** Graceful shutdown: lets queued flushes and compactions finish. */
    @Override
    public void close() throws InterruptedException {
        store.cleanup();
        ExecutorService ex = (ExecutorService) get(store, "flushExecutor");
        if (!ex.awaitTermination(10, TimeUnit.MINUTES)) {
            throw new IllegalStateException("flushExecutor did not terminate");
        }
    }

    // ------------------------------------------------------------------ helpers

    static void setLogLevel(Level level) {
        ((ch.qos.logback.classic.Logger) LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME)).setLevel(level);
    }

    /** fsync on tmpfs is a no-op, so any durability number measured there is meaningless. */
    static void requireRealDisk(Path dir) throws IOException {
        Files.createDirectories(dir);
        String type = Files.getFileStore(dir).type();
        if (type.equals("tmpfs") || type.equals("ramfs")) {
            throw new IllegalStateException(dir + " is on " + type
                    + ": fsync does nothing there. Use a directory on a real disk.");
        }
    }

    static String fileSystemType(Path dir) {
        try {
            return Files.getFileStore(dir).type();
        } catch (IOException e) {
            return "unknown";
        }
    }

    static void deleteRecursively(Path dir) throws IOException {
        if (!Files.exists(dir)) {
            return;
        }
        try (var walk = Files.walk(dir)) {
            for (Path p : walk.sorted((a, b) -> b.getNameCount() - a.getNameCount()).toList()) {
                Files.delete(p);
            }
        }
    }

    static void copyRecursively(Path from, Path to) throws IOException {
        try (var walk = Files.walk(from)) {
            for (Path p : walk.toList()) {
                Path target = to.resolve(from.relativize(p).toString());
                if (Files.isDirectory(p)) {
                    Files.createDirectories(target);
                } else {
                    Files.copy(p, target);
                }
            }
        }
    }

    private static void set(Object target, String name, Object value) {
        try {
            Field f = target.getClass().getDeclaredField(name);
            f.setAccessible(true);
            f.set(target, value);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("cannot set " + name, e);
        }
    }

    private static Object get(Object target, String name) {
        try {
            Field f = target.getClass().getDeclaredField(name);
            f.setAccessible(true);
            return f.get(target);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("cannot read " + name, e);
        }
    }
}
