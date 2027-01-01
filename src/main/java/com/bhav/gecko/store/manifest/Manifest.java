package com.bhav.gecko.store.manifest;

import com.bhav.gecko.store.FileSync;
import org.apache.commons.logging.Log;
import org.apache.commons.logging.LogFactory;

import java.io.*;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;

/**
 * Manifest tracks which SSTables are currently active in the database.
 *
 * It is the single source of truth for SSTable state across server restarts.
 * The manifest file is append-only and crash-safe — every write is fsynced
 * to disk before the corresponding WAL segment is deleted.
 *
 * File format (one line per event):
 *   ACTION:SST_ID:TIMESTAMP
 *
 * Example:
 *   ADD:1:1753012345678
 *   ADD:2:1753012346000
 *   REMOVE:1:1753012399000   <- used later during compaction
 */
public class Manifest {

    private static final Log logger = LogFactory.getLog(Manifest.class);
    private static final String MANIFEST_FILENAME = "gecko.manifest";
    private static final String ACTION_ADD = "ADD";
    private static final String ACTION_REMOVE = "REMOVE";

    private final String manifestPath;
    private final List<ManifestEntry> entries = new ArrayList<>();

    // Set when a failed append could not be rolled back: the file may end in half a line,
    // and everything after goodLength has to go before the next append.
    private boolean brokenTail;
    private long goodLength;

    public Manifest(String sstDirectory) {
        this.manifestPath = sstDirectory + File.separator + MANIFEST_FILENAME;
    }

    /**
     * Reads the manifest file from disk and populates the in-memory entries list.
     * If the file doesn't exist, this is treated as a fresh database with no SSTables.
     *
     * A last line with no newline is an append that a crash cut short. It is removed from
     * the file, because the next append would otherwise continue that line and both would
     * be lost. Dropping it is safe: its fsync never returned, so the caller had not yet
     * deleted the WAL segment or the SSTables that hold the same data.
     *
     * A malformed line that does end in a newline is damage, not a crash. Skipping it could
     * silently lose an SSTable, so this throws and leaves the file as it is.
     */
    public synchronized void load() throws IOException {
        Path path = Paths.get(manifestPath);
        if (!Files.exists(path)) {
            logger.info("No manifest file found — starting fresh database");
            return;
        }

        byte[] bytes = Files.readAllBytes(path);
        int committed = bytes.length;
        while (committed > 0 && bytes[committed - 1] != '\n') {
            committed--;
        }

        String[] lines = new String(bytes, 0, committed, StandardCharsets.UTF_8).split("\n");
        for (int i = 0; i < lines.length; i++) {
            if (lines[i].isBlank()) continue;
            try {
                entries.add(ManifestEntry.fromLine(lines[i]));
            } catch (IllegalArgumentException e) {
                throw new IOException("Manifest " + manifestPath + " is damaged at line " + (i + 1)
                        + ": '" + lines[i].trim() + "'. Refusing to start, because skipping it could"
                        + " lose an SSTable. Compare it with the sst_* files and repair it by hand.", e);
            }
        }

        if (committed < bytes.length) {
            logger.warn("Removing an unfinished last line from the manifest: '"
                    + new String(bytes, committed, bytes.length - committed, StandardCharsets.UTF_8) + "'");
            try (FileChannel channel = FileChannel.open(path, StandardOpenOption.WRITE)) {
                truncate(channel, committed);
            }
        }

        logger.info("Manifest loaded: " + entries.size() + " entries, "
                + getActiveSSTIds().size() + " active SSTables");
    }

    /**
     * Appends a new ADD entry to the manifest file for a freshly flushed SSTable.
     * This is the crash-safe commit point — we fsync the manifest before the caller
     * deletes the WAL segment.
     */
    public synchronized void addEntry(int sstCounter) throws IOException {
        ManifestEntry entry = new ManifestEntry(ACTION_ADD, sstCounter, System.currentTimeMillis());
        appendToDisk(entry);
        entries.add(entry);
        logger.info("Manifest: recorded ADD for sst_" + sstCounter);
    }

