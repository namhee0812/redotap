package io.redotap.dict;

/** SYS.TABCOMPART$ 의 한 행. 서브파티션을 가진 파티션이고 bo 는 테이블의 obj. */
public record SysTabComPart(String rowId, long obj, long dataObj, long bo) {
}
