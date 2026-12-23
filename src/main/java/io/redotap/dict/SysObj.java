package io.redotap.dict;

/** SYS.OBJ$ 의 한 행. dataObj 는 세그먼트가 없으면 0 이다. */
public record SysObj(String rowId, long owner, long obj, long dataObj, String name, int type, long flags) {

    public static final int TYPE_TABLE = 2;
    public static final int TYPE_TABLE_PARTITION = 19;
    public static final int TYPE_TABLE_SUBPARTITION = 34;

    private static final long FLAG_TEMPORARY = 1L << 1;
    private static final long FLAG_SECONDARY = 1L << 4;
    private static final long FLAG_IN_MEMORY_TEMP = 1L << 5;
    private static final long FLAG_DROPPED = 1L << 7;

    public boolean isTable() {
        return type == TYPE_TABLE;
    }

    public boolean isTemporary() {
        return (flags & (FLAG_TEMPORARY | FLAG_SECONDARY | FLAG_IN_MEMORY_TEMP)) != 0;
    }

    /** 휴지통으로 간 객체. */
    public boolean isDropped() {
        return (flags & FLAG_DROPPED) != 0;
    }
}
