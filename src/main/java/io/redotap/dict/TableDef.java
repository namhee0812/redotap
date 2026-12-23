package io.redotap.dict;

import java.util.List;

/**
 * 추출 대상 테이블 하나. columns 는 행에 저장되는 컬럼만, 저장 순서(segCol)대로 있다.
 * segments 는 이 테이블의 행이 들어가는 객체 전부다. 파티션이 없으면 테이블 자신 하나다.
 */
public record TableDef(String owner, String name, long obj, long dataObj, boolean clustered, int cluCols,
        List<SysCol> columns, List<Segment> segments) {

    /** 행이 들어가는 객체 하나. 파티션 테이블 자신처럼 세그먼트가 없으면 dataObj 는 0 이다. */
    public record Segment(long obj, long dataObj) {
    }

    public TableDef {
        columns = List.copyOf(columns);
        segments = List.copyOf(segments);
    }

    public String fullName() {
        return owner + "." + name;
    }
}
