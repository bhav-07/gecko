package com.bhav.gecko.store.sstable;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import com.bhav.gecko.store.FileSync;
import com.bhav.gecko.store.memtable.Header;
import com.bhav.gecko.store.memtable.MemTableRecord;

public class SSTable {

    private static final String DATA_FILE_EXTENSION = ".data";
    private static final String INDEX_FILE_EXTENSION = ".index";
    private static final String BLOOM_FILE_EXTENSION = ".bloom";
    private static final int SPARSE_INDEX_SAMPLE_SIZE = 4;
    private static final AtomicInteger sstTableCounter = new AtomicInteger(0);

    private RandomAccessFile dataFile;
    private RandomAccessFile indexFile;
    private BloomFilterStore bloomFilter;
    private final int sstCounter;
    private String minKey;
    private String maxKey;
    private Integer sizeInBytes = 0;
    private List<SparseIndex> sparseKeys = new ArrayList<>();

    public SSTable(int sstCounter) {
        this.sstCounter = sstCounter;
    }

    /**
     * Advances the global SSTable counter to at least the given value.
     * Called during startup so new flushes don't produce filenames that
     * already exist on disk from a previous run.
     */
    public static void syncCounter(int minValue) {
        int current = sstTableCounter.get();
        while (current < minValue) {
            if (sstTableCounter.compareAndSet(current, minValue))
                break;
            current = sstTableCounter.get();
        }
    }

    public static SSTable initSSTableOnDisk(List<MemTableRecord> entries, String SST_DIR) throws IOException {
        int counter = sstTableCounter.incrementAndGet();
        SSTable table = new SSTable(counter);
        table.initTableFiles(SST_DIR);

        // An earlier run may have crashed after creating files with this id but
        // before recording them in the manifest. "rw" mode overwrites from offset 0
        // without truncating, so clear any leftover bytes from that orphan first.
        table.dataFile.setLength(0);
        table.indexFile.setLength(0);

        writeEntriesToSST(entries, table);

        // Force every file and the directory entry to disk. The caller records this
        // SSTable in the manifest and then deletes the WAL (or, for compaction, the
        // input SSTables), so after this returns these files are the only copy.
        table.dataFile.getFD().sync();
        table.indexFile.getFD().sync();
        FileSync.syncDirectory(Paths.get(SST_DIR));
        return table;
    }

    public static SSTable loadFromDisk(String sstDir, int sstCounter) throws IOException {
        // initTableFiles opens in "rw" mode, which would silently create empty files
        // for a missing SSTable. A table listed in the manifest must already exist.
        String base = sstDir + File.separator + "sst_" + sstCounter;
        for (String ext : new String[] { DATA_FILE_EXTENSION, INDEX_FILE_EXTENSION, BLOOM_FILE_EXTENSION }) {
            File f = new File(base + ext);
            if (!f.isFile() || f.length() == 0) {
                throw new IOException("SSTable file missing or empty: " + f.getPath());
            }
        }

        SSTable table = new SSTable(sstCounter);
        table.initTableFiles(sstDir);
        table.sparseKeys = loadSparseIndexFile(table.indexFile);
        table.bloomFilter.loadFromFile(0);
        table.loadKeyRange();
        return table;
    }

    /**
     * Restores minKey and maxKey. The sparse index always holds the first key, and the last
     * key is at most SPARSE_INDEX_SAMPLE_SIZE records after the last indexed one.
     */
    private void loadKeyRange() throws IOException {
        if (sparseKeys.isEmpty()) {
            throw new IOException("SSTable index has no entries: sst_" + sstCounter);
        }
        minKey = sparseKeys.getFirst().getKey();

        long offset = sparseKeys.getLast().getOffsetInbytes();
        long length = dataFile.length();
        while (offset < length) {
            dataFile.seek(offset);
            byte[] headerBytes = new byte[Header.HEADER_SIZE];
            dataFile.readFully(headerBytes);
            Header header = new Header();
            try {
                header.decodeHeader(headerBytes);
            } catch (Exception e) {
                throw new IOException("Corrupt record header in sst_" + sstCounter, e);
            }
            long next = offset + Header.HEADER_SIZE + header.getKeySize() + (long) header.getValueSize();
            if (header.getKeySize() < 0 || header.getValueSize() < 0 || next > length) {
                throw new IOException("SSTable data file is truncated or damaged: sst_" + sstCounter);
            }
            byte[] key = new byte[header.getKeySize()];
            dataFile.readFully(key);
            maxKey = new String(key);
            offset = next;
        }
        if (maxKey == null) {
            throw new IOException("SSTable data file is truncated: sst_" + sstCounter);
        }
    }

