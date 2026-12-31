package io.redotap.stream;

import io.redotap.common.RedoFormatException;
import io.redotap.reader.AsmAccess;
import io.redotap.reader.RedoFile;
import java.io.IOException;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;

/**
 * DB 의 뷰에서 로그 파일을 찾는다. 부를 때마다 접속한다. 로그가 바뀔 때만 부르므로 잦지 않다.
 * 한 redo 스레드의 로그만 본다. 따로 정하지 않으면 스레드 1 이다.
 */
public final class DbLogFinder implements LogFinder {

    private static final String THIS_INCARNATION = "(SELECT RESETLOGS_CHANGE# FROM V$DATABASE)";
    private static final String SQL_SEQUENCE_OF = "SELECT MAX(SEQUENCE#) FROM ("
            + "SELECT SEQUENCE#, FIRST_CHANGE# FROM V$LOG WHERE THREAD# = 1 AND SEQUENCE# > 0"
            + " UNION SELECT SEQUENCE#, FIRST_CHANGE# FROM V$ARCHIVED_LOG WHERE THREAD# = 1 AND DELETED = 'NO'"
            + " AND NAME IS NOT NULL AND STANDBY_DEST = 'NO' AND RESETLOGS_CHANGE# = " + THIS_INCARNATION
            + ") WHERE FIRST_CHANGE# <= ?";
    private static final String SQL_CURRENT = "SELECT SEQUENCE# FROM V$LOG WHERE THREAD# = 1 AND STATUS = 'CURRENT'";
    private static final String SQL_OLDEST_OPEN = "SELECT NVL(MIN(START_SCN), 0) FROM V$TRANSACTION WHERE START_SCN > 0";
    private static final String SQL_ONLINE = "SELECT F.MEMBER FROM V$LOG L JOIN V$LOGFILE F ON F.GROUP# = L.GROUP#"
            + " WHERE L.THREAD# = 1 AND L.SEQUENCE# = ? AND F.TYPE = 'ONLINE' ORDER BY F.MEMBER";
    private static final String SQL_ARCHIVED = "SELECT NAME FROM V$ARCHIVED_LOG WHERE THREAD# = 1 AND SEQUENCE# = ?"
            + " AND DELETED = 'NO' AND NAME IS NOT NULL AND STANDBY_DEST = 'NO' AND RESETLOGS_CHANGE# = "
            + THIS_INCARNATION + " ORDER BY NAME";

    private static final String SQL_THREADS = "SELECT THREAD# FROM V$THREAD WHERE ENABLED <> 'DISABLED' ORDER BY THREAD#";
    private static final String SQL_OLDEST_OPEN_ALL = "SELECT NVL(MIN(START_SCN), 0) FROM GV$TRANSACTION WHERE START_SCN > 0";

    private static final String SQL_INSTANCE_NOW = "SELECT D.CURRENT_SCN FROM GV$DATABASE D JOIN GV$INSTANCE I ON I.INST_ID = D.INST_ID"
            + " WHERE I.THREAD# = 1 AND I.STATUS = 'OPEN'";
    private static final int ASK_TIMEOUT_SECONDS = 5;
    private static final String SQL_NOW = "SELECT CURRENT_SCN FROM V$DATABASE";
    private static final String SQL_THREAD_STATUS = "SELECT STATUS FROM V$THREAD WHERE THREAD# = 1";
    private static final String SQL_LOGS_FROM = "SELECT COUNT(*) FROM ("
            + "SELECT SEQUENCE# FROM V$LOG WHERE THREAD# = 1 AND SEQUENCE# >= ?"
            + " UNION ALL SELECT SEQUENCE# FROM V$ARCHIVED_LOG WHERE THREAD# = 1 AND SEQUENCE# >= ?"
            + " AND RESETLOGS_CHANGE# = " + THIS_INCARNATION + ")";

