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
import io.redotap.dict.SysCol;
import io.redotap.dict.SysDictionary;
import io.redotap.dict.SysObj;
import io.redotap.dict.SysTab;
import io.redotap.dict.SysUser;
import io.redotap.dict.TableMap;
import io.redotap.parser.TestRecords;
import io.redotap.txn.Transaction;
import io.redotap.txn.TransactionAssembler;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;

class RowAssemblerTest {

    private static final long OBJ = 500;
    private static final long BDBA = 0x01000010L;
    private static final long OTHER_BDBA = 0x01000020L;
    private static final int SLOT = 4;

    /** 행 전체를 담은 조각(H, F, L). */
    private static final int WHOLE = 0x2C;

    private final RowAssembler rows = new RowAssembler(tables());
    private final List<byte[]> records = new ArrayList<>();

    /** 컬럼 셋짜리 테이블 APP.T. */
    private static TableMap tables() {
        SysDictionary dict = new SysDictionary(1);
        dict.put(new SysUser("u", 100, "APP"));
        dict.put(new SysObj("o", 100, OBJ, OBJ + 1, "T", SysObj.TYPE_TABLE, 0));
        dict.put(new SysTab("t", OBJ, OBJ + 1, 4, 0, 0, 0));
        for (int i = 1; i <= 3; i++) {
            dict.put(new SysCol("c" + i, OBJ, i, i, i, "C" + i, 1, 10, SysCol.NO_VALUE, SysCol.NO_VALUE, 1, 873, true, 0));
        }
        return TableMap.build(dict, (owner, name) -> true);
    }

    private static byte[] undo(byte[]... fromKdo) {
        return undoWith(2, 3, 7, OBJ, fromKdo);
    }

    private void op(byte[] undo, byte[] redo) {
        records.add(concat(undo, redo));
    }

    private List<RowChange> assemble() throws RedoFormatException {
        List<Transaction> ended = new ArrayList<>();
        TransactionAssembler assembler = new TransactionAssembler(19, ended::add);
        long scn = 100;
        assembler.add(TestRecords.record(++scn, begin(2, 3, 7)));
        for (byte[] record : records) {
            assembler.add(TestRecords.record(++scn, record));
        }
        assembler.add(TestRecords.record(++scn, commit(2, 3, 7, 0)));
        assertEquals(records.size(), ended.get(0).ops().size());
        return rows.assemble(ended.get(0));
    }

    /** 컬럼 값을 16진수로. 원소가 NULL 이면 NULL, 값이 NULL 이면 빈 글. */
    private static List<String> hex(byte[][] values) {
        return Arrays.stream(values).map(v -> v == null ? null : HexFormat.of().formatHex(v)).toList();
    }

    private static List<String> values(String... texts) {
        return Arrays.stream(texts).map(t -> t == null ? null : HexFormat.of().formatHex(ascii(t))).toList();
    }

    private static final List<String> ABSENT = Arrays.asList(null, null, null);

    private static void assertRow(RowChange row, RowChange.Kind kind, long bdba, int slot) {
        assertEquals(kind, row.kind());
        assertEquals(OBJ, row.obj());
        assertEquals(OBJ + 1, row.dataObj());
        assertEquals(bdba, row.bdba());
        assertEquals(slot, row.slot());
    }

    private static byte[] supp(int fb, int first) {
        return suppHead(fb, 0, first, first, BDBA, SLOT);
    }

    /** 컬럼 셋 중 앞의 둘만 저장된 INSERT. */
    private void insert(int suppFb) {
        op(undo(kdoDelete(3, BDBA, SLOT), supp(suppFb, 1)),
                rowWith(2, kdoInsert(2, BDBA, WHOLE, 2, SLOT), ascii("a"), ascii("b")));
    }

    @Test
    void insertFillsTrailingColumnsWithNull() throws Exception {
        insert(WHOLE);

        List<RowChange> out = assemble();

        assertEquals(1, out.size());
        assertRow(out.get(0), RowChange.Kind.INSERT, BDBA, SLOT);
        assertEquals(ABSENT, hex(out.get(0).before()));
        assertEquals(values("a", "b", ""), hex(out.get(0).after()));
        assertEquals(1, rows.stats().rowsInsert);
    }

    @Test
    void deleteTakesValuesFromUndo() throws Exception {
        op(undo(kdoInsert(2, BDBA, WHOLE, 2, SLOT), ascii("a"), ascii("b"), supp(WHOLE, 1)),
                rowWith(3, kdoDelete(3, BDBA, SLOT)));

        List<RowChange> out = assemble();

        assertEquals(1, out.size());
        assertRow(out.get(0), RowChange.Kind.DELETE, BDBA, SLOT);
        assertEquals(values("a", "b", ""), hex(out.get(0).before()));
        assertEquals(ABSENT, hex(out.get(0).after()));
        assertEquals(1, rows.stats().rowsDelete);
    }

