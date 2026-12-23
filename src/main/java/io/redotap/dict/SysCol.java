package io.redotap.dict;

/**
 * SYS.COL$ 의 한 행. col 은 사용자에게 보이는 순서, segCol 은 행 안에 저장된 순서, intCol 은 내부 번호다.
 * segCol 이 0 이면 행에 저장되지 않는 컬럼이다. precision 과 scale 은 없으면 -1.
 */
public record SysCol(String rowId, long obj, int col, int segCol, int intCol, String name, int type, int length,
        int precision, int scale, int charsetForm, int charsetId, boolean nullable, long property) {

    public static final int NO_VALUE = -1;

    private static final long PROPERTY_HIDDEN = 1L << 5;
    private static final long PROPERTY_STORED_AS_LOB = 1L << 7;
    private static final long PROPERTY_SYSTEM_GENERATED = 1L << 8;
    private static final long PROPERTY_UNUSED = 1L << 15;
    private static final long PROPERTY_LENGTH_IN_CHARS = 1L << 23;
    private static final long PROPERTY_ADDED = 1L << 30;
    private static final long PROPERTY_GUARD = 1L << 39;

    public boolean isHidden() {
        return (property & PROPERTY_HIDDEN) != 0;
    }

    public boolean isStoredAsLob() {
        return (property & PROPERTY_STORED_AS_LOB) != 0;
    }

    public boolean isSystemGenerated() {
        return (property & PROPERTY_SYSTEM_GENERATED) != 0;
    }

    /** SET UNUSED 로 버려진 컬럼. 행에는 값이 남아 있을 수 있다. */
    public boolean isUnused() {
        return (property & PROPERTY_UNUSED) != 0;
    }

    public boolean isLengthInChars() {
        return (property & PROPERTY_LENGTH_IN_CHARS) != 0;
    }

    /** 기본값과 함께 추가돼 기존 행에는 값이 저장되지 않은 컬럼. */
    public boolean isAdded() {
        return (property & PROPERTY_ADDED) != 0;
    }

    public boolean isGuard() {
        return (property & PROPERTY_GUARD) != 0;
    }
}
