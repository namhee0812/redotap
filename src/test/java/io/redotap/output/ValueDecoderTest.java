package io.redotap.output;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.redotap.common.RedoFormatException;
import io.redotap.dict.SysCol;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;

class ValueDecoderTest {

    private static SysCol column(int type, int charsetForm) {
        return new SysCol("c", 1, 1, 1, 1, "C", type, 100, SysCol.NO_VALUE, SysCol.NO_VALUE, charsetForm, 0, true, 0);
    }

    private static String decode(int type, int charsetForm, String hex) throws RedoFormatException {
        return new ValueDecoder("KO16MSWIN949", "AL16UTF16").decode(column(type, charsetForm),
                HexFormat.of().parseHex(hex));
    }

    private static String decode(int type, String hex) throws RedoFormatException {
        return decode(type, 1, hex);
    }

    private static void assertDecodes(int type, String hex, String expected) throws RedoFormatException {
        assertEquals(expected, decode(type, hex), hex);
    }

    private static void assertFails(int type, String hex) {
        assertThrows(RedoFormatException.class, () -> decode(type, hex), hex);
    }

    private static void number(String hex, String expected) throws RedoFormatException {
        assertDecodes(ValueDecoder.TYPE_NUMBER, hex, expected);
    }

    @Test
    void numbers() throws Exception {
        number("80", "0");
        number("c102", "1");
        number("c10b", "10");
        number("c164", "99");
        number("c202", "100");
        number("c20202", "101");
        number("c033", "0.5");
        number("c10233", "1.5");
        number("3e6466", "-1");
        number("3e643366", "-1.5");
        number("3f3366", "-0.5");
        number("cb02", "100000000000000000000");
        number("bc02", "0.0000000001");
        number("ca0d23394f5b0d23394f5b", "12345678901234567890");
        number("d4" + "64".repeat(20), "9".repeat(40));
        number("00", "-Infinity");
        number("ff65", "Infinity");
    }

    @Test
    void invalidNumbers() {
        assertFails(ValueDecoder.TYPE_NUMBER, "81");
        assertFails(ValueDecoder.TYPE_NUMBER, "c165");
        assertFails(ValueDecoder.TYPE_NUMBER, "c100");
        assertFails(ValueDecoder.TYPE_NUMBER, "3e6666");
        assertFails(ValueDecoder.TYPE_NUMBER, "3e66");
    }

    @Test
    void characters() throws Exception {
        assertEquals("가", decode(ValueDecoder.TYPE_VARCHAR2, 1, "b0a1"));
        assertEquals("A ", decode(ValueDecoder.TYPE_CHAR, 1, "4120"));
        assertEquals("가", decode(ValueDecoder.TYPE_VARCHAR2, 2, "ac00"));
        assertFails(ValueDecoder.TYPE_VARCHAR2, "b0");
    }

    @Test
    void date() throws Exception {
        assertDecodes(ValueDecoder.TYPE_DATE, "787e0c170b1f2e", "2026-12-23 10:30:45");
        assertDecodes(ValueDecoder.TYPE_DATE, "35580101010101", "-4712-01-01 00:00:00");
        assertFails(ValueDecoder.TYPE_DATE, "787e0c170b1f");
        assertFails(ValueDecoder.TYPE_DATE, "787e0c170b1f2e00");
    }

    @Test
    void timestamps() throws Exception {
        for (int type : new int[] {ValueDecoder.TYPE_TIMESTAMP, ValueDecoder.TYPE_TIMESTAMP_LTZ}) {
            assertDecodes(type, "787e0c170b1f2e", "2026-12-23 10:30:45.000000000");
            assertDecodes(type, "787e0c170b1f2e075bcd15", "2026-12-23 10:30:45.123456789");
            assertDecodes(type, "787e0c170b1f2e00000001", "2026-12-23 10:30:45.000000001");
            assertFails(type, "787e0c170b1f2e0000");
        }
    }

    @Test
    void timestampWithTimeZoneOffset() throws Exception {
        assertDecodes(ValueDecoder.TYPE_TIMESTAMP_TZ, "787e0c17021f2e000000001d3c",
                "2026-12-23 01:30:45.000000000 UTC offset=+09:00");
        assertDecodes(ValueDecoder.TYPE_TIMESTAMP_TZ, "787e0c17021f2e000000000f1e",
                "2026-12-23 01:30:45.000000000 UTC offset=-05:30");
        assertFails(ValueDecoder.TYPE_TIMESTAMP_TZ, "787e0c17021f2e00000000");
    }

    @Test
    void binaryFloatingPoint() throws Exception {
        assertDecodes(ValueDecoder.TYPE_BINARY_FLOAT, "bfc00000", "1.5");
        assertDecodes(ValueDecoder.TYPE_BINARY_FLOAT, "403fffff", "-1.5");
        assertDecodes(ValueDecoder.TYPE_BINARY_FLOAT, "80000000", "0.0");
        assertDecodes(ValueDecoder.TYPE_BINARY_DOUBLE, "bff8000000000000", "1.5");
        assertDecodes(ValueDecoder.TYPE_BINARY_DOUBLE, "4007ffffffffffff", "-1.5");
        assertDecodes(ValueDecoder.TYPE_BINARY_DOUBLE, "8000000000000000", "0.0");
        assertFails(ValueDecoder.TYPE_BINARY_FLOAT, "bfc000");
        assertFails(ValueDecoder.TYPE_BINARY_DOUBLE, "bff80000");
    }

    @Test
    void intervals() throws Exception {
        assertDecodes(ValueDecoder.TYPE_INTERVAL_YM, "800000013e", "+1-02");
        assertDecodes(ValueDecoder.TYPE_INTERVAL_YM, "7fffffff3a", "-1-02");
        assertDecodes(ValueDecoder.TYPE_INTERVAL_DS, "800000023f404180000006", "+2 03:04:05.000000006");
        assertDecodes(ValueDecoder.TYPE_INTERVAL_DS, "7ffffffe39383762329b00", "-2 03:04:05.500000000");
        assertFails(ValueDecoder.TYPE_INTERVAL_YM, "80000001");
        assertFails(ValueDecoder.TYPE_INTERVAL_DS, "800000023f4041");
    }

    @Test
    void unknownCharacterSetFails() {
        assertThrows(RedoFormatException.class, () -> new ValueDecoder("XX16UNKNOWN", "AL16UTF16"));
        assertThrows(RedoFormatException.class, () -> new ValueDecoder("AL32UTF8", "XX16UNKNOWN"));
    }

    @Test
    void rawAndUnsupportedTypesAreHex() throws Exception {
        assertTrue(ValueDecoder.supports(ValueDecoder.TYPE_RAW));
        assertFalse(ValueDecoder.supports(112));
        assertDecodes(ValueDecoder.TYPE_RAW, "00ff10", "00ff10");
        assertDecodes(112, "00ff10", "00ff10");
    }
}
