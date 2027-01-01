package com.bhav.gecko.store.manifest;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class ManifestTest {

    @TempDir
    Path dir;

    private Path file() {
        return dir.resolve("gecko.manifest");
    }

    private Manifest load() throws IOException {
        Manifest m = new Manifest(dir.toString());
        m.load();
        return m;
    }

    /**
     * A crash can leave half a line. The next append used to continue that line, and the
     * combined line was skipped on the following restart, losing the new SSTable after
     * its WAL segment had already been deleted.
     */
    @Test
    void entryAddedAfterATornLineSurvivesTheNextRestart() throws Exception {
        Files.writeString(file(), "ADD:1:1700000000000\nADD:2:17");

        Manifest afterCrash = load();
        assertEquals(List.of(1), afterCrash.getActiveSSTIds(), "the torn entry was never committed");
        afterCrash.addEntry(3);

        assertEquals(List.of(1, 3), load().getActiveSSTIds());
    }

    /** A line can be cut at a point where it still parses, so only the newline proves it is whole. */
    @Test
    void lastLineWithoutANewlineIsNotCommittedEvenIfItParses() throws Exception {
        Files.writeString(file(), "ADD:1:1700000000000\nADD:2:1700000000000");

        Manifest afterCrash = load();
        assertEquals(List.of(1), afterCrash.getActiveSSTIds());
        afterCrash.addEntry(3);

        assertEquals(List.of(1, 3), load().getActiveSSTIds());
    }

    @Test
    void manifestHoldingOnlyATornLineLoadsAsEmpty() throws Exception {
        Files.writeString(file(), "AD");

        Manifest afterCrash = load();
        assertEquals(List.of(), afterCrash.getActiveSSTIds());
        afterCrash.addEntry(1);

        assertEquals(List.of(1), load().getActiveSSTIds());
    }

    /** A complete but unreadable line is damage, not a crash. Skipping it would silently lose a table. */
    @Test
    void malformedCompleteLineStopsStartup() throws Exception {
        String content = "ADD:1:1700000000000\nADD:2:17ADD:3:1700000000000\nADD:4:1700000000000\n";
        Files.writeString(file(), content);

        IOException e = assertThrows(IOException.class, this::load);
        assertTrue(e.getMessage().contains("line 2"), e.getMessage());
        assertEquals(content, Files.readString(file()), "a damaged manifest must be left as it was found");
    }

    @Test
    void unknownActionStopsStartup() throws Exception {
        Files.writeString(file(), "XADD:1:1700000000000\n");
        assertThrows(IOException.class, this::load);
    }

    @Test
    void addAndRemoveSurviveReload() throws Exception {
        Manifest m = load();
        m.addEntry(1);
        m.addEntry(2);
        m.addEntry(3);
        m.removeEntry(1);
        m.removeEntry(2);
        assertEquals(List.of(3), load().getActiveSSTIds());
        assertEquals(3, load().getMaxSSTId());
    }

    /** A full disk can cut an append short without a crash. The next entry must still be readable. */
    @Test
    void failedAppendLeavesNoPartialLineBehind() throws Exception {
        boolean[] diskFull = { false };
        Manifest m = new Manifest(dir.toString()) {
            @Override
            void writeAndSync(FileChannel channel, byte[] bytes) throws IOException {
                if (diskFull[0]) {
                    channel.write(ByteBuffer.wrap(bytes, 0, 6));
                    throw new IOException("No space left on device");
                }
                super.writeAndSync(channel, bytes);
            }
        };
        m.load();
        m.addEntry(1);
        diskFull[0] = true;
        assertThrows(IOException.class, () -> m.addEntry(2));
        diskFull[0] = false;
        m.addEntry(3);

        assertEquals(List.of(1, 3), m.getActiveSSTIds());
        assertEquals(List.of(1, 3), load().getActiveSSTIds());
    }
}
