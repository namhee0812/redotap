package io.redotap.parser;

import static io.redotap.testutil.RedoFileBuilder.lwnRecord;
import static io.redotap.testutil.RedoFileBuilder.record;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.redotap.common.RedoFormatException;
import io.redotap.common.Scn;
import io.redotap.reader.RedoFile;
import io.redotap.testutil.RedoFileBuilder;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class LwnReaderTest {

    private static final byte[] EMPTY = new byte[0];

    @TempDir
    Path dir;

    private RedoFile file;

    @AfterEach
    void close() throws IOException {
        if (file != null) {
            file.close();
        }
    }

    private LwnReader reader(RedoFileBuilder b) throws IOException, RedoFormatException {
        file = RedoFile.open(b.write(dir.resolve("redo"), Scn.NONE));
        return new LwnReader(file.cursor(RedoFile.FIRST_DATA_BLOCK));
    }

    private static List<String> positions(Lwn lwn) {
        return lwn.records().stream()
                .map(r -> r.scn() + "." + r.subScn() + "@" + r.block() + ":" + r.blockOffset())
                .toList();
    }

    private static byte[] bytes(RedoRecord r) {
        byte[] out = new byte[r.length()];
        r.data().get(0, out);
        return out;
    }

    @Test
    void singleBlockLwn() throws Exception {
        LwnReader reader = reader(new RedoFileBuilder()
                .add(lwnRecord(100, 1, 1, 1, 1, 100, EMPTY))
                .add(record(0x01, 101, 1, new byte[16])));
        Lwn lwn = reader.next();
        assertNotNull(lwn);
        assertEquals(2, lwn.startBlock());
        assertEquals(3, lwn.endBlock());
        assertEquals(100, lwn.scn());
        assertEquals(List.of("100.1@2:16", "101.1@2:84"), positions(lwn));
        assertNull(reader.next());
        assertFalse(reader.partial());
        assertEquals(3, reader.nextLwnBlock());
    }

    @Test
    void recordAcrossBlocksIsJoined() throws Exception {
        byte[] body = new byte[1000];
        for (int i = 0; i < body.length; i++) {
            body[i] = (byte) (i % 251);
        }
        byte[] big = record(0x01, 101, 1, body);
        LwnReader reader = reader(new RedoFileBuilder()
                .add(lwnRecord(100, 1, 1, 1, 3, 100, EMPTY))
                .add(big));
        Lwn lwn = reader.next();
        assertEquals(5, lwn.endBlock());
        assertEquals(2, lwn.records().size());
        assertArrayEquals(big, bytes(lwn.records().get(1)));
        assertNull(reader.next());
    }

    @Test
    void recordsAreSortedByScnSubScnAndPosition() throws Exception {
        LwnReader reader = reader(new RedoFileBuilder()
                .add(lwnRecord(300, 1, 1, 1, 2, 300, EMPTY))
                .add(record(0x01, 200, 2, EMPTY))
                .add(record(0x01, 200, 1, EMPTY))
                .add(record(0x01, 100, 1, EMPTY))
                .startBlock()
                .add(record(0x01, 200, 1, EMPTY)));
        assertEquals(List.of("100.1@2:132", "200.1@2:108", "200.1@3:16", "200.2@2:84", "300.1@2:16"),
                positions(reader.next()));
    }

    @Test
    void twoPartLwnComesAtOnce() throws Exception {
        LwnReader reader = reader(new RedoFileBuilder()
                .add(lwnRecord(100, 1, 1, 2, 1, 100, EMPTY))
                .add(record(0x01, 103, 1, EMPTY))
                .startBlock()
                .add(lwnRecord(101, 1, 2, 2, 1, 100, EMPTY))
                .add(record(0x01, 102, 1, EMPTY)));
        Lwn lwn = reader.next();
        assertEquals(2, lwn.startBlock());
        assertEquals(4, lwn.endBlock());
        assertEquals(List.of("100.1@2:16", "101.1@3:16", "102.1@3:84", "103.1@2:84"), positions(lwn));
        assertNull(reader.next());
    }

    @Test
    void twoLwnsInOrderThenNull() throws Exception {
        LwnReader reader = reader(new RedoFileBuilder()
                .add(lwnRecord(100, 1, 1, 1, 1, 100, EMPTY))
                .startBlock()
                .add(lwnRecord(200, 1, 1, 1, 1, 200, EMPTY)));
        Lwn first = reader.next();
        assertEquals(100, first.scn());
        assertEquals(2, first.startBlock());
        Lwn second = reader.next();
        assertEquals(200, second.scn());
        assertEquals(3, second.startBlock());
        assertEquals(1, second.records().size());
        assertNull(reader.next());
    }

    @Test
    void restOfBlockAfterZeroLengthIsIgnored() throws Exception {
        LwnReader reader = reader(new RedoFileBuilder()
                .add(lwnRecord(100, 1, 1, 1, 2, 100, EMPTY))
                .zeroLength()
                .add(record(0x01, 101, 1, EMPTY)));
        assertEquals(List.of("100.1@2:16", "101.1@3:16"), positions(reader.next()));
    }

    @Test
    void recordDoesNotStartInShortTail() throws Exception {
        // LWN 레코드 뒤 84 에서 408 바이트를 채우면 20 바이트가 남는다.
        LwnReader reader = reader(new RedoFileBuilder()
                .add(lwnRecord(100, 1, 1, 1, 2, 100, EMPTY))
                .add(record(0x01, 101, 1, new byte[408 - 24]))
                .add(record(0x01, 102, 1, EMPTY)));
        assertEquals(List.of("100.1@2:16", "101.1@2:84", "102.1@3:16"), positions(reader.next()));
    }

    @Test
    void lastLwnWithMissingBlocksIsPartial() throws Exception {
        LwnReader reader = reader(new RedoFileBuilder()
                .add(lwnRecord(100, 1, 1, 1, 1, 100, EMPTY))
                .startBlock()
                .add(lwnRecord(200, 1, 1, 1, 3, 200, EMPTY)));
        assertNotNull(reader.next());
        assertNull(reader.next());
        assertTrue(reader.partial());
        assertEquals(3, reader.nextLwnBlock());
    }

    @Test
    void rejectsBlockWithoutLwnHeader() throws Exception {
        LwnReader reader = reader(new RedoFileBuilder().add(record(0x01, 100, 1, new byte[64])));
        assertThrows(RedoFormatException.class, reader::next);
    }

    @Test
    void rejectsLengthThatIsNotMultipleOfFour() throws Exception {
        assertRejectsLength(26);
    }

    @Test
    void rejectsLengthSmallerThanHeader() throws Exception {
        assertRejectsLength(20);
    }

    private void assertRejectsLength(int length) throws Exception {
        byte[] bad = record(0x01, 101, 1, new byte[8]);
        ByteBuffer.wrap(bad).order(ByteOrder.LITTLE_ENDIAN).putInt(0, length);
        LwnReader reader = reader(new RedoFileBuilder()
                .add(lwnRecord(100, 1, 1, 1, 1, 100, EMPTY))
                .add(bad));
        assertThrows(RedoFormatException.class, reader::next);
    }

    @Test
    void rejectsRecordPastEndOfLwn() throws Exception {
        LwnReader reader = reader(new RedoFileBuilder()
                .add(lwnRecord(100, 1, 1, 1, 1, 100, EMPTY))
                .add(record(0x01, 101, 1, new byte[576])));
        assertThrows(RedoFormatException.class, reader::next);
    }

    @Test
    void rejectsPartsWithDifferentPartCount() throws Exception {
        LwnReader reader = reader(new RedoFileBuilder()
                .add(lwnRecord(100, 1, 1, 2, 1, 100, EMPTY))
                .startBlock()
                .add(lwnRecord(101, 1, 2, 3, 1, 100, EMPTY)));
        assertThrows(RedoFormatException.class, reader::next);
    }
}
