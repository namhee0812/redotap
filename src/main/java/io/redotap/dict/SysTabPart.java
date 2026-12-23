package io.redotap.dict;

/** SYS.TABPART$ 의 한 행. bo 는 파티션이 속한 테이블의 obj. */
public record SysTabPart(String rowId, long obj, long dataObj, long bo) {
}
