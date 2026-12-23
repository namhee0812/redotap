package io.redotap.dict;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

/**
 * DB 의 사전 테이블을 한 시점(SCN)으로 읽는다. 읽는 범위는 소유자 단위다.
 * 모든 조회가 같은 SCN 을 쓰므로 읽는 도중의 DDL 에 영향받지 않는다.
 */
public final class DictionaryLoader {

    private static final int FETCH_SIZE = 1000;
    // 플래그 컬럼은 64비트를 넘을 수 있어 아래 64비트만 읽는다.
    private static final String LOW64 = "18446744073709551616";

    private static final String SQL_USER = "SELECT U.ROWID, U.USER#, U.NAME FROM SYS.USER$ AS OF SCN ? U"
            // TYPE# 1 은 사용자다. 같은 테이블에 롤도 들어 있다.
            + " WHERE U.NAME = ? AND U.TYPE# = 1";
    private static final String SQL_OBJ = "SELECT O.ROWID, O.OWNER#, O.OBJ#, O.DATAOBJ#, O.NAME, O.TYPE#, MOD(O.FLAGS, " + LOW64 + ")"
            + " FROM SYS.OBJ$ AS OF SCN ? O WHERE O.OWNER# = ?";
    private static final String SQL_TAB = "SELECT T.ROWID, T.OBJ#, T.DATAOBJ#, T.TS#, T.CLUCOLS, MOD(T.FLAGS, " + LOW64 + "),"
            + " MOD(T.PROPERTY, " + LOW64 + ")"
            + " FROM SYS.OBJ$ AS OF SCN ? O JOIN SYS.TAB$ AS OF SCN ? T ON O.OBJ# = T.OBJ# WHERE O.OWNER# = ?";
    private static final String SQL_COL = "SELECT C.ROWID, C.OBJ#, C.COL#, C.SEGCOL#, C.INTCOL#, C.NAME, C.TYPE#, C.LENGTH,"
            + " C.PRECISION#, C.SCALE, C.CHARSETFORM, C.CHARSETID, C.NULL$, MOD(C.PROPERTY, " + LOW64 + ")"
            + " FROM SYS.OBJ$ AS OF SCN ? O JOIN SYS.COL$ AS OF SCN ? C ON O.OBJ# = C.OBJ# WHERE O.OWNER# = ?";
    private static final String SQL_TABPART = "SELECT P.ROWID, P.OBJ#, P.DATAOBJ#, P.BO#"
            + " FROM SYS.OBJ$ AS OF SCN ? O JOIN SYS.TABPART$ AS OF SCN ? P ON O.OBJ# = P.OBJ# WHERE O.OWNER# = ?";
    private static final String SQL_TABCOMPART = "SELECT P.ROWID, P.OBJ#, P.DATAOBJ#, P.BO#"
            + " FROM SYS.OBJ$ AS OF SCN ? O JOIN SYS.TABCOMPART$ AS OF SCN ? P ON O.OBJ# = P.OBJ# WHERE O.OWNER# = ?";
    private static final String SQL_TABSUBPART = "SELECT P.ROWID, P.OBJ#, P.DATAOBJ#, P.POBJ#"
            + " FROM SYS.OBJ$ AS OF SCN ? O JOIN SYS.TABSUBPART$ AS OF SCN ? P ON O.OBJ# = P.OBJ# WHERE O.OWNER# = ?";

    private DictionaryLoader() {
    }

