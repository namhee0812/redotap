package io.redotap.parser;

import io.redotap.common.RedoFormatException;

/**
 * 행 연산의 머리 필드. 행 벡터에서는 2번째, undo 벡터에서는 4번째 필드다.
 * 연산 종류에 없는 값은 0 이고, nullsAt 과 slotsAt 은 없으면 -1 이다.
 */
public record Kdo(long bdba, int op, boolean rowDependencies, int flags, int fb, int cc, int slot, int sizeDelta,
        int nullsAt, int rowCount, int slotsAt) {

    public static final int OP_INSERT_PIECE = 2;
    public static final int OP_DELETE_PIECE = 3;
    public static final int OP_LOCK = 4;
    public static final int OP_UPDATE_PIECE = 5;
    public static final int OP_OVERWRITE_PIECE = 6;
    public static final int OP_FORWARD = 8;
    public static final int OP_MULTI_INSERT = 11;
    public static final int OP_MULTI_DELETE = 12;

    /** 클러스터 키. */
    public static final int FB_K = 0x80;
    /** 행의 머리 조각. */
    public static final int FB_H = 0x20;
    /** 행 데이터의 첫 조각. */
    public static final int FB_F = 0x08;
    /** 행 데이터의 마지막 조각. */
    public static final int FB_L = 0x04;
    /** 첫 컬럼이 앞 조각에서 이어진다. */
    public static final int FB_P = 0x02;
    /** 마지막 컬럼이 다음 조각으로 이어진다. */
    public static final int FB_N = 0x01;

    /** 값이 한 필드에 뭉쳐 있는 UPDATE 형식. */
    public static final int FLAG_COLUMN_VECTOR = 0x80;

    private static final int OP_MASK = 0x1F;
    private static final int OP_ROW_DEPENDENCIES = 0x40;

    public static Kdo parse(ChangeVector v, int field) throws RedoFormatException {
        int len = need(v, field, 16);
        long bdba = v.u32(field, 0);
        int rawOp = v.u8(field, 10);
        int op = rawOp & OP_MASK;
        boolean rowDeps = (rawOp & OP_ROW_DEPENDENCIES) != 0;
        int flags = v.u8(field, 11);
        switch (op) {
            case OP_INSERT_PIECE, OP_OVERWRITE_PIECE -> {
                need(v, field, 48);
                int cc = v.u8(field, 18);
                need(v, field, 45 + (cc + 7) / 8);
                return new Kdo(bdba, op, rowDeps, flags, v.u8(field, 16), cc, v.u16(field, 42), v.u16(field, 40), 45, 0, -1);
            }
            case OP_UPDATE_PIECE -> {
                need(v, field, 28);
                int cc = v.u8(field, 23);
                need(v, field, 26 + (cc + 7) / 8);
                return new Kdo(bdba, op, rowDeps, flags, v.u8(field, 16), cc, v.u16(field, 20), 0, 26, 0, -1);
            }
            case OP_DELETE_PIECE, OP_LOCK -> {
                need(v, field, 20);
                return new Kdo(bdba, op, rowDeps, flags, 0, 0, v.u16(field, 16), 0, -1, 0, -1);
            }
            case OP_FORWARD -> {
                need(v, field, 32);
                return new Kdo(bdba, op, rowDeps, flags, 0, 0, v.u16(field, 24), 0, -1, 0, -1);
            }
            case OP_MULTI_INSERT, OP_MULTI_DELETE -> {
                need(v, field, 24);
                int rows = v.u8(field, 18);
                need(v, field, 20 + rows * 2);
                return new Kdo(bdba, op, rowDeps, flags, 0, 0, 0, 0, -1, rows, 20);
            }
            default -> {
                return new Kdo(bdba, op, rowDeps, flags, 0, 0, 0, 0, -1, 0, -1);
            }
        }
    }

    private static int need(ChangeVector v, int field, int length) throws RedoFormatException {
        if (v.fieldCount() < field || v.fieldLength(field) < length) {
            throw new RedoFormatException("row operation header of vector " + OpCodes.toString(v.opCode()) + " in field "
                    + field + " is shorter than " + length + " at block " + v.record().block());
        }
        return v.fieldLength(field);
    }

    /** 이 조각의 i 번째 컬럼이 NULL 인지. i 는 0 부터다. */
    public boolean isNull(ChangeVector v, int field, int i) {
        return nullsAt >= 0 && (v.u8(field, nullsAt + i / 8) & (1 << (i % 8))) != 0;
    }

    /** 다건 연산의 r 번째 행 번호. r 은 0 부터다. */
    public int slotOf(ChangeVector v, int field, int r) {
        return v.u16(field, slotsAt + r * 2);
    }
}
