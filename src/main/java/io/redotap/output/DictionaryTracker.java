package io.redotap.output;

import io.redotap.common.RedoFormatException;
import io.redotap.dict.DictionaryLoader;
import io.redotap.dict.SysCol;
import io.redotap.dict.SysDictionary;
import io.redotap.dict.SysObj;
import io.redotap.dict.SysTab;
import io.redotap.dict.SysTabComPart;
import io.redotap.dict.SysTabPart;
import io.redotap.dict.SysTabSubPart;
import io.redotap.dict.SysUser;
import io.redotap.dict.TableDef;
import java.math.BigDecimal;
import java.nio.charset.Charset;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * redo 에 찍힌 사전 테이블의 행 변경을 메모리의 사전에 반영한다. 행은 ROWID 로 찾는다.
 * INSERT 는 새 행을 넣고, UPDATE 는 가진 행만 고치고, DELETE 는 지운다.
 */
public final class DictionaryTracker {

    private static final String ROWID_DIGITS = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
    private static final int USER_TYPE_USER = 1;

    private final SysDictionary dict;
    private final Charset charset;
    private final Set<String> owners;

    public long rowsInserted;
    public long rowsUpdated;
    public long rowsDeleted;
    /** 가진 행의 UPDATE 인데 보관하는 값이 그대로인 경우. */
    public long rowsUnchanged;
    /** 가지고 있지 않은 행의 UPDATE 나 DELETE. 읽지 않은 소유자의 객체면 정상이다. */
    public long rowsNotHeld;
    /** 사전에 반영하지 못한 행 변경. 0 이어야 한다. */
    public long rowsFailed;

    /** charset 은 DB 문자셋으로 사전의 이름 컬럼을 푸는 데 쓴다. owners 밖의 소유자에 딸린 행은 두지 않는다. */
    public DictionaryTracker(SysDictionary dict, Charset charset, Collection<String> owners) {
        this.dict = dict;
        this.charset = charset;
        this.owners = new HashSet<>(owners);
        this.owners.add(DictionaryLoader.SYSTEM_OWNER);
    }

    public static boolean isSystemTable(TableDef table) {
        return table.owner().equals(DictionaryLoader.SYSTEM_OWNER)
                && DictionaryLoader.SYSTEM_TABLES.contains(table.name());
    }

    /** 확장 ROWID 18자. 데이터 객체 번호 6자, 상대 파일 번호 3자, 블록 번호 6자, 행 번호 3자. */
    public static String rowId(long dataObj, long bdba, int slot) {
        StringBuilder out = new StringBuilder(18);
        base64(out, dataObj, 6);
        base64(out, bdba >>> 22, 3);
        base64(out, bdba & 0x3FFFFF, 6);
        base64(out, slot, 3);
        return out.toString();
    }

    private static void base64(StringBuilder out, long value, int digits) {
        for (int i = digits - 1; i >= 0; i--) {
            out.append(ROWID_DIGITS.charAt((int) ((value >>> (6 * i)) & 0x3F)));
        }
    }

    /** 한 트랜잭션의 행 변경 중 사전 테이블의 것을 반영한다. 사전이 바뀌었으면 true. */
    public boolean apply(List<RowChange> rows) {
        boolean changed = false;
        for (RowChange row : rows) {
            changed |= offer(row);
        }
        if (changed) {
            prune();
        }
        return changed;
    }

    /** 행 하나가 사전 테이블의 것이면 반영한다. 사전이 바뀌었으면 true 이고, 트랜잭션 끝에 {@link #prune} 을 불러야 한다. */
    public boolean offer(RowChange row) {
        if (!isSystemTable(row.table())) {
            return false;
        }
        try {
            return applyRow(row);
        } catch (RedoFormatException | RuntimeException e) {
            rowsFailed++;
            return false;
        }
    }

