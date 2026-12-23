package io.redotap.parser;

import static io.redotap.testutil.RowRedo.kdoDelete;
import static io.redotap.testutil.RowRedo.kdoForward;
import static io.redotap.testutil.RowRedo.kdoInsert;
import static io.redotap.testutil.RowRedo.kdoMulti;
import static io.redotap.testutil.RowRedo.kdoUpdate;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.redotap.common.RedoFormatException;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

class KdoTest {

    private static final long BDBA = 0x01000010L;

    private static ChangeVector vectorWith(byte[] kdo) throws RedoFormatException {
        return TestVectors.of(11, 2, new byte[4], kdo);
    }

    private static Kdo parse(byte[] kdo) throws RedoFormatException {
        return Kdo.parse(vectorWith(kdo), 2);
    }

    @Test
    void insertAndOverwritePieceHeader() throws Exception {
        for (int op : new int[] {Kdo.OP_INSERT_PIECE, Kdo.OP_OVERWRITE_PIECE}) {
            Kdo k = parse(kdoInsert(op, BDBA, 0x2C, 3, 7));

            assertEquals(BDBA, k.bdba());
            assertEquals(op, k.op());
            assertEquals(0x2C, k.fb());
            assertEquals(3, k.cc());
            assertEquals(7, k.slot());
            assertEquals(999, k.sizeDelta());
            assertEquals(45, k.nullsAt());
            assertFalse(k.rowDependencies());
        }
    }

    @Test
    void updatePieceHeader() throws Exception {
        Kdo k = parse(kdoUpdate(BDBA, 0x2C, 2, 9));

        assertEquals(Kdo.OP_UPDATE_PIECE, k.op());
        assertEquals(0x2C, k.fb());
        assertEquals(2, k.cc());
        assertEquals(9, k.slot());
        assertEquals(26, k.nullsAt());
    }

    @Test
    void deleteAndLockHaveOnlySlot() throws Exception {
        for (int op : new int[] {Kdo.OP_DELETE_PIECE, Kdo.OP_LOCK}) {
            Kdo k = parse(kdoDelete(op, BDBA, 11));

            assertEquals(op, k.op());
            assertEquals(11, k.slot());
            assertEquals(0, k.fb());
            assertEquals(0, k.cc());
            assertEquals(-1, k.nullsAt());
        }
    }

    @Test
    void forwardHeader() throws Exception {
        Kdo k = parse(kdoForward(BDBA, 13));

        assertEquals(Kdo.OP_FORWARD, k.op());
        assertEquals(13, k.slot());
    }

    @Test
    void multiRowHeader() throws Exception {
        for (int op : new int[] {Kdo.OP_MULTI_INSERT, Kdo.OP_MULTI_DELETE}) {
            byte[] field = kdoMulti(op, BDBA, 5, 6, 300);
            ChangeVector v = vectorWith(field);
            Kdo k = Kdo.parse(v, 2);

            assertEquals(3, k.rowCount());
            assertEquals(5, k.slotOf(v, 2, 0));
            assertEquals(6, k.slotOf(v, 2, 1));
            assertEquals(300, k.slotOf(v, 2, 2));
        }
    }

    @Test
    void rowDependenciesBitIsNotPartOfOperation() throws Exception {
        byte[] field = kdoInsert(Kdo.OP_INSERT_PIECE, BDBA, 0x2C, 1, 0);
        field[10] |= 0x40;

        Kdo k = parse(field);

        assertEquals(Kdo.OP_INSERT_PIECE, k.op());
        assertTrue(k.rowDependencies());
    }

    @Test
    void nullBitmapBeyondEightColumns() throws Exception {
        ChangeVector v = vectorWith(kdoInsert(Kdo.OP_INSERT_PIECE, BDBA, 0x2C, 20, 0, 0, 7, 8, 19));
        Kdo k = Kdo.parse(v, 2);

        for (int i = 0; i < 20; i++) {
            assertEquals(i == 0 || i == 7 || i == 8 || i == 19, k.isNull(v, 2, i), "column " + i);
        }
    }

    private static void assertTooShort(byte[] field, int length) {
        assertThrows(RedoFormatException.class, () -> parse(Arrays.copyOf(field, length)));
    }

    @Test
    void shortFieldFails() {
        assertTooShort(kdoInsert(Kdo.OP_INSERT_PIECE, BDBA, 0x2C, 1, 0), 15);
        assertTooShort(kdoInsert(Kdo.OP_INSERT_PIECE, BDBA, 0x2C, 1, 0), 47);
        // 25 컬럼의 NULL 비트맵은 4바이트라 49바이트가 필요하다.
        assertTooShort(kdoInsert(Kdo.OP_INSERT_PIECE, BDBA, 0x2C, 25, 0), 48);
        assertTooShort(kdoUpdate(BDBA, 0x2C, 1, 0), 27);
        assertTooShort(kdoUpdate(BDBA, 0x2C, 17, 0), 28);
        assertTooShort(kdoDelete(Kdo.OP_DELETE_PIECE, BDBA, 0), 19);
        assertTooShort(kdoForward(BDBA, 0), 31);
        assertTooShort(kdoMulti(Kdo.OP_MULTI_INSERT, BDBA, 1), 23);
        assertTooShort(kdoMulti(Kdo.OP_MULTI_INSERT, BDBA, 1, 2, 3), 24);
    }

    @Test
    void missingFieldFails() {
        assertThrows(RedoFormatException.class, () -> Kdo.parse(TestVectors.of(11, 2, new byte[4]), 2));
    }
}
