package io.redotap.output;

import io.redotap.common.RedoFormatException;
import io.redotap.parser.Kdo;
import io.redotap.parser.OpCodes;
import io.redotap.parser.RowPiece;
import io.redotap.parser.SuppLog;
import io.redotap.txn.Transaction;
import io.redotap.txn.TxOp;
import java.util.ArrayList;
import java.util.List;
import java.util.function.LongPredicate;

/**
 * 트랜잭션의 연산을 행 단위로 묶는다. 한 행이 여러 조각으로 기록되면 보충 로그의 행 위치로 묶고,
 * 보충 로그에 마지막 조각 표시가 오면 행 하나로 넘긴다.
 */
public final class RowGrouper {

    /** 조각 하나. redo 는 머리 필드가 없는 벡터면 NULL. */
    public record Piece(TxOp op, RowPiece undo, RowPiece redo) {
    }

    public interface Handler {
        /** 조각들이 모여 행 하나가 됐다. pieces 는 앞 조각부터다. */
        void row(RowChange.Kind kind, List<Piece> pieces) throws RedoFormatException;

        /** 다건 연산 하나. 행 이미지가 여러 개 들어 있다. */
        void multi(TxOp op, RowChange.Kind kind) throws RedoFormatException;
    }

    private RowGrouper() {
    }

    /** wanted 가 거절한 객체의 연산은 버린다. */
    public static void group(Transaction tx, LongPredicate wanted, RowStats stats, Handler handler)
            throws RedoFormatException {
        List<Piece> pending = new ArrayList<>();
        RowChange.Kind kind = null;
        for (TxOp op : tx.eachOp()) {
            int code = op.redoOpCode();
            if (op.undo() == null || op.redo() == null || !isRowOp(code)) {
                continue;
            }
            if (!wanted.test(op.obj())) {
                stats.opsFiltered++;
                continue;
            }
            if (code == OpCodes.ROW_MULTI_INSERT) {
                handler.multi(op, RowChange.Kind.INSERT);
                continue;
            }
            if (code == OpCodes.ROW_MULTI_DELETE) {
                handler.multi(op, RowChange.Kind.DELETE);
                continue;
            }
            RowPiece undo;
            RowPiece redo;
            try {
                undo = RowPiece.ofUndo(op.undo());
                redo = RowPiece.ofRedo(op.redo());
            } catch (RedoFormatException e) {
                stats.piecesUnparsed++;
                continue;
            }
            SuppLog supp = undo.supp();
            if ((undo.kdo().fb() & Kdo.FB_K) != 0 || (redo != null && (redo.kdo().fb() & Kdo.FB_K) != 0)
                    || (supp != null && (supp.fb() & Kdo.FB_K) != 0)) {
                stats.piecesKeyFlag++;
                continue;
            }
            kind = nextKind(kind, code);
            Piece piece = new Piece(op, undo, redo);
            if (supp == null) {
                // 묶을 기준이 없다. 이 조각만으로 행 하나를 만든다.
                stats.piecesWithoutSuppLog++;
                if (!pending.isEmpty()) {
                    stats.piecesGroupMismatch++;
                    pending.clear();
                }
                handler.row(nextKind(null, code), List.of(piece));
                kind = null;
                continue;
            }
            if (pending.isEmpty()) {
                if (supp.bdba() == 0 && code == OpCodes.ROW_SUPPLEMENTAL && (supp.fb() & Kdo.FB_L) == 0) {
                    continue;
                }
                pending.add(piece);
            } else {
                SuppLog last = pending.get(pending.size() - 1).undo().supp();
                if (last.bdba() != supp.bdba() || last.slot() != supp.slot() || pending.get(0).op().obj() != op.obj()) {
                    stats.piecesGroupMismatch++;
                    pending.clear();
                    kind = nextKind(null, code);
                    pending.add(piece);
                } else if (kind == RowChange.Kind.INSERT) {
                    // INSERT 는 뒤 조각이 먼저 기록된다.
                    pending.add(0, piece);
                } else if (code == OpCodes.ROW_OVERWRITE
                        && pending.get(pending.size() - 1).op().redoOpCode() == OpCodes.ROW_INSERT) {
                    pending.add(pending.size() - 1, piece);
                } else {
                    pending.add(piece);
                }
            }
            if ((supp.fb() & Kdo.FB_L) != 0) {
                handler.row(kind, List.copyOf(pending));
                pending.clear();
                kind = null;
            }
        }
        if (!pending.isEmpty()) {
            stats.rowsIncomplete++;
        }
    }

    private static boolean isRowOp(int code) {
        return switch (code) {
            case OpCodes.ROW_INSERT, OpCodes.ROW_DELETE, OpCodes.ROW_UPDATE, OpCodes.ROW_OVERWRITE, OpCodes.ROW_FORWARD,
                    OpCodes.ROW_SUPPLEMENTAL, OpCodes.ROW_COMPRESSED, OpCodes.ROW_MULTI_INSERT,
                    OpCodes.ROW_MULTI_DELETE -> true;
            default -> false;
        };
    }

    /** 조각의 연산이 섞이면 UPDATE 다. */
    private static RowChange.Kind nextKind(RowChange.Kind kind, int code) {
        RowChange.Kind own = code == OpCodes.ROW_INSERT ? RowChange.Kind.INSERT
                : code == OpCodes.ROW_DELETE ? RowChange.Kind.DELETE : RowChange.Kind.UPDATE;
        if (kind == null) {
            return own;
        }
        if (kind == RowChange.Kind.UPDATE) {
            return kind;
        }
        if (code == OpCodes.ROW_INSERT || code == OpCodes.ROW_DELETE || code == OpCodes.ROW_UPDATE
                || code == OpCodes.ROW_OVERWRITE || code == OpCodes.ROW_FORWARD) {
            return own == kind ? kind : RowChange.Kind.UPDATE;
        }
        return kind;
    }
}
