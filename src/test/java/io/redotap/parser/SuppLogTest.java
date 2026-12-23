package io.redotap.parser;

import static io.redotap.testutil.RowRedo.EMPTY;
import static io.redotap.testutil.RowRedo.ascii;
import static io.redotap.testutil.RowRedo.suppHead;
import static io.redotap.testutil.RowRedo.suppShortHead;
import static io.redotap.testutil.RowRedo.u16s;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.redotap.common.RedoFormatException;
import org.junit.jupiter.api.Test;

class SuppLogTest {

    private static final long ROW_BDBA = 0x01000010L;

    private static SuppLog parse(byte[]... fields) throws RedoFormatException {
        return SuppLog.parse(TestVectors.of(5, 1, fields), 1, ROW_BDBA, 4);
    }

    @Test
    void emptyFieldsBeforeHeaderAreSkipped() throws Exception {
        SuppLog s = parse(EMPTY, EMPTY, suppHead(0x2C, 2, 3, 4, 0x02000020L, 8), u16s(1, 5), u16s(2, 1), ascii("ab"),
                ascii("c"));

        assertEquals(0x2C, s.fb());
        assertEquals(3, s.before());
        assertEquals(4, s.after());
        assertEquals(0x02000020L, s.bdba());
        assertEquals(8, s.slot());
        assertArrayEquals(new int[] {1, 5}, s.columns());
        assertArrayEquals(ascii("ab"), s.values()[0]);
        assertArrayEquals(ascii("c"), s.values()[1]);
    }

    @Test
    void absentWhenNoFieldRemains() throws Exception {
        assertNull(parse());
        assertNull(parse(EMPTY, EMPTY));
    }

    @Test
    void headerWithoutRowLocationUsesGivenOne() throws Exception {
        SuppLog s = parse(suppShortHead(0x04, 0, 1, 1));

        assertEquals(ROW_BDBA, s.bdba());
        assertEquals(4, s.slot());
        assertEquals(0, s.columns().length);
        assertEquals(0, s.values().length);
    }

    @Test
    void lengthFFFFMeansNull() throws Exception {
        SuppLog s = parse(suppShortHead(0x2C, 2, 1, 1), u16s(1, 2), u16s(0xFFFF, 1), EMPTY, ascii("x"));

        assertArrayEquals(EMPTY, s.values()[0]);
        assertArrayEquals(ascii("x"), s.values()[1]);
    }

    private static void assertFails(byte[]... fields) {
        assertThrows(RedoFormatException.class, () -> parse(fields));
    }

    @Test
    void shortHeaderFails() {
        assertFails(new byte[19]);
    }

    @Test
    void missingValueFieldsFail() {
        assertFails(suppShortHead(0x2C, 2, 1, 1), u16s(1, 2), u16s(1, 1), ascii("a"));
        assertFails(suppShortHead(0x2C, 2, 1, 1), u16s(1), u16s(1, 1), ascii("a"), ascii("b"));
        assertFails(suppShortHead(0x2C, 2, 1, 1), u16s(1, 2), u16s(1), ascii("a"), ascii("b"));
    }

    @Test
    void valueShorterThanItsLengthFails() {
        assertFails(suppShortHead(0x2C, 1, 1, 1), u16s(1), u16s(3), ascii("ab"));
    }
}
