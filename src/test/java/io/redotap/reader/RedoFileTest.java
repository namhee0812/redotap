package io.redotap.reader;

import static io.redotap.testutil.RedoFileBuilder.BS;
import static io.redotap.testutil.RedoFileBuilder.SEQ;
import static io.redotap.testutil.RedoFileBuilder.newFile;
import static io.redotap.testutil.RedoFileBuilder.putBlock;
import static io.redotap.testutil.RedoFileBuilder.sealChecksum;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.redotap.common.RedoFormatException;
import io.redotap.common.Scn;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class RedoFileTest {

    @TempDir
    Path dir;

    private Path write(ByteBuffer f, String name) throws IOException {
        Path p = dir.resolve(name);
        Files.write(p, f.array());
        return p;
    }

    /** 블록 0 을 내주지 않는 원천. 블록 크기와 블록 수는 따로 알려 준다. */
    private static BlockSource withoutBlock0(ByteBuffer f, long blockCount) throws Exception {
        byte[] bytes = f.array();
        ByteOrder order = RedoFileHeader.byteOrderOfBlock1(ByteBuffer.wrap(bytes, BS, BS).slice());
        return new BlockSource() {
            @Override
            public String name() {
                return "+DG/arc";
            }

            @Override
            public int blockSize() {
                return BS;
            }

            @Override
            public long blockCount() {
                return blockCount;
            }

            @Override
            public ByteOrder byteOrder() {
                return order;
            }

            @Override
            public long endBlock() {
                return bytes.length / BS;
            }

            @Override
            public int read(long block, ByteBuffer dst) throws IOException {
                if (block < 1) {
                    throw new IOException("block 0 cannot be read");
                }
                int n = (int) Math.min(dst.remaining(), bytes.length - block * BS);
                dst.put(bytes, (int) (block * BS), n);
                return n;
            }

            @Override
            public void close() {
            }
        };
    }

    @Test
    void aSourceWithoutBlock0GivesTheSameHeaderAndBlocks() throws Exception {
        ByteBuffer f = newFile(6, 6, 10271156L);
        for (long b = 2; b < 6; b++) {
            putBlock(f, b, SEQ);
        }
        try (RedoFile file = RedoFile.open(write(f, "arc")); RedoFile other = RedoFile.open(withoutBlock0(f, 6))) {
            assertEquals(file.header(), other.header());
            assertEquals("+DG/arc", other.name());
            assertEquals(file.scan(), other.scan());
            assertTrue(other.scan().complete());
        }
    }

    @Test
    void aLongFileIsReadAheadAndGivesEveryBlockInOrder() throws Exception {
        // 앞서 읽기는 1MB 를 가득 채워 읽은 뒤에 시작한다. 그보다 훨씬 긴 파일을 쓴다.
        int blocks = 20_000;
        ByteBuffer f = newFile(blocks, blocks, 10271156L);
        for (long b = 2; b < blocks; b++) {
            putBlock(f, b, SEQ);
        }
        try (RedoFile file = RedoFile.open(write(f, "long")); RedoFile other = RedoFile.open(withoutBlock0(f, blocks))) {
            for (RedoFile each : new RedoFile[] {file, other}) {
                BlockCursor cursor = each.cursor(RedoFile.FIRST_DATA_BLOCK);
                long expected = RedoFile.FIRST_DATA_BLOCK;
                while (cursor.next()) {
                    assertEquals(expected, cursor.block());
                    assertEquals(expected, RedoBlocks.blockNumber(cursor.buffer(), cursor.offset()));
                    expected++;
                }
                assertEquals(blocks, expected);
                assertNull(cursor.stopStatus());
                assertFalse(cursor.shortRead());
            }
        }
    }

    @Test
    void readingAheadStopsAtTheFirstInvalidBlock() throws Exception {
        int blocks = 20_000;
        int bad = 15_001;
        ByteBuffer f = newFile(blocks, RedoFileHeader.USED_BLOCKS_UNKNOWN, Scn.NONE);
        for (long b = 2; b < bad; b++) {
            putBlock(f, b, SEQ);
        }
        try (RedoFile file = RedoFile.open(write(f, "online"))) {
            RedoFile.ScanResult r = file.scan();
            assertEquals(bad, r.stopBlock());
            assertEquals(bad - RedoFile.FIRST_DATA_BLOCK, r.validBlocks());
            assertFalse(r.complete());
        }
    }

    @Test
    void headerFields() throws Exception {
        ByteBuffer f = newFile(6, 6, 10271156L);
        for (long b = 2; b < 6; b++) {
            putBlock(f, b, SEQ);
        }
        try (RedoFile file = RedoFile.open(write(f, "arc"))) {
            RedoFileHeader h = file.header();
            assertEquals(BS, h.blockSize());
            assertEquals(6, h.blockCount());
            assertEquals(ByteOrder.LITTLE_ENDIAN, h.byteOrder());
            assertEquals(SEQ, h.sequence());
            assertEquals(19, h.majorVersion());
            assertEquals(0x9ABCDEF0L, h.dbId());
            assertEquals("O19C", h.dbName());
            assertEquals("T 0001, S 0000000120", h.description());
            assertEquals(1, h.thread());
            assertEquals((2L << 32) + 10251433L, h.firstScn());
            assertEquals(10271156L, h.nextScn());
            assertTrue(h.usedBlocksKnown());

            RedoFile.ScanResult r = file.scan();
            assertTrue(r.complete());
            assertEquals(4, r.validBlocks());
            assertEquals(6, r.stopBlock());
        }
    }

    @Test
    void onlineLogStopsAtBlockFromOlderSequence() throws Exception {
        ByteBuffer f = newFile(6, RedoFileHeader.USED_BLOCKS_UNKNOWN, Scn.NONE);
        putBlock(f, 2, SEQ);
        putBlock(f, 3, SEQ);
        putBlock(f, 4, SEQ - 3);
        putBlock(f, 5, SEQ - 3);
        try (RedoFile file = RedoFile.open(write(f, "online"))) {
            assertFalse(file.header().usedBlocksKnown());
            assertTrue(Scn.isNone(file.header().nextScn()));
            RedoFile.ScanResult r = file.scan();
            assertEquals(2, r.validBlocks());
            assertEquals(4, r.stopBlock());
            assertEquals(BlockStatus.NOT_WRITTEN, r.stopStatus());
        }
    }

    @Test
    void scanReportsEachBadBlockKind() throws Exception {
        ByteBuffer overwritten = newFile(4, 4, 1);
        putBlock(overwritten, 2, SEQ);
        putBlock(overwritten, 3, SEQ + 1);
        try (RedoFile file = RedoFile.open(write(overwritten, "ow"))) {
            assertEquals(BlockStatus.OVERWRITTEN, file.scan().stopStatus());
        }

        ByteBuffer badSum = newFile(4, 4, 1);
        putBlock(badSum, 2, SEQ);
        putBlock(badSum, 3, SEQ);
        badSum.put(3 * BS + 100, (byte) 0x5a);
        try (RedoFile file = RedoFile.open(write(badSum, "sum"))) {
            RedoFile.ScanResult r = file.scan();
            assertEquals(BlockStatus.BAD_CHECKSUM, r.stopStatus());
            assertEquals(1, r.validBlocks());
        }

        ByteBuffer badNo = newFile(4, 4, 1);
        putBlock(badNo, 2, SEQ);
        putBlock(badNo, 3, SEQ - 1);
        badNo.putInt(3 * BS + 4, 7);
        sealChecksum(badNo, 3 * BS);
        try (RedoFile file = RedoFile.open(write(badNo, "no"))) {
            assertEquals(BlockStatus.BAD_BLOCK_NUMBER, file.scan().stopStatus());
        }

        ByteBuffer badSig = newFile(4, 4, 1);
        putBlock(badSig, 2, SEQ);
        try (RedoFile file = RedoFile.open(write(badSig, "sig"))) {
            assertEquals(BlockStatus.BAD_SIGNATURE, file.scan().stopStatus());
        }
    }

    @Test
    void fileShorterThanUsedBlocksIsNotComplete() throws Exception {
        ByteBuffer f = newFile(4, 10, 1);
        putBlock(f, 2, SEQ);
        putBlock(f, 3, SEQ);
        try (RedoFile file = RedoFile.open(write(f, "short"))) {
            RedoFile.ScanResult r = file.scan();
            assertFalse(r.complete());
            assertTrue(r.shortRead());
            assertEquals(2, r.validBlocks());
            assertEquals(4, r.stopBlock());
            assertNull(r.stopStatus());
        }
    }

    @Test
    void rejectsFilesThatAreNotRedoLogs() throws Exception {
        ByteBuffer notRedo = ByteBuffer.allocate(4 * BS);
        assertThrows(RedoFormatException.class, () -> RedoFile.open(write(notRedo, "zero")).close());

        ByteBuffer badHeaderSum = newFile(4, 4, 1);
        badHeaderSum.put(BS + 300, (byte) 1);
        assertThrows(RedoFormatException.class, () -> RedoFile.open(write(badHeaderSum, "hsum")).close());

        ByteBuffer tiny = ByteBuffer.allocate(10);
        assertThrows(RedoFormatException.class, () -> RedoFile.open(write(tiny, "tiny")).close());
    }
}
