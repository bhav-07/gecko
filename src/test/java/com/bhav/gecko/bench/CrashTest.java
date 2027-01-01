package com.bhav.gecko.bench;

import ch.qos.logback.classic.Level;
import com.bhav.gecko.exception.KeyNotFoundException;
import com.bhav.gecko.store.memtable.MemTableRecord;

import java.io.BufferedReader;
import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.SplittableRandom;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Process-crash test: repeatedly runs the engine in a child JVM under write load and
 * kills it with SIGKILL at a random moment, then checks the recovered state.
 *
 * Protocol (child stdout, one write() per line, so every line printed before the kill
 * reaches the parent):
 *   S <key> <version|-> state of every key after recovery ('-' = absent)
 *   E <key> <message>   a read failed after recovery
 *   READY               recovery finished, writers starting
 *   B <key> <version> P|D   an op is about to start (put or delete)
 *   A <key>             that op returned, i.e. it was acknowledged
 *
 * Invariant: each key has exactly one writer thread, which has at most one op in
 * flight. So after a crash every key must be in the state its last acknowledged op
 * left it in, or in the state its in-flight op would have left it in. Anything else
 * is a lost or corrupted write.
 *
 * What this does NOT test: SIGKILL leaves the kernel page cache intact, so data that
 * was written but never fsynced still survives. This proves the engine survives a
 * process crash; it says nothing about power loss.
 *
 * Options (key=value): iterations, keys, threads, memtable (bytes), compaction
 * (threshold or off), sync (ms), minRunMs, maxRunMs, startupKillPercent, dataDir, seed.
 */
public final class CrashTest {

    static final Pattern MANIFEST_LINE = Pattern.compile("^(ADD|REMOVE):(\\d+):\\d+$");
    static final Pattern SST_FILE = Pattern.compile("^sst_(\\d+)\\.(data|index|bloom)$");

    public static void main(String[] args) throws Exception {
        if (args.length > 0 && args[0].equals("child")) {
            Child.run(args);
            return;
        }
        Opts o = Opts.parse(args, 0);
        BenchEngine.requireRealDisk(o.dataDir);
        BenchEngine.deleteRecursively(o.dataDir);
        Files.createDirectories(o.dataDir);
        new CrashTest(o).run();
    }

    // ------------------------------------------------------------------ options

    static final class Opts {
        int iterations = 50;
        int keys = 20_000;
        int threads = 4;
        int memtable = 256 * 1024;
        int compaction = 4;
        long syncMs = 200;
        int minRunMs = 200;
        int maxRunMs = 3000;
        int startupKillPercent = 10;
        long seed = System.nanoTime();
        int iteration;                 // child only
        Path dataDir = Paths.get("target/crash-data");

        static Opts parse(String[] args, int from) {
            Opts o = new Opts();
            for (int i = from; i < args.length; i++) {
                String[] kv = args[i].split("=", 2);
                String v = kv[1];
                switch (kv[0]) {
                    case "iterations" -> o.iterations = Integer.parseInt(v);
                    case "keys" -> o.keys = Integer.parseInt(v);
                    case "threads" -> o.threads = Integer.parseInt(v);
                    case "memtable" -> o.memtable = Integer.parseInt(v);
                    case "compaction" -> o.compaction = v.equals("off") ? 1_000_000 : Integer.parseInt(v);
                    case "sync" -> o.syncMs = Long.parseLong(v);
                    case "minRunMs" -> o.minRunMs = Integer.parseInt(v);
                    case "maxRunMs" -> o.maxRunMs = Integer.parseInt(v);
                    case "startupKillPercent" -> o.startupKillPercent = Integer.parseInt(v);
                    case "seed" -> o.seed = Long.parseLong(v);
                    case "iteration" -> o.iteration = Integer.parseInt(v);
                    case "dataDir" -> o.dataDir = Paths.get(v);
                    default -> throw new IllegalArgumentException("unknown option " + kv[0]);
                }
            }
            return o;
        }