    // UPDATE 의 보충 로그 before, after 는 컬럼 번호 목록의 첫 컬럼 번호(1부터)라고 둔다.

    @Test
    void updateHasOnlyChangedColumns() throws Exception {
        op(undo(kdoUpdate(BDBA, WHOLE, 1, SLOT), u16s(1), ascii("o"), supp(WHOLE, 2)),
                rowWith(5, kdoUpdate(BDBA, WHOLE, 1, SLOT), u16s(1), ascii("n")));

        List<RowChange> out = assemble();

        assertRow(out.get(0), RowChange.Kind.UPDATE, BDBA, SLOT);
        assertEquals(values(null, "o", null), hex(out.get(0).before()));
        assertEquals(values(null, "n", null), hex(out.get(0).after()));
        assertEquals(1, rows.stats().rowsUpdate);
    }

    @Test
    void updateSupplementalColumnGoesToBothImages() throws Exception {
        op(undo(kdoUpdate(BDBA, WHOLE, 1, SLOT), u16s(1), ascii("o"), suppHead(WHOLE, 1, 2, 2, BDBA, SLOT), u16s(1),
                u16s(1), ascii("k")),
                rowWith(5, kdoUpdate(BDBA, WHOLE, 1, SLOT), u16s(1), ascii("n")));

        RowChange row = assemble().get(0);

        assertEquals(values("k", "o", null), hex(row.before()));
        assertEquals(values("k", "n", null), hex(row.after()));
    }

    @Test
    void nullBeforeValueIsTakenFromSupplementalLog() throws Exception {
        op(undo(kdoUpdate(BDBA, WHOLE, 1, SLOT, 0), u16s(1), suppHead(WHOLE, 1, 2, 2, BDBA, SLOT), u16s(2), u16s(1),
                ascii("s")),
                rowWith(5, kdoUpdate(BDBA, WHOLE, 1, SLOT), u16s(1), ascii("n")));

        RowChange row = assemble().get(0);

        assertEquals(values(null, "s", null), hex(row.before()));
        assertEquals(values(null, "n", null), hex(row.after()));
    }

    @Test
    void otherTableIsFiltered() throws Exception {
        op(undoWith(2, 3, 7, 999, kdoDelete(3, BDBA, SLOT), supp(WHOLE, 1)),
                rowWith(2, kdoInsert(2, BDBA, WHOLE, 1, SLOT), ascii("a")));

        assertTrue(assemble().isEmpty());
        assertEquals(1, rows.stats().opsFiltered);
    }

    /** 조각 하나의 INSERT. rowid 는 행 머리의 위치, at 은 조각이 놓인 위치다. */
    private void insertPiece(long at, int slot, int fb, int suppFb, int first, byte[]... columns) {
        byte[][] redo = new byte[1 + columns.length][];
        redo[0] = kdoInsert(2, at, fb, columns.length, slot);
        System.arraycopy(columns, 0, redo, 1, columns.length);
        op(undo(kdoDelete(3, at, slot), supp(suppFb, first)), rowWith(2, redo));
    }

    @Test
    void twoPieceInsertIsPlacedByColumnPosition() throws Exception {
        insertPiece(OTHER_BDBA, 7, 0x04, 0, 3, ascii("c"));
        insertPiece(BDBA, SLOT, 0x28, 0x04, 1, ascii("a"), ascii("b"));

        List<RowChange> out = assemble();

        assertEquals(1, out.size());
        assertRow(out.get(0), RowChange.Kind.INSERT, BDBA, SLOT);
        assertEquals(values("a", "b", "c"), hex(out.get(0).after()));
    }

    @Test
    void splitColumnValueIsJoined() throws Exception {
        insertPiece(OTHER_BDBA, 7, 0x06, 0, 2, ascii("llo"), ascii("c"));
        insertPiece(BDBA, SLOT, 0x29, 0x04, 1, ascii("a"), ascii("he"));

        RowChange row = assemble().get(0);

        assertEquals(values("a", "hello", "c"), hex(row.after()));
    }

    @Test
    void columnValueOverThreePiecesIsJoined() throws Exception {
        insertPiece(OTHER_BDBA, 8, 0x06, 0, 2, ascii("ef"), ascii("c"));
        insertPiece(OTHER_BDBA, 7, 0x03, 0, 2, ascii("cd"));
        insertPiece(BDBA, SLOT, 0x29, 0x04, 1, ascii("a"), ascii("ab"));

        RowChange row = assemble().get(0);

        assertEquals(values("a", "abcdef", "c"), hex(row.after()));
    }

