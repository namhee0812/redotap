package io.redotap.stream;

import java.io.PrintStream;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

/**
 * 같은 상태를 쓰는 실행 가운데 하나만 일하게 한다. 상태를 두는 테이블의 행 하나에 잠금을 걸고, 건 쪽이 일한다.
 * 잠금은 접속이 살아 있는 동안만 유지되므로 일하던 쪽이 죽으면 기다리던 쪽이 잡는다.
 * 잡을 때마다 번호를 올려 적는다. 상태를 고치는 쪽은 그 번호가 자기 것일 때만 고치므로, 밀려난 쪽이 뒤늦게 덮어쓰지 못한다.
 * 번호 행에는 잡은 쪽의 주소도 같이 적는다. 밖에서 그 행을 읽으면 지금 일하는 쪽에 붙을 주소를 안다.
 */
public final class ActiveLock {

    private static final int RESOURCE_BUSY = 54;
    private static final int UNIQUE_VIOLATED = 1;
    private static final long POLL_MILLIS = 3000;
    /** 기다리던 쪽은 잠금이 이만큼 떨어진 두 시점에 모두 비어 있어야 잡는다. 접속만 잃은 쪽이 다시 잡을 틈이다. */
    private static final long SETTLE_MILLIS = 2000;
    private static final long PING_MILLIS = 1000;
    /** 접속을 잃은 뒤 이만큼은 다시 잡아 본다. */
    private static final long RETAKE_MILLIS = 20_000;
    private static final int SPARE_TRIES = 6;

    private final String url;
    private final String user;
    private final String password;
    private final String table;
    private final String lockRow;
    private final String epochRow;
    private final String address;
    private final PrintStream log;
    private Connection held;
    /** 잠금을 건 접속과 다른 인스턴스에 맺어 둔 접속. 그 인스턴스가 내려갈 때 바로 다시 잡는 데 쓴다. 없으면 NULL. */
    private Connection spare;
    private long epoch;

    /**
     * @param name 상태 행의 이름. 잠금과 번호는 이 이름에 접미사를 붙인 행에 둔다
     * @param address 받는 쪽이 이 서버에 붙을 주소. "호스트:포트"
     */
    public ActiveLock(String url, String user, String password, String table, String name, String address,
            PrintStream log) {
        this.url = url;
        this.user = user;
        this.password = password;
        this.table = table;
        this.lockRow = name + ".lock";
        this.epochRow = name + ".epoch";
        this.address = address;
        this.log = log;
    }

    public String epochRow() {
        return epochRow;
    }

    /** 잡은 번호. acquire 뒤에만 뜻이 있다. */
    public long epoch() {
        return epoch;
    }

    /** 잠금을 잡을 때까지 기다린다. 잡으면 번호를 올려 적고 돌아온다. */
    public void acquire() throws SQLException, InterruptedException {
        ensureRows();
        boolean waited = false;
        Connection conn = null;
        while (held == null) {
            try {
                if (conn == null) {
                    conn = open();
                }
                if (tryLock(conn)) {
                    if (!waited) {
                        held = conn;
                        break;
                    }
                    conn.rollback();
                    Thread.sleep(SETTLE_MILLIS);
                    if (tryLock(conn)) {
                        held = conn;
                        break;
                    }
                } else if (!waited) {
                    waited = true;
                    log.println("another redotap holds the lock " + lockRow + " in " + table + ", waiting as standby");
                }
            } catch (SQLException e) {
                close(conn);
                conn = null;
                if (!waited) {
                    waited = true;
                    log.println("lock " + lockRow + " cannot be checked (" + e.getMessage().strip() + "), trying again");
                }
            }
            Thread.sleep(POLL_MILLIS);
        }
        try (Connection other = open(); PreparedStatement st = other.prepareStatement("UPDATE " + table
                + " SET START_SEQUENCE = START_SEQUENCE + 1, START_THREADS = ?, UPDATED = SYSTIMESTAMP WHERE NAME = ?")) {
            st.setString(1, address);
            st.setString(2, epochRow);
            st.executeUpdate();
            epoch = readEpoch(other);
            other.commit();
        }
        log.println((waited ? "took the lock " : "holding the lock ") + lockRow + " in " + table + ", epoch " + epoch
                + ", advertised as " + address);
        openSpare();
    }

    /** 잠금을 건 접속을 지켜본다. 접속을 잃고 다시 잡지 못하면 lost 를 부르고 끝난다. */
    public void watch(Runnable lost) {
        Thread watcher = new Thread(() -> {
            try {
                while (true) {
                    Thread.sleep(PING_MILLIS);
                    if (!alive(held) && !retake()) {
                        lost.run();
                        return;
                    }
                }
            } catch (InterruptedException e) {
                // 서버가 끝나는 중이다.
            }
        }, "redotap-lock");
        watcher.setDaemon(true);
        watcher.start();
    }