    public MemTableRecord search(String key) throws Exception {
        // 1. Bloom Filter Check
        if (!bloomFilter.mightContain(key)) {
            return null;
        }

        // 2. Sparse Index Binary Search
        if (sparseKeys.isEmpty()) {
            return null;
        }

        int left = 0;
        int right = sparseKeys.size() - 1;
        int bestIdx = 0;

        while (left <= right) {
            int mid = left + (right - left) / 2;
            int cmp = sparseKeys.get(mid).getKey().compareTo(key);

            if (cmp == 0) {
                bestIdx = mid;
                break;
            } else if (cmp < 0) {
                bestIdx = mid; // Candidate (largest key <= target)
                left = mid + 1;
            } else {
                right = mid - 1;
            }
        }

        // One RandomAccessFile is shared by every reader of this table and by the
        // compaction iterator, and seek()+read() moves a shared file pointer. Without
        // this lock, concurrent lookups read from each other's offsets and can report
        // a key as missing, falling through to an older SSTable.
        synchronized (dataFile) {
            long startOffset = sparseKeys.get(bestIdx).getOffsetInbytes();
            long endOffset = (bestIdx + 1 < sparseKeys.size())
                    ? sparseKeys.get(bestIdx + 1).getOffsetInbytes()
                    : dataFile.length();

            // 3. Sequential Disk Scan
            dataFile.seek(startOffset);

            while (dataFile.getFilePointer() < endOffset) {
                byte[] headerBytes = new byte[Header.HEADER_SIZE];
                if (dataFile.read(headerBytes) < headerBytes.length) {
                    break;
                }

                Header header = new Header();
                header.decodeHeader(headerBytes);

                int keySize = header.getKeySize();
                int valueSize = header.getValueSize();

                int totalSize = Header.HEADER_SIZE + keySize + valueSize;
                byte[] recordBytes = new byte[totalSize];
                System.arraycopy(headerBytes, 0, recordBytes, 0, headerBytes.length);

                dataFile.readFully(recordBytes, headerBytes.length, keySize + valueSize);

                MemTableRecord record = MemTableRecord.decodeKV(recordBytes);

                int cmp = record.getKey().compareTo(key);
                if (cmp == 0) {
                    if (!record.verifyChecksum()) {
                        // Don't report this as a miss: the caller would fall through to an
                        // older SSTable and return a stale value (or resurrect a deleted key).
                        throw new IOException("Data corruption: checksum mismatch for key '" + key
                                + "' in sst_" + sstCounter);
                    }
                    return record;
                } else if (cmp > 0) {
                    // Since the SSTable is sorted, if we encounter a key greater than our target,
                    // it's not here.
                    return null;
                }
            }

            return null;
        }
    }

    public void close() throws IOException {
        if (dataFile != null) {
            dataFile.close();
        }
        if (indexFile != null) {
            indexFile.close();
        }
    }

    public void initTableFiles(String directory) throws IOException {
        File storageDir = new File(directory);
        if (!storageDir.exists()) {
            if (!storageDir.mkdirs()) {
                throw new IOException("Failed to create storage directory: " + directory);
            }
        }

        storageDir.setReadable(true, false);
        storageDir.setWritable(true, true);
        storageDir.setExecutable(true, true);

        String baseFilename = getNextSstFilename(directory, sstCounter);
        File dataFile = new File(baseFilename + DATA_FILE_EXTENSION);
        this.dataFile = new RandomAccessFile(dataFile, "rw");

        File indexFile = new File(baseFilename + INDEX_FILE_EXTENSION);
        this.indexFile = new RandomAccessFile(indexFile, "rw");

        File bloomFile = new File(baseFilename + BLOOM_FILE_EXTENSION);
        this.bloomFilter = new BloomFilterStore(bloomFile);
    }

    private String getNextSstFilename(String directory, int sstCounter) {
        return directory + File.separator + "sst_" + sstCounter;
    }

    private static void writeEntriesToSST(List<MemTableRecord> sortedEntries, SSTable table)
            throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        int byteOffsetCounter = 0;

        table.minKey = sortedEntries.getFirst().getKey();
        table.maxKey = sortedEntries.getLast().getKey();

        // Every SPARSE_INDEX_SAMPLE_SIZE-th key goes into the sparse index
        for (int i = 0; i < sortedEntries.size(); i++) {
            MemTableRecord record = sortedEntries.get(i);
            table.sizeInBytes += record.getRecordSize();

            if (i % SPARSE_INDEX_SAMPLE_SIZE == 0) {
                table.sparseKeys.add(new SparseIndex(
                        record.getHeader().getKeySize(),
                        record.getKey(),
                        byteOffsetCounter));
            }

            byteOffsetCounter += record.getRecordSize();
            byte[] encodedRecord = record.encodeKV();
            buf.write(encodedRecord);
        }

