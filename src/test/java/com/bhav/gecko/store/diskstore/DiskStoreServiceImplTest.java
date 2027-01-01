package com.bhav.gecko.store.diskstore;

import com.bhav.gecko.exception.KeyNotFoundException;
import com.bhav.gecko.store.memtable.MemTableRecord;
import com.bhav.gecko.store.wal.Operation;
import com.bhav.gecko.store.wal.WriteAheadLog;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class DiskStoreServiceImplTest {

    @TempDir
    Path tempDir;

    private DiskStoreServiceImpl newStore(int flushThresholdBytes, int compactionThreshold) {
        DiskStoreServiceImpl store = new DiskStoreServiceImpl(new SimpleMeterRegistry());
        ReflectionTestUtils.setField(store, "SST_DIR", tempDir.resolve("sst").toString());
        ReflectionTestUtils.setField(store, "WAL_DIR", tempDir.resolve("wal").toString());
        ReflectionTestUtils.setField(store, "walSyncIntervalMs", 50L);
        ReflectionTestUtils.setField(store, "MEMTABLE_FLUSH_THRESHOLD", flushThresholdBytes);
        ReflectionTestUtils.setField(store, "CACHE_ENABLED", true);
        ReflectionTestUtils.setField(store, "CACHE_CAPACITY", 100);
        ReflectionTestUtils.setField(store, "COMPACTION_THRESHOLD", compactionThreshold);
        store.initialize();
        return store;
    }

    private static void shutdownAndWait(DiskStoreServiceImpl store) throws InterruptedException {
        store.cleanup();
        ExecutorService flush = (ExecutorService) ReflectionTestUtils.getField(store, "flushExecutor");
        assertTrue(flush.awaitTermination(60, TimeUnit.SECONDS));
    }

    /**
     * Each thread owns its keys, so the expected value of every read is known.
     * A tiny flush threshold forces many memtable swaps while threads read their
     * own writes back, which exercises the flush hand-off (I1) and the ordering of
     * pending memtables (I2). Compaction is disabled because the shared file
     * pointer (I5) and merge ordering (C1) bugs are not fixed yet.
     */
    @Test
    void readsYourWritesAcrossManyFlushesAndSurvivesRestart() throws Exception {
        int threads = 6, keysPerThread = 25, rounds = 40;
        // Small enough for one thread's keys (about 700 bytes) to fill a memtable, so there
        // are many flushes even if the threads happen to run one after another.
        int flushThreshold = 512;
        DiskStoreServiceImpl store = newStore(flushThreshold, 1_000_000);

        ExecutorService pool = Executors.newFixedThreadPool(threads);
        List<Future<?>> futures = new ArrayList<>();
        for (int t = 0; t < threads; t++) {
            final int tid = t;
            futures.add(pool.submit(() -> {
                for (int r = 0; r < rounds; r++) {
                    for (int k = 0; k < keysPerThread; k++) {
                        String key = "t" + tid + "-k" + k;
                        String value = "r" + r;
                        store.put(key, value);
                        assertEquals(value, store.get(key).getValue(), "read-your-writes for " + key);
                    }
                }
                return null;
            }));
        }
        for (Future<?> f : futures) {
            f.get(120, TimeUnit.SECONDS);
        }
        pool.shutdown();

        String last = "r" + (rounds - 1);
        for (int t = 0; t < threads; t++) {
            for (int k = 0; k < keysPerThread; k++) {
                assertEquals(last, store.get("t" + t + "-k" + k).getValue());
            }
        }
        shutdownAndWait(store);

        // Counted after shutdown, because writers can outrun the flush thread.
        @SuppressWarnings("unchecked")
        List<Object> sstables = (List<Object>) ReflectionTestUtils.getField(store, "sstables");
        assertTrue(sstables.size() > 5, "test should have produced several flushes, got " + sstables.size());

        // Restart on the same directories: every key must still have its last value.
        DiskStoreServiceImpl restarted = newStore(flushThreshold, 1_000_000);
        for (int t = 0; t < threads; t++) {
            for (int k = 0; k < keysPerThread; k++) {
                assertEquals(last, restarted.get("t" + t + "-k" + k).getValue());
            }
        }
        shutdownAndWait(restarted);
    }

    /** Waits until no flush or compaction is queued or running (they share one executor). */
    private static void quiesce(DiskStoreServiceImpl store) throws Exception {
        List<?> pending = (List<?>) ReflectionTestUtils.getField(store, "immutableMemtables");
        while (!pending.isEmpty()) {
            Thread.sleep(5);
        }
        ExecutorService ex = (ExecutorService) ReflectionTestUtils.getField(store, "flushExecutor");
        for (int i = 0; i < 2; i++) {
            ex.submit(() -> { }).get(60, TimeUnit.SECONDS);
        }
    }

    /**
     * Regression test for C1. With a tiny memtable and compaction every 4 SSTables,
     * flushes and full-database compactions happen constantly. When compaction ran on
     * its own thread, a flush finishing during a merge got a lower SSTable id than the
     * merged table, so the merged table's older values shadowed the newer flush.
     * Reads only happen after writers stop, so this checks ordering alone.
     */
    @Test
    void newestValueWinsWhenCompactionsAndFlushesInterleave() throws Exception {
        int threads = 4, keysPerThread = 200, rounds = 60;
        DiskStoreServiceImpl store = newStore(2048, 4);

        ExecutorService pool = Executors.newFixedThreadPool(threads);
        List<Future<?>> futures = new ArrayList<>();
        for (int t = 0; t < threads; t++) {
            final int tid = t;
            futures.add(pool.submit(() -> {
                for (int r = 0; r < rounds; r++) {
                    for (int k = 0; k < keysPerThread; k++) {
                        store.put("t" + tid + "-k" + k, "r" + r);
                    }
                }
                return null;
            }));
        }
        for (Future<?> f : futures) {
            f.get(120, TimeUnit.SECONDS);
        }
        pool.shutdown();
        quiesce(store);

        String last = "r" + (rounds - 1);
        int stale = 0;
        for (int t = 0; t < threads; t++) {
            for (int k = 0; k < keysPerThread; k++) {
                if (!last.equals(store.get("t" + t + "-k" + k).getValue())) stale++;
            }
        }
        assertEquals(0, stale, "keys returning an older value than the last write");
        shutdownAndWait(store);

        // The manifest must restore the same, correct order after a restart.
        DiskStoreServiceImpl restarted = newStore(2048, 4);
        for (int t = 0; t < threads; t++) {
            for (int k = 0; k < keysPerThread; k++) {
                assertEquals(last, restarted.get("t" + t + "-k" + k).getValue());
            }
        }
        shutdownAndWait(restarted);
    }

    @Test
    void deletesSurviveFlushAndRestart() throws Exception {
        DiskStoreServiceImpl store = newStore(512, 1_000_000);
        for (int i = 0; i < 50; i++) {
            store.put("key" + i, "value" + i);
        }
        store.delete("key7");
        for (int i = 50; i < 100; i++) {
            store.put("key" + i, "value" + i);
        }
        assertThrows(KeyNotFoundException.class, () -> store.get("key7"));
        shutdownAndWait(store);

        DiskStoreServiceImpl restarted = newStore(512, 1_000_000);
        assertThrows(KeyNotFoundException.class, () -> restarted.get("key7"));
        assertEquals("value8", restarted.get("key8").getValue());
        shutdownAndWait(restarted);
    }

    @Test
    void startupFailsWhenManifestListsAMissingSSTable() throws Exception {
        Path sstDir = tempDir.resolve("sst");
        Files.createDirectories(sstDir);
        Files.writeString(sstDir.resolve("gecko.manifest"), "ADD:99:1700000000000\n");

        RuntimeException e = assertThrows(RuntimeException.class, () -> newStore(4096, 4));
        assertTrue(e.getCause().getMessage().contains("sst_99"), e.getCause().getMessage());
        assertFalse(Files.exists(sstDir.resolve("sst_99.data")), "startup must not create an empty table");
    }

    private static WriteAheadLog activeWal(DiskStoreServiceImpl store) {
        return (WriteAheadLog) ReflectionTestUtils.getField(store, "activeWal");
    }

    private Path writeSegment(long number, String... keyValues) throws Exception {
        Path file = tempDir.resolve("wal").resolve("wal_" + number + ".log");
        WriteAheadLog wal = new WriteAheadLog(file.toString());
        for (int i = 0; i < keyValues.length; i += 2) {
            wal.appendWALOperation(Operation.PUT, new MemTableRecord(keyValues[i], keyValues[i + 1]));
        }
        wal.close();
        return file;
    }

    /**
     * Recovery deletes the segments it replayed. If one held records it could not read,
     * that file is the only copy of them, so it must be kept.
     */
    @Test
    void damagedSegmentIsKeptAndLaterSegmentsStillReplay() throws Exception {
        Path damaged = writeSegment(1, "a", "old", "b", "1", "c", "1");
        byte[] bytes = Files.readAllBytes(damaged);
        bytes[bytes.length / 2] ^= (byte) 0xFF;      // inside the second of three records
        Files.write(damaged, bytes);
        writeSegment(2, "a", "new", "d", "1");

        DiskStoreServiceImpl store = newStore(4096, 1_000_000);
        assertEquals("new", store.get("a").getValue());
        assertEquals("1", store.get("d").getValue());
        assertThrows(KeyNotFoundException.class, () -> store.get("b"));
        assertThrows(KeyNotFoundException.class, () -> store.get("c"));
        assertFalse(Files.exists(damaged), "a damaged segment must not be replayed again");
        assertArrayEquals(bytes, Files.readAllBytes(tempDir.resolve("wal").resolve("wal_1.log.corrupt")));
        // wal_2 was replayed and deleted, and the kept file's number must not be used again.
        assertTrue(activeWal(store).getFilePath().endsWith("wal_2.log"), activeWal(store).getFilePath());
        shutdownAndWait(store);
    }
}
