package io.redotap.txn;

import static io.redotap.testutil.RedoFileBuilder.concat;
import static io.redotap.testutil.TxRedo.begin;
import static io.redotap.testutil.TxRedo.commit;
import static io.redotap.testutil.TxRedo.index;
import static io.redotap.testutil.TxRedo.rollback;
import static io.redotap.testutil.TxRedo.row;
import static io.redotap.testutil.TxRedo.undo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.redotap.common.RedoFormatException;
import io.redotap.common.Xid;
import io.redotap.parser.TestRecords;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class TransactionAssemblerTest {

    private static final long OBJ = 500;
    private static final long ADDRESS = 0x01000010L;

    private final List<Transaction> ended = new ArrayList<>();
    private final TransactionAssembler assembler = new TransactionAssembler(19, ended::add);
    private long scn = 100;

    private void add(byte[]... vectors) throws RedoFormatException {
        assembler.add(TestRecords.record(++scn, concat(vectors)));
    }

    /** 트랜잭션 2.3.7 의 행 연산 하나. */
    private void op(int code) throws RedoFormatException {
        add(undo(2, 3, 7, OBJ, ADDRESS), row(code, ADDRESS, 1));
    }

    @Test
    void committedTransaction() throws Exception {
        add(begin(2, 3, 7));
        op(2);
        add(commit(2, 3, 7, 0));

        assertEquals(1, ended.size());
        Transaction tx = ended.get(0);
        assertEquals(new Xid(2, 3, 7), tx.xid());
        assertEquals(1, tx.ops().size());
        assertEquals(OBJ, tx.ops().get(0).obj());
        assertEquals(101, tx.beginScn());
        assertEquals(103, tx.commitScn());
        assertFalse(tx.rolledBack());
        assertEquals(1, assembler.stats().committed);
        assertEquals(0, assembler.stats().open);
    }

    @Test
    void rollbackFlagMarksTransaction() throws Exception {
        add(begin(2, 3, 7));
        add(commit(2, 3, 7, 0x04));

        assertTrue(ended.get(0).rolledBack());
        assertEquals(1, assembler.stats().rolledBack);
        assertEquals(0, assembler.stats().committed);
    }

    @Test
    void beginWithZeroSequenceIsSkipped() throws Exception {
        add(begin(2, 3, 0));

        assertEquals(1, assembler.stats().beginSkipped);
        assertEquals(0, assembler.stats().begun);
        assertEquals(0, assembler.stats().open);
    }

    @Test
    void operationAndEndWithoutBegin() throws Exception {
        op(2);
        add(commit(2, 3, 7, 0));

        assertTrue(ended.isEmpty());
        assertEquals(1, assembler.stats().opsWithoutTransaction);
        assertEquals(1, assembler.stats().endWithoutTransaction);
    }

    private void assertReversed(int original, int reverse) throws RedoFormatException {
        add(begin(2, 3, 7));
        op(original);
        add(row(reverse, ADDRESS, 1), rollback(6, 2, 3, OBJ));
        add(commit(2, 3, 7, 0));

        assertEquals(0, ended.get(0).ops().size());
        assertEquals(1, assembler.stats().opsRolledBack);
        assertEquals(0, assembler.stats().rollbackMismatch);
    }

    @Test
    void insertIsReversedByDelete() throws Exception {
        assertReversed(2, 3);
    }

    @Test
    void updateIsReversedByUpdate() throws Exception {
        assertReversed(5, 5);
    }

    @Test
    void multiInsertIsReversedByMultiDelete() throws Exception {
        assertReversed(11, 12);
    }

    @Test
    void rollbackOfRowLockIsIgnored() throws Exception {
        add(begin(2, 3, 7));
        op(5);
        add(row(4, ADDRESS, 1), rollback(6, 2, 3, OBJ));
        add(commit(2, 3, 7, 0));

        assertEquals(1, ended.get(0).ops().size());
        assertEquals(1, assembler.stats().rollbackIgnored);
        assertEquals(0, assembler.stats().rollbackMismatch);
    }

    @Test
    void mismatchedRollbackKeepsOperation() throws Exception {
        add(begin(2, 3, 7));
        op(2);
        add(row(5, ADDRESS, 1), rollback(6, 2, 3, OBJ));
        add(commit(2, 3, 7, 0));

        assertEquals(1, ended.get(0).ops().size());
        assertEquals(1, assembler.stats().rollbackMismatch);
        assertEquals(0, assembler.stats().opsRolledBack);
    }

    @Test
    void rollbackOfOtherObjectIsMismatch() throws Exception {
        add(begin(2, 3, 7));
        op(2);
        add(row(3, ADDRESS, 1), rollback(11, 2, 3, OBJ + 1));
        add(commit(2, 3, 7, 0));

        assertEquals(1, ended.get(0).ops().size());
        assertEquals(1, assembler.stats().rollbackMismatch);
    }

    @Test
    void rollbackWithoutRemainingOperation() throws Exception {
        add(begin(2, 3, 7));
        add(row(3, ADDRESS, 1), rollback(6, 2, 3, OBJ));

        assertEquals(1, assembler.stats().rollbackOnEmpty);
        assertEquals(0, assembler.stats().opsRolledBack);
    }

    @Test
    void operationOfAnObjectThatIsNotWantedIsNotHeld() throws Exception {
        assembler.objectFilter(obj -> obj == OBJ);
        add(begin(2, 3, 7));
        op(2);
        add(undo(2, 3, 7, OBJ + 1, ADDRESS), row(2, ADDRESS, 1));
        long held = assembler.memoryBytes();
        add(undo(2, 3, 7, OBJ + 1, ADDRESS), row(5, ADDRESS, 1));
        add(commit(2, 3, 7, 0));

        assertEquals(held, assembler.memoryBytes() + ended.get(0).memoryBytes());
        assertEquals(1, ended.get(0).ops().size());
        assertEquals(OBJ, ended.get(0).ops().get(0).obj());
        assertEquals(2, assembler.stats().opsFiltered);
        assertEquals(1, assembler.stats().opsAdded);
    }

    @Test
    void rollbackOfAnOperationThatWasNotHeldLeavesTheOthers() throws Exception {
        assembler.objectFilter(obj -> obj == OBJ);
        add(begin(2, 3, 7));
        op(2);
        add(undo(2, 3, 7, OBJ + 1, ADDRESS), row(2, ADDRESS, 1));
        add(row(3, ADDRESS, 1), rollback(11, 2, 3, OBJ + 1));
        add(commit(2, 3, 7, 0));

        assertEquals(1, ended.get(0).ops().size());
        assertEquals(1, assembler.stats().rollbackFiltered);
        assertEquals(0, assembler.stats().opsRolledBack);
        assertEquals(0, assembler.stats().rollbackMismatch);
        assertEquals(0, assembler.stats().rollbackOnEmpty);
    }

    @Test
    void rollbackOfAHeldOperationStillWorksBetweenOperationsThatWereNotHeld() throws Exception {
        assembler.objectFilter(obj -> obj == OBJ);
        add(begin(2, 3, 7));
        op(2);
        add(undo(2, 3, 7, OBJ + 1, ADDRESS), row(2, ADDRESS, 1));
        op(2);
        add(row(3, ADDRESS, 1), rollback(11, 2, 3, OBJ));
        add(row(3, ADDRESS, 1), rollback(11, 2, 3, OBJ + 1));
        add(row(3, ADDRESS, 1), rollback(11, 2, 3, OBJ));
        add(commit(2, 3, 7, 0));

        assertEquals(0, ended.get(0).ops().size());
        assertEquals(2, assembler.stats().opsRolledBack);
        assertEquals(1, assembler.stats().rollbackFiltered);
        assertEquals(0, assembler.stats().rollbackMismatch);
    }

    @Test
    void theFilterIsAskedAgainForEveryOperation() throws Exception {
        java.util.Set<Long> wanted = new java.util.HashSet<>();
        assembler.objectFilter(wanted::contains);
        add(begin(2, 3, 7));
        op(2);
        wanted.add(OBJ);
        op(2);
        add(commit(2, 3, 7, 0));

        assertEquals(1, ended.get(0).ops().size());
        assertEquals(1, assembler.stats().opsFiltered);
    }

    @Test
    void indexPairIsNotAdded() throws Exception {
        add(begin(2, 3, 7));
        add(undo(2, 3, 7, OBJ, ADDRESS), index());
        add(commit(2, 3, 7, 0));

        assertEquals(0, ended.get(0).ops().size());
        assertEquals(1, assembler.stats().indexPairs);
    }

    @Test
    void unhandledRowOperationIsSkipped() throws Exception {
        add(begin(2, 3, 7));
        op(4);
        add(commit(2, 3, 7, 0));

        assertEquals(0, ended.get(0).ops().size());
        assertEquals(1, assembler.stats().opsSkipped);
    }

    @Test
    void beginOnOccupiedSlotFails() throws Exception {
        add(begin(2, 3, 7));

        assertThrows(RedoFormatException.class, () -> add(begin(2, 3, 8)));
    }

    @Test
    void undoWithOtherSequenceFails() throws Exception {
        add(begin(2, 3, 7));

        assertThrows(RedoFormatException.class, () -> add(undo(2, 3, 8, OBJ, ADDRESS), row(2, ADDRESS, 1)));
    }

    @Test
    void interleavedTransactionsKeepTheirOwnOperations() throws Exception {
        add(begin(2, 3, 7));
        add(begin(4, 3, 9));
        op(2);
        add(undo(4, 3, 9, OBJ + 1, ADDRESS), row(3, ADDRESS, 1));
        op(5);
        add(commit(4, 3, 9, 0));
        add(commit(2, 3, 7, 0));

        assertEquals(List.of(new Xid(4, 3, 9), new Xid(2, 3, 7)), ended.stream().map(Transaction::xid).toList());
        assertEquals(List.of(0x0B03), ended.get(0).ops().stream().map(TxOp::redoOpCode).toList());
        assertEquals(List.of(0x0B02, 0x0B05), ended.get(1).ops().stream().map(TxOp::redoOpCode).toList());
    }

    @Test
    void differentBlockAddressIsCounted() throws Exception {
        add(begin(2, 3, 7));
        add(undo(2, 3, 7, OBJ, ADDRESS), row(2, ADDRESS + 1, 1));

        assertEquals(1, assembler.stats().blockAddressMismatch);
    }

    private static byte[] sql(String text) {
        return text.getBytes(java.nio.charset.StandardCharsets.US_ASCII);
    }

    @Test
    void ddlStatementIsAttachedToItsTransactionInOrder() throws Exception {
        add(begin(2, 3, 7));
        add(io.redotap.testutil.TxRedo.ddl(2, 3, 7, 9, 1, 1, "APP", "T_PK", 500, sql("create unique index t_pk on t(id)")));
        add(io.redotap.testutil.TxRedo.ddl(2, 3, 7, 1, 1, 1, "APP", "T", 500, sql("create table t (id number)")));
        add(commit(2, 3, 7, 0));
        Transaction tx = ended.get(0);
        assertEquals(2, tx.ddls().size());
        assertEquals(9, tx.ddls().get(0).type());
        assertEquals("T", new String(tx.ddls().get(1).name()));
        assertEquals("APP", new String(tx.ddls().get(1).owner()));
        assertEquals(500, tx.ddls().get(1).obj());
        assertEquals("create table t (id number)", new String(tx.ddls().get(1).sql()));
        assertEquals(0, tx.ops().size());
        assertEquals(2, assembler.stats().ddlVectors);
        assertEquals(2, assembler.stats().ddlStatements);
    }

    @Test
    void ddlOfAnotherTransactionDoesNotLeak() throws Exception {
        add(begin(2, 3, 7));
        add(begin(4, 5, 9));
        add(io.redotap.testutil.TxRedo.ddl(4, 5, 9, 12, 1, 1, "APP", "T", 500, sql("drop table t")));
        add(commit(2, 3, 7, 0));
        add(commit(4, 5, 9, 0));
        assertEquals(0, ended.get(0).ddls().size());
        assertEquals(1, ended.get(1).ddls().size());
    }

    @Test
    void ddlWithoutOpenTransactionIsCounted() throws Exception {
        add(io.redotap.testutil.TxRedo.ddl(2, 3, 7, 12, 1, 1, "APP", "T", 500, sql("drop table t")));
        assertEquals(0, assembler.stats().ddlStatements);
        assertEquals(1, assembler.stats().ddlWithoutTransaction);
    }

    @Test
    void ddlVectorThatIsNotOneWholeStatementIsOnlyCounted() throws Exception {
        add(begin(2, 3, 7));
        add(io.redotap.testutil.TxRedo.ddl(2, 3, 7, 1, 1, 4, "APP", "T", 500, sql("x")));
        add(io.redotap.testutil.TxRedo.ddl(2, 3, 7, 1, 2, 4, "APP", "T", 500, sql("x")));
        add(io.redotap.testutil.TxRedo.ddl(2, 3, 7, 1, 1, 1, "APP", "T", 500, new byte[0]));
        add(commit(2, 3, 7, 0));
        assertEquals(0, ended.get(0).ddls().size());
        assertEquals(3, assembler.stats().ddlVectors);
        assertEquals(0, assembler.stats().ddlStatements);
        assertEquals(1, assembler.stats().ddlIncomplete);
    }

    @Test
    void ddlSplitOverSeveralVectorsIsJoined() throws Exception {
        add(begin(2, 3, 7));
        add(io.redotap.testutil.TxRedo.ddlFirst(2, 3, 7, 1, 3, "APP", "T", 500, sql("create table t (")));
        add(io.redotap.testutil.TxRedo.ddlNext(2, 3, 7, 1, 2, 3, sql("id number, ")));
        add(io.redotap.testutil.TxRedo.ddlNext(2, 3, 7, 1, 3, 3, sql("v varchar2(10))\0")));
        add(io.redotap.testutil.TxRedo.ddl(2, 3, 7, 9, 1, 1, "APP", "T_PK", 500, sql("create index t_pk on t(id)")));
        add(commit(2, 3, 7, 0));
        Transaction tx = ended.get(0);
        assertEquals(2, tx.ddls().size());
        assertEquals("create table t (id number, v varchar2(10))", new String(tx.ddls().get(0).sql()));
        assertEquals("T", new String(tx.ddls().get(0).name()));
        assertEquals(500, tx.ddls().get(0).obj());
        assertEquals("create index t_pk on t(id)", new String(tx.ddls().get(1).sql()));
        assertEquals(4, assembler.stats().ddlVectors);
        assertEquals(2, assembler.stats().ddlStatements);
        assertEquals(0, assembler.stats().ddlIncomplete);
    }

    @Test
    void ddlPiecesOfTwoTransactionsDoNotMix() throws Exception {
        add(begin(2, 3, 7));
        add(begin(4, 5, 9));
        add(io.redotap.testutil.TxRedo.ddlFirst(2, 3, 7, 1, 2, "APP", "A", 500, sql("create table a (")));
        add(io.redotap.testutil.TxRedo.ddlFirst(4, 5, 9, 1, 2, "APP", "B", 501, sql("create table b (")));
        add(io.redotap.testutil.TxRedo.ddlNext(4, 5, 9, 1, 2, 2, sql("y number)\0")));
        add(io.redotap.testutil.TxRedo.ddlNext(2, 3, 7, 1, 2, 2, sql("x number)\0")));
        add(commit(2, 3, 7, 0));
        add(commit(4, 5, 9, 0));
        assertEquals("create table a (x number)", new String(ended.get(0).ddls().get(0).sql()));
        assertEquals("create table b (y number)", new String(ended.get(1).ddls().get(0).sql()));
    }

    @Test
    void ddlWithAMissingPieceIsDroppedAndCounted() throws Exception {
        add(begin(2, 3, 7));
        add(io.redotap.testutil.TxRedo.ddlFirst(2, 3, 7, 1, 3, "APP", "T", 500, sql("create table t (")));
        add(io.redotap.testutil.TxRedo.ddlNext(2, 3, 7, 1, 3, 3, sql("v varchar2(10))\0")));
        add(io.redotap.testutil.TxRedo.ddlNext(2, 3, 7, 1, 2, 2, sql("stray\0")));
        add(commit(2, 3, 7, 0));
        assertEquals(0, ended.get(0).ddls().size());
        assertEquals(1, assembler.stats().ddlIncomplete);
        assertEquals(0, assembler.stats().ddlStatements);
    }

    @Test
    void ddlWithoutObjectNumberGetsZero() throws Exception {
        add(begin(2, 3, 7));
        add(io.redotap.testutil.TxRedo.ddl(2, 3, 7, 1, 1, 1, "APP", "T", -1, sql("create table t (id number)")));
        add(commit(2, 3, 7, 0));
        assertEquals(0, ended.get(0).ddls().get(0).obj());
    }

    @Test
    void ddlOfRolledBackTransactionStaysWithIt() throws Exception {
        add(begin(2, 3, 7));
        add(io.redotap.testutil.TxRedo.ddl(2, 3, 7, 12, 1, 1, "APP", "T", 500, sql("drop table t")));
        add(commit(2, 3, 7, 0x04));
        assertTrue(ended.get(0).rolledBack());
    }
}
