package io.redotap.output;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.redotap.dict.SysCol;
import io.redotap.dict.SysDictionary;
import io.redotap.dict.SysObj;
import io.redotap.dict.SysTab;
import io.redotap.dict.SysTabComPart;
import io.redotap.dict.SysTabPart;
import io.redotap.dict.SysTabSubPart;
import io.redotap.dict.SysUser;
import io.redotap.dict.TableDef;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class DictionaryTrackerTest {

    private static final long DATA_OBJ = 2;
    private static final long BDBA = (1L << 22) | 96446;
    private static final long APP_ID = 100;
    private static final long OTHER_ID = 101;

    /** 반영기가 읽는 컬럼만 가진 사전 테이블. 컬럼 순서가 저장 순서다. */
    private static final Map<String, List<String>> COLUMNS = Map.of(
            "USER$", List.of("USER#", "NAME", "TYPE#"),
            "OBJ$", List.of("OWNER#", "OBJ#", "DATAOBJ#", "NAME", "TYPE#", "FLAGS"),
            "TAB$", List.of("OBJ#", "DATAOBJ#", "TS#", "CLUCOLS", "FLAGS", "PROPERTY"),
            "COL$", List.of("OBJ#", "COL#", "SEGCOL#", "INTCOL#", "NAME", "TYPE#", "LENGTH", "PRECISION#", "SCALE",
                    "CHARSETFORM", "CHARSETID", "NULL$", "PROPERTY"),
            "TABPART$", List.of("OBJ#", "DATAOBJ#", "BO#"),
            "TABCOMPART$", List.of("OBJ#", "DATAOBJ#", "BO#"),
            "TABSUBPART$", List.of("OBJ#", "DATAOBJ#", "POBJ#"));

    private final SysDictionary dict = dictionary();
    private final DictionaryTracker tracker = new DictionaryTracker(dict, StandardCharsets.UTF_8, List.of("APP"));

    private static SysDictionary dictionary() {
        SysDictionary dict = new SysDictionary(1);
        dict.put(new SysUser("sys", 0, "SYS"));
        dict.put(new SysUser("app", APP_ID, "APP"));
        return dict;
    }

    private static TableDef table(String owner, String name) {
        List<SysCol> columns = new ArrayList<>();
        List<String> names = COLUMNS.getOrDefault(name, List.of("ID"));
        for (int i = 1; i <= names.size(); i++) {
            columns.add(new SysCol("d" + i, 1, i, i, i, names.get(i - 1), 1, 30, SysCol.NO_VALUE, SysCol.NO_VALUE, 1,
                    873, true, 0));
        }
        return new TableDef(owner, name, 1, DATA_OBJ, false, 0, columns, List.of(new TableDef.Segment(1, DATA_OBJ)));
    }

    /** 0 이상의 정수를 NUMBER 저장 형식으로 만든다. */
    private static byte[] number(long value) {
        if (value == 0) {
            return new byte[] {(byte) 0x80};
        }
        List<Integer> digits = new ArrayList<>();
        for (long v = value; v > 0; v /= 100) {
            digits.add(0, (int) (v % 100));
        }
        int exponent = digits.size() - 1;
        while (digits.get(digits.size() - 1) == 0) {
            digits.remove(digits.size() - 1);
        }
        byte[] out = new byte[1 + digits.size()];
        out[0] = (byte) (0xC1 + exponent);
        for (int i = 0; i < digits.size(); i++) {
            out[i + 1] = (byte) (digits.get(i) + 1);
        }
        return out;
    }

    private static String rowId(int slot) {
        return DictionaryTracker.rowId(DATA_OBJ, BDBA, slot);
    }

    /** pairs 는 컬럼 이름과 값의 나열. 값이 NULL 이면 SQL NULL, 빠진 컬럼은 redo 에 없는 것이다. */
    private static RowChange change(RowChange.Kind kind, TableDef table, int slot, Object... pairs) {
        byte[][] after = new byte[table.columns().size()][];
        for (int i = 0; i < pairs.length; i += 2) {
            int at = COLUMNS.get(table.name()).indexOf((String) pairs[i]);
            Object value = pairs[i + 1];
            if (value == null) {
                after[at] = new byte[0];
            } else if (value instanceof byte[] raw) {
                after[at] = raw;
            } else if (value instanceof String text) {
                after[at] = text.getBytes(StandardCharsets.UTF_8);
            } else {
                after[at] = number(((Number) value).longValue());
            }
        }
        return new RowChange(kind, table, 1, DATA_OBJ, BDBA, slot, new byte[table.columns().size()][], after);
    }

    private static RowChange insert(String table, int slot, Object... pairs) {
        return change(RowChange.Kind.INSERT, table("SYS", table), slot, pairs);
    }

    private static RowChange update(String table, int slot, Object... pairs) {
        return change(RowChange.Kind.UPDATE, table("SYS", table), slot, pairs);
    }

    private static RowChange delete(String table, int slot) {
        return change(RowChange.Kind.DELETE, table("SYS", table), slot);
    }

    private static RowChange insertObj(int slot, long owner, long obj, String name) {
        return insert("OBJ$", slot, "OWNER#", owner, "OBJ#", obj, "DATAOBJ#", obj + 1, "NAME", name, "TYPE#",
                SysObj.TYPE_TABLE, "FLAGS", 0);
    }

    private static RowChange insertTab(int slot, long obj) {
        return insert("TAB$", slot, "OBJ#", obj, "DATAOBJ#", obj + 1, "TS#", 4, "CLUCOLS", null, "FLAGS", 0,
                "PROPERTY", 0);
    }

    private static RowChange insertCol(int slot, long obj, String name) {
        return insert("COL$", slot, "OBJ#", obj, "COL#", 1, "SEGCOL#", 1, "INTCOL#", 1, "NAME", name, "TYPE#", 2,
                "LENGTH", 22, "PRECISION#", 10, "SCALE", 2, "CHARSETFORM", 0, "CHARSETID", 0, "NULL$", 0, "PROPERTY", 0);
    }

    private SysCol heldColumn(int slot) {
        SysCol col = new SysCol(rowId(slot), 500, 1, 1, 1, "C1", 2, 22, 10, 2, 1, 873, false, 0);
        dict.put(col);
        return col;
    }

    @Test
    void rowIdEncodesObjectFileBlockAndSlot() {
        String rowId = DictionaryTracker.rowId(2, BDBA, 35);

        assertEquals("AAAAACAABAAAXi+AAj", rowId);
        assertEquals("AAAAAC", rowId.substring(0, 6));
        assertEquals("AAB", rowId.substring(6, 9));
        assertEquals("AAAXi+", rowId.substring(9, 15));
        assertEquals("AAj", rowId.substring(15));
    }

    @Test
    void onlySevenSysTablesAreSystemTables() {
        for (String name : List.of("USER$", "OBJ$", "TAB$", "COL$", "TABPART$", "TABCOMPART$", "TABSUBPART$")) {
            assertTrue(DictionaryTracker.isSystemTable(table("SYS", name)), name);
            assertFalse(DictionaryTracker.isSystemTable(table("APP", name)), name);
        }
        assertFalse(DictionaryTracker.isSystemTable(table("SYS", "IND$")));
    }

    @Test
    void objInsertAddsRow() {
        assertTrue(tracker.apply(List.of(insertObj(1, APP_ID, 500, "T"))));

        assertEquals(new SysObj(rowId(1), APP_ID, 500, 501, "T", SysObj.TYPE_TABLE, 0),
                dict.get(SysObj.class, rowId(1)));
        assertEquals(1, tracker.rowsInserted);
    }

    @Test
    void partitionInsertsAreKeptUnderTargetObject() {
        assertTrue(tracker.apply(List.of(
                insert("TABPART$", 2, "OBJ#", 500, "DATAOBJ#", 601, "BO#", 400),
                insert("TABCOMPART$", 3, "OBJ#", 500, "DATAOBJ#", 0, "BO#", 400),
                insert("TABSUBPART$", 4, "OBJ#", 500, "DATAOBJ#", 603, "POBJ#", 402),
                insertObj(1, APP_ID, 500, "T"))));

        assertEquals(new SysTabPart(rowId(2), 500, 601, 400), dict.get(SysTabPart.class, rowId(2)));
        assertEquals(new SysTabComPart(rowId(3), 500, 0, 400), dict.get(SysTabComPart.class, rowId(3)));
        assertEquals(new SysTabSubPart(rowId(4), 500, 603, 402), dict.get(SysTabSubPart.class, rowId(4)));
        assertEquals(4, tracker.rowsInserted);
    }

    @Test
    void colUpdateKeepsColumnsMissingFromRedo() {
        dict.put(new SysObj("o", APP_ID, 500, 501, "T", SysObj.TYPE_TABLE, 0));
        heldColumn(1);

        assertTrue(tracker.apply(List.of(update("COL$", 1, "NAME", "RENAMED", "LENGTH", 40))));

        assertEquals(new SysCol(rowId(1), 500, 1, 1, 1, "RENAMED", 2, 40, 10, 2, 1, 873, false, 0),
                dict.get(SysCol.class, rowId(1)));
        assertEquals(1, tracker.rowsUpdated);
    }

    @Test
    void updateWithSameKeptValuesIsNotAChange() {
        SysCol col = heldColumn(1);

        assertFalse(tracker.apply(List.of(update("COL$", 1, "NAME", "C1", "LENGTH", 22))));

        assertEquals(col, dict.get(SysCol.class, rowId(1)));
        assertEquals(1, tracker.rowsUnchanged);
        assertEquals(0, tracker.rowsUpdated);
    }

    @Test
    void updateAndDeleteOfUnheldRowAreCounted() {
        assertFalse(tracker.apply(List.of(update("OBJ$", 9, "NAME", "X"), delete("COL$", 9))));

        assertEquals(2, tracker.rowsNotHeld);
        assertNull(dict.get(SysObj.class, rowId(9)));
        assertEquals(0, tracker.rowsDeleted);
    }

    @Test
    void deleteRemovesHeldRow() {
        heldColumn(1);

        assertTrue(tracker.apply(List.of(delete("COL$", 1))));

        assertNull(dict.get(SysCol.class, rowId(1)));
        assertEquals(1, tracker.rowsDeleted);
    }

    @Test
    void userInsertSkipsRole() {
        assertFalse(tracker.apply(List.of(insert("USER$", 1, "USER#", 200, "NAME", "APP", "TYPE#", 0))));

        assertNull(dict.get(SysUser.class, rowId(1)));
        assertEquals(0, tracker.rowsInserted);
    }

    @Test
    void userInsertKeepsTargetUser() {
        assertTrue(tracker.apply(List.of(insert("USER$", 1, "USER#", 200, "NAME", "APP", "TYPE#", 1))));

        assertEquals(new SysUser(rowId(1), 200, "APP"), dict.get(SysUser.class, rowId(1)));
        assertEquals(1, tracker.rowsInserted);
    }

    @Test
    void rowsOfOtherOwnerDoNotRemainAfterTransaction() {
        tracker.apply(List.of(
                insert("USER$", 1, "USER#", OTHER_ID, "NAME", "OTHER", "TYPE#", 1),
                insertObj(2, OTHER_ID, 700, "X"),
                insertTab(3, 700),
                insertCol(4, 700, "C1")));

        assertNull(dict.get(SysUser.class, rowId(1)));
        assertNull(dict.get(SysObj.class, rowId(2)));
        assertNull(dict.get(SysTab.class, rowId(3)));
        assertNull(dict.get(SysCol.class, rowId(4)));
    }

    @Test
    void colBeforeObjInSameTransactionIsKeptForTargetOwner() {
        assertTrue(tracker.apply(List.of(
                insertCol(1, 500, "C1"),
                insertCol(2, 700, "C1"),
                insertTab(3, 500),
                insertObj(4, APP_ID, 500, "T"),
                insertObj(5, OTHER_ID, 700, "X"))));

        assertNotNull(dict.get(SysCol.class, rowId(1)));
        assertNotNull(dict.get(SysTab.class, rowId(3)));
        assertNotNull(dict.get(SysObj.class, rowId(4)));
        assertNull(dict.get(SysCol.class, rowId(2)));
        assertNull(dict.get(SysObj.class, rowId(5)));
    }

    @Test
    void nullNumbersAreZeroAndNullPrecisionScaleHaveNoValue() {
        dict.put(new SysObj("o", APP_ID, 500, 501, "T", SysObj.TYPE_TABLE, 0));

        assertTrue(tracker.apply(List.of(insert("COL$", 1, "OBJ#", 500, "COL#", null, "SEGCOL#", null, "INTCOL#", null,
                "NAME", "C", "TYPE#", null, "LENGTH", null, "PRECISION#", null, "SCALE", null, "CHARSETFORM", null,
                "CHARSETID", null, "NULL$", null, "PROPERTY", null))));

        assertEquals(new SysCol(rowId(1), 500, 0, 0, 0, "C", 0, 0, SysCol.NO_VALUE, SysCol.NO_VALUE, 0, 0, true, 0),
                dict.get(SysCol.class, rowId(1)));
    }

    @Test
    void updateToNullClearsPrecisionAndScale() {
        dict.put(new SysObj("o", APP_ID, 500, 501, "T", SysObj.TYPE_TABLE, 0));
        heldColumn(1);

        assertTrue(tracker.apply(List.of(update("COL$", 1, "PRECISION#", null, "SCALE", null))));

        SysCol col = dict.get(SysCol.class, rowId(1));
        assertEquals(SysCol.NO_VALUE, col.precision());
        assertEquals(SysCol.NO_VALUE, col.scale());
    }

    @Test
    void rowOfOrdinaryTableIsIgnored() {
        RowChange row = new RowChange(RowChange.Kind.INSERT, table("APP", "OBJ$"), 1, DATA_OBJ, BDBA, 1,
                new byte[6][], new byte[6][]);

        assertFalse(tracker.apply(List.of(row)));

        assertNull(dict.get(SysObj.class, rowId(1)));
        assertEquals(0, tracker.rowsInserted);
        assertEquals(0, tracker.rowsFailed);
    }

    @Test
    void undecodableValueIsCountedAndDoesNotStopOtherRows() {
        byte[] broken = {(byte) 0x81};

        assertTrue(tracker.apply(List.of(
                insert("OBJ$", 1, "OWNER#", APP_ID, "OBJ#", broken),
                insertObj(2, APP_ID, 500, "T"))));

        assertEquals(1, tracker.rowsFailed);
        assertNull(dict.get(SysObj.class, rowId(1)));
        assertNotNull(dict.get(SysObj.class, rowId(2)));
    }

    @Test
    void failedRowAloneIsNotAChange() {
        byte[] negativeInfinity = {0x00};

        assertFalse(tracker.apply(List.of(insert("OBJ$", 1, "OWNER#", negativeInfinity))));

        assertEquals(1, tracker.rowsFailed);
        assertEquals(0, tracker.rowsInserted);
    }
}