    private final String url;
    private final String user;
    private final String password;
    private final AsmAccess asm;
    private final int thread;
    /** 되풀이하는 조회에 쓰는 접속. 스레드가 여럿인 DB 의 한 스레드를 볼 때만 잡아 둔다. */
    private Connection kept;
    /** 스레드가 여럿인 DB 의 한 스레드를 보는 것인지. 그때는 열린 트랜잭션을 모든 인스턴스에서 찾는다. */
    private final boolean oneOfMany;

    /** asm 은 ASM 에 있는 로그를 읽을 접속. ASM 을 쓰지 않으면 NULL. */
    public DbLogFinder(String url, String user, String password, AsmAccess asm) {
        this(url, user, password, asm, 1, false);
    }

    private DbLogFinder(String url, String user, String password, AsmAccess asm, int thread, boolean oneOfMany) {
        this.url = url;
        this.user = user;
        this.password = password;
        this.asm = asm;
        this.thread = thread;
        this.oneOfMany = oneOfMany;
    }

    @Override
    public List<Integer> threads() throws SQLException {
        List<Integer> out = new ArrayList<>();
        try (Connection conn = DriverManager.getConnection(url, user, password);
                PreparedStatement st = conn.prepareStatement(SQL_THREADS);
                ResultSet rs = st.executeQuery()) {
            while (rs.next()) {
                out.add(rs.getInt(1));
            }
        }
        if (out.isEmpty()) {
            throw new SQLException("no enabled redo thread in V$THREAD");
        }
        return out;
    }

    /** ASM 을 쓰면 접속을 따로 하나 더 맺는다. */
    @Override
    public DbLogFinder forThread(int thread) {
        return new DbLogFinder(url, user, password, asm == null ? null : asm.another(), thread, true);
    }

    /** 답이 제때 오지 않으면 모르는 것으로 한다. 기동 중이거나 내려가는 인스턴스가 그렇다. */
    @Override
    public long instanceScn() {
        try (Connection conn = DriverManager.getConnection(url, user, password);
                PreparedStatement st = conn.prepareStatement(SQL_INSTANCE_NOW.replace("I.THREAD# = 1", "I.THREAD# = " + thread))) {
            st.setQueryTimeout(ASK_TIMEOUT_SECONDS);
            try (ResultSet rs = st.executeQuery()) {
                return rs.next() ? rs.getLong(1) : -1;
            }
        } catch (SQLException e) {
            return -1;
        }
    }

    /** 조회 순서가 뜻을 만든다. 현재 SCN 을 먼저 읽고, 그 뒤에 닫혔는지와 남은 로그가 없는지를 본다. */
    @Override
    public long closedScn(long sequence) throws SQLException {
        return polled(conn -> closedScn(conn, sequence));
    }

    private long closedScn(Connection conn, long sequence) throws SQLException {
        long now;
        try (PreparedStatement st = conn.prepareStatement(SQL_NOW); ResultSet rs = st.executeQuery()) {
            rs.next();
            now = rs.getLong(1);
        }
        try (PreparedStatement st = conn.prepareStatement(ofThread(SQL_THREAD_STATUS)); ResultSet rs = st.executeQuery()) {
            if (!rs.next() || !"CLOSED".equals(rs.getString(1))) {
                return -1;
            }
        }
        try (PreparedStatement st = conn.prepareStatement(ofThread(SQL_LOGS_FROM))) {
            st.setLong(1, sequence);
            st.setLong(2, sequence);
            try (ResultSet rs = st.executeQuery()) {
                rs.next();
                return rs.getLong(1) == 0 ? now : -1;
            }
        }
    }

    private interface Query<T> {
        T run(Connection conn) throws SQLException;
    }