        List<String> childArgs(int iteration) {
            return List.of("child", "keys=" + keys, "threads=" + threads, "memtable=" + memtable,
                    "compaction=" + (compaction >= 1_000_000 ? "off" : compaction), "sync=" + syncMs,
                    "dataDir=" + dataDir, "iteration=" + iteration);
        }
    }

    // ------------------------------------------------------------------ parent

    /** A key's state: absent, or present with the version of the put that wrote it. */
    static final long ABSENT = -1;

    private final Opts o;
    private final long[] acked;          // state after the last acknowledged op
    private final long[] inflight;       // state the in-flight op would produce
    private final boolean[] hasInflight;
    private final long[] stored;         // state read back after recovery
    private final boolean[] storedSeen;
    private final Random rnd;

    private long totalAcked;
    private long violations;
    private long readErrors;
    private int verifiedRestarts;
    private int startupKills;
    private int killsWithFlushPending;
    private int killsWithOrphanSSTables;
    private final List<String> examples = new ArrayList<>();

    CrashTest(Opts o) {
        this.o = o;
        acked = new long[o.keys];
        inflight = new long[o.keys];
        hasInflight = new boolean[o.keys];
        stored = new long[o.keys];
        storedSeen = new boolean[o.keys];
        Arrays.fill(acked, ABSENT);
        rnd = new Random(o.seed);
    }

    void run() throws Exception {
        System.out.printf("Crash test: %d iterations, %d keys, %d writer threads, memtable=%dB, compaction=%s, sync=%dms, seed=%d%n",
                o.iterations, o.keys, o.threads, o.memtable, o.compaction >= 1_000_000 ? "off" : o.compaction, o.syncMs, o.seed);
        System.out.println("Data dir: " + o.dataDir.toAbsolutePath() + " (" + BenchEngine.fileSystemType(o.dataDir) + ")");

        for (int it = 1; it <= o.iterations; it++) {
            boolean killDuringStartup = rnd.nextInt(100) < o.startupKillPercent;
            Outcome out = runChild(it, killDuringStartup ? rnd.nextInt(400) : -1,
                    o.minRunMs + rnd.nextInt(Math.max(1, o.maxRunMs - o.minRunMs)));
            if (out.exitedOnItsOwn) {
                System.out.println("Iteration " + it + ": child exited by itself with code " + out.exitCode
                        + ". The engine refused to start or crashed; see " + out.log);
                violations++;
                break;
            }
            inspectAfterKill();
            System.out.printf("Iteration %3d: %s, acked %,d ops, violations so far %d%n", it,
                    out.verified ? "recovered state verified" : "killed during startup (verified next run)",
                    out.ackedThisRun, violations);
        }

        // Final restart with no writers: verify, then shut down cleanly.
        Outcome last = runChild(o.iterations + 1, -1, -1);
        if (!last.verified) {
            System.out.println("Final verification run did not complete; see " + last.log);
            violations++;
        }

        System.out.println();
        System.out.println("============================================================");
        System.out.printf("Kills (SIGKILL):              %d (%d during startup recovery)%n", o.iterations, startupKills);
        System.out.printf("Kills with a flush pending:   %d%n", killsWithFlushPending);
        System.out.printf("Kills mid-flush/compaction:   %d (SSTable files not yet in the manifest)%n", killsWithOrphanSSTables);
        System.out.printf("Restarts verified:            %d (every key checked each time)%n", verifiedRestarts);
        System.out.printf("Acknowledged ops:             %,d%n", totalAcked);
        System.out.printf("Read errors after recovery:   %d%n", readErrors);
        System.out.printf("Invariant violations:         %d%n", violations);
        for (String ex : examples) System.out.println("   " + ex);
        System.out.println("Scope: process crash only. SIGKILL keeps the OS page cache, so this does not test power loss.");
        System.out.println(violations == 0 && readErrors == 0 ? "RESULT: PASS" : "RESULT: FAIL");
        System.exit(violations == 0 && readErrors == 0 ? 0 : 1);
    }

    static final class Outcome {
        boolean verified, exitedOnItsOwn;
        int exitCode;
        long ackedThisRun;
        Path log;
    }

