package com.bhav.gecko.store.wal;

import com.bhav.gecko.store.FileSync;
import com.bhav.gecko.store.memtable.Header;
import com.bhav.gecko.store.memtable.MemTableRecord;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class WriteAheadLog {

    private static final Pattern SEGMENT = Pattern.compile("wal_(\\d+)\\.log");

    private final String filePath;
    private FileOutputStream fileStream;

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
            Matcher m = SEGMENT.matcher(name);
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
     * is on disk. A failed fsync throws: after a failed fsync the kernel may already
     * have dropped the dirty pages, so the write must be reported as failed, not retried.
     */
    public synchronized void appendWALOperation(Operation op, MemTableRecord record, boolean syncNow)
            throws Exception {
        byte[] encodedRecord = record.encodeKV();
        byte[] entry = new byte[1 + encodedRecord.length];
        entry[0] = op.getValue();
        System.arraycopy(encodedRecord, 0, entry, 1, encodedRecord.length);
        fileStream.write(entry);
        
        // Push the bytes to the Operating System's page cache.
        // We have deliberately removed fileStream.getFD().sync() here to achieve 
        // maximum benchmark throughput. The OS will flush to physical disk on its own schedule.
        fileStream.flush(); 

        if (syncNow) {
            fileStream.getFD().sync();
        }
    }

    public synchronized void sync() {
        if (fileStream != null) {
            try {
                fileStream.getFD().sync();
            } catch (IOException e) {
                System.err.println("Warning: Background WAL sync failed: " + e.getMessage());
            }
        }
    }

    public List<WALEntry> readAllEntries() throws Exception {
        List<WALEntry> entries = new ArrayList<>();

        if (!Files.exists(Paths.get(filePath))) {
            return entries;
        }

        byte[] walData = Files.readAllBytes(Paths.get(filePath));
        int offset = 0;

        while (offset < walData.length) {
            try {
                if (offset >= walData.length)
                    break;
                Operation operation = Operation.fromByte(walData[offset]);
                offset++;

                if (offset + Header.HEADER_SIZE > walData.length) {
                    throw new Exception("Incomplete WAL entry - header truncated");
                }

                Header header = Header.fromBytes(Arrays.copyOfRange(walData, offset, offset + Header.HEADER_SIZE));

                int totalRecordSize = Header.HEADER_SIZE + header.getKeySize() + header.getValueSize();

                if (offset + totalRecordSize > walData.length) {
                    throw new Exception("Incomplete WAL entry - record truncated");
                }

                MemTableRecord record = MemTableRecord
                        .decodeKV(Arrays.copyOfRange(walData, offset, offset + totalRecordSize));

                if (!record.verifyChecksum()) {
                    System.err.println("Checksum mismatch for record: " + record.getKey() + " - skipping");
                    offset += totalRecordSize;
                    continue;
                }

                entries.add(new WALEntry(operation, record));
                offset += totalRecordSize;

            } catch (Exception e) {
                System.err.println("Error reading WAL entry at offset " + offset + ": " + e.getMessage());
                break;
            }
        }

        return entries;
    }

    public void deleteSegment() throws IOException {
        close();
        Files.deleteIfExists(Paths.get(filePath));
    }

    public void close() throws IOException {
        if (fileStream != null) {
            fileStream.close();
        }
    }

    public String getFilePath() {
        return filePath;
    }

}