    /**
     * Appends a REMOVE entry for an SSTable that has been merged away during compaction.
     */
    public synchronized void removeEntry(int sstCounter) throws IOException {
        ManifestEntry entry = new ManifestEntry(ACTION_REMOVE, sstCounter, System.currentTimeMillis());
        appendToDisk(entry);
        entries.add(entry);
        logger.info("Manifest: recorded REMOVE for sst_" + sstCounter);
    }

    /**
     * Returns the IDs of all currently active SSTables by replaying the log:
     * an ID is active if it has been ADD-ed and not subsequently REMOVE-d.
     * The returned list is in insertion order — oldest first — which is the
     * correct order to add them to DiskStoreServiceImpl.sstables so that
     * sstables.add(0, sst) during future flushes always puts the newest first.
     */
    public synchronized List<Integer> getActiveSSTIds() {
        List<Integer> active = new ArrayList<>();
        for (ManifestEntry entry : entries) {
            if (ACTION_ADD.equals(entry.getAction())) {
                active.add(entry.getSstId());
            } else if (ACTION_REMOVE.equals(entry.getAction())) {
                active.remove(Integer.valueOf(entry.getSstId()));
            }
        }
        return active;
    }

    /**
     * Returns the highest SSTable ID currently tracked by the manifest.
     * Used on startup to initialize the SSTable counter so new flushes
     * don't collide with existing filenames.
     * Returns 0 if no SSTables have been recorded yet.
     */
    public synchronized int getMaxSSTId() {
        return entries.stream()
                .filter(e -> ACTION_ADD.equals(e.getAction()))
                .mapToInt(ManifestEntry::getSstId)
                .max()
                .orElse(0);
    }

    // -----------------------------------------------------------------------
    // Private Helpers
    // -----------------------------------------------------------------------

    /**
     * Appends a single entry line to the manifest file and fsyncs it to disk.
     * This guarantees the entry survives a power failure immediately after the write.
     * If the append fails, whatever part of the line was written is removed again, so the
     * next append starts on a line of its own.
     */
    private void appendToDisk(ManifestEntry entry) throws IOException {
        Path path = Paths.get(manifestPath);
        // Ensure the parent directory exists
        Files.createDirectories(path.getParent());

        String line = entry.toLine() + System.lineSeparator();
        byte[] bytes = line.getBytes(StandardCharsets.UTF_8);

        boolean isNewFile = !Files.exists(path);
        try (FileChannel channel = FileChannel.open(path,
                StandardOpenOption.CREATE, StandardOpenOption.WRITE)) {
            long end = channel.size();
            if (brokenTail) {
                // An earlier rollback failed. Retry it before adding anything.
                truncate(channel, goodLength);
                end = goodLength;
                brokenTail = false;
            }
            try {
                channel.position(end);
                // Critical: forces the OS page cache to physical disk before we return
                // to the caller, who will then delete the WAL segment.
                writeAndSync(channel, bytes);
            } catch (IOException e) {
                goodLength = end;
                brokenTail = true;
                try {
                    truncate(channel, end);
                    brokenTail = false;
                } catch (IOException rollback) {
                    e.addSuppressed(rollback);
                }
                throw e;
            }
        }
        if (isNewFile) {
            // The first write creates the manifest file; persist its directory entry too.
            FileSync.syncDirectory(path.getParent());
        }
    }

    /** Separate from appendToDisk so a test can make it fail halfway. */
    void writeAndSync(FileChannel channel, byte[] bytes) throws IOException {
        ByteBuffer buffer = ByteBuffer.wrap(bytes);
        while (buffer.hasRemaining()) {
            channel.write(buffer);
        }
        channel.force(true);
    }

    private static void truncate(FileChannel channel, long length) throws IOException {
        channel.truncate(length);
        channel.force(true);
    }

    public String getManifestPath() {
        return manifestPath;
    }

    public synchronized List<ManifestEntry> getEntries() {
        return new ArrayList<>(entries);
    }
}
