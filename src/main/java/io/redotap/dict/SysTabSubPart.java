package io.redotap.dict;

/** SYS.TABSUBPART$ 의 한 행. pObj 는 서브파티션이 속한 파티션(TABCOMPART$)의 obj. */
public record SysTabSubPart(String rowId, long obj, long dataObj, long pObj) {
}
