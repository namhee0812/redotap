package io.redotap.cli;

import io.redotap.dict.DictionaryLoader;
import io.redotap.dict.SysCol;
import io.redotap.dict.SysDictionary;
import io.redotap.dict.SysUser;
import io.redotap.dict.TableDef;
import io.redotap.dict.TableMap;
import java.io.BufferedOutputStream;
import java.io.PrintStream;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.List;

/** dict 명령. DB 의 사전을 읽어 테이블 표를 탭 구분 줄로 출력한다. */
public final class DictCommand {

    private DictCommand() {
    }

    /** scn 이 NULL 이면 DB 의 현재 SCN 으로 읽는다. 종료 코드를 돌려준다. */
    public static int run(String url, String user, String password, List<String> owners, Long scn, PrintStream out,
            PrintStream err) {
        SysDictionary dict;
        try (Connection conn = DriverManager.getConnection(url, user, password)) {
            long at = scn != null ? scn : DictionaryLoader.currentScn(conn);
            dict = DictionaryLoader.load(conn, at, owners);
        } catch (SQLException e) {
            err.println("error: " + e.getMessage());
            return Outcome.EXIT_ERROR;
        }
        TableMap map = TableMap.build(dict, (owner, name) -> true);
        // 줄이 많아 버퍼를 거친다. out 은 닫지 않고 flush 만 한다.
        PrintStream buffered = new PrintStream(new BufferedOutputStream(out, 1 << 16), false);
        print(dict, map, buffered);
        buffered.flush();

        return checkOwners(dict, owners, err);
    }

    /** 사전에 없는 소유자를 오류로 내고 종료 코드를 돌려준다. */
    static int checkOwners(SysDictionary dict, List<String> owners, PrintStream err) {
        List<String> found = dict.users().stream().map(SysUser::name).toList();
        int code = Outcome.EXIT_OK;
        for (String owner : owners) {
            if (!found.contains(owner)) {
                err.println("error: owner not found: " + owner);
                code = Outcome.EXIT_ERROR;
            }
        }
        return code;
    }

    private static void print(SysDictionary dict, TableMap map, PrintStream out) {
        line(out, "scn", dict.scn());
        for (SysUser u : dict.users()) {
            line(out, "owner", u.name(), u.user());
        }
        for (TableDef t : map.tables()) {
            line(out, "table", t.owner(), t.name(), t.obj(), t.dataObj(), yesNo(t.clustered()), t.cluCols(),
                    t.columns().size(), t.segments().size());
            for (TableDef.Segment s : t.segments()) {
                line(out, "segment", t.owner(), t.name(), s.obj(), s.dataObj());
            }
            for (SysCol c : t.columns()) {
                line(out, "column", t.owner(), t.name(), c.segCol(), c.col(), c.intCol(), c.type(), c.length(),
                        number(c.precision()), number(c.scale()), c.charsetForm(), c.charsetId(), yesNo(c.nullable()),
                        marks(c), c.name());
            }
        }
        for (TableMap.Skipped s : map.skipped()) {
            line(out, "skipped", s.owner(), s.name(), s.obj(), s.reason());
        }
        line(out, "dict_users", dict.users().size());
        line(out, "dict_objs", dict.objs().size());
        line(out, "dict_tabs", dict.tabs().size());
        line(out, "dict_cols", dict.cols().size());
        line(out, "dict_tab_parts", dict.tabParts().size());
        line(out, "dict_tab_com_parts", dict.tabComParts().size());
        line(out, "dict_tab_sub_parts", dict.tabSubParts().size());
        line(out, "dict_tables", map.tables().size());
        line(out, "dict_skipped", map.skipped().size());
    }

    private static void line(PrintStream out, String kind, Object... values) {
        StringBuilder b = new StringBuilder(kind);
        for (Object v : values) {
            b.append('\t').append(v);
        }
        out.println(b);
    }

    private static String yesNo(boolean value) {
        return value ? "Y" : "N";
    }

    private static String number(int value) {
        return value == SysCol.NO_VALUE ? "-" : Integer.toString(value);
    }

    private static String marks(SysCol c) {
        StringBuilder b = new StringBuilder();
        if (c.isHidden()) {
            b.append('H');
        }
        if (c.isUnused()) {
            b.append('U');
        }
        if (c.isAdded()) {
            b.append('A');
        }
        if (c.isGuard()) {
            b.append('G');
        }
        if (c.isStoredAsLob()) {
            b.append('L');
        }
        if (c.isSystemGenerated()) {
            b.append('S');
        }
        if (c.isLengthInChars()) {
            b.append('C');
        }
        return b.isEmpty() ? "-" : b.toString();
    }
}
