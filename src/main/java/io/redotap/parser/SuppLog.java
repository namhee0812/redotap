package io.redotap.parser;

import io.redotap.common.RedoFormatException;

/**
 * undo 벡터 끝에 붙는 보충 로그. 한 행의 조각들을 묶는 기준인 행 위치(bdba, slot)와
 * 이 조각의 컬럼이 행 전체에서 몇 번째부터인지(before, after. 1부터)를 알려 준다.
 * values 는 보충 로그가 실어 준 컬럼 값이고 columns 는 그 컬럼의 번호(1부터)다.
 */
public record SuppLog(int fb, int before, int after, long bdba, int slot, int[] columns, byte[][] values) {

    private static final int HEADER_MIN = 20;
    private static final int HEADER_WITH_ROWID = 26;
    private static final int NO_LENGTH = 0xFFFF;

    /**
     * undo 의 from 번째 필드부터 보충 로그를 찾는다. 길이 0 인 필드는 건너뛴다. 없으면 NULL.
     * rowBdba, rowSlot 은 머리에 행 위치가 없을 때 쓰는 값이다.
     */
    public static SuppLog parse(ChangeVector undo, int from, long rowBdba, int rowSlot) throws RedoFormatException {
        int f = from;
        while (f <= undo.fieldCount() && undo.fieldLength(f) == 0) {
            f++;
        }
        if (f > undo.fieldCount()) {
            return null;
        }
        if (undo.fieldLength(f) < HEADER_MIN) {
            throw new RedoFormatException("supplemental log header in field " + f + " is " + undo.fieldLength(f)
                    + " bytes at block " + undo.record().block());
        }
        int fb = undo.u8(f, 1);
        int cc = undo.u16(f, 2);
        int before = undo.u16(f, 6);
        int after = undo.u16(f, 8);
        long bdba = rowBdba;
        int slot = rowSlot;
        if (undo.fieldLength(f) >= HEADER_WITH_ROWID) {
            bdba = undo.u32(f, 20);
            slot = undo.u16(f, 24);
        }
        int numsField = f + 1;
        int lensField = f + 2;
        if (cc == 0 || lensField > undo.fieldCount()) {
            return new SuppLog(fb, before, after, bdba, slot, new int[0], new byte[0][]);
        }
        if (undo.fieldLength(numsField) < cc * 2 || undo.fieldLength(lensField) < cc * 2
                || lensField + cc > undo.fieldCount()) {
            throw new RedoFormatException("supplemental log with " + cc + " columns does not fit in vector fields "
                    + numsField + ".." + undo.fieldCount() + " at block " + undo.record().block());
        }
        int[] columns = new int[cc];
        byte[][] values = new byte[cc][];
        for (int i = 0; i < cc; i++) {
            columns[i] = undo.u16(numsField, i * 2);
            int length = undo.u16(lensField, i * 2);
            values[i] = undo.bytes(lensField + 1 + i, 0, length == NO_LENGTH ? 0 : length);
        }
        return new SuppLog(fb, before, after, bdba, slot, columns, values);
    }
}
