package io.redotap.output;

import io.redotap.dict.TableDef;

/**
 * 행 하나의 변경. before 와 after 는 저장 순서(segCol - 1)로 놓인 컬럼 값이다.
 * 원소가 NULL 이면 redo 에 그 컬럼이 없었다는 뜻이고, 길이 0 이면 값이 NULL 이다.
 * INSERT 는 before 가, DELETE 는 after 가 전부 NULL 이다.
 */
public record RowChange(Kind kind, TableDef table, long obj, long dataObj, long bdba, int slot, byte[][] before,
        byte[][] after) {

    public enum Kind {
        INSERT, UPDATE, DELETE
    }
}
