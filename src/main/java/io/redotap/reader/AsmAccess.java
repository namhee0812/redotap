package io.redotap.reader;

import io.redotap.common.RedoFormatException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.NoSuchFileException;
import java.sql.CallableStatement;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Types;
import java.util.Properties;

/**
 * ASM 인스턴스에 접속해 그 안의 redo 로그를 읽는다. 접속 하나를 계속 쓰고, 오류가 나면 버린 뒤 다음에 다시 접속한다.
 * 마지막으로 연 로그는 닫지 않고 두었다가 같은 이름을 다시 열 때 그대로 쓴다. 쓰이고 있는 로그의 끝을 되풀이해 볼 때
 * 여닫는 호출을 없애려는 것이다. 다른 이름을 열거나 {@link #close()} 를 부르면 닫는다.
 * 한 번에 한 스레드만 쓴다.
 */
public final class AsmAccess implements AutoCloseable {

    // 읽은 내용을 RAW 하나로 받는다. 이보다 길게 청하면 ASM 이 내부 오류를 낸다.
    private static final int MAX_READ_BYTES = 32767;
    // 한 번 다녀올 때 같이 보내는 read 호출 수. 같은 서버에서는 이보다 늘려도 빨라지지 않았다.
    private static final int READS_PER_TRIP = 4;
    // ORA-15173: 디렉토리에 그 이름이 없다. ORA-15056 에 딸려 온다.
    private static final String NOT_FOUND = "ORA-15173";

    private final String url;
    private final Properties login = new Properties();
    private Connection conn;
    private Source kept;

    public AsmAccess(String url, String user, String password) {
        this.url = url;
        login.setProperty("user", user);
        login.setProperty("password", password);
        login.setProperty("internal_logon", "sysdba");
    }

    /** 같은 계정으로 따로 접속하는 것을 하나 더 만든다. 읽는 스레드마다 하나씩 쓴다. */
    public AsmAccess another() {
        return new AsmAccess(url, login.getProperty("user"), login.getProperty("password"));
    }

    /** ASM 안의 이름인지. 디스크 그룹 이름은 + 로 시작한다. */
    public static boolean isAsmName(String name) {
        return name.startsWith("+");
    }

    /** 접속되는지 확인한다. */
    public synchronized void check() throws SQLException {
        connection();
    }

    /** name 의 로그를 읽기로 연다. 그 이름이 없으면 NoSuchFileException. */
    public synchronized BlockSource open(String name) throws IOException, RedoFormatException {
        if (kept != null && kept.owner == conn && kept.name.equals(name)) {
            return kept;
        }
        try {
            Connection c = connection();
            release();
            long type;
            long blocks;
            int blockSize;
            try (CallableStatement st = c.prepareCall("{call dbms_diskgroup.getfileattr(?, ?, ?, ?)}")) {
                st.setString(1, name);
                st.registerOutParameter(2, Types.NUMERIC);
                st.registerOutParameter(3, Types.NUMERIC);
                st.registerOutParameter(4, Types.NUMERIC);
                st.execute();
                type = st.getLong(2);
                blocks = st.getLong(3);
                blockSize = st.getInt(4);
            }
            if (blockSize != 512 && blockSize != 1024 && blockSize != 4096) {
                throw new RedoFormatException("block size " + blockSize + " of " + name + " is not 512, 1024 or 4096");
            }
            long handle;
            try (CallableStatement st = c.prepareCall("{call dbms_diskgroup.open(?, 'r', ?, ?, ?, ?, ?)}")) {
                st.setString(1, name);
                st.setLong(2, type);
                st.setInt(3, blockSize);
                st.registerOutParameter(4, Types.NUMERIC);
                st.registerOutParameter(5, Types.NUMERIC);
                st.registerOutParameter(6, Types.NUMERIC);
                st.execute();
                handle = st.getLong(4);
            }
            Source source = new Source(name, handle, blockSize, blocks);
            try {
                ByteBuffer block1 = ByteBuffer.allocate(blockSize);
                if (source.read(1, block1) < blockSize) {
                    throw new RedoFormatException("file is too short: " + name + " (" + blocks + " blocks)");
                }
                source.byteOrder = RedoFileHeader.byteOrderOfBlock1(block1);
                kept = source;
                return source;
            } catch (IOException | RedoFormatException | RuntimeException e) {
                kept = source;
                release();
                throw e;
            }
        } catch (SQLException e) {
            throw failed(name, e);
        }
    }

    /** 열어 둔 로그를 닫고 접속을 끊는다. 다음에 열 때 다시 접속한다. */
    @Override
    public synchronized void close() {
        release();
        drop();
    }

