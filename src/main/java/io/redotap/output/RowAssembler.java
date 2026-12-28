package io.redotap.output;

import io.redotap.common.RedoFormatException;
import io.redotap.dict.TableDef;
import io.redotap.dict.TableMap;
import io.redotap.parser.ChangeVector;
import io.redotap.parser.Kdo;
import io.redotap.parser.OpCodes;
import io.redotap.parser.RowPiece;
import io.redotap.output.RowGrouper.Piece;
import io.redotap.parser.SuppLog;
import io.redotap.txn.Transaction;
import io.redotap.txn.TxOp;
import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.Predicate;

/**
 * 트랜잭션의 연산을 행 단위 변경으로 바꾼다. 묶인 조각들의 값을 컬럼 자리에 놓아 전 값과 후 값을 만든다.
 * 대상 테이블이 아닌 연산은 버린다.
 */
public final class RowAssembler {

    private static final int BEFORE = 0;
    private static final int BEFORE_SUPP = 1;
    private static final int AFTER = 2;
    private static final int AFTER_SUPP = 3;
    private static final int ROW_LOCK = 0x0B04;
    private static final byte[] NULL_VALUE = new byte[0];

    private static final int IMAGE_HEADER = 3;
    private static final int IMAGE_ROW_DEPENDENCIES = 8;
    private static final int IMAGE_NULL = 0xFF;
    private static final int IMAGE_LONG = 0xFE;

    private TableMap tables;
    private RowStats stats = new RowStats();

    public RowAssembler(TableMap tables) {
        this.tables = tables;
    }

    /** 사전이 바뀐 뒤 새 표로 바꾼다. 그 뒤에 조립하는 트랜잭션부터 적용된다. */
    public void tables(TableMap tables) {
        this.tables = tables;
    }

    /** obj 가 지금의 표에 든 테이블(또는 그 파티션)인지. */
    public boolean wants(long obj) {
        return tables.find(obj) != null;
    }

    public RowStats stats() {
        return stats;
    }

    /** 컬럼 번호가 사전의 범위를 벗어났다. 그 행을 버리는 데만 쓴다. */
    private static final class ColumnOutOfRange extends Exception {
        private static final long serialVersionUID = 1L;
    }

    /** 조각 경계에서 잘린 값의 부분들. */
    private static final class Value {
        byte[] whole;
        byte[] head;
        List<byte[]> middle;
        byte[] tail;

        byte[] merged() {
            if (head == null && middle == null && tail == null) {
                return whole;
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            if (head != null) {
                out.writeBytes(head);
            }
            if (middle != null) {
                middle.forEach(out::writeBytes);
            }
            if (tail != null) {
                out.writeBytes(tail);
            }
            return out.toByteArray();
        }
    }

    /** 커밋된 트랜잭션의 행 변경을 연산 순서대로 돌려준다. */
    public List<RowChange> assemble(Transaction tx) throws RedoFormatException {
        List<RowChange> out = new ArrayList<>();
        assemble(tx, out::add);
        return out;
    }

    /** 행 변경의 수만 센다. 통계는 건드리지 않는다. */
    public long count(Transaction tx, Predicate<RowChange> wanted) throws RedoFormatException {
        RowStats kept = stats;
        stats = new RowStats();
        long[] count = {0};
        try {
            assemble(tx, row -> count[0] += wanted.test(row) ? 1 : 0);
        } finally {
            stats = kept;
        }
        return count[0];
    }

    /** 행 변경을 연산 순서대로 하나씩 넘긴다. 목록을 만들지 않는다. */
    public void assemble(Transaction tx, Consumer<RowChange> out) throws RedoFormatException {
        RowGrouper.group(tx, obj -> tables.find(obj) != null, stats, new RowGrouper.Handler() {
            @Override
            public void row(RowChange.Kind kind, List<Piece> pieces) {
                emit(pieces, kind, tables.find(pieces.get(0).op().obj()), out);
            }

            @Override
            public void multi(TxOp op, RowChange.Kind kind) throws RedoFormatException {
                boolean insert = kind == RowChange.Kind.INSERT;
                multiRows(op, tables.find(op.obj()), insert ? op.redo() : op.undo(), insert ? 2 : 4, kind, out);
            }
        });
    }

