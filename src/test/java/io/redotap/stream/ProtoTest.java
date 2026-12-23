package io.redotap.stream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.redotap.common.RedoFormatException;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;

class ProtoTest {

    /** 요청 바이트는 16진수로 적는다. 빈칸은 필드 구분용이다. */
    private static Proto.Request decode(String hex) throws RedoFormatException {
        return Proto.decodeRequest(HexFormat.of().parseHex(hex.replace(" ", "")));
    }

    private static void assertFails(String hex) {
        assertThrows(RedoFormatException.class, () -> decode(hex), hex);
    }

    @Test
    void startRequest() throws Exception {
        Proto.Request request = decode("0801 12044f52434c 1864");

        assertEquals(Proto.REQUEST_START, request.code());
        assertEquals("ORCL", request.database());
        assertEquals(100L, request.scn());
        assertNull(request.cScn());
        assertNull(request.cIdx());
    }

    @Test
    void continueRequest() throws Exception {
        Proto.Request request = decode("0802 4064 4803");

        assertEquals(Proto.REQUEST_CONTINUE, request.code());
        assertNull(request.scn());
        assertEquals(100L, request.cScn());
        assertEquals(3L, request.cIdx());
    }

    @Test
    void confirmRequest() throws Exception {
        Proto.Request request = decode("0803 4064 4800");

        assertEquals(Proto.REQUEST_CONFIRM, request.code());
        assertNull(request.scn());
        assertEquals(100L, request.cScn());
        assertEquals(0L, request.cIdx());
    }

    @Test
    void infoRequest() throws Exception {
        for (String hex : new String[] {"", "12044f52434c"}) {
            Proto.Request request = decode(hex);

            assertEquals(Proto.REQUEST_INFO, request.code(), hex);
            assertNull(request.scn(), hex);
            assertNull(request.cScn(), hex);
            assertNull(request.cIdx(), hex);
        }
        assertEquals("ORCL", decode("12044f52434c").database());
    }

    @Test
    void databaseNotSentIsNull() throws Exception {
        assertNull(decode("").database());
        assertNull(decode("0803").database());
    }

    @Test
    void multiByteNumbers() throws Exception {
        assertEquals(10334097L, decode("18 91df f604").scn());
        assertEquals(Long.MAX_VALUE, decode("18 ffffffffffffffff7f").scn());
        assertEquals(-1L, decode("40 ffffffffffffffffff01").cScn());
        assertEquals(1L << 32, decode("48 8080808010").cIdx());
    }

    @Test
    void unknownFieldsAreSkipped() throws Exception {
        String unknown = "20ac02" // 필드 4, varint
                + "2a03616263" // 필드 5, 길이 지정
                + "310102030405060708" // 필드 6, fixed64
                + "3d01020304"; // 필드 7, fixed32
        Proto.Request request = decode("0801" + unknown + "1864" + unknown + "12044f52434c" + unknown);

        assertEquals(Proto.REQUEST_START, request.code());
        assertEquals("ORCL", request.database());
        assertEquals(100L, request.scn());
        assertNull(request.cScn());
        assertNull(request.cIdx());
    }

    @Test
    void truncatedNumberFails() {
        assertFails("08");
        assertFails("1891df");
        assertFails("0801 80");
        assertFails("12");
    }

    @Test
    void lengthPastTheMessageFails() {
        assertFails("12054f52434c");
        assertFails("2a0461");
        assertFails("12ffffffffffffffffff01");
        assertFails("3101020304050607");
        assertFails("3d010203");
    }

    @Test
    void responses() {
        assertArrayEquals(new byte[0], Proto.encodeResponse(Proto.RESPONSE_READY));
        assertArrayEquals(new byte[] {0x08, 0x04}, Proto.encodeResponse(Proto.RESPONSE_REPLICATE));
        assertArrayEquals(new byte[] {0x08, 0x01}, Proto.encodeResponse(Proto.RESPONSE_FAILED_START));
        assertArrayEquals(new byte[] {0x08, 0x07}, Proto.encodeResponse(Proto.RESPONSE_INVALID_COMMAND));
        assertArrayEquals(new byte[] {0x08, (byte) 0xAC, 0x02}, Proto.encodeResponse(300));
    }
}
