package io.redotap.parser;

import io.redotap.common.RedoFormatException;
import io.redotap.common.Xid;

/** 트랜잭션 조립에 쓰는 변경 벡터의 필드 해석. 호출하는 쪽이 연산 코드에 맞는 메서드를 고른다. */
public final class TxVectors {

    /** undo 가 여러 블록에 걸칠 때 머리 조각. */
    public static final int UNDO_FLAG_MULTI_HEAD = 0x0001;
    /** 꼬리 조각. */
    public static final int UNDO_FLAG_MULTI_TAIL = 0x0002;
    /** 중간 조각. */
    public static final int UNDO_FLAG_MULTI_MID = 0x0100;
    /** 사용자 undo 를 적용했다는 표시. 롤백 벡터에서 본다. */
    public static final int UNDO_FLAG_USER_UNDO_DONE = 0x0010;

    /** undo 가 되돌리는 대상이 힙 테이블의 행 연산. */
    public static final int UNDO_FOR_ROW = 0x0B01;
    /** 인덱스 연산. */
    public static final int UNDO_FOR_INDEX = 0x0A16;
    /** undo 자신. */
    public static final int UNDO_FOR_UNDO = 0x0501;

    private static final int COMMIT_FLAG_ROLLBACK = 0x04;

    private TxVectors() {
    }

    /**
     * undo 벡터의 공통 머리.
     *
     * @param obj 객체 번호
     * @param dataObj 데이터 객체 번호
     * @param undoFor 이 undo 가 되돌리는 연산의 종류
     * @param slot 트랜잭션 테이블 슬롯
     * @param flags 조각과 롤백 표시
     */
    public record UndoHead(long obj, long dataObj, int undoFor, int slot, int flags) {

        static final UndoHead EMPTY = new UndoHead(0, 0, 0, 0, 0);

        public boolean multiBlock() {
            return (flags & (UNDO_FLAG_MULTI_HEAD | UNDO_FLAG_MULTI_TAIL | UNDO_FLAG_MULTI_MID)) != 0;
        }
    }

    /** 5.1 의 트랜잭션 ID. */
    public static Xid undoXid(ChangeVector v) throws RedoFormatException {
        need(v, 1, 20);
        return new Xid(v.u16(1, 8), v.u16(1, 10), v.u32(1, 12));
    }

    /** 5.1 의 undo 머리. 둘째 필드가 없으면 빈 값이다. */
    public static UndoHead undoHead(ChangeVector v) throws RedoFormatException {
        return v.fieldCount() < 2 ? UndoHead.EMPTY : head(v, 2);
    }

    /** 5.1 이 되돌리는 행 연산의 블록 주소. 알 수 없으면 0. */
    public static long undoBlockAddress(ChangeVector v, UndoHead head) {
        if (head.undoFor() != UNDO_FOR_ROW || head.multiBlock() || v.fieldCount() < 4 || v.fieldLength(4) < 16) {
            return 0;
        }
        return v.u32(4, 0);
    }

    /** 5.6, 5.11 의 undo 머리. 트랜잭션은 벡터의 undo 세그먼트 번호와 이 머리의 슬롯으로 찾는다. */
    public static UndoHead rollbackHead(ChangeVector v) throws RedoFormatException {
        return head(v, 1);
    }

    /** 5.2 의 트랜잭션 ID. */
    public static Xid beginXid(ChangeVector v) throws RedoFormatException {
        need(v, 1, 32);
        return new Xid(v.usn(), v.u16(1, 0), v.u32(1, 4));
    }

    /** 5.4 의 트랜잭션 ID. */
    public static Xid commitXid(ChangeVector v) throws RedoFormatException {
        need(v, 1, 20);
        return new Xid(v.usn(), v.u16(1, 0), v.u32(1, 4));
    }

    /** 5.4 가 롤백으로 끝난 트랜잭션인지. */
    public static boolean commitIsRollback(ChangeVector v) throws RedoFormatException {
        need(v, 1, 20);
        return (v.u8(1, 16) & COMMIT_FLAG_ROLLBACK) != 0;
    }

    /** 행 연산 벡터의 블록 주소. 알 수 없으면 0. */
    public static long rowBlockAddress(ChangeVector v) {
        return v.fieldCount() >= 2 && v.fieldLength(2) >= 16 ? v.u32(2, 0) : 0;
    }

    /** 행 연산 벡터가 다루는 행 수. 다건 연산이 아니면 1. */
    public static int rowCount(ChangeVector v) {
        int op = v.opCode();
        if ((op == OpCodes.ROW_MULTI_INSERT || op == OpCodes.ROW_MULTI_DELETE) && v.fieldCount() >= 2 && v.fieldLength(2) >= 20) {
            return v.u8(2, 18);
        }
        return 1;
    }

    /** 행 조각 플래그에서 행의 머리 조각이라는 표시. 꺼져 있으면 이주되거나 이어진 조각이다. */
    public static final int ROW_FLAG_HEAD = 0x20;

    /** 11.2 가 넣는 행 조각의 플래그. 알 수 없으면 -1. */
    public static int insertedRowFlags(ChangeVector row) {
        return row.fieldCount() >= 2 && row.fieldLength(2) >= 17 ? row.u8(2, 16) : -1;
    }

    /** 11.3 이 지우는 행 조각의 플래그. 지워지는 행은 undo 에 들어 있다. 알 수 없으면 -1. */
    public static int deletedRowFlags(ChangeVector undo) {
        return undo.fieldCount() >= 4 && undo.fieldLength(4) >= 17 ? undo.u8(4, 16) : -1;
    }

    private static UndoHead head(ChangeVector v, int field) throws RedoFormatException {
        need(v, field, 24);
        return new UndoHead(v.u32(field, 0), v.u32(field, 4), (v.u8(field, 16) << 8) | v.u8(field, 17), v.u8(field, 18), v.u16(field, 20));
    }

    private static void need(ChangeVector v, int field, int length) throws RedoFormatException {
        if (v.fieldCount() < field || v.fieldLength(field) < length) {
            RedoRecord r = v.record();
            throw new RedoFormatException("block " + r.block() + " offset " + r.blockOffset() + ": vector " + OpCodes.toString(v.opCode())
                    + " at " + v.offset() + " field " + field + " is shorter than " + length);
        }
    }
}
