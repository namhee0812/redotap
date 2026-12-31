package io.redotap.stream;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Pattern;

/**
 * 다시 시작할 때 필요한 상태를 읽는 DB 의 테이블에 행 하나로 둔다. 어느 노드에서 띄워도 같은 상태를 본다.
 * 테이블은 미리 만들어져 있어야 하고 여기서 만들거나 지우지 않는다.
 * 행은 이 프로세스가 마지막으로 적은 그대로일 때만 고친다. 다른 프로세스가 고쳤으면 쓰지 않고 오류를 낸다.
 */
public final class TableCheckpointStore implements Checkpoint.Store {

    private static final Pattern TABLE_NAME = Pattern.compile("[A-Za-z][A-Za-z0-9_$#]*(\\.[A-Za-z][A-Za-z0-9_$#]*)?");
    private static final long NONE = -1;
    private static final int UNIQUE_VIOLATED = 1;

    private final String url;
    private final String user;
    private final String password;
    private final String table;
    private final String name;
    private Connection kept;
    /** 테이블에 있는 행의 시작 시퀀스. 행이 없으면 NULL. */
    private Long stored;
    /** 일하는 쪽을 가리는 번호가 적힌 행과, 이 프로세스가 받은 번호. 가리지 않으면 NULL. */
    private String epochRow;
    private long epoch;

    /**
     * @param table 테이블 이름. 소유자를 붙여도 된다
     * @param name 행의 이름. 같은 테이블을 쓰는 여러 실행이 이것으로 나뉜다
     */
    public TableCheckpointStore(String url, String user, String password, String table, String name) {
        if (!validTable(table)) {
            throw new IllegalArgumentException("not a table name: " + table);
        }
        this.url = url;
        this.user = user;
        this.password = password;
        this.table = table;
        this.name = name;
    }

    /** 그 행의 번호가 epoch 일 때만 상태를 고치게 한다. 다른 실행이 이어받아 번호를 올린 뒤에는 고치지 못한다. */
    public TableCheckpointStore fencedBy(String epochRow, long epoch) {
        this.epochRow = epochRow;
        this.epoch = epoch;
        return this;
    }

    public static boolean validTable(String table) {
        return TABLE_NAME.matcher(table).matches();
    }

    /** 테이블을 조회할 수 있는지 본다. 없거나 권한이 없으면 SQLException. */
    public void check() throws SQLException {
        try (Connection conn = DriverManager.getConnection(url, user, password);
                PreparedStatement st = conn.prepareStatement("SELECT COUNT(*) FROM " + table + " WHERE NAME = ?")) {
            st.setString(1, name);
            try (ResultSet rs = st.executeQuery()) {
                rs.next();
            }
        }
    }

    private interface Work<T> {
        T run(Connection conn) throws SQLException, IOException;
    }