    @Test
    void pieceOfOtherRowIsCountedAsMismatch() throws Exception {
        insertPiece(BDBA, SLOT, 0x04, 0, 2, ascii("b"));
        op(undo(kdoDelete(3, BDBA, 9), suppHead(0x04, 0, 1, 1, BDBA, 9)),
                rowWith(2, kdoInsert(2, BDBA, WHOLE, 1, 9), ascii("a")));

        assemble();

        assertEquals(1, rows.stats().piecesGroupMismatch);
    }

    @Test
    void rowWithoutLastPieceIsIncomplete() throws Exception {
        insert(0);

        assertTrue(assemble().isEmpty());
        assertEquals(1, rows.stats().rowsIncomplete);
    }

    @Test
    void pieceWithoutSupplementalLogIsOneRow() throws Exception {
        op(undo(kdoDelete(3, BDBA, SLOT)), rowWith(2, kdoInsert(2, BDBA, WHOLE, 1, SLOT), ascii("a")));

        List<RowChange> out = assemble();

        assertEquals(1, out.size());
        assertRow(out.get(0), RowChange.Kind.INSERT, BDBA, SLOT);
        assertEquals(values("a", "", ""), hex(out.get(0).after()));
        assertEquals(1, rows.stats().piecesWithoutSuppLog);
    }

    @Test
    void clusterKeyPieceIsSkipped() throws Exception {
        op(undo(kdoDelete(3, BDBA, SLOT), supp(WHOLE, 1)),
                rowWith(2, kdoInsert(2, BDBA, WHOLE | 0x80, 1, SLOT), ascii("a")));

        assertTrue(assemble().isEmpty());
        assertEquals(1, rows.stats().piecesKeyFlag);
    }

    @Test
    void columnBeyondTableIsRejected() throws Exception {
        op(undo(kdoDelete(3, BDBA, SLOT), supp(WHOLE, 1)), rowWith(2, kdoInsert(2, BDBA, WHOLE, 4, SLOT), ascii("a"),
                ascii("b"), ascii("c"), ascii("d")));

        assertTrue(assemble().isEmpty());
        assertEquals(1, rows.stats().rowsColumnOutOfRange);
    }

    /** 컬럼 셋("x", NULL, "abc"), 컬럼 하나("y")인 행 이미지 둘. */
    private static byte[] firstImage() {
        return bytes(WHOLE, 0, 3, 1, 'x', 0xFF, 0xFE, 3, 0, 'a', 'b', 'c');
    }

    private static byte[] secondImage(int fb) {
        return bytes(fb, 0, 1, 1, 'y');
    }

    private void multiInsert(int secondFb) {
        byte[] first = firstImage();
        byte[] second = secondImage(secondFb);
        op(undo(kdoMulti(12, BDBA, 5, 6)),
                rowWith(11, kdoMulti(11, BDBA, 5, 6), u16s(first.length, second.length), concat(first, second)));
    }

    @Test
    void multiInsertMakesOneRowPerImage() throws Exception {
        multiInsert(WHOLE);

        List<RowChange> out = assemble();

        assertEquals(2, out.size());
        assertRow(out.get(0), RowChange.Kind.INSERT, BDBA, 5);
        assertRow(out.get(1), RowChange.Kind.INSERT, BDBA, 6);
        assertEquals(ABSENT, hex(out.get(0).before()));
        assertEquals(values("x", "", "abc"), hex(out.get(0).after()));
        assertEquals(values("y", "", ""), hex(out.get(1).after()));
        assertEquals(2, rows.stats().rowsInsert);
    }

    @Test
    void multiDeleteTakesImagesFromUndo() throws Exception {
        byte[] first = firstImage();
        byte[] second = secondImage(WHOLE);
        op(undo(kdoMulti(11, BDBA, 5, 6), u16s(first.length, second.length), concat(first, second)),
                rowWith(12, kdoMulti(12, BDBA, 5, 6)));

        List<RowChange> out = assemble();

        assertEquals(2, out.size());
        assertRow(out.get(0), RowChange.Kind.DELETE, BDBA, 5);
        assertRow(out.get(1), RowChange.Kind.DELETE, BDBA, 6);
        assertEquals(values("x", "", "abc"), hex(out.get(0).before()));
        assertEquals(values("y", "", ""), hex(out.get(1).before()));
        assertEquals(ABSENT, hex(out.get(0).after()));
        assertEquals(2, rows.stats().rowsDelete);
    }

    @Test
    void incompleteMultiRowImageIsSkipped() throws Exception {
        multiInsert(0x28);

        List<RowChange> out = assemble();

        assertEquals(1, out.size());
        assertEquals(5, out.get(0).slot());
        assertEquals(1, rows.stats().rowsMultiPartial);
    }
}
