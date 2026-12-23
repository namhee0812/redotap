package io.redotap.parser;

import static io.redotap.testutil.RedoFileBuilder.vector;

import io.redotap.common.RedoFormatException;

/** 필드만 지정해 변경 벡터 하나를 만드는 테스트용 도구. */
final class TestVectors {

    private TestVectors() {
    }

    static ChangeVector of(int layer, int code, byte[]... fields) throws RedoFormatException {
        byte[] bytes = vector(32, layer, code, 1, 4, 5, 3, 0, fields);
        return ChangeVector.parseAll(TestRecords.record(1, bytes), 19).get(0);
    }
}