    /** 접속 하나를 잡아 두고 쓴다. 끊겨 있었으면 새로 맺어 한 번 더 해 본다. */
    private <T> T with(Work<T> work) throws IOException {
        SQLException first = null;
        for (int attempt = 0; attempt < 2; attempt++) {
            try {
                if (kept == null) {
                    kept = DriverManager.getConnection(url, user, password);
                    kept.setAutoCommit(false);
                }
                return work.run(kept);
            } catch (SQLException e) {
                drop();
                if (first == null) {
                    first = e;
                }
            }
        }
        throw new IOException("checkpoint table " + table + ": " + first.getMessage().strip(), first);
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

    @Override
    public synchronized Checkpoint.Saved load() throws IOException {
        Checkpoint.Saved saved = with(this::read);
        stored = saved == null ? null : saved.sequence();
        return saved;
    }

    private Checkpoint.Saved read(Connection conn) throws SQLException, IOException {
        try (PreparedStatement st = conn.prepareStatement("SELECT START_SEQUENCE, START_THREADS, DICTIONARY_SCN,"
                + " CONFIRMED_SCN, CONFIRMED_IDX FROM " + table + " WHERE NAME = ?")) {
            st.setString(1, name);
            try (ResultSet rs = st.executeQuery()) {
                if (!rs.next()) {
                    conn.commit();
                    return null;
                }
                long sequence = rs.getLong(1);
                Map<Integer, Long> threads = parseThreads(rs.getString(2));
                long dictionaryScn = rs.getLong(3);
                if (rs.wasNull()) {
                    dictionaryScn = NONE;
                }
                long scn = rs.getLong(4);
                Resume confirmed = rs.wasNull() ? null : new Resume(scn, rs.getLong(5));
                conn.commit();
                return new Checkpoint.Saved(sequence, threads, dictionaryScn, confirmed);
            }
        }
    }

    @Override
    public synchronized byte[] dictionary(long scn) throws IOException {
        return with(conn -> {
            try (PreparedStatement st = conn.prepareStatement("SELECT DICTIONARY FROM " + table
                    + " WHERE NAME = ? AND DICTIONARY_SCN = ?")) {
                st.setString(1, name);
                st.setLong(2, scn);
                try (ResultSet rs = st.executeQuery()) {
                    byte[] bytes = rs.next() ? rs.getBytes(1) : null;
                    conn.commit();
                    if (bytes == null) {
                        throw new IOException("checkpoint table " + table + " has no dictionary at SCN " + scn
                                + " in row " + name);
                    }
                    return bytes;
                }
            }
        });
    }

    @Override
    public synchronized void save(Checkpoint.Saved state, byte[] dictionary) throws IOException {
        with(conn -> {
            if (epochRow != null && !holdEpoch(conn)) {
                conn.rollback();
                throw new IOException("another redotap took over: epoch in row " + epochRow + " of table " + table
                        + " is not " + epoch + " any more");
            }
            int rows = stored == null ? insert(conn, state, dictionary) : update(conn, state, dictionary);
            if (rows == 1) {
                conn.commit();
            } else {
                conn.rollback();
                // 커밋은 됐는데 답을 못 받고 다시 온 것이면 행이 이미 적으려던 대로다.
                Checkpoint.Saved now = read(conn);
                if (now == null || now.sequence() != state.sequence() || now.dictionaryScn() != state.dictionaryScn()) {
                    throw new IOException("checkpoint row " + name + " in table " + table
                            + " was changed by another process: start sequence there is "
                            + (now == null ? "none" : Long.toString(now.sequence())) + ", expected " + stored);
                }
            }
            stored = state.sequence();
            return null;
        });
    }

    /** 번호 행을 이 트랜잭션이 끝날 때까지 잡아 둔다. 이어받는 쪽이 번호를 올리는 것과 이 저장이 겹치지 않는다. */
    private boolean holdEpoch(Connection conn) throws SQLException {
        try (PreparedStatement st = conn.prepareStatement("SELECT 1 FROM " + table
                + " WHERE NAME = ? AND START_SEQUENCE = ? FOR UPDATE")) {
            st.setString(1, epochRow);
            st.setLong(2, epoch);
            try (ResultSet rs = st.executeQuery()) {
                return rs.next();
            }
        }
    }

    private int insert(Connection conn, Checkpoint.Saved state, byte[] dictionary) throws SQLException {
        try (PreparedStatement st = conn.prepareStatement("INSERT INTO " + table + " (NAME, START_SEQUENCE, START_THREADS,"
                + " DICTIONARY_SCN, CONFIRMED_SCN, CONFIRMED_IDX, DICTIONARY, UPDATED)"
                + " VALUES (?, ?, ?, ?, ?, ?, ?, SYSTIMESTAMP)")) {
            st.setString(1, name);
            positions(st, 2, state);
            blob(st, 7, dictionary);
            return st.executeUpdate();
        } catch (SQLException e) {
            // 같은 이름의 행을 다른 프로세스가 먼저 넣었다.
            if (e.getErrorCode() == UNIQUE_VIOLATED) {
                return 0;
            }
            throw e;
        }
    }

    private int update(Connection conn, Checkpoint.Saved state, byte[] dictionary) throws SQLException {
        try (PreparedStatement st = conn.prepareStatement("UPDATE " + table + " SET START_SEQUENCE = ?, START_THREADS = ?,"
                + " DICTIONARY_SCN = ?, CONFIRMED_SCN = ?, CONFIRMED_IDX = ?, UPDATED = SYSTIMESTAMP"
                + (dictionary == null ? "" : ", DICTIONARY = ?") + " WHERE NAME = ? AND START_SEQUENCE = ?")) {
            int next = positions(st, 1, state);
            if (dictionary != null) {
                blob(st, next++, dictionary);
            }
            st.setString(next++, name);
            st.setLong(next, stored);
            return st.executeUpdate();
        }
    }

    /** 사전은 수십 KB 이상이라 바이트 배열로 묶지 않고 스트림으로 넘긴다. */
    private static void blob(PreparedStatement st, int at, byte[] bytes) throws SQLException {
        if (bytes == null) {
            st.setNull(at, Types.BLOB);
        } else {
            st.setBinaryStream(at, new ByteArrayInputStream(bytes), bytes.length);
        }
    }

    /** 위치 컬럼 다섯 개를 채우고 다음 자리 번호를 돌려준다. */
    private static int positions(PreparedStatement st, int at, Checkpoint.Saved state) throws SQLException {
        st.setLong(at++, state.sequence());
        st.setString(at++, formatThreads(state.threads()));
        if (state.dictionaryScn() == NONE) {
            st.setNull(at++, Types.NUMERIC);
        } else {
            st.setLong(at++, state.dictionaryScn());
        }
        if (state.confirmed() == null) {
            st.setNull(at++, Types.NUMERIC);
            st.setNull(at++, Types.NUMERIC);
        } else {
            st.setLong(at++, state.confirmed().scn());
            st.setLong(at++, state.confirmed().idx() == null ? 0 : state.confirmed().idx());
        }
        return at;
    }

    /** "1=55,2=71" 꼴. 스레드가 하나면 NULL. */
    static String formatThreads(Map<Integer, Long> threads) {
        if (threads == null) {
            return null;
        }
        StringBuilder text = new StringBuilder();
        for (Map.Entry<Integer, Long> e : new TreeMap<>(threads).entrySet()) {
            if (text.length() > 0) {
                text.append(',');
            }
            text.append(e.getKey()).append('=').append(e.getValue());
        }
        return text.toString();
    }

    static Map<Integer, Long> parseThreads(String text) throws IOException {
        if (text == null || text.isBlank()) {
            return null;
        }
        Map<Integer, Long> threads = new TreeMap<>();
        try {
            for (String part : text.split(",")) {
                int eq = part.indexOf('=');
                threads.put(Integer.parseInt(part.substring(0, eq).trim()), Long.parseLong(part.substring(eq + 1).trim()));
            }
        } catch (RuntimeException e) {
            throw new IOException("checkpoint row has start threads that cannot be read: " + text);
        }
        return threads;
    }
}