    /** 대상 소유자의 객체에 딸리지 않은 행을 지운다. 행이 들어오는 순서에 기대지 않으려고 트랜잭션 끝에 한다. */
    public void prune() {
        dict.removeIf(SysUser.class, u -> !owners.contains(u.name()));
        Set<Long> users = new HashSet<>();
        dict.users().forEach(u -> users.add(u.user()));
        dict.removeIf(SysObj.class, o -> !users.contains(o.owner()));
        Set<Long> objs = new HashSet<>();
        dict.objs().forEach(o -> objs.add(o.obj()));
        dict.removeIf(SysTab.class, t -> !objs.contains(t.obj()));
        dict.removeIf(SysCol.class, c -> !objs.contains(c.obj()));
        dict.removeIf(SysTabPart.class, p -> !objs.contains(p.obj()));
        dict.removeIf(SysTabComPart.class, p -> !objs.contains(p.obj()));
        dict.removeIf(SysTabSubPart.class, p -> !objs.contains(p.obj()));
    }

    private boolean applyRow(RowChange row) throws RedoFormatException {
        Class<?> kind = kindOf(row.table().name());
        String rowId = rowId(row.dataObj(), row.bdba(), row.slot());
        if (row.kind() == RowChange.Kind.DELETE) {
            if (!dict.remove(kind, rowId)) {
                rowsNotHeld++;
                return false;
            }
            rowsDeleted++;
            return true;
        }
        Object old = dict.get(kind, rowId);
        if (row.kind() == RowChange.Kind.UPDATE && old == null) {
            rowsNotHeld++;
            return false;
        }
        Values v = new Values(row);
        switch (row.table().name()) {
            case "USER$" -> {
                SysUser o = (SysUser) old;
                // 롤도 이 테이블에 있다. 사용자만 둔다.
                if (o == null && v.number("TYPE#", 0) != USER_TYPE_USER) {
                    return false;
                }
                dict.put(new SysUser(rowId, v.number("USER#", o == null ? 0 : o.user()),
                        v.text("NAME", o == null ? "" : o.name())));
            }
            case "OBJ$" -> {
                SysObj o = (SysObj) old;
                dict.put(new SysObj(rowId, v.number("OWNER#", o == null ? 0 : o.owner()),
                        v.number("OBJ#", o == null ? 0 : o.obj()), v.number("DATAOBJ#", o == null ? 0 : o.dataObj()),
                        v.text("NAME", o == null ? "" : o.name()), (int) v.number("TYPE#", o == null ? 0 : o.type()),
                        v.number("FLAGS", o == null ? 0 : o.flags())));
            }
            case "TAB$" -> {
                SysTab o = (SysTab) old;
                dict.put(new SysTab(rowId, v.number("OBJ#", o == null ? 0 : o.obj()),
                        v.number("DATAOBJ#", o == null ? 0 : o.dataObj()), v.number("TS#", o == null ? 0 : o.ts()),
                        (int) v.number("CLUCOLS", o == null ? 0 : o.cluCols()),
                        v.number("FLAGS", o == null ? 0 : o.flags()), v.number("PROPERTY", o == null ? 0 : o.property())));
            }
            case "COL$" -> {
                SysCol o = (SysCol) old;
                dict.put(new SysCol(rowId, v.number("OBJ#", o == null ? 0 : o.obj()),
                        (int) v.number("COL#", o == null ? 0 : o.col()), (int) v.number("SEGCOL#", o == null ? 0 : o.segCol()),
                        (int) v.number("INTCOL#", o == null ? 0 : o.intCol()), v.text("NAME", o == null ? "" : o.name()),
                        (int) v.number("TYPE#", o == null ? 0 : o.type()), (int) v.number("LENGTH", o == null ? 0 : o.length()),
                        (int) v.optional("PRECISION#", o == null ? SysCol.NO_VALUE : o.precision()),
                        (int) v.optional("SCALE", o == null ? SysCol.NO_VALUE : o.scale()),
                        (int) v.number("CHARSETFORM", o == null ? 0 : o.charsetForm()),
                        (int) v.number("CHARSETID", o == null ? 0 : o.charsetId()),
                        v.number("NULL$", o == null || o.nullable() ? 0 : 1) == 0,
                        v.number("PROPERTY", o == null ? 0 : o.property())));
            }
            case "TABPART$" -> {
                SysTabPart o = (SysTabPart) old;
                dict.put(new SysTabPart(rowId, v.number("OBJ#", o == null ? 0 : o.obj()),
                        v.number("DATAOBJ#", o == null ? 0 : o.dataObj()), v.number("BO#", o == null ? 0 : o.bo())));
            }
            case "TABCOMPART$" -> {
                SysTabComPart o = (SysTabComPart) old;
                dict.put(new SysTabComPart(rowId, v.number("OBJ#", o == null ? 0 : o.obj()),
                        v.number("DATAOBJ#", o == null ? 0 : o.dataObj()), v.number("BO#", o == null ? 0 : o.bo())));
            }
            case "TABSUBPART$" -> {
                SysTabSubPart o = (SysTabSubPart) old;
                dict.put(new SysTabSubPart(rowId, v.number("OBJ#", o == null ? 0 : o.obj()),
                        v.number("DATAOBJ#", o == null ? 0 : o.dataObj()), v.number("POBJ#", o == null ? 0 : o.pObj())));
            }
            default -> throw new RedoFormatException("not a tracked dictionary table: " + row.table().name());
        }
        if (old == null) {
            rowsInserted++;
        } else if (old.equals(dict.get(kind, rowId))) {
            // 보관하지 않는 컬럼만 바뀐 UPDATE 다. 통계 수집과 접속 시각 기록이 그렇다.
            rowsUnchanged++;
            return false;
        } else {
            rowsUpdated++;
        }
        return true;
    }

