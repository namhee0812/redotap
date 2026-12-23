package io.redotap.common;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import org.junit.jupiter.api.Test;

class ScnTest {

    private static ByteBuffer buffer(ByteOrder order, int low, int mid, int next) {
        return ByteBuffer.allocate(8).order(order).putInt(0, low).putShort(4, (short) mid).putShort(6, (short) next);
    }

    @Test
    void sixByteForm() {
        for (ByteOrder order : new ByteOrder[] {ByteOrder.LITTLE_ENDIAN, ByteOrder.BIG_ENDIAN}) {
            // 뒤 두 바이트는 SCN 이 아니다.
            assertEquals(0x7FFF_89AB_CDEFL, Scn.read(buffer(order, 0x89ABCDEF, 0x7FFF, 0x1234), 0));
        }
    }

    @Test
    void eightByteForm() {
        for (ByteOrder order : new ByteOrder[] {ByteOrder.LITTLE_ENDIAN, ByteOrder.BIG_ENDIAN}) {
            assertEquals(0x0001_0002_89AB_CDEFL, Scn.read(buffer(order, 0x89ABCDEF, 0x8001, 0x0002), 0));
        }
    }

    @Test
    void allOnesIsNone() {
        for (ByteOrder order : new ByteOrder[] {ByteOrder.LITTLE_ENDIAN, ByteOrder.BIG_ENDIAN}) {
            assertEquals(Scn.NONE, Scn.read(buffer(order, -1, 0xFFFF, 0), 0));
        }
    }
}
