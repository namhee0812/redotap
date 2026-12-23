package io.redotap.parser;

import static io.redotap.testutil.RedoFileBuilder.concat;
import static io.redotap.testutil.RedoFileBuilder.lwnRecord;
import static io.redotap.testutil.RedoFileBuilder.record;
import static io.redotap.testutil.RedoFileBuilder.vector;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.redotap.common.RedoFormatException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.List;
import org.junit.jupiter.api.Test;

class ChangeVectorTest {

    private static RedoRecord wrap(byte[] bytes) {
        return new RedoRecord(100, 1, 2, 16, ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN));
    }

    @Test
    void twoVectors() throws Exception {
        byte[] first = vector(32, 5, 1, 17, 3, 0x00C00123L, 3, 0, new byte[] {1, 2, 3, 4, 5}, new byte[8], new byte[2]);
        byte[] second = vector(32, 11, 2, 1, 4, 0x81000456L, 4, 0, new byte[] {7, 8, 9});
        RedoRecord r = wrap(record(0x01, 100, 1, concat(first, second)));

        List<ChangeVector> vectors = ChangeVector.parseAll(r, 19);
        assertEquals(2, vectors.size());

        ChangeVector a = vectors.get(0);
        assertEquals(24, a.offset());
        assertEquals(60, a.length());
        assertEquals(0x0501, a.opCode());
        assertEquals(17, a.blockClass());
        assertEquals(1, a.usn());
        assertEquals(3, a.afn());
        assertEquals(0x00C00123L, a.dba());
        assertEquals(3, a.conId());
        assertEquals(3, a.fieldCount());
        assertEquals(64, a.fieldOffset(1));
        assertEquals(5, a.fieldLength(1));
        assertEquals(72, a.fieldOffset(2));
        assertEquals(8, a.fieldLength(2));
        assertEquals(80, a.fieldOffset(3));
        assertEquals(2, a.fieldLength(3));
        assertEquals(5, r.data().get(a.fieldOffset(1) + 4));

        ChangeVector b = vectors.get(1);
        assertEquals(84, b.offset());
        assertEquals(40, b.length());
        assertEquals(0x0B02, b.opCode());
        assertEquals(1, b.blockClass());
        assertEquals(-1, b.usn());
        assertEquals(4, b.afn());
        assertEquals(0x81000456L, b.dba());
        assertEquals(4, b.conId());
        assertEquals(1, b.fieldCount());
        assertEquals(120, b.fieldOffset(1));
        assertEquals(3, b.fieldLength(1));
    }

    @Test
    void vectorWithoutFields() throws Exception {
        RedoRecord r = wrap(record(0x01, 100, 1, vector(32, 5, 4, 15, 1, 1, 0, 0)));
        List<ChangeVector> vectors = ChangeVector.parseAll(r, 19);
        assertEquals(1, vectors.size());
        assertEquals(0, vectors.get(0).fieldCount());
        assertEquals(36, vectors.get(0).length());
    }

    @Test
    void invalidRecordHasNoVectors() throws Exception {
        assertTrue(ChangeVector.parseAll(wrap(record(0x00, 100, 1, new byte[8])), 19).isEmpty());
    }

    @Test
    void version11HasShortVectorHeader() throws Exception {
        byte[] one = vector(24, 11, 2, 1, 4, 5, 0, 0, new byte[4]);
        List<ChangeVector> vectors = ChangeVector.parseAll(wrap(record(0x01, 100, 1, concat(one, one))), 11);
        assertEquals(2, vectors.size());
        assertEquals(52, vectors.get(0).fieldOffset(1));
        assertEquals(32, vectors.get(0).length());
        assertEquals(56, vectors.get(1).offset());
        assertEquals(0, vectors.get(1).conId());
    }

    @Test
    void vectorsStartAfterLwnHeader() throws Exception {
        RedoRecord r = wrap(lwnRecord(100, 1, 1, 1, 1, 100, vector(32, 5, 2, 15, 1, 1, 0, 0, new byte[4])));
        List<ChangeVector> vectors = ChangeVector.parseAll(r, 19);
        assertEquals(1, vectors.size());
        assertEquals(68, vectors.get(0).offset());
        assertEquals(0x0502, vectors.get(0).opCode());
    }

    @Test
    void encryptedBitIsSeparatedFromTyp() throws Exception {
        byte[] plain = vector(32, 11, 2, 1, 4, 5, 0, 0x06);
        byte[] encrypted = vector(32, 11, 2, 1, 4, 5, 0, 0x86);
        List<ChangeVector> vectors = ChangeVector.parseAll(wrap(record(0x01, 100, 1, concat(plain, encrypted))), 19);
        assertFalse(vectors.get(0).encrypted());
        assertEquals(6, vectors.get(0).typ());
        assertTrue(vectors.get(1).encrypted());
        assertEquals(6, vectors.get(1).typ());
    }

    @Test
    void rejectsFieldPastEndOfRecord() {
        byte[] v = vector(32, 11, 2, 1, 4, 5, 0, 0, new byte[4]);
        ByteBuffer.wrap(v).order(ByteOrder.LITTLE_ENDIAN).putShort(34, (short) 100);
        assertThrows(RedoFormatException.class, () -> ChangeVector.parseAll(wrap(record(0x01, 100, 1, v)), 19));
    }

    @Test
    void rejectsLengthTableOutsideRecord() {
        assertThrows(RedoFormatException.class,
                () -> ChangeVector.parseAll(wrap(record(0x01, 100, 1, new byte[8])), 19));

        byte[] v = vector(32, 11, 2, 1, 4, 5, 0, 0, new byte[4]);
        ByteBuffer.wrap(v).order(ByteOrder.LITTLE_ENDIAN).putShort(32, (short) 200);
        assertThrows(RedoFormatException.class, () -> ChangeVector.parseAll(wrap(record(0x01, 100, 1, v)), 19));
    }
}