    private static Class<?> kindOf(String table) throws RedoFormatException {
        return switch (table) {
            case "USER$" -> SysUser.class;
            case "OBJ$" -> SysObj.class;
            case "TAB$" -> SysTab.class;
            case "COL$" -> SysCol.class;
            case "TABPART$" -> SysTabPart.class;
            case "TABCOMPART$" -> SysTabComPart.class;
            case "TABSUBPART$" -> SysTabSubPart.class;
            default -> throw new RedoFormatException("not a tracked dictionary table: " + table);
        };
    }

    /** 행 변경의 후 값을 컬럼 이름으로 읽는다. redo 에 없는 컬럼은 주어진 기존 값을 돌려준다. */
    private final class Values {
        private final RowChange row;

        Values(RowChange row) {
            this.row = row;
        }

        private byte[] raw(String column) {
            for (SysCol c : row.table().columns()) {
                if (c.name().equals(column)) {
                    return c.segCol() <= row.after().length ? row.after()[c.segCol() - 1] : null;
                }
            }
            throw new IllegalStateException("dictionary table " + row.table().name() + " has no column " + column);
        }

        /** NULL 은 0 으로 본다. 64비트를 넘는 값은 아래 64비트만 남긴다. */
        long number(String column, long current) throws RedoFormatException {
            byte[] v = raw(column);
            if (v == null) {
                return current;
            }
            return v.length == 0 ? 0 : new BigDecimal(ValueDecoder.number(v)).toBigInteger().longValue();
        }

        /** NULL 이면 값 없음 표시를 돌려준다. */
        long optional(String column, long current) throws RedoFormatException {
            byte[] v = raw(column);
            if (v == null) {
                return current;
            }
            return v.length == 0 ? SysCol.NO_VALUE : new BigDecimal(ValueDecoder.number(v)).toBigInteger().longValue();
        }

        String text(String column, String current) {
            byte[] v = raw(column);
            return v == null ? current : new String(v, charset);
        }
    }
}
