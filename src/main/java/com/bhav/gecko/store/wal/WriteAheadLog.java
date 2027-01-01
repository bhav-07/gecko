package com.bhav.gecko.store.wal;

import com.bhav.gecko.store.FileSync;
import com.bhav.gecko.store.memtable.Header;
import com.bhav.gecko.store.memtable.MemTableRecord;

import org.apache.commons.logging.Log;
import org.apache.commons.logging.LogFactory;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class WriteAheadLog {

    private static final Log logger = LogFactory.getLog(WriteAheadLog.class);
    private static final String CORRUPT_SUFFIX = ".corrupt";
    private static final Pattern SEGMENT = Pattern.compile("wal_(\\d+)\\.log");
    private static final Pattern SEGMENT_OR_CORRUPT = Pattern.compile("wal_(\\d+)\\.log(\\.corrupt)?");

    private final String filePath;
    private FileOutputStream fileStream;
    private boolean closed;
    // The first append or fsync error. Once set, this segment never accepts a write again.
    private IOException failure;

    public WriteAheadLog(String filePath) throws IOException {
        this.filePath = filePath;
        Path path = Paths.get(filePath);

        Files.createDirectories(path.getParent());
        if (!Files.exists(path)) {
            Files.createFile(path);
        }
        this.fileStream = new FileOutputStream(path.toFile(), true);
    }

    /**
     * Creates the next segment. Its number is one more than the highest in the directory,
     * so segments replay in the order they were created whatever the clock does, and two
     * can never share a file. Segments named by timestamp, as older versions did, are
     * simply large numbers, so new ones still sort after them.
     */
    public static WriteAheadLog createSegment(String walDirectory) throws IOException {
        Path directory = Paths.get(walDirectory);
        Files.createDirectories(directory);

        long next = 1;
        for (String name : fileNames(directory)) {
            // Kept damaged segments count too, so their names are never reused.
            Matcher m = SEGMENT_OR_CORRUPT.matcher(name);
            if (m.matches()) {
                next = Math.max(next, Long.parseLong(m.group(1)) + 1);
            }
        }

        Path path = directory.resolve("wal_" + next + ".log");
        Files.createFile(path); // fails if it exists, rather than sharing it
        WriteAheadLog wal = new WriteAheadLog(path.toString());
        // Persist the new directory entry. Without this, the segment file itself can
        // vanish after a power loss even though its contents were fsynced.
        FileSync.syncDirectory(directory);
        return wal;
    }

    /** Returns the segments in a directory in the order they must be replayed. */
    public static List<Path> listSegments(String walDirectory) throws IOException {
        Path directory = Paths.get(walDirectory);
        List<Path> segments = new ArrayList<>();
        for (String name : fileNames(directory)) {
            if (SEGMENT.matcher(name).matches()) {
                segments.add(directory.resolve(name));
            }
        }
        segments.sort(Comparator.comparingLong(WriteAheadLog::segmentNumber));
        return segments;
    }

    private static long segmentNumber(Path segment) {
        Matcher m = SEGMENT.matcher(segment.getFileName().toString());
        if (!m.matches()) {
            throw new IllegalArgumentException("Not a WAL segment: " + segment);
        }
        return Long.parseLong(m.group(1));
    }

    private static List<String> fileNames(Path directory) throws IOException {
        if (!Files.isDirectory(directory)) {
            return List.of();
        }
        String[] names = new File(directory.toString()).list();
        if (names == null) {
            throw new IOException("Cannot list WAL directory " + directory);
        }
        return Arrays.asList(names);
    }

    public void appendWALOperation(Operation op, MemTableRecord record) throws Exception {
        appendWALOperation(op, record, false);
    }

    /**
     * Appends one operation. With syncNow, the record is also fsynced before this
     * returns, inside the same lock, so the caller acknowledges the write only once it
     * is on disk.
     *
     * Any write or fsync error is permanent for this segment. A failed write can leave
     * half a record behind, which makes everything after it unreadable on replay. After a
     * failed fsync the kernel may already have dropped the dirty pages, so a retry can
     * report success for data that is gone.
     */
    public synchronized void appendWALOperation(Operation op, MemTableRecord record, boolean syncNow)
            throws Exception {
        throwIfFailed();
        if (closed) {
            throw new IOException("WAL segment is closed: " + filePath);
        }
        byte[] encodedRecord = record.encodeKV();
        byte[] entry = new byte[1 + encodedRecord.length];
        entry[0] = op.getValue();
        System.arraycopy(encodedRecord, 0, entry, 1, encodedRecord.length);

        try {
            // This only reaches the operating system's page cache. Unless syncNow is set,
            // the background sync is what puts it on disk.
            fileStream.write(entry);
            if (syncNow) {
                fileStream.getFD().sync();
            }
        } catch (IOException e) {
            failure = e;
            throw e;
        }
    }

    /**
     * Forces everything appended so far to disk. Does nothing on a closed segment: a flush
     * closes and deletes a segment once its data is safe in an SSTable, and the sync thread
     * may still be holding it at that moment.
     */
    public synchronized void sync() throws IOException {
        if (closed) {
            return;
        }
        throwIfFailed();
        try {
            fileStream.getFD().sync();
        } catch (IOException e) {
            failure = e;
            throw e;
        }
    }

    private void throwIfFailed() throws IOException {
        if (failure != null) {
            throw new IOException("WAL segment " + filePath + " failed earlier: " + failure.getMessage(), failure);
        }
    }

    /** What replay found. damage is null if every byte was read, otherwise why it stopped. */
    public record Replay(List<WALEntry> entries, String damage) {
    }

    public List<WALEntry> readAllEntries() throws IOException {
        return replay().entries();
    }

    /**
     * Reads records until the end of the segment or the first bad one. It never continues
     * past a bad record: the length used to find the next one may be what got damaged.
     */
    public Replay replay() throws IOException {
        List<WALEntry> entries = new ArrayList<>();
        Path path = Paths.get(filePath);
        if (!Files.exists(path)) {
            return new Replay(entries, null);
        }

        byte[] walData = Files.readAllBytes(path);
        int offset = 0;
        while (offset < walData.length) {
            try {
                Operation operation = Operation.fromByte(walData[offset]);
                int recordStart = offset + 1;
                if (recordStart + Header.HEADER_SIZE > walData.length) {
                    throw new IOException("the file ends inside a record header");
                }

                Header header = Header.fromBytes(
                        Arrays.copyOfRange(walData, recordStart, recordStart + Header.HEADER_SIZE));
                if (header.getKeySize() < 0 || header.getValueSize() < 0) {
                    throw new IOException("negative record length");
                }
                long recordEnd = (long) recordStart + Header.HEADER_SIZE
                        + header.getKeySize() + header.getValueSize();
                if (recordEnd > walData.length) {
                    throw new IOException("the file ends inside a record");
                }

                MemTableRecord record = MemTableRecord
                        .decodeKV(Arrays.copyOfRange(walData, recordStart, (int) recordEnd));
                if (!record.verifyChecksum()) {
                    throw new IOException("checksum mismatch");
                }

                entries.add(new WALEntry(operation, record));
                offset = (int) recordEnd;
            } catch (Exception e) {
                String damage = e.getMessage() + " at byte " + offset + " of " + walData.length;
                logger.error("Stopped replaying WAL segment " + filePath + ": " + damage + ". Recovered "
                        + entries.size() + " records before it.");
                return new Replay(entries, damage);
            }
        }
        return new Replay(entries, null);
    }

    /**
     * Sets a segment that replay could not fully read aside, next to the live segments but
     * under a name that recovery ignores. It may hold the only copy of some writes.
     */
    public static Path keepDamagedSegment(Path segment) throws IOException {
        Path kept = segment.resolveSibling(segment.getFileName() + CORRUPT_SUFFIX);
        Files.move(segment, kept, StandardCopyOption.ATOMIC_MOVE);
        return kept;
    }

    public void deleteSegment() throws IOException {
        close();
        Files.deleteIfExists(Paths.get(filePath));
    }

    public synchronized void close() throws IOException {
        closed = true;
        fileStream.close();
    }

    public String getFilePath() {
        return filePath;
    }

}
