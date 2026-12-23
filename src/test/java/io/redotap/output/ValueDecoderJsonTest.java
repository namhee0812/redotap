package io.redotap.output;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.redotap.common.RedoFormatException;
import io.redotap.dict.SysCol;
import java.nio.charset.Charset;
import java.util.HexFormat;
import oracle.sql.INTERVALDS;
import oracle.sql.INTERVALYM;
import org.junit.jupiter.api.Test;

class ValueDecoderJsonTest {

    private static SysCol column(int type, int charsetForm) {
        return new SysCol("c", 1, 1, 1, 1, "C", type, 100, SysCol.NO_VALUE, SysCol.NO_VALUE, charsetForm, 0, true, 0);
    }

    private static ValueDecoder decoder() throws RedoFormatException {
        return new ValueDecoder("KO16MSWIN949", "AL16UTF16");
    }

    private static String json(int type, String hex) throws RedoFormatException {
        return decoder().json(column(type, 1), HexFormat.of().parseHex(hex));
    }

    private static void assertJson(int type, String hex, String expected) throws RedoFormatException {
        assertEquals(expected, json(type, hex), hex);
    }

    private static void assertFails(int type, String hex) {
        assertThrows(RedoFormatException.class, () -> json(type, hex), hex);
    }

    @Test
    void numbers() throws Exception {
        int type = ValueDecoder.TYPE_NUMBER;
        assertJson(type, "c102", "1");
        assertJson(type, "c20202", "101");
        assertJson(type, "3e6466", "-1");
        assertJson(type, "c10233", "1.5");
        assertJson(type, "3e643366", "-1.5");
        assertJson(type, "bc02", "0.0000000001");
        assertJson(type, "80", "0");
        assertJson(type, "cb02", "100000000000000000000");
        assertJson(type, "d4" + "64".repeat(20), "9".repeat(40));
        assertJson(type, "ff65", "\"Infinity\"");
        assertJson(type, "00", "\"-Infinity\"");
    }

    @Test
    void stringsAreEscaped() throws Exception {
        String text = "a\"b\\c\nd\re\tf\u0001g\u001fh 한글";
        String expected = "\"a\\\"b\\\\c\\nd\\re\\tf\\u0001g\\u001fh 한글\"";
        ValueDecoder decoder = decoder();
        byte[] database = text.getBytes(Charset.forName("x-windows-949"));
        byte[] national = text.getBytes(Charset.forName("UTF-16BE"));

        assertEquals(expected, decoder.json(column(ValueDecoder.TYPE_VARCHAR2, 1), database));
        assertEquals(expected, decoder.json(column(ValueDecoder.TYPE_CHAR, 1), database));
        assertEquals(expected, decoder.json(column(ValueDecoder.TYPE_VARCHAR2, 2), national));
        assertEquals(expected, decoder.json(column(ValueDecoder.TYPE_CHAR, 2), national));
    }

    @Test
    void date() throws Exception {
        int type = ValueDecoder.TYPE_DATE;
        assertJson(type, "77aa0101010101", "0");
        assertJson(type, "787e0c170b1f2e", "1798021845000000000");
        // 저장 연도 -4712 는 천문학적 연도 -4711 이다.
        assertJson(type, "35580101010101", "-210831897600000000000");
        // 기원전 1년은 천문학적 연도 0 이다.
        assertJson(type, "64630101010101", "-62167219200000000000");
        assertFails(type, "787e0d010b1f2e");
        assertFails(type, "787e0c170b1f");
    }

    @Test
    void timestamps() throws Exception {
        for (int type : new int[] {ValueDecoder.TYPE_TIMESTAMP, ValueDecoder.TYPE_TIMESTAMP_LTZ}) {
            assertJson(type, "787e0c170b1f2e", "1798021845000000000");
            assertJson(type, "787e0c170b1f2e075bcd15", "1798021845123456789");
            assertFails(type, "787e0c170b1f2e0000");
        }
    }

