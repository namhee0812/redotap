package io.redotap.output;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.redotap.common.RedoFormatException;
import io.redotap.common.Xid;
import io.redotap.dict.SysCol;
import io.redotap.dict.TableDef;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;

class EventJsonTest {

    private static final long DATA_OBJ = 2;
    private static final long BDBA = (1L << 22) | 96446;
    private static final String RID = "AAAAACAABAAAXi+AAj";

    private static final long HIDDEN = 1L << 5;
    private static final long SYSTEM_GENERATED = 1L << 8;
    private static final long UNUSED = 1L << 15;

    private static final EventJson.Head HEAD = new EventJson.Head(1000, 1798021845000000000L, new Xid(23, 11, 600),
            999, 7);

    private static final String PREFIX = "{\"scn\":1000,\"tm\":1798021845000000000,\"xid\":\"0x0017.00b.00000258\","
            + "\"db\":\"ORCL\",\"c_scn\":999,\"c_idx\":7,\"payload\":[";

    private static SysCol column(int segCol, String name, int type, long property) {
        return new SysCol("c" + segCol, 1, segCol, segCol, segCol, name, type, 100, SysCol.NO_VALUE, SysCol.NO_VALUE, 1,
                0, true, property);
    }

    private static TableDef table(String owner, String name, SysCol... columns) {
        return new TableDef(owner, name, 5, DATA_OBJ, false, 0, List.of(columns),
                List.of(new TableDef.Segment(5, DATA_OBJ)));
    }

    private static final TableDef TABLE = table("APP", "T", column(1, "ID", ValueDecoder.TYPE_NUMBER, 0),
            column(2, "NAME", ValueDecoder.TYPE_VARCHAR2, 0));

    private static EventJson events(String database) throws RedoFormatException {
        return new EventJson(database, new ValueDecoder("AL32UTF8", "AL16UTF16"));
    }

    private static byte[] hex(String hex) {
        return HexFormat.of().parseHex(hex);
    }