    /**
     * 로그를 기다리며 되풀이하는 조회를 돌린다. 스레드가 여럿인 DB 에서는 접속 하나를 잡아 두고 쓴다.
     * 한 인스턴스가 내려가는 동안에는 새 접속이 수십 초 걸려, 그때마다 새로 맺으면 닫힌 스레드를 알아채지 못한다.
     * 잡아 둔 접속이 끊겨 있었으면 새로 맺어 한 번 더 해 본다.
     */
    private <T> T polled(Query<T> query) throws SQLException {
        if (!oneOfMany) {
            try (Connection conn = DriverManager.getConnection(url, user, password)) {
                return query.run(conn);
            }
        }
        if (kept != null) {
            try {
                return query.run(kept);
            } catch (SQLException e) {
                drop();
            }
        }
        kept = DriverManager.getConnection(url, user, password);
        try {
            return query.run(kept);
        } catch (SQLException e) {
            drop();
            throw e;
        }
    }

    private void drop() {
        Connection conn = kept;
        kept = null;
        if (conn != null) {
            try {
                conn.close();
            } catch (SQLException e) {
                // 이미 끊긴 접속이다.
            }
        }
    }

    private String ofThread(String sql) {
        return sql.replace("THREAD# = 1", "THREAD# = " + thread);
    }

    /** 뷰가 준 이름이 + 로 시작하면 ASM 에서, 아니면 파일로 읽는다. */
    @Override
    public RedoFile open(Path path) throws IOException, RedoFormatException {
        String name = path.toString();
        if (!AsmAccess.isAsmName(name)) {
            return RedoFile.open(path);
        }
        if (asm == null) {
            throw new IOException(name + " is in ASM and asm.url is not set");
        }
        return RedoFile.open(asm.open(name));
    }

    @Override
    public void release() {
        drop();
        if (asm != null) {
            asm.close();
        }
    }

    /** ASM 에 있는 온라인 로그 멤버 수. */
    public long asmMembers() throws SQLException {
        try (Connection conn = DriverManager.getConnection(url, user, password);
                PreparedStatement st = conn.prepareStatement("SELECT COUNT(*) FROM V$LOGFILE WHERE MEMBER LIKE '+%'");
                ResultSet rs = st.executeQuery()) {
            rs.next();
            return rs.getLong(1);
        }
    }

    @Override
    public long sequenceOf(long scn) throws SQLException {
        try (Connection conn = DriverManager.getConnection(url, user, password);
                PreparedStatement st = conn.prepareStatement(ofThread(SQL_SEQUENCE_OF))) {
            st.setLong(1, scn);
            try (ResultSet rs = st.executeQuery()) {
                rs.next();
                long sequence = rs.getLong(1);
                if (rs.wasNull()) {
                    throw new SQLException("no online or archived log" + (oneOfMany ? " of thread " + thread : "") + " holds SCN " + scn);
                }
                return sequence;
            }
        }
    }

    @Override
    public long currentSequence() throws SQLException {
        try (Connection conn = DriverManager.getConnection(url, user, password);
                PreparedStatement st = conn.prepareStatement(ofThread(SQL_CURRENT));
                ResultSet rs = st.executeQuery()) {
            if (!rs.next()) {
                throw new SQLException("no current log" + (oneOfMany ? " of thread " + thread : "") + " in V$LOG");
            }
            return rs.getLong(1);
        }
    }

    @Override
    public long oldestOpenScn() throws SQLException {
        try (Connection conn = DriverManager.getConnection(url, user, password);
                PreparedStatement st = conn.prepareStatement(oneOfMany ? SQL_OLDEST_OPEN_ALL : SQL_OLDEST_OPEN);
                ResultSet rs = st.executeQuery()) {
            rs.next();
            return rs.getLong(1);
        }
    }

    @Override
    public List<Path> find(long sequence) throws SQLException {
        return polled(conn -> find(conn, sequence));
    }

    private List<Path> find(Connection conn, long sequence) throws SQLException {
        List<Path> out = new ArrayList<>();
        for (String sql : new String[] {SQL_ONLINE, SQL_ARCHIVED}) {
            try (PreparedStatement st = conn.prepareStatement(ofThread(sql))) {
                st.setLong(1, sequence);
                try (ResultSet rs = st.executeQuery()) {
                    while (rs.next()) {
                        out.add(Path.of(rs.getString(1)));
                    }
                }
            }
        }
        return out;
    }
}