    @Test
    void timestampWithTimeZone() throws Exception {
        ValueDecoder decoder = decoder();
        SysCol column = column(ValueDecoder.TYPE_TIMESTAMP_TZ, 1);
        HexFormat hex = HexFormat.of();

        assertEquals("\"1797989445000000000,+09:00\"",
                decoder.json(column, hex.parseHex("787e0c17021f2e000000001d3c")));
        assertEquals("\"1797989445123456789,-05:30\"",
                decoder.json(column, hex.parseHex("787e0c17021f2e075bcd150f1e")));
        assertEquals(0, decoder.regionZonesAsUtc);

        assertEquals("\"1797989445000000000,Asia/Seoul\"",
                decoder.json(column, hex.parseHex("787e0c17021f2e000000008444")));
        assertEquals("\"1797989445000000000,UTC\"",
                decoder.json(column, hex.parseHex("787e0c17021f2e00000000d004")));
        assertEquals(0, decoder.regionZonesAsUtc);

        assertEquals("\"1797989445000000000,+00:00\"",
                decoder.json(column, hex.parseHex("787e0c17021f2e00000000fffc")));
        assertEquals(1, decoder.regionZonesAsUtc);
        decoder.json(column, hex.parseHex("787e0c17021f2e00000000fffc"));
        assertEquals(2, decoder.regionZonesAsUtc);
    }

    @Test
    void raw() throws Exception {
        assertJson(ValueDecoder.TYPE_RAW, "00ABFF10", "\"00abff10\"");
    }

    @Test
    void binaryFloatingPoint() throws Exception {
        int f = ValueDecoder.TYPE_BINARY_FLOAT;
        assertJson(f, "bfc00000", "1.5");
        assertJson(f, "403fffff", "-1.5");
        assertJson(f, "ff800000", "\"Infinity\"");
        assertJson(f, "007fffff", "\"-Infinity\"");
        assertJson(f, "ffc00000", "\"NaN\"");

        int d = ValueDecoder.TYPE_BINARY_DOUBLE;
        assertJson(d, "bff8000000000000", "1.5");
        assertJson(d, "4007ffffffffffff", "-1.5");
        assertJson(d, "fff0000000000000", "\"Infinity\"");
        assertJson(d, "000fffffffffffff", "\"-Infinity\"");
        assertJson(d, "fff8000000000000", "\"NaN\"");
    }

    @Test
    void intervals() throws Exception {
        assertJson(ValueDecoder.TYPE_INTERVAL_YM, "800000013e", "\"+1-02\"");
        assertJson(ValueDecoder.TYPE_INTERVAL_YM, "7fffffff3a", "\"-1-02\"");
        assertJson(ValueDecoder.TYPE_INTERVAL_DS, "800000023f404180000006", "\"+2,03:04:05.000000006\"");
        assertJson(ValueDecoder.TYPE_INTERVAL_DS, "7ffffffe39383762329b00", "\"-2,03:04:05.500000000\"");
    }

    /** JSON 문자열의 따옴표를 뗀다. */
    private static String unquoted(int type, String hex) throws RedoFormatException {
        String json = json(type, hex);
        return json.substring(1, json.length() - 1);
    }

    @Test
    void oracleDriverReadsYearToMonthText() throws Exception {
        for (String hex : new String[] {"800000013e", "7fffffff3a", "800000003c"}) {
            String text = unquoted(ValueDecoder.TYPE_INTERVAL_YM, hex);

            assertArrayEquals(HexFormat.of().parseHex(hex), new INTERVALYM(text).getBytes(), text);
        }
    }

    @Test
    void oracleDriverReadsDayToSecondText() throws Exception {
        for (String hex : new String[] {"800000023f404180000006", "7ffffffe39383762329b00",
                "800000003c3c3c80000000"}) {
            String text = unquoted(ValueDecoder.TYPE_INTERVAL_DS, hex).replace(',', ' ');

            assertArrayEquals(HexFormat.of().parseHex(hex), new INTERVALDS(text).getBytes(), text);
        }
    }

    @Test
    void unsupportedTypeFails() {
        assertFails(112, "00ff10");
    }
}
