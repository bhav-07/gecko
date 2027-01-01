package com.bhav.gecko.bench;

import ch.qos.logback.classic.Level;
import com.bhav.gecko.exception.KeyNotFoundException;
import com.bhav.gecko.store.memtable.MemTableRecord;
import org.HdrHistogram.Histogram;

import java.io.IOException;
import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.SplittableRandom;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.LongAdder;
import java.util.concurrent.locks.LockSupport;

/**
 * Engine-level write benchmark for Gecko.
 *
 * Modes (first argument):
 *   throughput  closed loop: N threads call put() back to back. Gives the maximum
 *               rate. The per-op times it records are service times under saturation,
 *               not latency.
 *   latency     open loop at a fixed total rate. Each op has an intended start time on a
 *               schedule; latency is measured from that time, so a stall also counts
 *               against every op that should have started during it (no coordinated
 *               omission).
 *   suite       the runs used for the README/resume numbers.
 *
 * Every run starts from the same pre-loaded copy of the data set, discards a warmup,
 * measures a fixed window, then reads back every key to check the engine returned
 * the last value written. A run with any wrong reads is reported as invalid.
 *
 * Options are key=value: threads, sync (ms, 0 = fsync per write), cache (on/off),
 * cacheCapacity, memtable (bytes), compaction (threshold, or off), keys, valueBytes,
 * warmup, measure (seconds), rate (ops/s, latency mode), dataDir, outDir.
 */
public final class WriteBenchmark {

    // ------------------------------------------------------------------ settings

    static final class Settings {
        int threads = 8;
        long syncMs = 200;
        boolean cache = true;
        int cacheCapacity = 1000;
        int memtable = 10 * 1024 * 1024;
        int compaction = 4;
        int keys = 1_000_000;
        int valueBytes = 100;
        int warmupSec = 10;
        int measureSec = 60;
        double rate = 0;
        Path dataDir = Paths.get("target/bench-data");
        Path outDir = Paths.get("target/bench-results");

        static Settings parse(String[] args, int from) {
            Settings s = new Settings();
            for (int i = from; i < args.length; i++) {
                String[] kv = args[i].split("=", 2);
                if (kv.length != 2) {
                    throw new IllegalArgumentException("expected key=value, got " + args[i]);
                }
                String v = kv[1];
                switch (kv[0]) {
                    case "threads" -> s.threads = Integer.parseInt(v);
                    case "sync" -> s.syncMs = Long.parseLong(v);
                    case "cache" -> s.cache = v.equals("on") || v.equals("true");
                    case "cacheCapacity" -> s.cacheCapacity = Integer.parseInt(v);
                    case "memtable" -> s.memtable = Integer.parseInt(v);
                    case "compaction" -> s.compaction = v.equals("off") ? 1_000_000 : Integer.parseInt(v);
                    case "keys" -> s.keys = Integer.parseInt(v);
                    case "valueBytes" -> s.valueBytes = Integer.parseInt(v);
                    case "warmup" -> s.warmupSec = Integer.parseInt(v);
                    case "measure" -> s.measureSec = Integer.parseInt(v);
                    case "rate" -> s.rate = Double.parseDouble(v);
                    case "dataDir" -> s.dataDir = Paths.get(v);
                    case "outDir" -> s.outDir = Paths.get(v);
                    default -> throw new IllegalArgumentException("unknown option " + kv[0]);
                }
            }
            if (s.valueBytes < 11) {
                throw new IllegalArgumentException("valueBytes must be at least 11 (it holds the version)");
            }
            return s;
        }

        Settings copy() {
            Settings c = new Settings();
            c.threads = threads; c.syncMs = syncMs; c.cache = cache; c.cacheCapacity = cacheCapacity;
            c.memtable = memtable; c.compaction = compaction; c.keys = keys; c.valueBytes = valueBytes;
            c.warmupSec = warmupSec; c.measureSec = measureSec; c.rate = rate;
            c.dataDir = dataDir; c.outDir = outDir;
            return c;
        }

        BenchEngine.Config engineConfig(Path dir) {
            return new BenchEngine.Config(dir, memtable, syncMs, cache, cacheCapacity, compaction);
        }
    }

    // ------------------------------------------------------------------ workload

