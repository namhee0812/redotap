package io.redotap.dict;

/** SYS.TAB$ 의 한 행. dataObj 는 세그먼트가 없으면 0 이다. */
public record SysTab(String rowId, long obj, long dataObj, long ts, int cluCols, long flags, long property) {

    private static final long PROPERTY_BINARY = 1L << 0;
    private static final long PROPERTY_PARTITIONED = 1L << 5;
    private static final long PROPERTY_IOT_INDEX_ONLY = 1L << 6;
    private static final long PROPERTY_IOT_ROW_OVERFLOW = 1L << 7;
    private static final long PROPERTY_CLUSTERED = 1L << 10;
    private static final long PROPERTY_NESTED = 1L << 13;
    private static final long FLAG_IOT_MAPPING = 1L << 29;

    public boolean isBinary() {
        return (property & PROPERTY_BINARY) != 0;
    }

    public boolean isPartitioned() {
        return (property & PROPERTY_PARTITIONED) != 0;
    }

    public boolean isIot() {
        return (property & (PROPERTY_IOT_INDEX_ONLY | PROPERTY_IOT_ROW_OVERFLOW)) != 0 || (flags & FLAG_IOT_MAPPING) != 0;
    }

    public boolean isClustered() {
        return (property & PROPERTY_CLUSTERED) != 0;
    }

    public boolean isNested() {
        return (property & PROPERTY_NESTED) != 0;
    }
}