    /** 잠금을 건 접속이 끊겼다. 다른 접속으로 다시 잡는다. 다른 실행이 잡았거나 그사이 번호가 바뀌었으면 false. */
    private boolean retake() throws InterruptedException {
        log.println("the connection holding the lock " + lockRow + " is lost, taking the lock again");
        close(held);
        held = null;
        Connection conn = spare;
        spare = null;
        long until = System.nanoTime() + RETAKE_MILLIS * 1_000_000L;
        while (System.nanoTime() < until) {
            try {
                if (conn == null) {
                    conn = open();
                }
                if (!tryLock(conn)) {
                    log.println("another redotap holds the lock " + lockRow + " now");
                    close(conn);
                    return false;
                }
                long now = readEpoch(conn);
                if (now != epoch) {
                    log.println("the lock " + lockRow + " was held by another redotap meanwhile, epoch " + now + " is not " + epoch);
                    close(conn);
                    return false;
                }
                held = conn;
                log.println("took the lock " + lockRow + " again, epoch " + epoch);
                openSpare();
                return true;
            } catch (SQLException e) {
                close(conn);
                conn = null;
                Thread.sleep(PING_MILLIS);
            }
        }
        log.println("the lock " + lockRow + " could not be taken again in " + RETAKE_MILLIS / 1000 + " seconds");
        return false;
    }

    private Connection open() throws SQLException {
        Connection conn = DriverManager.getConnection(url, user, password);
        conn.setAutoCommit(false);
        return conn;
    }

    private boolean tryLock(Connection conn) throws SQLException {
        try (PreparedStatement st = conn.prepareStatement("SELECT NAME FROM " + table + " WHERE NAME = ? FOR UPDATE NOWAIT")) {
            st.setString(1, lockRow);
            try (ResultSet rs = st.executeQuery()) {
                if (!rs.next()) {
                    throw new SQLException("lock row " + lockRow + " is missing in " + table);
                }
                return true;
            }
        } catch (SQLException e) {
            if (e.getErrorCode() == RESOURCE_BUSY) {
                return false;
            }
            throw e;
        }
    }

    private long readEpoch(Connection conn) throws SQLException {
        try (PreparedStatement st = conn.prepareStatement("SELECT START_SEQUENCE FROM " + table + " WHERE NAME = ?")) {
            st.setString(1, epochRow);
            try (ResultSet rs = st.executeQuery()) {
                if (!rs.next()) {
                    throw new SQLException("epoch row " + epochRow + " is missing in " + table);
                }
                return rs.getLong(1);
            }
        }
    }

    private void ensureRows() throws SQLException {
        try (Connection conn = open()) {
            for (String row : new String[] {lockRow, epochRow}) {
                try (PreparedStatement st = conn.prepareStatement("INSERT INTO " + table
                        + " (NAME, START_SEQUENCE, UPDATED) VALUES (?, 0, SYSTIMESTAMP)")) {
                    st.setString(1, row);
                    st.executeUpdate();
                    conn.commit();
                } catch (SQLException e) {
                    conn.rollback();
                    if (e.getErrorCode() != UNIQUE_VIOLATED) {
                        throw e;
                    }
                }
            }
        }
    }

    /** 잠금을 건 접속과 다른 인스턴스에 붙은 접속을 하나 맺어 둔다. 인스턴스가 하나뿐이면 두지 않는다. */
    private void openSpare() {
        close(spare);
        spare = null;
        try {
            String mine = instance(held);
            for (int i = 0; i < SPARE_TRIES; i++) {
                Connection conn = open();
                if (!instance(conn).equals(mine)) {
                    spare = conn;
                    return;
                }
                close(conn);
            }
        } catch (SQLException e) {
            // 없어도 된다. 잃었을 때 새로 맺어 잡는다.
        }
    }

    private static String instance(Connection conn) throws SQLException {
        try (Statement st = conn.createStatement();
                ResultSet rs = st.executeQuery("SELECT SYS_CONTEXT('USERENV', 'INSTANCE') FROM DUAL")) {
            rs.next();
            return String.valueOf(rs.getString(1));
        }
    }

    private static boolean alive(Connection conn) {
        try (Statement st = conn.createStatement()) {
            st.setQueryTimeout(3);
            try (ResultSet rs = st.executeQuery("SELECT 1 FROM DUAL")) {
                return rs.next();
            }
        } catch (SQLException e) {
            return false;
        }
    }

    private static void close(Connection conn) {
        if (conn != null) {
            try {
                conn.close();
            } catch (SQLException e) {
                // 이미 끊긴 접속이다.
            }
        }
    }
}