        // Write encoded entries to the SSTable data file
        table.dataFile.write(buf.toByteArray());
        // Set up sparse index
        populateSparseIndexFile(table.sparseKeys, table.indexFile);

        // Set up + populate bloom filter
        table.bloomFilter.initBloomFilterAttrs(sortedEntries.size());
        populateBloomFilter(sortedEntries, table.bloomFilter);
    }

    private static void populateSparseIndexFile(List<SparseIndex> sparseKeys, RandomAccessFile indexFile)
            throws IOException {
        for (SparseIndex entry : sparseKeys) {
            byte[] keyBytes = entry.getKey().getBytes();
            int keySize = keyBytes.length;
            int offset = entry.getOffsetInbytes();
            // 4 bytes keySize + variable key bytes + 4 bytes offset
            ByteBuffer buffer = ByteBuffer.allocate(Integer.BYTES + keySize + Integer.BYTES);
            buffer.order(ByteOrder.LITTLE_ENDIAN);
            buffer.putInt(keySize);
            buffer.put(keyBytes);
            buffer.putInt(offset);
            indexFile.write(buffer.array());
        }
    }

    private static void populateBloomFilter(List<MemTableRecord> sortedEntries, BloomFilterStore bloomFilter)
            throws IOException {
        for (MemTableRecord record : sortedEntries) {
            bloomFilter.add(record.getKey());
        }

        bloomFilter.saveToFile();
    }

    private static List<SparseIndex> loadSparseIndexFile(RandomAccessFile indexFile) throws IOException {
        List<SparseIndex> sparseKeys = new ArrayList<>();
        byte[] intBuf = new byte[Integer.BYTES];

        while (indexFile.read(intBuf) == Integer.BYTES) {
            // Read keySize
            int keySize = ByteBuffer.wrap(intBuf)
                    .order(ByteOrder.LITTLE_ENDIAN)
                    .getInt();

            // Read key
            byte[] keyBytes = new byte[keySize];
            indexFile.readFully(keyBytes);
            String key = new String(keyBytes);

            // Read offset
            indexFile.readFully(intBuf);
            int offset = ByteBuffer.wrap(intBuf)
                    .order(ByteOrder.LITTLE_ENDIAN)
                    .getInt();

            sparseKeys.add(new SparseIndex(keySize, key, offset));
        }

        return sparseKeys;
    }

    private static void loadBloomFilter(BloomFilterStore bloomFilter,
            int numElements) throws IOException {
        bloomFilter.loadFromFile(numElements);
    }

    public RandomAccessFile getDataFile() {
        return dataFile;
    }

    public void setDataFile(RandomAccessFile dataFile) {
        this.dataFile = dataFile;
    }

    public RandomAccessFile getIndexFile() {
        return indexFile;
    }

    public void setIndexFile(RandomAccessFile indexFile) {
        this.indexFile = indexFile;
    }

    public BloomFilterStore getBloomFilter() {
        return bloomFilter;
    }

    public void setBloomFilter(BloomFilterStore bloomFilter) {
        this.bloomFilter = bloomFilter;
    }

    public Integer getSstCounter() {
        return sstCounter;
    }

    public String getMinKey() {
        return minKey;
    }

    public void setMinKey(String minKey) {
        this.minKey = minKey;
    }

    public String getMaxKey() {
        return maxKey;
    }

    public void setMaxKey(String maxKey) {
        this.maxKey = maxKey;
    }

    public Integer getSizeInBytes() {
        return sizeInBytes;
    }

    public void setSizeInBytes(Integer sizeInBytes) {
        this.sizeInBytes = sizeInBytes;
    }

    /**
     * Closes all open file handles and deletes the three files that make up this
     * SSTable (.data, .index, .bloom) from disk.
     *
     * Must be called only after the SSTable has been removed from the active list
     * so no reader can attempt to use it while files are being deleted.
     * On Windows, the close() must happen before any delete attempt because the
     * OS holds a file lock while a RandomAccessFile is open.
     */
    public void deleteFiles(String sstDir) throws IOException {
        close(); // release OS file locks first
        String base = sstDir + File.separator + "sst_" + sstCounter;
        deleteIfExists(base + DATA_FILE_EXTENSION);
        deleteIfExists(base + INDEX_FILE_EXTENSION);
        deleteIfExists(base + BLOOM_FILE_EXTENSION);
    }

    private void deleteIfExists(String path) {
        File f = new File(path);
        if (f.exists() && !f.delete()) {
            // Log rather than throw — a failed delete is not worth bringing down the server.
            // The file is simply orphaned on disk and can be cleaned up on the next restart.
            System.err.println("Warning: could not delete SSTable file: " + path);
        }
    }

}
