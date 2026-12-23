package io.redotap.parser;

import static io.redotap.testutil.RedoFileBuilder.vector;
import static io.redotap.testutil.TxRedo.begin;
import static io.redotap.testutil.TxRedo.commit;
import static io.redotap.testutil.TxRedo.head;
import static io.redotap.testutil.TxRedo.rollback;
import static io.redotap.testutil.TxRedo.row;
import static io.redotap.testutil.TxRedo.undo;
import static io.redotap.testutil.TxRedo.usnClass;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.redotap.common.RedoFormatException;
import io.redotap.common.Xid;
import io.redotap.parser.TxVectors.UndoHead;
import org.junit.jupiter.api.Test;

class TxVectorsTest {

    private static ChangeVector parse(byte[] bytes) throws RedoFormatException {
        return ChangeVector.parseAll(TestRecords.record(100, bytes), 19).get(0);
    }

    private static ChangeVector shortVector(int code, byte[]... fields) throws RedoFormatException {
        return parse(vector(32, 5, code, usnClass(2), 4, 5, 3, 0, fields));
    }

    @Test
    void undoVector() throws Exception {
        ChangeVector v = parse(undo(2, 3, 7, 500, 0x01000010L));

        assertEquals(new Xid(2, 3, 7), TxVectors.undoXid(v));
        assertEquals(new UndoHead(500, 501, TxVectors.UNDO_FOR_ROW, 3, 0), TxVectors.undoHead(v));
    }

    @Test
    void rollbackVector() throws Exception {
        ChangeVector v = parse(vector(32, 5, 6, usnClass(2), 4, 5, 3, 0,
                head(500, 3, TxVectors.UNDO_FLAG_USER_UNDO_DONE)));

        assertEquals(new UndoHead(500, 501, TxVectors.UNDO_FOR_ROW, 3, TxVectors.UNDO_FLAG_USER_UNDO_DONE),
                TxVectors.rollbackHead(v));
        assertEquals(2, parse(rollback(11, 2, 3, 500)).usn());
    }

    @Test
    void beginAndCommitVectors() throws Exception {
        assertEquals(new Xid(2, 3, 0xFFFF_FFFEL), TxVectors.beginXid(parse(begin(2, 3, 0xFFFF_FFFEL))));

        ChangeVector committed = parse(commit(2, 3, 7, 0));
        assertEquals(new Xid(2, 3, 7), TxVectors.commitXid(committed));
        assertFalse(TxVectors.commitIsRollback(committed));
        assertTrue(TxVectors.commitIsRollback(parse(commit(2, 3, 7, 0x04))));
    }

    @Test
    void rowCounts() throws Exception {
        assertEquals(200, TxVectors.rowCount(parse(row(11, 1, 200))));
        assertEquals(3, TxVectors.rowCount(parse(row(12, 1, 3))));
        assertEquals(1, TxVectors.rowCount(parse(row(2, 1, 9))));
    }

    @Test
    void rejectsShortFields() throws Exception {
        ChangeVector undo = shortVector(1, new byte[19], new byte[23]);
        assertThrows(RedoFormatException.class, () -> TxVectors.undoXid(undo));
        assertThrows(RedoFormatException.class, () -> TxVectors.undoHead(undo));

        ChangeVector rolledBack = shortVector(6, new byte[23]);
        assertThrows(RedoFormatException.class, () -> TxVectors.rollbackHead(rolledBack));

        ChangeVector begin = shortVector(2, new byte[31]);
        assertThrows(RedoFormatException.class, () -> TxVectors.beginXid(begin));

        ChangeVector commit = shortVector(4, new byte[19]);
        assertThrows(RedoFormatException.class, () -> TxVectors.commitXid(commit));
        assertThrows(RedoFormatException.class, () -> TxVectors.commitIsRollback(commit));
    }
}
