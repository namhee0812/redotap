package io.redotap.cli;

import io.redotap.common.RedoFormatException;
import io.redotap.common.Scn;
import io.redotap.output.RowChange;
import io.redotap.output.RowGrouper;
import io.redotap.output.RowStats;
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
import java.util.List;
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
        RowStats rowStats = new RowStats();
        try {
            TransactionAssembler assembler = new TransactionAssembler(file.header().majorVersion(),
                    tx -> printTransaction(buffered, tx, rowStats));
            LwnPass.Sink sink = lwn -> {
                for (RedoRecord record : lwn.records()) {
                    assembler.add(record);
                }
            };
            return LwnPass.run(file, name, "txns             ", sink, s -> {
                printStats(s, assembler.stats());
                row(s, "rows_pieces_key_flag", rowStats.piecesKeyFlag);
                row(s, "rows_pieces_unparsed", rowStats.piecesUnparsed);
                row(s, "rows_pieces_without_supp_log", rowStats.piecesWithoutSuppLog);
                row(s, "rows_pieces_group_mismatch", rowStats.piecesGroupMismatch);
                row(s, "rows_incomplete", rowStats.rowsIncomplete);
            }, buffered, err);
        } finally {
            buffered.flush();
        }
    }

    private static int index(RowChange.Kind kind) {
        return kind == RowChange.Kind.INSERT ? INSERT : kind == RowChange.Kind.DELETE ? DELETE : UPDATE;
    }

    private static void printTransaction(PrintStream out, Transaction tx, RowStats rowStats) {
        out.println("T " + tx.xid() + " " + (tx.rolledBack() ? "R" : "C") + " " + Scn.toString(tx.beginScn()) + " "
                + Scn.toString(tx.commitScn()) + " " + tx.opCount());
        if (tx.rolledBack()) {
            return;
        }
        Map<Long, long[]> rows = new TreeMap<>();
        try {
            RowGrouper.group(tx, obj -> true, rowStats, new RowGrouper.Handler() {
                @Override
                public void row(RowChange.Kind kind, List<RowGrouper.Piece> pieces) {
                    rows.computeIfAbsent(pieces.get(0).op().obj(), k -> new long[3])[index(kind)]++;
                }

                @Override
                public void multi(TxOp op, RowChange.Kind kind) {
                    rows.computeIfAbsent(op.obj(), k -> new long[3])[index(kind)] += TxVectors.rowCount(op.redo());
                }
            });
        } catch (RedoFormatException e) {
            // 묶는 쪽은 해석하지 못한 조각을 세고 넘기므로 여기까지 오지 않는다.
            throw new IllegalStateException(e);
        }
        rows.forEach((obj, n) -> {
            if (n[INSERT] != 0 || n[UPDATE] != 0 || n[DELETE] != 0) {
                out.println("D " + tx.xid() + " " + obj + " " + n[INSERT] + " " + n[UPDATE] + " " + n[DELETE]);
            }
        });
    }

    static void printStats(PrintStream out, AssemblerStats s) {
        row(out, "tx_begun", s.begun);
        row(out, "tx_begin_skipped", s.beginSkipped);
        row(out, "tx_committed", s.committed);
        row(out, "tx_rolled_back", s.rolledBack);
        row(out, "tx_end_without_transaction", s.endWithoutTransaction);
        row(out, "tx_ops_added", s.opsAdded);
        row(out, "tx_ops_filtered", s.opsFiltered);
        row(out, "tx_rollback_filtered", s.rollbackFiltered);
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
        row(out, "tx_ddl_statements", s.ddlStatements);
        row(out, "tx_ddl_incomplete", s.ddlIncomplete);
        row(out, "tx_ddl_without_transaction", s.ddlWithoutTransaction);
        row(out, "tx_open", s.open);
    }

    private static void row(PrintStream out, String key, long value) {
        out.println(String.format("%-16s %s", key, value));
    }
}