    private void emit(List<Piece> pieces, RowChange.Kind kind, TableDef table, Consumer<RowChange> out) {
        for (Piece p : pieces) {
            if (p.undo().unsupported() != null || (p.redo() != null && p.redo().unsupported() != null)) {
                stats.rowsUnsupported++;
                return;
            }
        }
        int width = table.columns().isEmpty() ? 0 : table.columns().get(table.columns().size() - 1).segCol();
        Value[][] values = new Value[4][width];
        try {
            collect(pieces, values);
        } catch (ColumnOutOfRange e) {
            stats.rowsColumnOutOfRange++;
            return;
        }
        byte[][] before = new byte[width][];
        byte[][] after = new byte[width][];
        for (int c = 0; c < width; c++) {
            before[c] = resolve(values[BEFORE][c], values[BEFORE_SUPP][c]);
            after[c] = resolve(values[AFTER][c], values[AFTER_SUPP][c]);
            switch (kind) {
                case INSERT -> {
                    before[c] = null;
                    after[c] = after[c] == null ? NULL_VALUE : after[c];
                }
                case DELETE -> {
                    after[c] = null;
                    before[c] = before[c] == null ? NULL_VALUE : before[c];
                }
                default -> {
                    if (before[c] != null && after[c] == null) {
                        after[c] = NULL_VALUE;
                    } else if (after[c] != null && before[c] == null) {
                        before[c] = NULL_VALUE;
                    }
                }
            }
        }
        Piece at = pieces.get(0);
        long bdba = at.undo().supp() != null ? at.undo().supp().bdba() : 0;
        int slot = at.undo().supp() != null ? at.undo().supp().slot() : 0;
        if (kind == RowChange.Kind.INSERT || (bdba == 0 && slot == 0)) {
            for (Piece p : pieces) {
                if (p.redo() != null && (kind != RowChange.Kind.INSERT || (p.redo().kdo().fb() & Kdo.FB_F) != 0)) {
                    at = p;
                    bdba = p.redo().kdo().bdba();
                    slot = p.redo().kdo().slot();
                    break;
                }
            }
        }
        switch (kind) {
            case INSERT -> stats.rowsInsert++;
            case DELETE -> stats.rowsDelete++;
            default -> stats.rowsUpdate++;
        }
        out.accept(new RowChange(kind, table, at.op().obj(), at.op().dataObj(), bdba, slot, before, after));
    }

    /** 값이 없거나 NULL 이면 보충 로그의 값으로 채운다. */
    private static byte[] resolve(Value own, Value supp) {
        byte[] a = own == null ? null : own.merged();
        byte[] b = supp == null ? null : supp.merged();
        if (a == null) {
            return b;
        }
        return a.length == 0 && b != null ? b : a;
    }

    private void collect(List<Piece> pieces, Value[][] values) throws ColumnOutOfRange {
        boolean suppContinues = false;
        for (Piece p : pieces) {
            SuppLog supp = p.undo().supp();
            put(values[BEFORE], p.undo(), supp, supp == null ? 0 : supp.before());
            if (supp != null) {
                int code = p.op().redoOpCode();
                boolean toAfter = code == OpCodes.ROW_INSERT || code == ROW_LOCK || code == OpCodes.ROW_UPDATE
                        || code == OpCodes.ROW_SUPPLEMENTAL;
                boolean toBefore = code == OpCodes.ROW_DELETE || code == OpCodes.ROW_UPDATE
                        || code == OpCodes.ROW_OVERWRITE || code == OpCodes.ROW_SUPPLEMENTAL;
                int count = supp.columns().length;
                for (int i = 0; i < count; i++) {
                    int fb = 0;
                    if (i == 0 && (supp.fb() & Kdo.FB_P) != 0 && suppContinues) {
                        fb |= Kdo.FB_P;
                        suppContinues = false;
                    }
                    if (i == count - 1 && (supp.fb() & Kdo.FB_N) != 0) {
                        fb |= Kdo.FB_N;
                        suppContinues = true;
                    }
                    if (toAfter) {
                        set(values[AFTER_SUPP], supp.columns()[i] - 1, supp.values()[i], fb);
                    }
                    if (toBefore) {
                        set(values[BEFORE_SUPP], supp.columns()[i] - 1, supp.values()[i], fb);
                    }
                }
            }
            if (p.redo() != null) {
                put(values[AFTER], p.redo(), supp, supp == null ? 0 : supp.after());
            }
        }
    }

