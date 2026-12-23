package io.redotap.parser;

import io.redotap.testutil.RedoFileBuilder;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/** 파일 없이 레코드를 만드는 테스트용 도구. */
public final class TestRecords {

    private TestRecords() {
    }

    /** 유효한 레코드 하나. vectors 는 이어 붙인 변경 벡터다. */
    public static RedoRecord record(long scn, byte[] vectors) {
        byte[] bytes = RedoFileBuilder.record(0x01, scn, 1, vectors);
        return new RedoRecord(scn, 1, 2, 16, ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN));
    }
}
