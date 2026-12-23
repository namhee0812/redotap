package io.redotap.cli;

import io.redotap.common.Scn;
import io.redotap.parser.OpCodes;
import io.redotap.parser.RedoRecord;
import io.redotap.parser.TxVectors;
import io.redotap.reader.RedoFile;
import io.redotap.txn.AssemblerStats;
import io.redotap.txn.Transaction;
import io.redotap.txn.TransactionAssembler;
import io.redotap.txn.TxOp;
import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.util.Map;
import java.util.TreeMap;

/** txns 명령. 끝난 트랜잭션과 조립 통계를 출력한다. */
public final class TxnsCommand {

    private static final int INSERT = 0;
    private static final int UPDATE = 1;
    private static final int DELETE = 2;

    private TxnsCommand() {
    }

    /** 헤더 출력 뒤의 본문을 실행하고 종료 코드를 돌려준다. */
    public static int run(RedoFile file, String name, PrintStream out, PrintStream err) throws IOException {
        // 줄이 많아 버퍼를 거친다. out 은 닫지 않고 flush 만 한다.
        PrintStream buffered = new PrintStream(new BufferedOutputStream(out, 1 << 16), false);
        try {
            TransactionAssembler assembler = new TransactionAssembler(file.header().majorVersion(),
                    tx -> printTransaction(buffered, tx));
            LwnPass.Sink sink = lwn -> {
                for (RedoRecord record : lwn.records()) {
                    assembler.add(record);
                }
            };
            return LwnPass.run(file, name, "txns             ", sink, s -> printStats(s, assembler.stats()), buffered, err);
        } finally {
            buffered.flush();
        }
    }

    /** 행의 머리 조각만 행 하나로 센다. 이주된 행의 나머지 조각은 세지 않는다. */
    private static int headPiece(int rowFlags) {
        return rowFlags < 0 || (rowFlags & TxVectors.ROW_FLAG_HEAD) != 0 ? 1 : 0;
    }

    private static void printTransaction(PrintStream out, Transaction tx) {
        out.println("T " + tx.xid() + " " + (tx.rolledBack() ? "R" : "C") + " " + Scn.toString(tx.beginScn()) + " "
                + Scn.toString(tx.commitScn()) + " " + tx.ops().size());
        if (tx.rolledBack()) {
            return;
        }
        Map<Long, long[]> rows = new TreeMap<>();
        for (TxOp op : tx.ops()) {
            int kind;
            int count = 1;
            switch (op.redoOpCode()) {
                case OpCodes.ROW_INSERT -> {
                    kind = INSERT;
                    count = headPiece(TxVectors.insertedRowFlags(op.redo()));
                }
                case OpCodes.ROW_MULTI_INSERT -> {
                    kind = INSERT;
                    count = TxVectors.rowCount(op.redo());
                }
                case OpCodes.ROW_DELETE -> {
                    kind = DELETE;
                    count = headPiece(TxVectors.deletedRowFlags(op.undo()));
                }
                case OpCodes.ROW_MULTI_DELETE -> {
                    kind = DELETE;
                    count = TxVectors.rowCount(op.redo());
                }
                case OpCodes.ROW_UPDATE, OpCodes.ROW_OVERWRITE -> kind = UPDATE;
                default -> {
                    continue;
                }
            }
            rows.computeIfAbsent(op.obj(), k -> new long[3])[kind] += count;
        }
        rows.forEach((obj, n) -> {
            if (n[INSERT] != 0 || n[UPDATE] != 0 || n[DELETE] != 0) {
                out.println("D " + tx.xid() + " " + obj + " " + n[INSERT] + " " + n[UPDATE] + " " + n[DELETE]);
            }
        });
    }

    private static void printStats(PrintStream out, AssemblerStats s) {
        row(out, "tx_begun", s.begun);
        row(out, "tx_begin_skipped", s.beginSkipped);
        row(out, "tx_committed", s.committed);
        row(out, "tx_rolled_back", s.rolledBack);
        row(out, "tx_end_without_transaction", s.endWithoutTransaction);
        row(out, "tx_ops_added", s.opsAdded);
        row(out, "tx_ops_without_transaction", s.opsWithoutTransaction);
        row(out, "tx_ops_skipped", s.opsSkipped);
        row(out, "tx_ops_rolled_back", s.opsRolledBack);
        row(out, "tx_index_pairs", s.indexPairs);
        row(out, "tx_rollback_ignored", s.rollbackIgnored);
        row(out, "tx_rollback_without_transaction", s.rollbackWithoutTransaction);
        row(out, "tx_rollback_mismatch", s.rollbackMismatch);
        s.rollbackMismatchKinds.forEach((kind, n) -> out.println("tx_mismatch " + kind + ": " + n));
        row(out, "tx_rollback_on_empty", s.rollbackOnEmpty);
        row(out, "tx_block_address_mismatch", s.blockAddressMismatch);
        row(out, "tx_unknown_undo_pair", s.unknownUndoPair);
        row(out, "tx_unknown_rollback_pair", s.unknownRollbackPair);
        row(out, "tx_undo_before_control", s.undoBeforeControl);
        row(out, "tx_encrypted_vectors", s.encryptedVectors);
        row(out, "tx_ddl_vectors", s.ddlVectors);
        row(out, "tx_open", s.open);
    }

    private static void row(PrintStream out, String key, long value) {
        out.println(String.format("%-16s %s", key, value));
    }
}
