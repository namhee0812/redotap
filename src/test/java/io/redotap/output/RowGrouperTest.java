package io.redotap.output;

import static io.redotap.testutil.RedoFileBuilder.concat;
import static io.redotap.testutil.RowRedo.ascii;
import static io.redotap.testutil.RowRedo.bytes;
import static io.redotap.testutil.RowRedo.kdoDelete;
import static io.redotap.testutil.RowRedo.kdoInsert;
import static io.redotap.testutil.RowRedo.kdoMulti;
import static io.redotap.testutil.RowRedo.kdoUpdate;
import static io.redotap.testutil.RowRedo.suppHead;
import static io.redotap.testutil.RowRedo.u16s;
import static io.redotap.testutil.TxRedo.begin;
import static io.redotap.testutil.TxRedo.commit;
import static io.redotap.testutil.TxRedo.rowWith;
import static io.redotap.testutil.TxRedo.undoWith;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.redotap.common.RedoFormatException;
import io.redotap.output.RowGrouper.Piece;
import io.redotap.parser.OpCodes;
import io.redotap.parser.TestRecords;
import io.redotap.txn.Transaction;
import io.redotap.txn.TransactionAssembler;
import io.redotap.txn.TxOp;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class RowGrouperTest {

    private static final long OBJ = 500;
    private static final long BDBA = 0x01000010L;
    private static final long OTHER_BDBA = 0x01000020L;
    private static final int SLOT = 4;

    /** 행 전체를 담은 조각(H, F, L). */
    private static final int WHOLE = 0x2C;

    /** Handler 가 받은 호출 하나. row 는 pieces 가, multi 는 op 가 있다. */
    private record Call(RowChange.Kind kind, List<Piece> pieces, TxOp op) {
    }

    private final List<byte[]> records = new ArrayList<>();
    private final List<Call> calls = new ArrayList<>();
    private final RowStats stats = new RowStats();

    private static byte[] undo(byte[]... fromKdo) {
        return undoWith(2, 3, 7, OBJ, fromKdo);
    }

    private static byte[] supp(int fb, int first) {
        return suppHead(fb, 0, first, first, BDBA, SLOT);
    }

    private void op(byte[] undo, byte[] redo) {
        records.add(concat(undo, redo));
    }

    private void group() throws RedoFormatException {
        List<Transaction> ended = new ArrayList<>();
        TransactionAssembler assembler = new TransactionAssembler(19, ended::add);
        long scn = 100;
        assembler.add(TestRecords.record(++scn, begin(2, 3, 7)));
        for (byte[] record : records) {
            assembler.add(TestRecords.record(++scn, record));
        }
        assembler.add(TestRecords.record(++scn, commit(2, 3, 7, 0)));
        assertEquals(records.size(), ended.get(0).ops().size());
        RowGrouper.group(ended.get(0), obj -> obj == OBJ, stats, new RowGrouper.Handler() {
            @Override
            public void row(RowChange.Kind kind, List<Piece> pieces) {
                calls.add(new Call(kind, pieces, null));
            }

            @Override
            public void multi(TxOp op, RowChange.Kind kind) {
                calls.add(new Call(kind, null, op));
            }
        });
    }

    /** 조각 하나의 INSERT. at, slot 은 조각이 놓인 위치고 보충 로그의 행 위치는 고정이다. */
    private void insertPiece(long at, int slot, int fb, int suppFb, int first, String column) {
        op(undo(kdoDelete(3, at, slot), supp(suppFb, first)),
                rowWith(2, kdoInsert(2, at, fb, 1, slot), ascii(column)));
    }

    private void assertSingleRow(RowChange.Kind kind, int pieces) {
        assertEquals(1, calls.size());
        assertEquals(kind, calls.get(0).kind());
        assertEquals(pieces, calls.get(0).pieces().size());
    }

    private List<Integer> redoSlots() {
        return calls.get(0).pieces().stream().map(p -> p.redo().kdo().slot()).toList();
    }

    @Test
    void singlePieceInsertIsOneRow() throws Exception {
        insertPiece(BDBA, SLOT, WHOLE, WHOLE, 1, "a");

        group();

        assertSingleRow(RowChange.Kind.INSERT, 1);
    }

    @Test
    void singlePieceUpdateIsOneRow() throws Exception {
        op(undo(kdoUpdate(BDBA, WHOLE, 1, SLOT), u16s(1), ascii("o"), supp(WHOLE, 2)),
                rowWith(5, kdoUpdate(BDBA, WHOLE, 1, SLOT), u16s(1), ascii("n")));

        group();

        assertSingleRow(RowChange.Kind.UPDATE, 1);
    }

    @Test
    void singlePieceDeleteIsOneRow() throws Exception {
        op(undo(kdoInsert(2, BDBA, WHOLE, 1, SLOT), ascii("a"), supp(WHOLE, 1)),
                rowWith(3, kdoDelete(3, BDBA, SLOT)));

        group();

        assertSingleRow(RowChange.Kind.DELETE, 1);
    }

    @Test
    void multiPieceInsertIsOneRowFromFrontPiece() throws Exception {
        insertPiece(OTHER_BDBA, 8, 0x04, 0, 3, "c");
        insertPiece(OTHER_BDBA, 7, 0x00, 0, 2, "b");
        insertPiece(BDBA, SLOT, 0x28, 0x04, 1, "a");

        group();

        assertSingleRow(RowChange.Kind.INSERT, 3);
        assertEquals(List.of(SLOT, 7, 8), redoSlots());
    }

    @Test
    void multiPieceUpdateIsCountedAsOneRow() throws Exception {
        op(undo(kdoInsert(6, OTHER_BDBA, 0x04, 1, 7), ascii("o"), supp(0, 2)),
                rowWith(6, kdoInsert(6, OTHER_BDBA, 0x04, 1, 7), ascii("n")));
        op(undo(kdoUpdate(BDBA, 0x28, 1, SLOT), u16s(0), ascii("p"), supp(0x04, 1)),
                rowWith(5, kdoUpdate(BDBA, 0x28, 1, SLOT), u16s(0), ascii("q")));

        group();

        assertSingleRow(RowChange.Kind.UPDATE, 2);
        assertEquals(OpCodes.ROW_OVERWRITE, calls.get(0).pieces().get(0).op().redoOpCode());
        assertEquals(OpCodes.ROW_UPDATE, calls.get(0).pieces().get(1).op().redoOpCode());
    }

    @Test
    void multiInsertGoesToMulti() throws Exception {
        byte[] image = bytes(WHOLE, 0, 1, 1, 'y');
        op(undo(kdoMulti(12, BDBA, 5, 6)),
                rowWith(11, kdoMulti(11, BDBA, 5, 6), u16s(image.length, image.length), concat(image, image)));

        group();

        assertEquals(1, calls.size());
        assertEquals(RowChange.Kind.INSERT, calls.get(0).kind());
        assertEquals(OpCodes.ROW_MULTI_INSERT, calls.get(0).op().redoOpCode());
    }

    @Test
    void multiDeleteGoesToMulti() throws Exception {
        byte[] image = bytes(WHOLE, 0, 1, 1, 'y');
        op(undo(kdoMulti(11, BDBA, 5, 6), u16s(image.length, image.length), concat(image, image)),
                rowWith(12, kdoMulti(12, BDBA, 5, 6)));

        group();

        assertEquals(1, calls.size());
        assertEquals(RowChange.Kind.DELETE, calls.get(0).kind());
        assertEquals(OpCodes.ROW_MULTI_DELETE, calls.get(0).op().redoOpCode());
    }

    @Test
    void unwantedObjectIsFiltered() throws Exception {
        op(undoWith(2, 3, 7, 999, kdoDelete(3, BDBA, SLOT), supp(WHOLE, 1)),
                rowWith(2, kdoInsert(2, BDBA, WHOLE, 1, SLOT), ascii("a")));

        group();

        assertTrue(calls.isEmpty());
        assertEquals(1, stats.opsFiltered);
    }

    @Test
    void pieceWithoutSupplementalLogIsOneRow() throws Exception {
        op(undo(kdoDelete(3, BDBA, SLOT)), rowWith(2, kdoInsert(2, BDBA, WHOLE, 1, SLOT), ascii("a")));

        group();

        assertSingleRow(RowChange.Kind.INSERT, 1);
        assertEquals(1, stats.piecesWithoutSuppLog);
    }

    @Test
    void pieceOfOtherRowIsGroupMismatch() throws Exception {
        insertPiece(BDBA, SLOT, 0x04, 0, 2, "b");
        op(undo(kdoDelete(3, BDBA, 9), suppHead(0x04, 0, 1, 1, BDBA, 9)),
                rowWith(2, kdoInsert(2, BDBA, WHOLE, 1, 9), ascii("a")));

        group();

        assertEquals(1, stats.piecesGroupMismatch);
        assertSingleRow(RowChange.Kind.INSERT, 1);
        assertEquals(List.of(9), redoSlots());
    }

    @Test
    void rowWithoutLastPieceIsIncomplete() throws Exception {
        insertPiece(BDBA, SLOT, WHOLE, 0, 1, "a");

        group();

        assertTrue(calls.isEmpty());
        assertEquals(1, stats.rowsIncomplete);
    }

    @Test
    void clusterKeyPieceIsDropped() throws Exception {
        insertPiece(BDBA, SLOT, WHOLE | 0x80, WHOLE, 1, "a");

        group();

        assertTrue(calls.isEmpty());
        assertEquals(1, stats.piecesKeyFlag);
    }
}