    /** 열어 둔 로그를 닫는다. */
    private void release() {
        Source source = kept;
        kept = null;
        if (source == null || source.owner != conn || conn == null) {
            return;
        }
        try (CallableStatement st = conn.prepareCall("{call dbms_diskgroup.close(?)}")) {
            st.setLong(1, source.handle);
            st.execute();
        } catch (SQLException e) {
            drop();
        }
    }

    private Connection connection() throws SQLException {
        if (conn == null) {
            conn = DriverManager.getConnection(url, login);
        }
        return conn;
    }

    private void drop() {
        if (conn != null) {
            try {
                conn.close();
            } catch (SQLException e) {
                // 버리는 접속이다.
            }
            conn = null;
        }
        kept = null;
    }

    /** 이름이 없다는 오류가 아니면 접속을 버린다. 핸들은 접속과 함께 사라진다. */
    private IOException failed(String name, SQLException e) {
        String message = String.valueOf(e.getMessage());
        if (message.contains(NOT_FOUND)) {
            return new NoSuchFileException(name);
        }
        drop();
        return new IOException("cannot read " + name + " from ASM: " + message.strip().lines().findFirst().orElse(""), e);
    }

    private final class Source implements BlockSource {

        private final String name;
        private final long handle;
        private final int blockSize;
        private final long blocks;
        private final Connection owner;
        private ByteOrder byteOrder;

        Source(String name, long handle, int blockSize, long blocks) {
            this.name = name;
            this.handle = handle;
            this.blockSize = blockSize;
            this.blocks = blocks;
            this.owner = conn;
        }

        @Override
        public String name() {
            return name;
        }

        @Override
        public int blockSize() {
            return blockSize;
        }

        @Override
        public long blockCount() {
            return blocks;
        }

        @Override
        public ByteOrder byteOrder() {
            return byteOrder;
        }

        @Override
        public long endBlock() {
            return blocks + 1;
        }

        @Override
        public int read(long block, ByteBuffer dst) throws IOException {
            if (block < 1 || dst.remaining() % blockSize != 0) {
                throw new IllegalArgumentException("block " + block + ", " + dst.remaining() + " bytes");
            }
            synchronized (AsmAccess.this) {
                if (conn != owner) {
                    throw new IOException("cannot read " + name + " from ASM: the connection was closed");
                }
                long left = Math.min(dst.remaining() / blockSize, endBlock() - block);
                int perCall = MAX_READ_BYTES / blockSize;
                int total = 0;
                try (CallableStatement many = left >= (long) perCall * READS_PER_TRIP ? prepare(READS_PER_TRIP) : null;
                        CallableStatement one = prepare(1)) {
                    while (left > 0) {
                        // 가득 찬 호출 여러 개가 남았으면 한 번 다녀올 때 같이 보낸다.
                        boolean together = many != null && left >= (long) perCall * READS_PER_TRIP;
                        CallableStatement st = together ? many : one;
                        int reads = together ? READS_PER_TRIP : 1;
                        int count = (int) Math.min(perCall, left);
                        for (int i = 0; i < reads; i++) {
                            st.setLong(i * 4 + 1, handle);
                            st.setLong(i * 4 + 2, block + (long) i * count);
                            st.setInt(i * 4 + 3, count * blockSize);
                        }
                        st.execute();
                        for (int i = 0; i < reads; i++) {
                            byte[] bytes = st.getBytes(i * 4 + 4);
                            if (bytes == null || bytes.length != count * blockSize) {
                                throw new IOException("cannot read " + name + " from ASM: asked " + count * blockSize
                                        + " bytes at block " + block + ", got " + (bytes == null ? 0 : bytes.length));
                            }
                            dst.put(bytes);
                            total += bytes.length;
                            block += count;
                            left -= count;
                        }
                    }
                } catch (SQLException e) {
                    throw failed(name, e);
                }
                return total;
            }
        }

        /** read 호출 reads 개를 한 번에 보내는 문장. 호출마다 인자 4개가 차례로 놓인다. */
        private CallableStatement prepare(int reads) throws SQLException {
            CallableStatement st = owner.prepareCall("begin " + "dbms_diskgroup.read(?, ?, ?, ?); ".repeat(reads) + "end;");
            for (int i = 0; i < reads; i++) {
                st.registerOutParameter(i * 4 + 3, Types.NUMERIC);
                st.registerOutParameter(i * 4 + 4, Types.VARBINARY);
            }
            return st;
        }

        /** 닫지 않는다. 같은 이름을 다시 열 때 쓰도록 둔다. */
        @Override
        public void close() {
        }
    }
}