    /**
     * Starts a child. killAfterStartMs >= 0 kills it that long after launch (possibly
     * mid-recovery). Otherwise it is killed runMs after READY; runMs < 0 means a final
     * verification run that is asked to exit cleanly.
     */
    Outcome runChild(int iteration, int killAfterStartMs, int runMs) throws Exception {
        List<String> cmd = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-Xmx1g", "-cp", System.getProperty("java.class.path"), CrashTest.class.getName()));
        cmd.addAll(o.childArgs(iteration));
        if (runMs < 0 && killAfterStartMs < 0) cmd.add("verifyOnly");   // handled by Child
        Path log = o.dataDir.resolve("child-" + iteration + ".log");
        // The protocol goes to a file, not a pipe. Every write() the child made before
        // SIGKILL is in the file (page cache), and reading a file after the process is
        // dead has no race with the JDK's process reaper closing the pipe.
        Path protocolFile = o.dataDir.resolve("protocol-" + iteration + ".txt");
        Files.deleteIfExists(protocolFile);
        Process p = new ProcessBuilder(cmd).redirectError(log.toFile()).redirectOutput(protocolFile.toFile()).start();

        Outcome out = new Outcome();
        out.log = log;

        if (killAfterStartMs >= 0) {
            Thread.sleep(killAfterStartMs);
        } else {
            waitForReady(protocolFile, p, 120_000);
            if (runMs >= 0 && p.isAlive()) Thread.sleep(runMs);
        }

        if (runMs < 0 && killAfterStartMs < 0) {
            if (!p.waitFor(120, TimeUnit.SECONDS)) {   // verify-only child exits by itself
                p.destroyForcibly();
                p.waitFor();
            }
            if (p.exitValue() != 0) out.exitedOnItsOwn = true;
        } else if (p.isAlive()) {
            p.destroyForcibly();                       // SIGKILL on Linux
            p.waitFor();
        } else {
            out.exitedOnItsOwn = true;
        }
        out.exitCode = p.exitValue();

        long[] ackedCount = { 0 };
        boolean ready = replay(protocolFile, ackedCount);
        if (ready) {
            verifiedRestarts++;
            out.verified = true;
        } else if (killAfterStartMs >= 0) {
            startupKills++;
        }
        Files.deleteIfExists(protocolFile);
        out.ackedThisRun = ackedCount[0];
        totalAcked += ackedCount[0];
        return out;
    }

