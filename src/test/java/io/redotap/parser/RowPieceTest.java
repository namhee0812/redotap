package io.redotap.parser;

import static io.redotap.testutil.RowRedo.EMPTY;
import static io.redotap.testutil.RowRedo.ascii;
import static io.redotap.testutil.RowRedo.kdoDelete;
import static io.redotap.testutil.RowRedo.kdoInsert;
import static io.redotap.testutil.RowRedo.kdoUpdate;
import static io.redotap.testutil.RowRedo.suppHead;
import static io.redotap.testutil.RowRedo.u16s;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.redotap.common.RedoFormatException;
import org.junit.jupiter.api.Test;

class RowPieceTest {

    private static final long BDBA = 0x01000010L;

    private static ChangeVector undo(byte[]... fromKdo) throws RedoFormatException {
        byte[][] fields = new byte[3 + fromKdo.length][];
        fields[0] = new byte[20];
        fields[1] = new byte[24];
        fields[2] = EMPTY;
        System.arraycopy(fromKdo, 0, fields, 3, fromKdo.length);
        return TestVectors.of(5, 1, fields);
    }

    private static ChangeVector redo(int code, byte[]... fromKdo) throws RedoFormatException {
        byte[][] fields = new byte[1 + fromKdo.length][];
        fields[0] = new byte[4];
        System.arraycopy(fromKdo, 0, fields, 1, fromKdo.length);
        return TestVectors.of(11, code, fields);
    }

    private static byte[] supp() {
        return suppHead(0x04, 0, 2, 3, BDBA, 6);
    }

    private static void assertSupp(SuppLog s) {
        assertNotNull(s);
        assertEquals(2, s.before());
        assertEquals(3, s.after());
        assertEquals(6, s.slot());
    }

    @Test
    void undoUpdateTakesNoFieldForNullColumn() throws Exception {
        RowPiece p = RowPiece.ofUndo(undo(kdoUpdate(BDBA, 0x2C, 3, 6, 1), u16s(0, 2, 4), ascii("a"), ascii("c"), supp()));

        assertArrayEquals(new int[] {0, 2, 4}, p.columns());
        assertEquals(3, p.values().length);
        assertArrayEquals(ascii("a"), p.values()[0]);
        assertArrayEquals(EMPTY, p.values()[1]);
        assertArrayEquals(ascii("c"), p.values()[2]);
        assertSupp(p.supp());
        assertNull(p.unsupported());
    }

    @Test
    void undoInsertPieceHasEmptyFieldForNullColumn() throws Exception {
        RowPiece p = RowPiece.ofUndo(undo(kdoInsert(Kdo.OP_INSERT_PIECE, BDBA, 0x2C, 3, 6, 1), ascii("a"), EMPTY,
                ascii("c"), supp()));

        assertNull(p.columns());
        assertArrayEquals(ascii("a"), p.values()[0]);
        assertArrayEquals(EMPTY, p.values()[1]);
        assertArrayEquals(ascii("c"), p.values()[2]);
        assertSupp(p.supp());
    }

    @Test
    void undoDeletePieceHasOnlySupplementalLog() throws Exception {
        RowPiece p = RowPiece.ofUndo(undo(kdoDelete(Kdo.OP_DELETE_PIECE, BDBA, 6), supp()));

        assertEquals(0, p.values().length);
        assertSupp(p.supp());
    }

    @Test
    void undoWithRowDependenciesSkipsOneFieldBeforeSupplementalLog() throws Exception {
        byte[] kdo = kdoInsert(Kdo.OP_INSERT_PIECE, BDBA, 0x2C, 1, 6);
        kdo[10] |= 0x40;

        RowPiece p = RowPiece.ofUndo(undo(kdo, ascii("a"), new byte[8], supp()));

        assertArrayEquals(ascii("a"), p.values()[0]);
        assertSupp(p.supp());
    }

    @Test
    void undoWithoutSupplementalLog() throws Exception {
        assertNull(RowPiece.ofUndo(undo(kdoDelete(Kdo.OP_DELETE_PIECE, BDBA, 6))).supp());
    }

