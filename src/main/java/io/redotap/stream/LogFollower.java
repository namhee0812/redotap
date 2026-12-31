package io.redotap.stream;

import io.redotap.common.RedoFormatException;
import io.redotap.common.Scn;
import io.redotap.parser.Lwn;
import io.redotap.parser.LwnReader;
import io.redotap.reader.BlockCursor;
import io.redotap.reader.BlockStatus;
import io.redotap.reader.RedoFile;
import io.redotap.reader.RedoFileHeader;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.sql.SQLException;

/**
 * redo 로그를 시퀀스 순서로 이어 읽어 완성된 묶음을 차례로 넘긴다. 쓰이고 있는 로그의 끝에 닿으면 새로 쓰이기를 기다리고,
 * 로그가 닫히면 다음 시퀀스로 넘어간다.
 */
final class LogFollower {

    /** 읽은 것을 받는 쪽. */
    interface Handler {
        /**
         * 읽을 로그를 열 때마다 부른다. 같은 로그를 다시 열 때도 부른다.
         *
         * @return 다른 시퀀스부터 읽어야 하면 그 시퀀스, 아니면 -1
         */
        long open(long sequence, RedoFileHeader header) throws IOException, RedoFormatException, SQLException;

        /** 완성된 묶음 하나. block 은 그 묶음이 시작하는 블록이다. */
        void lwn(long sequence, long block, Lwn lwn) throws IOException, RedoFormatException;

        /** 다음에 읽을 묶음이 sequence 의 block 에서 시작할 때, 읽지 않고 끝낼지. 로그를 한 번 연 뒤부터 묻는다. */
        boolean stop(long sequence, long block);

        /** 읽을 차례인 sequence 의 로그가 아직 없다. 기다리는 동안 확인할 때마다 부른다. */
        default void missing(long sequence) throws IOException, SQLException {
        }

        /**
         * 쓰이고 있는 로그를 끝까지 읽었는데 새 묶음이 없었다. 확인할 때마다 부른다.
         * partial 이면 쓰이다 만 묶음이 있어 완성되기를 기다리는 중이다.
         */
        default void quiet(long sequence, boolean partial) throws IOException, SQLException {
        }
    }

    private final LogFinder finder;
    private final PrintStream log;
    private final long pollMillis;

    /** pollMillis 는 로그 끝에서 새 redo 를 다시 확인하기까지 쉬는 시간이다. */
    LogFollower(LogFinder finder, PrintStream log, long pollMillis) {
        this.finder = finder;
        this.log = log;
        this.pollMillis = pollMillis;
    }

    /** sequence 의 로그부터 읽는다. handler 가 끝내라고 하면 돌아오고, 스레드가 인터럽트되면 InterruptedException 이다. */
    void follow(long sequence, Handler handler) throws IOException, RedoFormatException, SQLException, InterruptedException {
        try {
            read(sequence, handler);
        } finally {
            finder.release();
        }
    }

    private void read(long sequence, Handler handler) throws IOException, RedoFormatException, SQLException, InterruptedException {
        long block = RedoFile.FIRST_DATA_BLOCK;
        Path path = null;
        boolean opened = false;
        while (true) {
            if (opened && handler.stop(sequence, block)) {
                return;
            }
            boolean progress = false;
            boolean closed = false;
            boolean partial = false;
            if (path == null) {
                path = locate(sequence);
            }
            if (path != null) {
                try (RedoFile file = finder.open(path)) {
                    RedoFileHeader header = file.header();
                    // 온라인 로그가 다음 시퀀스로 재사용됐으면 아카이브된 것을 다시 찾는다. 읽던 블록부터 이어 읽는다.
                    if (header.sequence() != sequence) {
                        path = null;
                    } else {
                        long other = handler.open(sequence, header);
                        if (other >= 0) {
                            sequence = other;
                            path = null;
                            continue;
                        }
                        opened = true;
                        if (handler.stop(sequence, block)) {
                            return;
                        }
                        BlockCursor cursor = file.cursor(block);
                        LwnReader reader = new LwnReader(cursor);
                        for (Lwn lwn = reader.next(); lwn != null; lwn = reader.next()) {
                            progress = true;
                            handler.lwn(sequence, block, lwn);
                            block = reader.nextLwnBlock();
                            if (handler.stop(sequence, block)) {
                                return;
                            }
                        }
                        // 완성된 묶음까지만 처리했다. 다음에는 그 뒤부터 다시 읽는다.
                        block = reader.nextLwnBlock();
                        partial = reader.partial();
                        if (cursor.stopStatus() == BlockStatus.OVERWRITTEN) {
                            path = null;
                        } else {
                            closed = header.nextScn() != Scn.NONE;
                        }
                    }
                } catch (NoSuchFileException e) {
                    path = null;
                }
            }
            if (closed && !progress) {
                // 닫힌 로그를 한 번 더 읽어도 새 것이 없었다. 다 읽은 것이다.
                if (partial) {
                    throw new RedoFormatException("sequence " + sequence + " ends in the middle of an lwn at block " + block);
                }
                sequence++;
                block = RedoFile.FIRST_DATA_BLOCK;
                path = null;
                log.println("moving to sequence " + sequence);
            } else if (!progress) {
                if (path == null) {
                    handler.missing(sequence);
                } else if (!closed) {
                    handler.quiet(sequence, partial);
                }
                Thread.sleep(pollMillis);
            }
            if (Thread.interrupted()) {
                throw new InterruptedException();
            }
        }
    }

    /**
     * 맨 처음 읽을 시퀀스. scn 보다 먼저 시작해 아직 열려 있는 트랜잭션이 있으면 그것이 시작한 로그다.
     * 그 로그가 없으면 requested 부터 읽고, 그 트랜잭션은 잡지 못한다고 적는다.
     */
    long firstSequence(long scn, long requested) throws SQLException {
        long oldest = finder.oldestOpenScn();
        if (oldest == 0 || oldest >= scn) {
            return requested;
        }
        long earlier;
        try {
            earlier = finder.sequenceOf(oldest);
        } catch (SQLException e) {
            log.println("a transaction is open since SCN " + oldest + " and its log is not available, reading from sequence "
                    + requested + ": transactions that began before it are not captured");
            return requested;
        }
        if (earlier < requested) {
            log.println("a transaction is open since SCN " + oldest + ", reading from sequence " + earlier);
            return earlier;
        }
        return requested;
    }

    /** 헤더의 시퀀스가 맞는 첫 후보. 없으면 NULL. */
    private Path locate(long sequence) throws SQLException {
        for (Path candidate : finder.find(sequence)) {
            try (RedoFile file = finder.open(candidate)) {
                if (file.header().sequence() == sequence) {
                    return candidate;
                }
            } catch (IOException | RedoFormatException e) {
                // 다음 후보를 본다. 지워진 아카이브나 재사용 중인 온라인 로그가 그렇다.
            }
        }
        return null;
    }
}
