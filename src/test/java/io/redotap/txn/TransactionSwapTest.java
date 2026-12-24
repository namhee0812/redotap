package io.redotap.txn;

import static io.redotap.testutil.RedoFileBuilder.concat;
import static io.redotap.testutil.TxRedo.begin;
import static io.redotap.testutil.TxRedo.commit;
import static io.redotap.testutil.TxRedo.rollback;
import static io.redotap.testutil.TxRedo.row;
import static io.redotap.testutil.TxRedo.undo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.redotap.common.RedoFormatException;
import io.redotap.parser.ChangeVector;
import io.redotap.parser.TestRecords;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class TransactionSwapTest {

    private static final long OBJ = 500;
    private static final long ADDRESS = 0x01000010L;

    @TempDir
    Path dir;

    private final List<Transaction> ended = new ArrayList<>();
    private long scn = 100;

    private TransactionAssembler assembler(long limit) throws IOException {
        TxSwap swap = new TxSwap(dir, limit);
        swap.clear();
        return new TransactionAssembler(19, ended::add, swap);
    }

    private void add(TransactionAssembler to, byte[]... vectors) throws RedoFormatException {
        to.add(TestRecords.record(++scn, concat(vectors)));
    }

    /** 트랜잭션 usn.3.7 의 행 연산 하나. */
    private void op(TransactionAssembler to, int usn, int code, int slot) throws RedoFormatException {
        add(to, undo(usn, 3, 7, OBJ, ADDRESS), row(code, ADDRESS, slot));
    }

    private long files() throws IOException {
        try (Stream<Path> list = Files.list(dir)) {
            return list.count();
        }
    }

    private static String describe(ChangeVector v) {
        if (v == null) {
            return "null";
        }
        StringBuilder out = new StringBuilder();
        out.append(v.record().scn()).append('/').append(v.record().block()).append('/').append(v.record().blockOffset())
                .append('/').append(v.offset()).append('/').append(v.length()).append('/').append(v.opCode());
        for (int n = 1; n <= v.fieldCount(); n++) {
            out.append(' ').append(v.fieldOffset(n)).append(':').append(v.fieldLength(n));
        }
        byte[] bytes = new byte[v.record().length()];
        v.record().data().get(0, bytes);
        return out.append(' ').append(java.util.HexFormat.of().formatHex(bytes)).toString();
    }

    private static List<String> describe(Transaction tx) {
        List<String> out = new ArrayList<>();
        for (TxOp op : tx.eachOp()) {
            out.add(op.obj() + " " + op.dataObj() + " | " + describe(op.undo()) + " | " + describe(op.redo()));
        }
        return out;
    }

    /** 같은 레코드들을 내리지 않는 조립기와 연산마다 내리는 조립기에 넣는다. */
    private List<Transaction> both(Feeder feeder) throws Exception {
        long start = scn;
        feeder.feed(new TransactionAssembler(19, ended::add));
        scn = start;
        feeder.feed(assembler(1));
        return ended;
    }

    private interface Feeder {
        void feed(TransactionAssembler to) throws RedoFormatException;
    }

    @Test
    void operationsReadBackFromTheFileAreTheOnesWritten() throws Exception {
        List<Transaction> txs = both(to -> {
            add(to, begin(2, 3, 7));
            op(to, 2, 2, 1);
            op(to, 2, 5, 2);
            add(to, undo(2, 3, 7, OBJ, ADDRESS));
            op(to, 2, 3, 3);
            add(to, commit(2, 3, 7, 0));
        });
        Transaction kept = txs.get(0);
        Transaction swapped = txs.get(1);
        assertEquals(0, kept.swapWritten());
        assertTrue(swapped.swapWritten() > 0);
        assertEquals(kept.opCount(), swapped.opCount());
        assertEquals(describe(kept), describe(swapped));
        // 두 번 읽어도 같다.
        assertEquals(describe(kept), describe(swapped));
        assertEquals(1, files());
        swapped.discard();
        assertEquals(0, files());
    }

    @Test
    void partialRollbackTakesBackOperationsThatWereMoved() throws Exception {
        List<Transaction> txs = both(to -> {
            add(to, begin(2, 3, 7));
            op(to, 2, 2, 1);
            op(to, 2, 2, 2);
            op(to, 2, 2, 3);
            add(to, row(3, ADDRESS, 3), rollback(6, 2, 3, OBJ));
            add(to, row(3, ADDRESS, 2), rollback(6, 2, 3, OBJ));
            op(to, 2, 2, 4);
            add(to, commit(2, 3, 7, 0));
        });
        assertEquals(2, txs.get(1).opCount());
        assertEquals(describe(txs.get(0)), describe(txs.get(1)));
    }

    @Test
    void rolledBackTransactionLeavesNoFile() throws Exception {
        TransactionAssembler to = assembler(1);
        add(to, begin(2, 3, 7));
        op(to, 2, 2, 1);
        assertEquals(1, files());
        assertEquals(0, to.memoryBytes());
        add(to, commit(2, 3, 7, 4));
        assertTrue(ended.get(0).rolledBack());
        assertEquals(0, files());
    }

    @Test
    void nothingIsMovedBelowTheLimit() throws Exception {
        TransactionAssembler to = assembler(1 << 20);
        add(to, begin(2, 3, 7));
        op(to, 2, 2, 1);
        assertTrue(to.memoryBytes() > 0);
        add(to, commit(2, 3, 7, 0));
        assertEquals(0, to.memoryBytes());
        assertEquals(0, ended.get(0).swapWritten());
        assertEquals(0, files());
    }

    @Test
    void theTransactionHoldingTheMostMemoryIsMovedFirst() throws Exception {
        TransactionAssembler probe = new TransactionAssembler(19, ended::add);
        add(probe, begin(2, 3, 7));
        op(probe, 2, 2, 1);
        long one = probe.memoryBytes();

        TransactionAssembler to = assembler(one * 4 - 1);
        add(to, begin(2, 3, 7));
        add(to, begin(4, 3, 7));
        op(to, 4, 2, 1);
        op(to, 2, 2, 2);
        op(to, 2, 2, 3);
        op(to, 2, 2, 4);
        add(to, commit(2, 3, 7, 0));
        add(to, commit(4, 3, 7, 0));
        assertTrue(ended.get(0).swapWritten() > 0);
        assertEquals(3, ended.get(0).opCount());
        assertEquals(0, ended.get(1).swapWritten());
    }
}