    @Test
    void undoMissingValueFieldFails() {
        assertThrows(RedoFormatException.class,
                () -> RowPiece.ofUndo(undo(kdoInsert(Kdo.OP_INSERT_PIECE, BDBA, 0x2C, 2, 6), ascii("a"))));
    }

    @Test
    void undoColumnVectorUpdateIsUnsupported() throws Exception {
        byte[] kdo = kdoUpdate(BDBA, 0x2C, 1, 6);
        kdo[11] = (byte) Kdo.FLAG_COLUMN_VECTOR;

        assertEquals("column vector update", RowPiece.ofUndo(undo(kdo, u16s(0), ascii("a"))).unsupported());
    }

    @Test
    void redoInsertAndOverwrite() throws Exception {
        for (int[] c : new int[][] {{2, Kdo.OP_INSERT_PIECE}, {6, Kdo.OP_OVERWRITE_PIECE}}) {
            RowPiece p = RowPiece.ofRedo(redo(c[0], kdoInsert(c[1], BDBA, 0x2C, 3, 6, 1), ascii("a"), EMPTY, ascii("c")));

            assertNull(p.columns());
            assertArrayEquals(ascii("a"), p.values()[0]);
            assertArrayEquals(EMPTY, p.values()[1]);
            assertArrayEquals(ascii("c"), p.values()[2]);
            assertNull(p.supp());
            assertNull(p.unsupported());
        }
    }

    @Test
    void redoUpdate() throws Exception {
        RowPiece p = RowPiece.ofRedo(redo(5, kdoUpdate(BDBA, 0x2C, 2, 6, 1), u16s(1, 3), ascii("z"), EMPTY));

        assertArrayEquals(new int[] {1, 3}, p.columns());
        assertArrayEquals(ascii("z"), p.values()[0]);
        assertArrayEquals(EMPTY, p.values()[1]);
    }

    @Test
    void redoDeleteHasNoValues() throws Exception {
        RowPiece p = RowPiece.ofRedo(redo(3, kdoDelete(Kdo.OP_DELETE_PIECE, BDBA, 6)));

        assertEquals(0, p.values().length);
        assertEquals(6, p.kdo().slot());
    }

    @Test
    void redoWithoutHeaderFieldIsNull() throws Exception {
        assertNull(RowPiece.ofRedo(TestVectors.of(11, 2, new byte[4])));
    }

    @Test
    void redoMayOmitTrailingNullFields() throws Exception {
        RowPiece p = RowPiece.ofRedo(redo(2, kdoInsert(Kdo.OP_INSERT_PIECE, BDBA, 0x2C, 2, 6, 1), ascii("a")));

        assertArrayEquals(EMPTY, p.values()[1]);
    }

    @Test
    void redoMissingFieldForValueFails() {
        assertThrows(RedoFormatException.class,
                () -> RowPiece.ofRedo(redo(2, kdoInsert(Kdo.OP_INSERT_PIECE, BDBA, 0x2C, 2, 6), ascii("a"))));
    }

    @Test
    void redoDataForNullColumnFails() {
        assertThrows(RedoFormatException.class,
                () -> RowPiece.ofRedo(redo(2, kdoInsert(Kdo.OP_INSERT_PIECE, BDBA, 0x2C, 1, 6, 0), ascii("a"))));
    }

    @Test
    void firstFieldAsLargeAsPieceMeansCompressed() throws Exception {
        byte[] kdo = kdoInsert(Kdo.OP_INSERT_PIECE, BDBA, 0x2C, 2, 6);
        // sizeDelta 를 999 로 두는 도구라 같은 길이의 필드를 만든다.
        byte[] whole = new byte[999];

        assertEquals("compressed row", RowPiece.ofRedo(redo(2, kdo, whole)).unsupported());
        assertEquals("compressed row", RowPiece.ofUndo(undo(kdo, whole)).unsupported());
    }

    @Test
    void redoColumnVectorUpdateIsUnsupported() throws Exception {
        byte[] kdo = kdoUpdate(BDBA, 0x2C, 1, 6);
        kdo[11] = (byte) Kdo.FLAG_COLUMN_VECTOR;

        assertEquals("column vector update", RowPiece.ofRedo(redo(5, kdo, u16s(0), ascii("a"))).unsupported());
    }
}
