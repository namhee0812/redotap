package io.redotap.txn;

import io.redotap.parser.ChangeVector;

/**
 * 트랜잭션 안의 연산 하나. undo 벡터와 그 짝인 벡터로 이뤄진다.
 *
 * @param undo undo 벡터
 * @param redo 짝인 벡터. undo 만 있는 연산이면 null
 * @param obj 객체 번호
 * @param dataObj 데이터 객체 번호
 */
public record TxOp(ChangeVector undo, ChangeVector redo, long obj, long dataObj) {

    /** 짝인 벡터의 연산 코드. 짝이 없으면 0. */
    public int redoOpCode() {
        return redo == null ? 0 : redo.opCode();
    }
}
