package io.redotap.dict;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;
import java.util.function.Predicate;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

class SysRowsTest {

    /** 64개 비트를 하나씩 켜서 check 가 참인 비트가 expected 와 같은지 본다. */
    private static void assertBits(List<Integer> expected, Predicate<Long> check) {
        List<Integer> actual = IntStream.range(0, 64).filter(i -> check.test(1L << i)).boxed().toList();
        assertEquals(expected, actual);
    }

    private static SysObj obj(long flags) {
        return new SysObj("o", 1, 2, 3, "T", SysObj.TYPE_TABLE, flags);
    }

    private static SysTab tab(long flags, long property) {
        return new SysTab("t", 2, 3, 4, 0, flags, property);
    }

    private static SysCol col(long property) {
        return new SysCol("c", 2, 1, 1, 1, "A", 1, 10, SysCol.NO_VALUE, SysCol.NO_VALUE, 1, 873, true, property);
    }

    @Test
    void objFlags() {
        assertBits(List.of(1, 4, 5), b -> obj(b).isTemporary());
        assertBits(List.of(7), b -> obj(b).isDropped());
    }

    @Test
    void objType() {
        assertEquals(true, obj(0).isTable());
        assertEquals(false, new SysObj("o", 1, 2, 3, "T", SysObj.TYPE_TABLE_PARTITION, 0).isTable());
        assertEquals(false, new SysObj("o", 1, 2, 3, "T", SysObj.TYPE_TABLE_SUBPARTITION, 0).isTable());
    }

    @Test
    void tabBits() {
        assertBits(List.of(0), b -> tab(0, b).isBinary());
        assertBits(List.of(5), b -> tab(0, b).isPartitioned());
        assertBits(List.of(6, 7), b -> tab(0, b).isIot());
        assertBits(List.of(29), b -> tab(b, 0).isIot());
        assertBits(List.of(10), b -> tab(0, b).isClustered());
        assertBits(List.of(13), b -> tab(0, b).isNested());
    }

    @Test
    void colProperties() {
        assertBits(List.of(5), b -> col(b).isHidden());
        assertBits(List.of(7), b -> col(b).isStoredAsLob());
        assertBits(List.of(8), b -> col(b).isSystemGenerated());
        assertBits(List.of(15), b -> col(b).isUnused());
        assertBits(List.of(23), b -> col(b).isLengthInChars());
        assertBits(List.of(30), b -> col(b).isAdded());
        assertBits(List.of(39), b -> col(b).isGuard());
    }
}
