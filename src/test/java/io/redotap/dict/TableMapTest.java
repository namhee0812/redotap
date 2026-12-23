package io.redotap.dict;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class TableMapTest {

    private static final long OWNER = 100;

    private final SysDictionary dict = new SysDictionary(1);

    @BeforeEach
    void owner() {
        dict.put(new SysUser("u1", OWNER, "APP"));
    }

    private void obj(long obj, String name, int type, long flags) {
        dict.put(new SysObj("o" + obj, OWNER, obj, obj, name, type, flags));
    }

    private void tab(long obj, long flags, long property) {
        dict.put(new SysTab("t" + obj, obj, obj + 1000, 4, 0, flags, property));
    }

    private void table(long obj, String name) {
        obj(obj, name, SysObj.TYPE_TABLE, 0);
        tab(obj, 0, 0);
    }

    private void col(String rowId, long obj, int segCol, String name) {
        dict.put(new SysCol(rowId, obj, segCol, segCol, segCol, name, 1, 10, SysCol.NO_VALUE, SysCol.NO_VALUE, 1, 873,
                true, 0));
    }

    private TableMap build() {
        return TableMap.build(dict, (owner, name) -> true);
    }

    @Test
    void plainTableHasStoredColumnsInSegColOrder() {
        table(10, "T");
        col("c1", 10, 2, "B");
        col("c2", 10, 0, "VIRT");
        col("c3", 10, 1, "A");

        TableMap map = build();

        TableDef t = map.find(10);
        assertEquals("APP.T", t.fullName());
        assertEquals(1010, t.dataObj());
        assertEquals(List.of("A", "B"), t.columns().stream().map(SysCol::name).toList());
        assertEquals(List.of(new TableDef.Segment(10, 1010)), t.segments());
        assertEquals(List.of(t), map.tables());
        assertTrue(map.skipped().isEmpty());
    }

    @Test
    void filteredTableIsNeitherListedNorSkipped() {
        table(10, "KEEP");
        table(11, "DROP_ME");
        obj(12, "NO_TAB", SysObj.TYPE_TABLE, 0);

        TableMap map = TableMap.build(dict, (owner, name) -> owner.equals("APP") && name.equals("KEEP"));

        assertEquals(List.of("KEEP"), map.tables().stream().map(TableDef::name).toList());
        assertTrue(map.skipped().isEmpty());
        assertNull(map.find(11));
    }

    @Test
    void nonTableAndRecycleBinObjectsAreIgnored() {
        obj(10, "IDX", 1, 0);
        tab(10, 0, 0);
        obj(11, "BIN$X", SysObj.TYPE_TABLE, 1L << 7);
        tab(11, 0, 0);

        TableMap map = build();

        assertTrue(map.tables().isEmpty());
        assertTrue(map.skipped().isEmpty());
    }

    @Test
    void objectWithoutOwnerRowIsIgnored() {
        dict.put(new SysObj("o10", 999, 10, 10, "ORPHAN", SysObj.TYPE_TABLE, 0));
        tab(10, 0, 0);

        TableMap map = build();

        assertTrue(map.tables().isEmpty());
        assertTrue(map.skipped().isEmpty());
    }

    private void assertSkipped(long obj, String reason) {
        TableMap map = build();
        assertEquals(List.of(new TableMap.Skipped("APP", "T", obj, reason)), map.skipped());
        assertTrue(map.tables().isEmpty());
        assertNull(map.find(obj));
    }

    @Test
    void skipsTableWithoutTabRow() {
        obj(10, "T", SysObj.TYPE_TABLE, 0);
        assertSkipped(10, "no TAB$ row");
    }

    @Test
    void skipsBinaryTable() {
        obj(10, "T", SysObj.TYPE_TABLE, 0);
        tab(10, 0, 1L << 0);
        assertSkipped(10, "binary");
    }

    @Test
    void skipsIndexOnlyIot() {
        obj(10, "T", SysObj.TYPE_TABLE, 0);
        tab(10, 0, 1L << 6);
        assertSkipped(10, "index-organized");
    }

    @Test
    void skipsIotRowOverflow() {
        obj(10, "T", SysObj.TYPE_TABLE, 0);
        tab(10, 0, 1L << 7);
        assertSkipped(10, "index-organized");
    }

    @Test
    void skipsIotMappingTable() {
        obj(10, "T", SysObj.TYPE_TABLE, 0);
        tab(10, 1L << 29, 0);
        assertSkipped(10, "index-organized");
    }

    @Test
    void skipsTemporaryTable() {
        obj(10, "T", SysObj.TYPE_TABLE, 1L << 1);
        tab(10, 0, 0);
        assertSkipped(10, "temporary");
    }

    @Test
    void skipsSecondaryTable() {
        obj(10, "T", SysObj.TYPE_TABLE, 1L << 4);
        tab(10, 0, 0);
        assertSkipped(10, "temporary");
    }

    @Test
    void skipsInMemoryTemporaryTable() {
        obj(10, "T", SysObj.TYPE_TABLE, 1L << 5);
        tab(10, 0, 0);
        assertSkipped(10, "temporary");
    }

    @Test
    void skipsNestedTable() {
        obj(10, "T", SysObj.TYPE_TABLE, 0);
        tab(10, 0, 1L << 13);
        assertSkipped(10, "nested");
    }

    @Test
    void skipsTableWithDuplicateStoredColumnPosition() {
        table(10, "T");
        col("c1", 10, 1, "A");
        col("c2", 10, 1, "B");
        assertSkipped(10, "duplicate stored column position");
    }

    @Test
    void partitionObjectsFindTheirTableOnly() {
        table(10, "P");
        table(20, "Q");
        dict.put(new SysTabPart("p1", 12, 112, 10));
        dict.put(new SysTabPart("p2", 11, 111, 10));
        dict.put(new SysTabPart("p3", 21, 121, 20));

        TableMap map = build();

        TableDef p = map.find(10);
        assertEquals("P", p.name());
        assertSame(p, map.find(11));
        assertSame(p, map.find(12));
        assertEquals("Q", map.find(21).name());
        assertEquals(List.of(new TableDef.Segment(10, 1010), new TableDef.Segment(11, 111),
                new TableDef.Segment(12, 112)), p.segments());
        assertNull(map.find(999));
    }

    @Test
    void subpartitionObjectsFindTheirTableButNotTheMiddlePartition() {
        table(10, "P");
        table(20, "Q");
        dict.put(new SysTabComPart("cp1", 11, 0, 10));
        dict.put(new SysTabComPart("cp2", 21, 0, 20));
        dict.put(new SysTabSubPart("sp1", 12, 112, 11));
        dict.put(new SysTabSubPart("sp2", 22, 122, 21));

        TableMap map = build();

        TableDef p = map.find(10);
        assertSame(p, map.find(12));
        assertNull(map.find(11));
        assertEquals("Q", map.find(22).name());
        assertEquals(List.of(new TableDef.Segment(10, 1010), new TableDef.Segment(12, 112)), p.segments());
    }

    @Test
    void puttingSameRowIdReplacesRow() {
        table(10, "OLD");
        dict.put(new SysObj("o10", OWNER, 10, 10, "NEW", SysObj.TYPE_TABLE, 0));

        assertEquals(1, dict.objs().size());
        assertEquals(List.of("NEW"), build().tables().stream().map(TableDef::name).toList());
    }
}
