package io.redotap.dict;

import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * DB 에서 읽은 사전 테이블의 행 모음. 행은 종류와 ROWID 로 구분한다.
 * 같은 ROWID 를 다시 넣으면 앞의 행을 바꾼다.
 */
public final class SysDictionary {

    private final long scn;
    private final Map<Class<?>, Map<String, Object>> rows = new HashMap<>();

    /** scn 은 이 행들을 읽은 시점. */
    public SysDictionary(long scn) {
        this.scn = scn;
    }

    public long scn() {
        return scn;
    }

    private Map<String, Object> of(Class<?> kind) {
        return rows.computeIfAbsent(kind, k -> new LinkedHashMap<>());
    }

    public void put(SysUser row) {
        of(SysUser.class).put(row.rowId(), row);
    }

    public void put(SysObj row) {
        of(SysObj.class).put(row.rowId(), row);
    }

    public void put(SysTab row) {
        of(SysTab.class).put(row.rowId(), row);
    }

    public void put(SysCol row) {
        of(SysCol.class).put(row.rowId(), row);
    }

    public void put(SysTabPart row) {
        of(SysTabPart.class).put(row.rowId(), row);
    }

    public void put(SysTabComPart row) {
        of(SysTabComPart.class).put(row.rowId(), row);
    }

    public void put(SysTabSubPart row) {
        of(SysTabSubPart.class).put(row.rowId(), row);
    }

    /** kind 종류의 행을 ROWID 로 찾는다. 없으면 NULL. */
    public <T> T get(Class<T> kind, String rowId) {
        return kind.cast(of(kind).get(rowId));
    }

    /** 지운 행이 있었으면 true. */
    public boolean remove(Class<?> kind, String rowId) {
        return of(kind).remove(rowId) != null;
    }

    /** drop 이 참인 행을 지운다. */
    public <T> void removeIf(Class<T> kind, java.util.function.Predicate<T> drop) {
        of(kind).values().removeIf(row -> drop.test(kind.cast(row)));
    }

    @SuppressWarnings("unchecked")
    private <T> Collection<T> all(Class<T> kind) {
        return (Collection<T>) Collections.unmodifiableCollection(of(kind).values());
    }

    public Collection<SysUser> users() {
        return all(SysUser.class);
    }

    public Collection<SysObj> objs() {
        return all(SysObj.class);
    }

    public Collection<SysTab> tabs() {
        return all(SysTab.class);
    }

    public Collection<SysCol> cols() {
        return all(SysCol.class);
    }

    public Collection<SysTabPart> tabParts() {
        return all(SysTabPart.class);
    }

    public Collection<SysTabComPart> tabComParts() {
        return all(SysTabComPart.class);
    }

    public Collection<SysTabSubPart> tabSubParts() {
        return all(SysTabSubPart.class);
    }
}