    /** 조각의 값을 행 전체의 컬럼 자리에 놓는다. first 는 이 조각의 첫 컬럼이 행에서 몇 번째인지(1부터, 모르면 0). */
    private static void put(Value[] target, RowPiece piece, SuppLog supp, int first) throws ColumnOutOfRange {
        int shift = first > 0 ? first - 1 : 0;
        int[] columns = piece.columns();
        if (columns != null && supp != null) {
            shift -= columns[0];
        }
        int count = piece.values().length;
        for (int i = 0; i < count; i++) {
            int fb = 0;
            if (i == 0 && (piece.kdo().fb() & Kdo.FB_P) != 0) {
                fb |= Kdo.FB_P;
            }
            if (i == count - 1 && (piece.kdo().fb() & Kdo.FB_N) != 0) {
                fb |= Kdo.FB_N;
            }
            set(target, (columns != null ? columns[i] : i) + shift, piece.values()[i], fb);
        }
    }

    private static void set(Value[] target, int column, byte[] data, int fb) throws ColumnOutOfRange {
        if (column < 0 || column >= target.length) {
            throw new ColumnOutOfRange();
        }
        Value v = target[column];
        if (v == null) {
            v = new Value();
            target[column] = v;
        }
        switch (fb & (Kdo.FB_P | Kdo.FB_N)) {
            case 0 -> v.whole = data;
            case Kdo.FB_N -> v.head = data;
            case Kdo.FB_P -> v.tail = data;
            default -> {
                if (v.middle == null) {
                    v.middle = new ArrayList<>();
                }
                v.middle.add(data);
            }
        }
    }

    /** 다건 연산의 행 이미지들을 푼다. 머리는 kdoField, 행별 길이는 그다음 필드, 이미지는 그다음 필드에 있다. */
    private void multiRows(TxOp op, TableDef table, ChangeVector v, int kdoField, RowChange.Kind kind,
            Consumer<RowChange> out) throws RedoFormatException {
        Kdo kdo = Kdo.parse(v, kdoField);
        int sizes = kdoField + 1;
        int data = kdoField + 2;
        if (v.fieldCount() < data || v.fieldLength(sizes) < kdo.rowCount() * 2) {
            throw new RedoFormatException("multi-row vector " + OpCodes.toString(v.opCode()) + " lacks row fields at block "
                    + v.record().block());
        }
        int width = table.columns().isEmpty() ? 0 : table.columns().get(table.columns().size() - 1).segCol();
        int start = 0;
        for (int r = 0; r < kdo.rowCount(); r++) {
            int size = v.u16(sizes, r * 2);
            if (start + IMAGE_HEADER > v.fieldLength(data)) {
                throw new RedoFormatException("multi-row image " + r + " starts past field end at block "
                        + v.record().block());
            }
            int fb = v.u8(data, start);
            int cc = v.u8(data, start + 2);
            int pos = start + IMAGE_HEADER + (kdo.rowDependencies() ? IMAGE_ROW_DEPENDENCIES : 0);
            start += size;
            if ((fb & (Kdo.FB_F | Kdo.FB_L)) != (Kdo.FB_F | Kdo.FB_L) || (fb & Kdo.FB_K) != 0) {
                stats.rowsMultiPartial++;
                continue;
            }
            if (cc > width) {
                stats.rowsColumnOutOfRange++;
                continue;
            }
            byte[][] row = new byte[width][];
            for (int c = 0; c < width; c++) {
                if (c >= cc) {
                    row[c] = NULL_VALUE;
                    continue;
                }
                int length = v.bytes(data, pos, 1)[0] & 0xFF;
                pos++;
                if (length == IMAGE_NULL) {
                    length = 0;
                } else if (length == IMAGE_LONG) {
                    v.bytes(data, pos, 2);
                    length = v.u16(data, pos);
                    pos += 2;
                }
                row[c] = v.bytes(data, pos, length);
                pos += length;
            }
            int slot = kdo.slotOf(v, kdoField, r);
            if (kind == RowChange.Kind.INSERT) {
                stats.rowsInsert++;
                out.accept(new RowChange(kind, table, op.obj(), op.dataObj(), kdo.bdba(), slot, new byte[width][], row));
            } else {
                stats.rowsDelete++;
                out.accept(new RowChange(kind, table, op.obj(), op.dataObj(), kdo.bdba(), slot, row, new byte[width][]));
            }
        }
    }
}