    /** Polls the protocol file until the child has printed READY (or died). */
    private static void waitForReady(Path file, Process p, long timeoutMs) throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMs;
        long offset = 0;
        byte[] tail = new byte[0];
        byte[] marker = "READY\n".getBytes(StandardCharsets.UTF_8);
        while (System.currentTimeMillis() < deadline && p.isAlive()) {
            try (var ch = Files.newByteChannel(file)) {
                if (ch.size() > offset) {
                    ch.position(offset);
                    byte[] chunk = new byte[(int) Math.min(ch.size() - offset, 1 << 20)];
                    java.nio.ByteBuffer buf = java.nio.ByteBuffer.wrap(chunk);
                    while (buf.hasRemaining() && ch.read(buf) > 0) { }
                    offset += buf.position();
                    byte[] joined = new byte[tail.length + buf.position()];
                    System.arraycopy(tail, 0, joined, 0, tail.length);
                    System.arraycopy(chunk, 0, joined, tail.length, buf.position());
                    if (indexOf(joined, marker) >= 0) return;
                    tail = Arrays.copyOfRange(joined, Math.max(0, joined.length - marker.length), joined.length);
                }
            }
            Thread.sleep(20);
        }
    }

    private static int indexOf(byte[] hay, byte[] needle) {
        outer:
        for (int i = 0; i + needle.length <= hay.length; i++) {
            for (int j = 0; j < needle.length; j++) if (hay[i + j] != needle[j]) continue outer;
            return i;
        }
        return -1;
    }

    /**
     * Applies a dead child's protocol file to the model, in order. Only complete lines
     * count: a torn final B line means the op never started, and a torn final A line
     * leaves the op in flight, where both outcomes are allowed. Returns whether READY
     * was reached.
     */
    private boolean replay(Path file, long[] ackedCount) throws IOException {
        Arrays.fill(storedSeen, false);
        byte[] all = Files.readAllBytes(file);
        int end = all.length;
        while (end > 0 && all[end - 1] != '\n') end--;      // drop a partial last line
        boolean ready = false;
        try (BufferedReader r = new BufferedReader(new InputStreamReader(
                new java.io.ByteArrayInputStream(all, 0, end), StandardCharsets.UTF_8))) {
            String line;
            while ((line = r.readLine()) != null) {
                if (line.isEmpty()) continue;
                char c = line.charAt(0);
                if (c == 'B') {
                    String[] f = line.split(" ");
                    int k = Integer.parseInt(f[1]);
                    inflight[k] = f[3].equals("P") ? Long.parseLong(f[2]) : ABSENT;
                    hasInflight[k] = true;
                } else if (c == 'A') {
                    int k = Integer.parseInt(line.substring(2));
                    acked[k] = inflight[k];
                    hasInflight[k] = false;
                    ackedCount[0]++;
                } else if (c == 'S') {
                    String[] f = line.split(" ");
                    int k = Integer.parseInt(f[1]);
                    stored[k] = f[2].equals("-") ? ABSENT : Long.parseLong(f[2]);
                    storedSeen[k] = true;
                } else if (c == 'E') {
                    readErrors++;
                    addExample("read error after recovery: " + line);
                } else if (line.equals("READY")) {
                    // All S lines are in and no B/A line of this run has been applied
                    // yet, so the model still describes the previous run's end state.
                    verifyRecoveredState();
                    ready = true;
                }
            }
        }
        return ready;
    }

    /**
     * Checks every key's recovered state against the model, then adopts the recovered
     * state as the new model. Allowed: the state after the last acknowledged op, or,
     * if an op was in flight at the kill, the state that op would have produced.
     */
    private void verifyRecoveredState() {
        for (int k = 0; k < o.keys; k++) {
            if (!storedSeen[k]) {
                violations++;
                addExample("key " + k + " missing from the recovered read-back");
                continue;
            }
            boolean ok = stored[k] == acked[k] || (hasInflight[k] && stored[k] == inflight[k]);
            if (!ok) {
                violations++;
                addExample("key " + k + ": recovered " + show(stored[k]) + ", last acknowledged " + show(acked[k])
                        + (hasInflight[k] ? ", in flight " + show(inflight[k]) : ", nothing in flight"));
            }
            acked[k] = stored[k];
            hasInflight[k] = false;
        }
    }

    private static String show(long state) {
        return state == ABSENT ? "absent" : "v" + state;
    }

    private void addExample(String s) {
        synchronized (examples) {
            if (examples.size() < 10) examples.add(s);
        }
    }

    /** Looks at the files a SIGKILL left behind, to show which phase the kill hit. */
    private void inspectAfterKill() throws IOException {
        Path wal = o.dataDir.resolve("wal");
        Path sst = o.dataDir.resolve("sst");
        long segments = countFiles(wal, n -> n.startsWith("wal_") && n.endsWith(".log"));
        if (segments > 1) killsWithFlushPending++;

        Set<Integer> referenced = new HashSet<>();
        Path manifest = sst.resolve("gecko.manifest");
        if (Files.exists(manifest)) {
            for (String line : Files.readAllLines(manifest)) {
                Matcher m = MANIFEST_LINE.matcher(line.trim());
                if (m.matches()) referenced.add(Integer.parseInt(m.group(2)));
            }
        }
        if (Files.isDirectory(sst)) {
            try (Stream<Path> files = Files.list(sst)) {
                boolean orphan = files.map(f -> SST_FILE.matcher(f.getFileName().toString()))
                        .filter(Matcher::matches)
                        .anyMatch(m -> !referenced.contains(Integer.parseInt(m.group(1))));
                if (orphan) killsWithOrphanSSTables++;
            }
        }
    }

    private static long countFiles(Path dir, java.util.function.Predicate<String> name) throws IOException {
        if (!Files.isDirectory(dir)) return 0;
        try (Stream<Path> files = Files.list(dir)) {
            return files.filter(f -> name.test(f.getFileName().toString())).count();
        }
    }

    // ------------------------------------------------------------------ child

    static final class Child {
        private static FileOutputStream protocol;

        static void run(String[] args) throws Exception {
            // Keep stdout for the protocol only: route System.out (and so any console
            // logging) to stderr before any logger is created.
            protocol = new FileOutputStream(FileDescriptor.out);
            System.setOut(new PrintStream(new FileOutputStream(FileDescriptor.err), true));
            BenchEngine.setLogLevel(Level.ERROR);

            boolean verifyOnly = Arrays.asList(args).contains("verifyOnly");
            Opts o = Opts.parse(Arrays.stream(args).skip(1).filter(a -> !a.equals("verifyOnly")).toArray(String[]::new), 0);
            String[] keys = new String[o.keys];
            for (int i = 0; i < o.keys; i++) keys[i] = String.format("k%015d", i);

            BenchEngine e = BenchEngine.open(new BenchEngine.Config(o.dataDir, o.memtable, o.syncMs, true, 1000, o.compaction));

            // Read back every key and report it, in large writes so this is quick.
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < o.keys; i++) {
                try {
                    MemTableRecord r = e.store.get(keys[i]);
                    sb.append("S ").append(i).append(' ').append(versionOf(r.getValue())).append('\n');
                } catch (KeyNotFoundException ex) {
                    sb.append("S ").append(i).append(" -\n");
                } catch (RuntimeException ex) {
                    sb.append("S ").append(i).append(" -\n");
                    sb.append("E ").append(i).append(' ').append(String.valueOf(ex.getMessage()).replace('\n', ' ')).append('\n');
                }
                if (sb.length() > 3500) {
                    emit(sb.toString());
                    sb.setLength(0);
                }
            }
            emit(sb.append("READY\n").toString());

            if (verifyOnly) {
                e.close();
                System.exit(0);
            }

            for (int t = 0; t < o.threads; t++) {
                final int tid = t;
                Thread w = new Thread(() -> write(e, keys, o, tid), "writer-" + t);
                w.start();
            }
            Thread.sleep(Long.MAX_VALUE);   // until SIGKILL
        }

        private static void write(BenchEngine e, String[] keys, Opts o, int tid) {
            SplittableRandom rnd = new SplittableRandom(o.iteration * 1000L + tid);
            int owned = (o.keys - tid + o.threads - 1) / o.threads;
            long seq = 0;
            char[] filler = new char[100];
            Arrays.fill(filler, 'x');
            try {
                while (true) {
                    int k = tid + o.threads * rnd.nextInt(owned);
                    // Versions are unique per key and increase across iterations.
                    long version = o.iteration * 1_000_000_000L + (++seq);
                    boolean put = rnd.nextInt(100) < 85;
                    emit("B " + k + " " + version + (put ? " P\n" : " D\n"));
                    if (put) {
                        e.store.put(keys[k], "v" + version + "|" + new String(filler, 0, 80));
                    } else {
                        e.store.delete(keys[k]);
                    }
                    emit("A " + k + "\n");
                }
            } catch (Exception ex) {
                System.err.println("writer " + tid + " failed: " + ex);
                ex.printStackTrace();
                Runtime.getRuntime().halt(3);
            }
        }

        static long versionOf(String value) {
            return Long.parseLong(value.substring(1, value.indexOf('|')));
        }

        /** One write() call per chunk; lines are under PIPE_BUF so they are never split. */
        private static synchronized void emit(String s) {
            try {
                protocol.write(s.getBytes(StandardCharsets.UTF_8));
            } catch (IOException ex) {
                Runtime.getRuntime().halt(4);
            }
        }
    }

}
