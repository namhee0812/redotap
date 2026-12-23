package io.redotap.dict;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.IOException;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

class DictionaryCodecTest {

    private static SysDictionary sample() {
        SysDictionary dict = new SysDictionary(10);
        dict.put(new SysUser("u1", 7, "APP"));
        dict.put(new SysObj("o1", 7, 100, 101, "T", SysObj.TYPE_TABLE, 1L << 40));
        dict.put(new SysObj("o2", 7, 200, 201, "한글", SysObj.TYPE_TABLE, 0));
        dict.put(new SysTab("t1", 100, 101, 4, 0, 1L << 29, 1L << 5));
        dict.put(new SysCol("c1", 100, 1, 1, 1, "ID", 2, 22, SysCol.NO_VALUE, SysCol.NO_VALUE, 0, 0, false, 0));
        dict.put(new SysCol("c2", 100, 2, 2, 2, null, 1, 4000, 0, 0, 1, 846, true, 1L << 39));
        dict.put(new SysTabPart("p1", 300, 301, 100));
        dict.put(new SysTabComPart("cp1", 400, 401, 100));
        dict.put(new SysTabSubPart("sp1", 500, 501, 400));
        return dict;
    }

    @Test
    void decodeGivesBackEveryRowInOrder() throws IOException {
        SysDictionary in = sample();
        SysDictionary out = DictionaryCodec.decode(DictionaryCodec.encode(in, in.scn()));
        assertEquals(10, out.scn());
        assertEquals(List.copyOf(in.users()), List.copyOf(out.users()));
        assertEquals(List.copyOf(in.objs()), List.copyOf(out.objs()));
        assertEquals(List.copyOf(in.tabs()), List.copyOf(out.tabs()));
        assertEquals(List.copyOf(in.cols()), List.copyOf(out.cols()));
        assertEquals(List.copyOf(in.tabParts()), List.copyOf(out.tabParts()));
        assertEquals(List.copyOf(in.tabComParts()), List.copyOf(out.tabComParts()));
        assertEquals(List.copyOf(in.tabSubParts()), List.copyOf(out.tabSubParts()));
    }

    @Test
    void scnIsTheOneGivenToEncode() throws IOException {
        assertEquals(999, DictionaryCodec.decode(DictionaryCodec.encode(sample(), 999)).scn());
    }

    @Test
    void emptyDictionaryRoundTrips() throws IOException {
        SysDictionary out = DictionaryCodec.decode(DictionaryCodec.encode(new SysDictionary(1), 1));
        assertEquals(0, out.objs().size());
        assertEquals(0, out.cols().size());
    }

    @Test
    void otherBytesAreRejected() {
        assertThrows(IOException.class, () -> DictionaryCodec.decode(new byte[] {0, 3, 'a', 'b', 'c'}));
        assertThrows(IOException.class, () -> DictionaryCodec.decode(new byte[0]));
    }

    @Test
    void truncatedOrExtendedBytesAreRejected() {
        byte[] bytes = DictionaryCodec.encode(sample(), 10);
        assertThrows(IOException.class, () -> DictionaryCodec.decode(Arrays.copyOf(bytes, bytes.length - 1)));
        assertThrows(IOException.class, () -> DictionaryCodec.decode(Arrays.copyOf(bytes, bytes.length + 1)));
    }

    @Test
    void rowShapeFromAnotherVersionIsRejected() {
        byte[] bytes = DictionaryCodec.encode(sample(), 10);
        // 첫 행 종류의 필드 이름 한 글자를 바꾼다.
        int at = indexOf(bytes, "user:long");
        bytes[at] = 'x';
        IOException e = assertThrows(IOException.class, () -> DictionaryCodec.decode(bytes));
        assertEquals(true, e.getMessage().contains("different version"));
    }

    private static int indexOf(byte[] bytes, String text) {
        byte[] want = text.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        for (int i = 0; i + want.length <= bytes.length; i++) {
            if (Arrays.equals(Arrays.copyOfRange(bytes, i, i + want.length), want)) {
                return i;
            }
        }
        throw new AssertionError("not found: " + text);
    }
}
