package io.redotap.output;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.redotap.dict.SysCol;
import io.redotap.dict.SysDictionary;
import io.redotap.dict.SysObj;
import io.redotap.dict.SysTab;
import io.redotap.dict.SysUser;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.Test;

class TableFilterTest {

    @Test
    void ownersAloneTakeEveryTableOfTheirs() {
        TableFilter filter = TableFilter.ofOwners(List.of("APP"));
        assertTrue(filter.wants("APP", "A"));
        assertTrue(filter.wants("APP", "B"));
        assertFalse(filter.wants("HR", "A"));
    }

    @Test
    void listedTablesAreTheOnlyOnesTaken() {
        TableFilter filter = new TableFilter(List.of("APP", "HR"), List.of("APP.A"));
        assertTrue(filter.wants("APP", "A"));
        assertFalse(filter.wants("APP", "B"));
        assertFalse(filter.wants("HR", "A"));
        assertFalse(filter.wants("APP", "a"));
    }

    @Test
    void pipelineReportsListedTablesThatTheDictionaryDoesNotHave() {
        SysDictionary dict = new SysDictionary(1);
        dict.put(new SysUser("u", 100, "APP"));
        dict.put(new SysObj("o", 100, 500, 501, "A", SysObj.TYPE_TABLE, 0));
        dict.put(new SysTab("t", 500, 501, 4, 0, 0, 0));
        dict.put(new SysCol("c", 500, 1, 1, 1, "C1", 1, 10, SysCol.NO_VALUE, SysCol.NO_VALUE, 1, 873, true, 0));
        RowPipeline rows = new RowPipeline(dict, StandardCharsets.UTF_8, new TableFilter(List.of("APP"), List.of("APP.A", "APP.GONE")));
        assertEquals(List.of("APP.GONE"), rows.missingTables());
    }
}