    /** DB 의 현재 SCN. */
    public static long currentScn(Connection conn) throws SQLException {
        try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery("SELECT CURRENT_SCN FROM V$DATABASE")) {
            if (!rs.next()) {
                throw new SQLException("V$DATABASE returned no row");
            }
            return rs.getLong(1);
        }
    }

    /** DB 문자셋과 국가 문자셋의 Oracle 이름. */
    public record DbCharsets(String database, String national) {
    }

    public static DbCharsets charsets(Connection conn) throws SQLException {
        String database = null;
        String national = null;
        try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery("SELECT PARAMETER, VALUE"
                + " FROM NLS_DATABASE_PARAMETERS WHERE PARAMETER IN ('NLS_CHARACTERSET', 'NLS_NCHAR_CHARACTERSET')")) {
            while (rs.next()) {
                if (rs.getString(1).equals("NLS_CHARACTERSET")) {
                    database = rs.getString(2);
                } else {
                    national = rs.getString(2);
                }
            }
        }
        if (database == null || national == null) {
            throw new SQLException("NLS_DATABASE_PARAMETERS has no character set rows");
        }
        return new DbCharsets(database, national);
    }

    /**
     * owners 의 객체를 scn 시점으로 읽는다. owners 는 대소문자까지 같은 사용자 이름이다.
     * 없는 소유자는 건너뛰므로, 읽은 소유자는 결과의 users() 로 확인한다.
     */
    public static SysDictionary load(Connection conn, long scn, Collection<String> owners) throws SQLException {
        SysDictionary dict = new SysDictionary(scn);
        List<SysUser> users = new ArrayList<>();
        try (PreparedStatement st = conn.prepareStatement(SQL_USER)) {
            for (String owner : owners) {
                st.setLong(1, scn);
                st.setString(2, owner);
                try (ResultSet rs = st.executeQuery()) {
                    while (rs.next()) {
                        users.add(new SysUser(rs.getString(1), rs.getLong(2), rs.getString(3)));
                    }
                }
            }
        }
        for (SysUser user : users) {
            dict.put(user);
            query(conn, SQL_OBJ, 1, scn, user.user(), rs -> dict.put(new SysObj(rs.getString(1), rs.getLong(2),
                    rs.getLong(3), rs.getLong(4), rs.getString(5), rs.getInt(6), low64(rs, 7))));
            query(conn, SQL_TAB, 2, scn, user.user(), rs -> dict.put(new SysTab(rs.getString(1), rs.getLong(2),
                    rs.getLong(3), rs.getLong(4), rs.getInt(5), low64(rs, 6), low64(rs, 7))));
            query(conn, SQL_COL, 2, scn, user.user(), rs -> dict.put(new SysCol(rs.getString(1), rs.getLong(2),
                    rs.getInt(3), rs.getInt(4), rs.getInt(5), rs.getString(6), rs.getInt(7), rs.getInt(8),
                    intOrNone(rs, 9), intOrNone(rs, 10), rs.getInt(11), rs.getInt(12), rs.getInt(13) == 0,
                    low64(rs, 14))));
            query(conn, SQL_TABPART, 2, scn, user.user(), rs -> dict.put(new SysTabPart(rs.getString(1),
                    rs.getLong(2), rs.getLong(3), rs.getLong(4))));
            query(conn, SQL_TABCOMPART, 2, scn, user.user(), rs -> dict.put(new SysTabComPart(rs.getString(1),
                    rs.getLong(2), rs.getLong(3), rs.getLong(4))));
            query(conn, SQL_TABSUBPART, 2, scn, user.user(), rs -> dict.put(new SysTabSubPart(rs.getString(1),
                    rs.getLong(2), rs.getLong(3), rs.getLong(4))));
        }
        return dict;
    }

    /** DB 의 최소 보충 로깅 설정. YES, IMPLICIT, NO 중 하나다. */
    public static String minimalSupplementalLogging(Connection conn) throws SQLException {
        try (Statement st = conn.createStatement();
                ResultSet rs = st.executeQuery("SELECT SUPPLEMENTAL_LOG_DATA_MIN FROM V$DATABASE")) {
            if (!rs.next()) {
                throw new SQLException("V$DATABASE returned no row");
            }
            return rs.getString(1);
        }
    }

    /** redo 에서 변경을 따라가는 사전 테이블. 전부 SYS 소유다. */
    public static final String SYSTEM_OWNER = "SYS";
    public static final List<String> SYSTEM_TABLES = List.of("USER$", "OBJ$", "TAB$", "COL$",
            "TABPART$", "TABCOMPART$", "TABSUBPART$");

    private static final String SYSTEM_NAMES = "('USER$', 'OBJ$', 'TAB$', 'COL$', 'TABPART$', 'TABCOMPART$', 'TABSUBPART$')";
    private static final String SQL_SYSTEM_OBJ = "SELECT O.ROWID, O.OWNER#, O.OBJ#, O.DATAOBJ#, O.NAME, O.TYPE#,"
            + " MOD(O.FLAGS, " + LOW64 + ") FROM SYS.OBJ$ AS OF SCN ? O"
            + " WHERE O.OWNER# = ? AND O.TYPE# = 2 AND O.NAME IN " + SYSTEM_NAMES;
    private static final String SQL_SYSTEM_TAB = "SELECT T.ROWID, T.OBJ#, T.DATAOBJ#, T.TS#, T.CLUCOLS, MOD(T.FLAGS, " + LOW64
            + "), MOD(T.PROPERTY, " + LOW64 + ") FROM SYS.OBJ$ AS OF SCN ? O JOIN SYS.TAB$ AS OF SCN ? T ON O.OBJ# = T.OBJ#"
            + " WHERE O.OWNER# = ? AND O.TYPE# = 2 AND O.NAME IN " + SYSTEM_NAMES;
    private static final String SQL_SYSTEM_COL = "SELECT C.ROWID, C.OBJ#, C.COL#, C.SEGCOL#, C.INTCOL#, C.NAME, C.TYPE#,"
            + " C.LENGTH, C.PRECISION#, C.SCALE, C.CHARSETFORM, C.CHARSETID, C.NULL$, MOD(C.PROPERTY, " + LOW64 + ")"
            + " FROM SYS.OBJ$ AS OF SCN ? O JOIN SYS.COL$ AS OF SCN ? C ON O.OBJ# = C.OBJ#"
            + " WHERE O.OWNER# = ? AND O.TYPE# = 2 AND O.NAME IN " + SYSTEM_NAMES;

    /** 사전 테이블 자신의 정의를 dict 에 더한다. redo 에 찍힌 사전 테이블의 행을 풀 때 쓴다. */
    public static void loadSystemTables(Connection conn, SysDictionary dict) throws SQLException {
        long scn = dict.scn();
        SysUser sys = null;
        try (PreparedStatement st = conn.prepareStatement(SQL_USER)) {
            st.setLong(1, scn);
            st.setString(2, SYSTEM_OWNER);
            try (ResultSet rs = st.executeQuery()) {
                if (rs.next()) {
                    sys = new SysUser(rs.getString(1), rs.getLong(2), rs.getString(3));
                }
            }
        }
        if (sys == null) {
            throw new SQLException("user " + SYSTEM_OWNER + " not found in SYS.USER$");
        }
        dict.put(sys);
        query(conn, SQL_SYSTEM_OBJ, 1, scn, sys.user(), rs -> dict.put(new SysObj(rs.getString(1), rs.getLong(2),
                rs.getLong(3), rs.getLong(4), rs.getString(5), rs.getInt(6), low64(rs, 7))));
        query(conn, SQL_SYSTEM_TAB, 2, scn, sys.user(), rs -> dict.put(new SysTab(rs.getString(1), rs.getLong(2),
                rs.getLong(3), rs.getLong(4), rs.getInt(5), low64(rs, 6), low64(rs, 7))));
        query(conn, SQL_SYSTEM_COL, 2, scn, sys.user(), rs -> dict.put(new SysCol(rs.getString(1), rs.getLong(2),
                rs.getInt(3), rs.getInt(4), rs.getInt(5), rs.getString(6), rs.getInt(7), rs.getInt(8),
                intOrNone(rs, 9), intOrNone(rs, 10), rs.getInt(11), rs.getInt(12), rs.getInt(13) == 0,
                low64(rs, 14))));
    }

    private interface RowHandler {
        void accept(ResultSet rs) throws SQLException;
    }

    /** 앞의 scnBinds 개 자리에 scn 을, 그다음 자리에 user 를 묶어 실행한다. */
    private static void query(Connection conn, String sql, int scnBinds, long scn, long user, RowHandler handler)
            throws SQLException {
        try (PreparedStatement st = conn.prepareStatement(sql)) {
            st.setFetchSize(FETCH_SIZE);
            for (int i = 1; i <= scnBinds; i++) {
                st.setLong(i, scn);
            }
            st.setLong(scnBinds + 1, user);
            try (ResultSet rs = st.executeQuery()) {
                while (rs.next()) {
                    handler.accept(rs);
                }
            }
        }
    }

    private static long low64(ResultSet rs, int column) throws SQLException {
        BigDecimal v = rs.getBigDecimal(column);
        return v == null ? 0 : v.toBigInteger().longValue();
    }

    private static int intOrNone(ResultSet rs, int column) throws SQLException {
        int v = rs.getInt(column);
        return rs.wasNull() ? SysCol.NO_VALUE : v;
    }
}