    /** Fixed-size keys and values. The value's first 11 chars carry the version so reads can be checked. */
    static final class Workload {
        final String[] keys;
        final char[] filler;

        Workload(int n, int valueBytes) {
            keys = new String[n];
            for (int i = 0; i < n; i++) {
                keys[i] = String.format("k%015d", i);
            }
            filler = new char[valueBytes];
            Arrays.fill(filler, 'x');
        }

        String value(int version) {
            char[] c = filler.clone();
            c[0] = 'v';
            for (int i = 10; i >= 1; i--) {
                c[i] = (char) ('0' + version % 10);
                version /= 10;
            }
            return new String(c);
        }

        static int versionOf(String value) {
            return Integer.parseInt(value.substring(1, 11));
        }

        /** Thread tid owns keys tid, tid+T, tid+2T... so each key has exactly one writer. */
        static int ownedCount(int n, int threads, int tid) {
            return (n - tid + threads - 1) / threads;
        }
    }

    // ------------------------------------------------------------------ results

    static final class Result {
        final Map<String, Object> fields = new LinkedHashMap<>();

        Result put(String k, Object v) {
            fields.put(k, v);
            return this;
        }

        Object get(String k) {
            return fields.get(k);
        }

        String toJson() {
            StringBuilder sb = new StringBuilder("{");
            boolean first = true;
            for (var e : fields.entrySet()) {
                if (!first) sb.append(',');
                first = false;
                sb.append('"').append(e.getKey()).append("\":");
                Object v = e.getValue();
                if (v instanceof Number || v instanceof Boolean) {
                    sb.append(v);
                } else {
                    sb.append('"').append(String.valueOf(v).replace("\\", "\\\\").replace("\"", "\\\"")).append('"');
                }
            }
            return sb.append('}').toString();
        }
    }

    // ------------------------------------------------------------------ main

