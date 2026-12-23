package io.redotap.dict;

import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * DB 에서 읽은 사전 테이블의 행 모음. 행은 ROWID 로 구분한다.
 * 같은 ROWID 를 다시 넣으면 앞의 행을 바꾼다.
 */
public final class SysDictionary {

    private final long scn;
    private final Map<String, SysUser> users = new LinkedHashMap<>();
    private final Map<String, SysObj> objs = new LinkedHashMap<>();
    private final Map<String, SysTab> tabs = new LinkedHashMap<>();
    private final Map<String, SysCol> cols = new LinkedHashMap<>();
    private final Map<String, SysTabPart> tabParts = new LinkedHashMap<>();
    private final Map<String, SysTabComPart> tabComParts = new LinkedHashMap<>();
    private final Map<String, SysTabSubPart> tabSubParts = new LinkedHashMap<>();

    /** scn 은 이 행들을 읽은 시점. */
    public SysDictionary(long scn) {
        this.scn = scn;
    }

    public long scn() {
        return scn;
    }

    public void put(SysUser row) {
        users.put(row.rowId(), row);
    }

    public void put(SysObj row) {
        objs.put(row.rowId(), row);
    }

    public void put(SysTab row) {
        tabs.put(row.rowId(), row);
    }

    public void put(SysCol row) {
        cols.put(row.rowId(), row);
    }

    public void put(SysTabPart row) {
        tabParts.put(row.rowId(), row);
    }

    public void put(SysTabComPart row) {
        tabComParts.put(row.rowId(), row);
    }

    public void put(SysTabSubPart row) {
        tabSubParts.put(row.rowId(), row);
    }

    public Collection<SysUser> users() {
        return Collections.unmodifiableCollection(users.values());
    }

    public Collection<SysObj> objs() {
        return Collections.unmodifiableCollection(objs.values());
    }

    public Collection<SysTab> tabs() {
        return Collections.unmodifiableCollection(tabs.values());
    }

    public Collection<SysCol> cols() {
        return Collections.unmodifiableCollection(cols.values());
    }

    public Collection<SysTabPart> tabParts() {
        return Collections.unmodifiableCollection(tabParts.values());
    }

    public Collection<SysTabComPart> tabComParts() {
        return Collections.unmodifiableCollection(tabComParts.values());
    }

    public Collection<SysTabSubPart> tabSubParts() {
        return Collections.unmodifiableCollection(tabSubParts.values());
    }
}
