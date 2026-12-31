package io.redotap.output;

import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.Set;

/**
 * 내보낼 테이블. 소유자만 주면 그 소유자의 테이블 전부고, 테이블을 주면 그 테이블만이다.
 * 이름은 사전에 저장된 대로 대소문자까지 같아야 한다.
 */
public final class TableFilter {

    private final Set<String> owners;
    private final Set<String> tables;
    private boolean none;
    /** 고르지 않는 테이블("소유자.테이블"). */
    private final Set<String> never = new LinkedHashSet<>();

    /**
     * @param owners 대상 소유자
     * @param tables "소유자.테이블" 들. 비어 있으면 소유자의 테이블 전부
     */
    public TableFilter(Collection<String> owners, Collection<String> tables) {
        this.owners = new LinkedHashSet<>(owners);
        this.tables = new LinkedHashSet<>(tables);
    }

    public static TableFilter ofOwners(Collection<String> owners) {
        return new TableFilter(owners, Set.of());
    }

    /** 어떤 테이블도 고르지 않는다. 사전은 이 소유자들의 객체를 따라간다. */
    public static TableFilter none(Collection<String> owners) {
        TableFilter filter = new TableFilter(owners, Set.of());
        filter.none = true;
        return filter;
    }

    /** 대상 소유자. 사전은 이 소유자들의 객체를 전부 가진다. */
    public Set<String> owners() {
        return owners;
    }

    /** 지정한 테이블들. 비어 있으면 소유자의 전부다. */
    public Set<String> tables() {
        return tables;
    }

    /** 이 테이블은 조건에 맞아도 고르지 않게 한다. */
    public TableFilter without(String table) {
        never.add(table);
        return this;
    }

    public boolean wants(String owner, String name) {
        return !none && owners.contains(owner) && (tables.isEmpty() || tables.contains(owner + "." + name))
                && (never.isEmpty() || !never.contains(owner + "." + name));
    }
}
