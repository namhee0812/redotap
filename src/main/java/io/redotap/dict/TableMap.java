package io.redotap.dict;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiPredicate;

/** redo 의 객체 번호로 추출 대상 테이블을 찾는 표. 파티션과 서브파티션의 번호도 그 테이블을 가리킨다. */
public final class TableMap {

    /** 필터에는 맞지만 표에 넣지 않은 테이블. */
    public record Skipped(String owner, String name, long obj, String reason) {
    }

    private final List<TableDef> tables;
    private final List<Skipped> skipped;
    private final Map<Long, TableDef> byObj;

    private TableMap(List<TableDef> tables, List<Skipped> skipped, Map<Long, TableDef> byObj) {
        this.tables = Collections.unmodifiableList(tables);
        this.skipped = Collections.unmodifiableList(skipped);
        this.byObj = byObj;
    }

    /** filter 는 (소유자, 테이블 이름)을 받아 추출 대상인지 답한다. */
    public static TableMap build(SysDictionary dict, BiPredicate<String, String> filter) {
        Map<Long, SysUser> users = new HashMap<>();
        dict.users().forEach(u -> users.put(u.user(), u));
        Map<Long, SysTab> tabs = new HashMap<>();
        dict.tabs().forEach(t -> tabs.put(t.obj(), t));
        Map<Long, List<SysCol>> cols = new HashMap<>();
        dict.cols().forEach(c -> cols.computeIfAbsent(c.obj(), k -> new ArrayList<>()).add(c));
        Map<Long, List<SysTabPart>> parts = new HashMap<>();
        dict.tabParts().forEach(p -> parts.computeIfAbsent(p.bo(), k -> new ArrayList<>()).add(p));
        Map<Long, List<SysTabComPart>> comParts = new HashMap<>();
        dict.tabComParts().forEach(p -> comParts.computeIfAbsent(p.bo(), k -> new ArrayList<>()).add(p));
        Map<Long, List<SysTabSubPart>> subParts = new HashMap<>();
        dict.tabSubParts().forEach(p -> subParts.computeIfAbsent(p.pObj(), k -> new ArrayList<>()).add(p));

        List<TableDef> tables = new ArrayList<>();
        List<Skipped> skipped = new ArrayList<>();
        for (SysObj o : dict.objs()) {
            if (!o.isTable() || o.isDropped()) {
                continue;
            }
            SysUser user = users.get(o.owner());
            if (user == null || !filter.test(user.name(), o.name())) {
                continue;
            }
            SysTab tab = tabs.get(o.obj());
            String reason = skipReason(o, tab);
            List<SysCol> columns = reason != null ? List.of() : storedColumns(cols.getOrDefault(o.obj(), List.of()));
            if (reason == null && columns == null) {
                reason = "duplicate stored column position";
            }
            if (reason != null) {
                skipped.add(new Skipped(user.name(), o.name(), o.obj(), reason));
                continue;
            }
            List<TableDef.Segment> segments = new ArrayList<>();
            segments.add(new TableDef.Segment(o.obj(), tab.dataObj()));
            for (SysTabPart p : parts.getOrDefault(o.obj(), List.of())) {
                segments.add(new TableDef.Segment(p.obj(), p.dataObj()));
            }
            for (SysTabComPart cp : comParts.getOrDefault(o.obj(), List.of())) {
                for (SysTabSubPart sp : subParts.getOrDefault(cp.obj(), List.of())) {
                    segments.add(new TableDef.Segment(sp.obj(), sp.dataObj()));
                }
            }
            segments.sort(Comparator.comparingLong(TableDef.Segment::obj));
            tables.add(new TableDef(user.name(), o.name(), o.obj(), tab.dataObj(), tab.isClustered(), tab.cluCols(),
                    columns, segments));
        }
        tables.sort(Comparator.comparing(TableDef::owner).thenComparing(TableDef::name));
        skipped.sort(Comparator.comparing(Skipped::owner).thenComparing(Skipped::name));

        Map<Long, TableDef> byObj = new HashMap<>();
        for (TableDef t : tables) {
            for (TableDef.Segment s : t.segments()) {
                TableDef other = byObj.put(s.obj(), t);
                if (other != null) {
                    throw new IllegalStateException("object " + s.obj() + " belongs to both " + other.fullName()
                            + " and " + t.fullName());
                }
            }
        }
        return new TableMap(tables, skipped, byObj);
    }

    private static String skipReason(SysObj o, SysTab tab) {
        if (tab == null) {
            return "no TAB$ row";
        }
        if (tab.isBinary()) {
            return "binary";
        }
        if (tab.isIot()) {
            return "index-organized";
        }
        if (o.isTemporary()) {
            return "temporary";
        }
        if (tab.isNested()) {
            return "nested";
        }
        return null;
    }

    /** 행에 저장되는 컬럼을 저장 순서로 돌려준다. 같은 자리의 컬럼이 둘이면 NULL. */
    private static List<SysCol> storedColumns(List<SysCol> all) {
        List<SysCol> stored = new ArrayList<>();
        Set<Integer> positions = new HashSet<>();
        for (SysCol c : all) {
            if (c.segCol() == 0) {
                continue;
            }
            if (!positions.add(c.segCol())) {
                return null;
            }
            stored.add(c);
        }
        stored.sort(Comparator.comparingInt(SysCol::segCol));
        return stored;
    }

    /** 표에 든 객체 번호 전부. 파티션과 서브파티션의 번호도 들어 있다. */
    public Set<Long> objs() {
        return Collections.unmodifiableSet(byObj.keySet());
    }

    /** obj 가 추출 대상 테이블(또는 그 파티션)이 아니면 NULL. */
    public TableDef find(long obj) {
        return byObj.get(obj);
    }

    public List<TableDef> tables() {
        return tables;
    }

    public List<Skipped> skipped() {
        return skipped;
    }
}