    public static void main(String[] args) throws Exception {
        if (args.length == 0) {
            System.err.println("usage: WriteBenchmark throughput|latency|suite [key=value ...]");
            System.exit(2);
        }
        BenchEngine.setLogLevel(Level.WARN);
        Settings s = Settings.parse(args, 1);
        BenchEngine.requireRealDisk(s.dataDir);
        Files.createDirectories(s.outDir);
        Path out = s.outDir.resolve("results-"
                + LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")) + ".jsonl");

        Map<String, Object> env = environment(s.dataDir);
        System.out.println("Environment: " + env);
        Result envLine = new Result();
        env.forEach(envLine::put);
        append(out, envLine.put("type", "environment"));

        Workload w = new Workload(s.keys, s.valueBytes);
        Path snapshot = ensureLoaded(s, w);

        List<Result> results = new ArrayList<>();
        switch (args[0]) {
            case "throughput" -> results.add(throughput(s, w, snapshot));
            case "latency" -> {
                if (s.rate <= 0) throw new IllegalArgumentException("latency mode needs rate=<ops/s>");
                results.add(latency(s, w, snapshot));
            }
            case "suite" -> results.addAll(suite(s, w, snapshot));
            default -> throw new IllegalArgumentException("unknown mode " + args[0]);
        }
        for (Result r : results) {
            append(out, r);
        }
        System.out.println();
        printTable(results);
        System.out.println("\nResults written to " + out.toAbsolutePath());
    }

    static List<Result> suite(Settings base, Workload w, Path snapshot) throws Exception {
        List<Result> results = new ArrayList<>();
        // 1. Write throughput vs threads at the shipped 200 ms group fsync.
        Result at8 = null;
        for (int t : new int[] { 1, 2, 4, 8, 12 }) {
            Settings s = base.copy();
            s.threads = t;
            s.syncMs = 200;
            Result r = throughput(s, w, snapshot);
            results.add(r);
            if (t == 8) at8 = r;
        }
        // 2. Cost of durability at 8 threads: 10 ms interval and fsync per write.
        Result perWrite8 = null;
        for (long sync : new long[] { 10, 0 }) {
            Settings s = base.copy();
            s.threads = 8;
            s.syncMs = sync;
            Result r = throughput(s, w, snapshot);
            results.add(r);
            if (sync == 0) perWrite8 = r;
        }
        Settings one = base.copy();
        one.threads = 1;
        one.syncMs = 0;
        results.add(throughput(one, w, snapshot));
        // 3. Cost of the read cache's global lock on the write path.
        Settings noCache = base.copy();
        noCache.threads = 8;
        noCache.syncMs = 200;
        noCache.cache = false;
        results.add(throughput(noCache, w, snapshot));
        // 4. Latency at 50% and 80% of the sustained maximum.
        for (Result max : new Result[] { at8, perWrite8 }) {
            double sustained = (double) max.get("sustained_ops_per_sec");
            for (double frac : new double[] { 0.5, 0.8 }) {
                Settings s = base.copy();
                s.threads = 8;
                s.syncMs = (long) max.get("sync_ms");
                s.rate = Math.max(1, Math.floor(sustained * frac));
                results.add(latency(s, w, snapshot).put("rate_fraction_of_max", frac));
            }
        }
        return results;
    }

    // ------------------------------------------------------------------ load phase

    /**
     * Writes every key once (version 1), shuts down cleanly and keeps the directory as
     * a snapshot. Each run copies it, so every run starts from the same full data set
     * instead of an empty store that grows during the measurement.
     */
    static Path ensureLoaded(Settings s, Workload w) throws Exception {
        Path snap = s.dataDir.resolve("loaded-" + s.keys + "x" + s.valueBytes + "-mt" + s.memtable);
        Path done = snap.resolve("COMPLETE");
        if (Files.exists(done)) {
            System.out.println("Using loaded snapshot " + snap);
            return snap;
        }
        BenchEngine.deleteRecursively(snap);
        System.out.println("Loading " + s.keys + " keys into " + snap + " ...");
        long t0 = System.nanoTime();
        BenchEngine e = BenchEngine.open(new BenchEngine.Config(snap, s.memtable, 200, true, 1000, s.compaction));
        int threads = 8;
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread[] ts = new Thread[threads];
        for (int t = 0; t < threads; t++) {
            final int tid = t;
            ts[t] = new Thread(() -> {
                try {
                    for (int i = tid; i < s.keys; i += threads) {
                        e.store.put(w.keys[i], w.value(1));
                    }
                } catch (Throwable ex) {
                    failure.compareAndSet(null, ex);
                }
            });
            ts[t].start();
        }
        for (Thread t : ts) t.join();
        if (failure.get() != null) throw new IllegalStateException("load failed", failure.get());
        e.quiesce(600_000);   // no flush or compaction running while we verify
        e.close();
        Files.writeString(done, "ok");
        System.out.printf("Loaded in %.1f s%n", (System.nanoTime() - t0) / 1e9);
        return snap;
    }

    static Path freshRunDir(Settings s, Path snapshot) throws IOException {
        Path run = s.dataDir.resolve("run");
        BenchEngine.deleteRecursively(run);
        BenchEngine.copyRecursively(snapshot, run);
        Files.deleteIfExists(run.resolve("COMPLETE"));
        settleDisk();
        return run;
    }

    /**
     * Writes out every dirty page in the system before a run starts. Otherwise the
     * previous run's data (and the snapshot copy) is still being written back during
     * this run, which slows its fsyncs and makes runs depend on what ran before them.
     */
    static void settleDisk() {
        try {
            new ProcessBuilder("sync").inheritIO().start().waitFor();
            Thread.sleep(2000);
        } catch (Exception e) {
            System.out.println("warning: could not run sync: " + e.getMessage());
        }
    }

    // ------------------------------------------------------------------ closed loop

    static Result throughput(Settings s, Workload w, Path snapshot) throws Exception {
        System.out.printf("%n== throughput: threads=%d %s%n", s.threads, s.engineConfig(null).describe());
        Path dir = freshRunDir(s, snapshot);
        BenchEngine e = BenchEngine.open(s.engineConfig(dir));
        int[] versions = new int[s.keys];
        Arrays.fill(versions, 1);

        LongAdder windowOps = new LongAdder();
        Histogram[] service = new Histogram[s.threads];
        AtomicReference<Throwable> failure = new AtomicReference<>();
        var flags = new Flags();

        Thread[] ts = new Thread[s.threads];
        for (int t = 0; t < s.threads; t++) {
            final int tid = t;
            service[t] = new Histogram(3_600_000_000_000L, 3);
            ts[t] = new Thread(() -> {
                SplittableRandom rnd = new SplittableRandom(42 + tid);
                int owned = Workload.ownedCount(s.keys, s.threads, tid);
                try {
                    while (!flags.stop) {
                        int idx = tid + s.threads * rnd.nextInt(owned);
                        int v = ++versions[idx];
                        String value = w.value(v);
                        long t0 = System.nanoTime();
                        e.store.put(w.keys[idx], value);
                        long dt = System.nanoTime() - t0;
                        if (flags.measuring) {
                            windowOps.increment();
                            service[tid].recordValue(dt);
                        }
                    }
                } catch (Throwable ex) {
                    failure.compareAndSet(null, ex);
                    flags.stop = true;
                }
            }, "writer-" + t);
        }

        Sampler sampler = new Sampler(e, flags);
        for (Thread t : ts) t.start();
        sampler.start();

        Thread.sleep(s.warmupSec * 1000L);
        Window win = Window.begin(e, sampler);
        flags.measuring = true;
        Thread.sleep(s.measureSec * 1000L);
        flags.measuring = false;
        win.end(e, sampler);
        flags.stop = true;
        for (Thread t : ts) t.join();
        sampler.halt();
        if (failure.get() != null) throw new IllegalStateException("writer failed", failure.get());

        long drainMs = e.awaitFlushBacklog(600_000);
        e.quiesce(600_000);   // no flush or compaction running while we verify
        Verify v = verify(e, w, versions);
        e.close();

        double sec = win.seconds();
        double tput = windowOps.sum() / sec;
        boolean backlogGrew = win.pendingEnd > win.pendingStart;
        // If unflushed memtables piled up during the window, the acknowledged rate is not
        // sustainable: charge the time it took to write that backlog out.
        double sustained = backlogGrew ? windowOps.sum() / (sec + drainMs / 1000.0) : tput;

        Histogram h = merge(service);
        Result r = base(s, "throughput")
                .put("ops", windowOps.sum())
                .put("window_sec", round(sec, 2))
                .put("ops_per_sec", round(tput, 0))
                .put("sustained_ops_per_sec", round(sustained, 0))
                .put("backlog_grew", backlogGrew)
                .put("pending_memtables_start", win.pendingStart)
                .put("pending_memtables_end", win.pendingEnd)
                .put("pending_memtables_max", sampler.maxPendingInWindow)
                .put("drain_ms_after_stop", drainMs)
                .put("service_p50_us", us(h.getValueAtPercentile(50)))
                .put("service_p99_us", us(h.getValueAtPercentile(99)))
                .put("service_p999_us", us(h.getValueAtPercentile(99.9)))
                .put("service_max_us", us(h.getMaxValue()));
        win.addTo(r, sampler);
        v.addTo(r);
        System.out.printf("   %,.0f ops/s (sustained %,.0f), service p99 %.0f us, flushes %d, compactions %d, verify %s%n",
                tput, sustained, us(h.getValueAtPercentile(99)), r.get("flushes"), r.get("compactions_observed"),
                v.ok() ? "OK" : "FAILED " + v);
        return r;
    }

    // ------------------------------------------------------------------ open loop

    static Result latency(Settings s, Workload w, Path snapshot) throws Exception {
        System.out.printf("%n== latency: rate=%,.0f ops/s threads=%d %s%n", s.rate, s.threads, s.engineConfig(null).describe());
        Path dir = freshRunDir(s, snapshot);
        BenchEngine e = BenchEngine.open(s.engineConfig(dir));
        int[] versions = new int[s.keys];
        Arrays.fill(versions, 1);

        Histogram[] latencyH = new Histogram[s.threads];
        Histogram[] serviceH = new Histogram[s.threads];
        long[] completedInWindow = new long[s.threads];
        AtomicReference<Throwable> failure = new AtomicReference<>();
        var flags = new Flags();

        long interval = (long) (1e9 * s.threads / s.rate);   // per-thread gap between intended starts
        long startNs = System.nanoTime() + 200_000_000L;
        long windowStart = startNs + s.warmupSec * 1_000_000_000L;
        long windowEnd = windowStart + s.measureSec * 1_000_000_000L;
        long giveUp = windowEnd + 30_000_000_000L;

        Thread[] ts = new Thread[s.threads];
        boolean[] overloaded = new boolean[1];
        for (int t = 0; t < s.threads; t++) {
            final int tid = t;
            latencyH[t] = new Histogram(3_600_000_000_000L, 3);
            serviceH[t] = new Histogram(3_600_000_000_000L, 3);
            ts[t] = new Thread(() -> {
                SplittableRandom rnd = new SplittableRandom(42 + tid);
                int owned = Workload.ownedCount(s.keys, s.threads, tid);
                long intended = startNs + interval * tid / s.threads;   // stagger threads
                try {
                    while (intended < windowEnd) {
                        waitUntil(intended);
                        int idx = tid + s.threads * rnd.nextInt(owned);
                        String value = w.value(++versions[idx]);
                        long actual = System.nanoTime();
                        e.store.put(w.keys[idx], value);
                        long done = System.nanoTime();
                        if (intended >= windowStart) {
                            latencyH[tid].recordValue(done - intended);   // includes waiting behind a stall
                            serviceH[tid].recordValue(done - actual);
                            if (done < windowEnd) completedInWindow[tid]++;
                        }
                        intended += interval;
                        if (done > giveUp) {
                            overloaded[0] = true;
                            break;
                        }
                    }
                } catch (Throwable ex) {
                    failure.compareAndSet(null, ex);
                }
            }, "writer-" + t);
        }

        Sampler sampler = new Sampler(e, flags);
        for (Thread t : ts) t.start();
        sampler.start();
        sleepUntil(windowStart);
        Window win = Window.begin(e, sampler);
        flags.measuring = true;
        sleepUntil(windowEnd);
        flags.measuring = false;
        win.end(e, sampler);
        for (Thread t : ts) t.join();
        sampler.halt();
        if (failure.get() != null) throw new IllegalStateException("writer failed", failure.get());

        e.quiesce(600_000);   // no flush or compaction running while we verify
        Verify v = verify(e, w, versions);
        e.close();

        Histogram lat = merge(latencyH);
        Histogram svc = merge(serviceH);
        long completed = Arrays.stream(completedInWindow).sum();
        double achieved = completed / win.seconds();
        Result r = base(s, "latency")
                .put("target_ops_per_sec", round(s.rate, 0))
                .put("completed_in_window_ops_per_sec", round(achieved, 0))
                .put("kept_up", !overloaded[0] && achieved >= 0.98 * s.rate)
                .put("latency_p50_us", us(lat.getValueAtPercentile(50)))
                .put("latency_p99_us", us(lat.getValueAtPercentile(99)))
                .put("latency_p999_us", us(lat.getValueAtPercentile(99.9)))
                .put("latency_max_us", us(lat.getMaxValue()))
                .put("service_p99_us", us(svc.getValueAtPercentile(99)))
                .put("service_p999_us", us(svc.getValueAtPercentile(99.9)))
                .put("service_max_us", us(svc.getMaxValue()))
                .put("pending_memtables_max", sampler.maxPendingInWindow);
        win.addTo(r, sampler);
        v.addTo(r);
        System.out.printf("   p50 %.0f us, p99 %.0f us, p99.9 %.0f us, max %.0f us (service p99 %.0f us, max %.0f us), kept up: %s, verify %s%n",
                us(lat.getValueAtPercentile(50)), us(lat.getValueAtPercentile(99)), us(lat.getValueAtPercentile(99.9)),
                us(lat.getMaxValue()), us(svc.getValueAtPercentile(99)), us(svc.getMaxValue()), r.get("kept_up"), v.ok() ? "OK" : "FAILED " + v);
        return r;
    }

    /**
     * Sleeps (parks) until the intended start. It never busy-spins: spinning load
     * threads would take CPU from the engine's own threads (lock holders, the flush
     * thread, GC) and change what is being measured. The cost is wake-up jitter, which
     * can only make measured latency larger; the harness floor is reported separately.
     */
    static void waitUntil(long targetNs) {
        long remaining;
        while ((remaining = targetNs - System.nanoTime()) > 0) {
            LockSupport.parkNanos(remaining);
        }
    }

    static void sleepUntil(long targetNs) throws InterruptedException {
        long ms;
        while ((ms = (targetNs - System.nanoTime()) / 1_000_000) > 0) {
            Thread.sleep(ms);
        }
    }

    // ------------------------------------------------------------------ verification

    record Verify(long checked, long wrong, long missing, long errors) {
        boolean ok() {
            return wrong == 0 && missing == 0 && errors == 0;
        }

        void addTo(Result r) {
            r.put("verify_keys", checked).put("verify_wrong_value", wrong)
                    .put("verify_missing", missing).put("verify_errors", errors).put("valid", ok());
        }

        @Override
        public String toString() {
            return "(wrong=" + wrong + " missing=" + missing + " errors=" + errors + ")";
        }
    }

    /** Reads every key back and compares it with the last version its owning thread wrote. */
    static Verify verify(BenchEngine e, Workload w, int[] versions) throws InterruptedException {
        int threads = 8;
        long[] wrong = new long[threads], missing = new long[threads], errors = new long[threads];
        Thread[] ts = new Thread[threads];
        for (int t = 0; t < threads; t++) {
            final int tid = t;
            ts[t] = new Thread(() -> {
                for (int i = tid; i < versions.length; i += threads) {
                    try {
                        MemTableRecord rec = e.store.get(w.keys[i]);
                        if (Workload.versionOf(rec.getValue()) != versions[i]) wrong[tid]++;
                    } catch (KeyNotFoundException ex) {
                        missing[tid]++;
                    } catch (RuntimeException ex) {
                        errors[tid]++;
                    }
                }
            });
            ts[t].start();
        }
        for (Thread t : ts) t.join();
        return new Verify(versions.length, Arrays.stream(wrong).sum(), Arrays.stream(missing).sum(),
                Arrays.stream(errors).sum());
    }

    // ------------------------------------------------------------------ sampling

    static final class Flags {
        volatile boolean measuring;
        volatile boolean stop;
    }

    /** Samples flush backlog and SSTable count every 100 ms; a drop in SSTable count is a finished compaction. */
    static final class Sampler extends Thread {
        private final BenchEngine e;
        private final Flags flags;
        private volatile boolean running = true;
        volatile int maxPendingInWindow;
        volatile int compactions;
        volatile int compactionsInWindow;

        Sampler(BenchEngine e, Flags flags) {
            super("sampler");
            this.e = e;
            this.flags = flags;
            setDaemon(true);
        }

        @Override
        public void run() {
            int lastSst = e.sstableCount();
            while (running) {
                int pending = e.pendingMemtables();
                int sst = e.sstableCount();
                if (sst < lastSst) {
                    compactions++;
                    if (flags.measuring) compactionsInWindow++;
                }
                lastSst = sst;
                if (flags.measuring && pending > maxPendingInWindow) maxPendingInWindow = pending;
                try {
                    Thread.sleep(100);
                } catch (InterruptedException ex) {
                    return;
                }
            }
        }

        void halt() throws InterruptedException {
            running = false;
            join();
        }
    }

    static final class Window {
        long t0, t1, flush0, flush1, gcCount0, gcCount1, gcMs0, gcMs1;
        int pendingStart, pendingEnd;

        static Window begin(BenchEngine e, Sampler s) {
            Window w = new Window();
            w.pendingStart = e.pendingMemtables();
            w.flush0 = e.flushCount();
            w.gcCount0 = gcCount();
            w.gcMs0 = gcMs();
            w.t0 = System.nanoTime();
            return w;
        }

        void end(BenchEngine e, Sampler s) {
            t1 = System.nanoTime();
            pendingEnd = e.pendingMemtables();
            flush1 = e.flushCount();
            gcCount1 = gcCount();
            gcMs1 = gcMs();
        }

        double seconds() {
            return (t1 - t0) / 1e9;
        }

        void addTo(Result r, Sampler s) {
            r.put("flushes", flush1 - flush0)
                    .put("compactions_observed", s.compactionsInWindow)
                    .put("gc_count", gcCount1 - gcCount0)
                    .put("gc_ms", gcMs1 - gcMs0);
        }

        private static long gcCount() {
            return ManagementFactory.getGarbageCollectorMXBeans().stream()
                    .mapToLong(GarbageCollectorMXBean::getCollectionCount).sum();
        }

        private static long gcMs() {
            return ManagementFactory.getGarbageCollectorMXBeans().stream()
                    .mapToLong(GarbageCollectorMXBean::getCollectionTime).sum();
        }
    }

    // ------------------------------------------------------------------ output

    static Result base(Settings s, String mode) {
        return new Result().put("type", mode)
                .put("threads", s.threads)
                .put("sync_ms", s.syncMs)
                .put("sync", s.syncMs == 0 ? "per-write" : s.syncMs + "ms")
                .put("cache", s.cache ? String.valueOf(s.cacheCapacity) : "off")
                .put("memtable_bytes", s.memtable)
                .put("compaction_threshold", s.compaction >= 1_000_000 ? "off" : String.valueOf(s.compaction))
                .put("keys", s.keys)
                .put("value_bytes", s.valueBytes)
                .put("warmup_sec", s.warmupSec)
                .put("measure_sec", s.measureSec);
    }

    static void printTable(List<Result> results) {
        System.out.printf("%-10s %4s %-9s %-5s %12s %12s %10s %10s %10s %8s %6s%n",
                "mode", "thr", "sync", "cache", "ops/s", "sustained", "p50 us", "p99 us", "p99.9 us", "flushes", "valid");
        for (Result r : results) {
            boolean lat = r.get("type").equals("latency");
            System.out.printf("%-10s %4s %-9s %-5s %12s %12s %10s %10s %10s %8s %6s%n",
                    r.get("type"), r.get("threads"), r.get("sync"), r.get("cache"),
                    fmt(lat ? r.get("completed_in_window_ops_per_sec") : r.get("ops_per_sec")),
                    lat ? "target " + fmt(r.get("target_ops_per_sec")) : fmt(r.get("sustained_ops_per_sec")),
                    lat ? fmt(r.get("latency_p50_us")) : "svc " + fmt(r.get("service_p50_us")),
                    lat ? fmt(r.get("latency_p99_us")) : "svc " + fmt(r.get("service_p99_us")),
                    lat ? fmt(r.get("latency_p999_us")) : "svc " + fmt(r.get("service_p999_us")),
                    r.get("flushes"), r.get("valid"));
        }
        System.out.println("(throughput rows show service time under saturation, not latency)");
    }

    static Map<String, Object> environment(Path dataDir) {
        Map<String, Object> env = new LinkedHashMap<>();
        env.put("cpu", cpuModel());
        env.put("hw_threads", Runtime.getRuntime().availableProcessors());
        env.put("jvm", System.getProperty("java.vm.name") + " " + System.getProperty("java.version"));
        env.put("max_heap_mb", Runtime.getRuntime().maxMemory() / (1024 * 1024));
        env.put("data_dir", dataDir.toAbsolutePath().toString());
        env.put("filesystem", BenchEngine.fileSystemType(dataDir));
        env.put("git_commit", gitCommit());
        env.put("started", LocalDateTime.now().toString());
        return env;
    }

    private static String cpuModel() {
        try {
            return Files.readAllLines(Paths.get("/proc/cpuinfo")).stream()
                    .filter(l -> l.startsWith("model name")).findFirst()
                    .map(l -> l.substring(l.indexOf(':') + 1).trim()).orElse("unknown");
        } catch (IOException e) {
            return "unknown";
        }
    }

    private static String gitCommit() {
        try {
            Process p = new ProcessBuilder("git", "rev-parse", "--short", "HEAD").redirectErrorStream(true).start();
            String out = new String(p.getInputStream().readAllBytes()).trim();
            String dirty = new String(new ProcessBuilder("git", "status", "--porcelain", "--untracked-files=no")
                    .start().getInputStream().readAllBytes()).isBlank() ? "" : "-dirty";
            return p.waitFor() == 0 ? out + dirty : "unknown";
        } catch (Exception e) {
            return "unknown";
        }
    }

    static void append(Path out, Result r) throws IOException {
        Files.writeString(out, r.toJson() + "\n", StandardOpenOption.CREATE, StandardOpenOption.APPEND);
    }

    static Histogram merge(Histogram[] hs) {
        Histogram all = new Histogram(3_600_000_000_000L, 3);
        for (Histogram h : hs) all.add(h);
        return all;
    }

    static double us(long ns) {
        return round(ns / 1000.0, 1);
    }

    static double round(double v, int places) {
        double f = Math.pow(10, places);
        return Math.round(v * f) / f;
    }

    static String fmt(Object o) {
        if (o instanceof Number n) return String.format("%,.0f", n.doubleValue());
        return String.valueOf(o);
    }

    private WriteBenchmark() {
    }
}
