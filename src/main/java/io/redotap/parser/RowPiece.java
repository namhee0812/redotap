package io.redotap.parser;

import io.redotap.common.RedoFormatException;

/**
 * 벡터 하나에 든 행 조각. values 의 i 번째가 이 조각의 i 번째 컬럼이고 NULL 컬럼은 길이 0 이다.
 * columns 는 UPDATE 처럼 컬럼 번호 목록(0부터)이 같이 올 때만 있고 없으면 NULL 이다.
 * supp 는 undo 벡터에서만 있을 수 있다. unsupported 가 NULL 이 아니면 값을 풀지 못한 형식이다.
 */
public record RowPiece(Kdo kdo, int[] columns, byte[][] values, SuppLog supp, String unsupported) {

    private static final int UNDO_KDO_FIELD = 4;
    private static final int REDO_KDO_FIELD = 2;
    private static final byte[] NULL_VALUE = new byte[0];

    /** undo 벡터(5.1)에 든 전 값 조각. */
    public static RowPiece ofUndo(ChangeVector undo) throws RedoFormatException {
        Kdo kdo = Kdo.parse(undo, UNDO_KDO_FIELD);
        int next = UNDO_KDO_FIELD + 1;
        int[] columns = null;
        byte[][] values = new byte[0][];
        String unsupported = null;
        switch (kdo.op()) {
            case Kdo.OP_UPDATE_PIECE -> {
                columns = columnList(undo, next, kdo.cc());
                next++;
                if ((kdo.flags() & Kdo.FLAG_COLUMN_VECTOR) != 0) {
                    unsupported = "column vector update";
                } else {
                    values = new byte[kdo.cc()][];
                    next = sparseValues(undo, UNDO_KDO_FIELD, kdo, next, values);
                }
            }
            case Kdo.OP_INSERT_PIECE, Kdo.OP_OVERWRITE_PIECE -> {
                if (compressed(undo, next, kdo, false)) {
                    unsupported = "compressed row";
                } else {
                    values = new byte[kdo.cc()][];
                    next = sparseValues(undo, UNDO_KDO_FIELD, kdo, next, values);
                }
            }
            case Kdo.OP_MULTI_INSERT, Kdo.OP_MULTI_DELETE -> {
                return new RowPiece(kdo, null, values, null, null);
            }
            default -> {
            }
        }
        if (unsupported != null) {
            return new RowPiece(kdo, columns, new byte[0][], null, unsupported);
        }
        if (kdo.rowDependencies()) {
            next = skipEmpty(undo, next) + 1;
        }
        SuppLog supp = SuppLog.parse(undo, next, kdo.bdba(), kdo.slot());
        return new RowPiece(kdo, columns, values, supp, null);
    }

    /** 행 벡터(11.x)에 든 후 값 조각. 머리 필드가 없는 벡터면 NULL. */
    public static RowPiece ofRedo(ChangeVector redo) throws RedoFormatException {
        if (redo.fieldCount() < REDO_KDO_FIELD) {
            return null;
        }
        Kdo kdo = Kdo.parse(redo, REDO_KDO_FIELD);
        int next = REDO_KDO_FIELD + 1;
        int[] columns = null;
        switch (kdo.op()) {
            case Kdo.OP_UPDATE_PIECE -> {
                columns = columnList(redo, next, kdo.cc());
                next++;
                if ((kdo.flags() & Kdo.FLAG_COLUMN_VECTOR) != 0) {
                    return new RowPiece(kdo, columns, new byte[0][], null, "column vector update");
                }
            }
            case Kdo.OP_INSERT_PIECE, Kdo.OP_OVERWRITE_PIECE -> {
                if (compressed(redo, next, kdo, true)) {
                    return new RowPiece(kdo, null, new byte[0][], null, "compressed row");
                }
            }
            default -> {
                return new RowPiece(kdo, null, new byte[0][], null, null);
            }
        }
        byte[][] values = new byte[kdo.cc()][];
        for (int i = 0; i < kdo.cc(); i++) {
            boolean isNull = kdo.isNull(redo, REDO_KDO_FIELD, i);
            if (next > redo.fieldCount()) {
                if (!isNull) {
                    throw new RedoFormatException("vector " + OpCodes.toString(redo.opCode()) + " has no field for column "
                            + i + " of " + kdo.cc() + " at block " + redo.record().block());
                }
                values[i] = NULL_VALUE;
                continue;
            }
            if (isNull && redo.fieldLength(next) > 0) {
                throw new RedoFormatException("vector " + OpCodes.toString(redo.opCode()) + " has data for NULL column "
                        + i + " at block " + redo.record().block());
            }
            values[i] = isNull ? NULL_VALUE : redo.bytes(next, 0, redo.fieldLength(next));
            next++;
        }
        return new RowPiece(kdo, columns, values, null, null);
    }

    /** 컬럼 번호 목록 필드. 비어 있으면 NULL. */
    private static int[] columnList(ChangeVector v, int field, int cc) throws RedoFormatException {
        if (field > v.fieldCount() || v.fieldLength(field) == 0 || cc == 0) {
            return null;
        }
        if (v.fieldLength(field) < cc * 2) {
            throw new RedoFormatException("column list in field " + field + " of vector " + OpCodes.toString(v.opCode())
                    + " is shorter than " + cc + " entries at block " + v.record().block());
        }
        int[] columns = new int[cc];
        for (int i = 0; i < cc; i++) {
            columns[i] = v.u16(field, i * 2);
        }
        return columns;
    }

    /** NULL 이 아닌 컬럼만 필드를 차지하는 배치를 읽는다. 다음에 읽을 필드 번호를 돌려준다. */
    private static int sparseValues(ChangeVector v, int kdoField, Kdo kdo, int from, byte[][] values)
            throws RedoFormatException {
        int next = from;
        for (int i = 0; i < kdo.cc(); i++) {
            if (kdo.isNull(v, kdoField, i)) {
                values[i] = NULL_VALUE;
                continue;
            }
            next = skipEmpty(v, next);
            if (next > v.fieldCount()) {
                throw new RedoFormatException("undo vector has no field for column " + i + " of " + kdo.cc()
                        + " at block " + v.record().block());
            }
            values[i] = v.bytes(next, 0, v.fieldLength(next));
            next++;
        }
        return next;
    }

    private static int skipEmpty(ChangeVector v, int from) {
        int f = from;
        while (f <= v.fieldCount() && v.fieldLength(f) == 0) {
            f++;
        }
        return f;
    }

    /** 첫 값 필드의 길이가 조각 전체 크기와 같으면 값이 압축 형식으로 한 필드에 들어 있다. */
    private static boolean compressed(ChangeVector v, int field, Kdo kdo, boolean allowNoColumns) {
        boolean ccFits = kdo.cc() > 1 || (allowNoColumns && kdo.cc() == 0);
        return ccFits && field <= v.fieldCount() && v.fieldLength(field) == kdo.sizeDelta();
    }
}