    private static byte[] utf8(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    private static RowChange change(RowChange.Kind kind, TableDef table, byte[][] before, byte[][] after) {
        return new RowChange(kind, table, 5, DATA_OBJ, BDBA, 35, before, after);
    }

    /** 행 메시지 전체. images 는 before, after 부분의 글이다. */
    private static String message(String op, long num, String images) {
        return PREFIX + "{\"op\":\"" + op + "\",\"schema\":{\"owner\":\"APP\",\"table\":\"T\",\"obj\":5},\"num\":" + num
                + ",\"rid\":\"" + RID + "\"," + images + "}]}";
    }

    private static String insertValues(EventJson json, TableDef table, byte[]... after) {
        String out = json.row(HEAD, change(RowChange.Kind.INSERT, table, new byte[after.length][], after), 0);
        String marker = "\"after\":";
        return out.substring(out.indexOf(marker) + marker.length(), out.length() - "}]}".length());
    }

    @Test
    void beginAndCommit() throws Exception {
        EventJson json = events("ORCL");

        assertEquals(PREFIX + "{\"op\":\"begin\"}]}", json.begin(HEAD));
        assertEquals(PREFIX + "{\"op\":\"commit\"}]}", json.commit(HEAD));
    }

    @Test
    void insertHasOnlyAfter() throws Exception {
        RowChange row = change(RowChange.Kind.INSERT, TABLE, new byte[2][], new byte[][] {hex("c102"), utf8("a")});

        assertEquals(message("c", 0, "\"after\":{\"ID\":1,\"NAME\":\"a\"}"), events("ORCL").row(HEAD, row, 0));
    }

    @Test
    void deleteHasOnlyBefore() throws Exception {
        RowChange row = change(RowChange.Kind.DELETE, TABLE, new byte[][] {hex("c102"), utf8("a")}, new byte[2][]);

        assertEquals(message("d", 3, "\"before\":{\"ID\":1,\"NAME\":\"a\"}"), events("ORCL").row(HEAD, row, 3));
    }

    @Test
    void updateHasBeforeAndAfter() throws Exception {
        RowChange row = change(RowChange.Kind.UPDATE, TABLE, new byte[][] {hex("c102"), utf8("a")},
                new byte[][] {hex("c102"), utf8("b")});

        assertEquals(message("u", 1, "\"before\":{\"ID\":1,\"NAME\":\"a\"},\"after\":{\"ID\":1,\"NAME\":\"b\"}"),
                events("ORCL").row(HEAD, row, 1));
    }

    @Test
    void absentValuesAreOmittedAndEmptyValuesAreNull() throws Exception {
        EventJson json = events("ORCL");

        assertEquals("{\"NAME\":null}", insertValues(json, TABLE, null, new byte[0]));
        assertEquals("{\"ID\":null}", insertValues(json, TABLE, new byte[0], null));
        assertEquals("{}", insertValues(json, TABLE, null, null));
        // 저장 순서가 배열 길이를 넘는 컬럼도 없는 값이다.
        assertEquals("{\"ID\":1}", insertValues(json, TABLE, hex("c102")));
        assertEquals(0, json.valuesFailed);
        assertEquals(0, json.valuesUnsupported);
    }

    @Test
    void systemGeneratedAndUnusedColumnsAreOmitted() throws Exception {
        TableDef table = table("APP", "T", column(1, "SYS_GEN", ValueDecoder.TYPE_NUMBER, SYSTEM_GENERATED),
                column(2, "DROPPED", ValueDecoder.TYPE_NUMBER, UNUSED),
                column(3, "INVISIBLE", ValueDecoder.TYPE_NUMBER, HIDDEN),
                column(4, "HIDDEN_SYS", ValueDecoder.TYPE_NUMBER, HIDDEN | SYSTEM_GENERATED),
                column(5, "ID", ValueDecoder.TYPE_NUMBER, 0));
        byte[] one = hex("c102");

        assertEquals("{\"INVISIBLE\":1,\"ID\":1}", insertValues(events("ORCL"), table, one, one, one, one, one));
    }

    @Test
    void unsupportedAndBrokenValuesAreOmittedAndCounted() throws Exception {
        TableDef table = table("APP", "T", column(1, "LOB", 112, 0), column(2, "BAD", ValueDecoder.TYPE_NUMBER, 0),
                column(3, "ID", ValueDecoder.TYPE_NUMBER, 0), column(4, "BAD_DATE", ValueDecoder.TYPE_DATE, 0));
        EventJson json = events("ORCL");

        assertEquals("{\"ID\":1}",
                insertValues(json, table, hex("00ff"), hex("81"), hex("c102"), hex("787e0d010b1f2e")));
        assertEquals(1, json.valuesUnsupported);
        assertEquals(2, json.valuesFailed);

        // NULL 값은 타입과 관계없이 null 이고 세지 않는다.
        assertEquals("{\"LOB\":null}", insertValues(json, table, new byte[0], null, null, null));
        assertEquals(1, json.valuesUnsupported);
        assertEquals(2, json.valuesFailed);
    }

    @Test
    void namesWithQuotesAreEscaped() throws Exception {
        TableDef table = table("A\"P", "T\\\"1", column(1, "C\"1", ValueDecoder.TYPE_NUMBER, 0));
        EventJson json = events("O\"R");
        RowChange row = change(RowChange.Kind.INSERT, table, new byte[1][], new byte[][] {hex("c102")});
        String head = PREFIX.replace("\"ORCL\"", "\"O\\\"R\"");

        assertEquals(head + "{\"op\":\"begin\"}]}", json.begin(HEAD));
        assertEquals(head + "{\"op\":\"c\",\"schema\":{\"owner\":\"A\\\"P\",\"table\":\"T\\\\\\\"1\",\"obj\":5},"
                + "\"num\":0,\"rid\":\"" + RID + "\",\"after\":{\"C\\\"1\":1}}]}", json.row(HEAD, row, 0));
    }
}
