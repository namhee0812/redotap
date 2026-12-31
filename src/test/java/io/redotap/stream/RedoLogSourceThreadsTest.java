package io.redotap.stream;

import static io.redotap.testutil.RedoFileBuilder.concat;
import static io.redotap.testutil.RedoFileBuilder.lwnRecord;
import static io.redotap.testutil.RowRedo.ascii;
import static io.redotap.testutil.RowRedo.kdoDelete;
import static io.redotap.testutil.RowRedo.kdoInsert;
import static io.redotap.testutil.RowRedo.suppHead;
import static io.redotap.testutil.TxRedo.begin;
import static io.redotap.testutil.TxRedo.commit;
import static io.redotap.testutil.TxRedo.rowWith;
import static io.redotap.testutil.TxRedo.undoWith;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.redotap.common.RedoFormatException;
import io.redotap.common.Scn;
import io.redotap.dict.DictionaryLoader.DbCharsets;
import io.redotap.dict.SysCol;
import io.redotap.dict.SysDictionary;
import io.redotap.dict.SysObj;
import io.redotap.dict.SysTab;
import io.redotap.dict.SysUser;
import io.redotap.output.MessageBuilder.Message;
import io.redotap.output.TableFilter;
import io.redotap.testutil.RedoFileBuilder;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** redo 스레드가 둘인 DB 를 읽는 경로. 스레드 1 은 시퀀스 10, 스레드 2 는 시퀀스 7 에서 시작한다. */
class RedoLogSourceThreadsTest {

    private static final long OBJ = 500;
    private static final long BDBA = 0x01000010L;
    private static final int WHOLE = 0x2C;

    @TempDir
    Path dir;

    private final Map<String, List<Path>> files = new ConcurrentHashMap<>();
    private final List<Long> loadedAt = new ArrayList<>();
    private final List<String> received = new ArrayList<>();
    private final ByteArrayOutputStream logBytes = new ByteArrayOutputStream();
    /** 0 이상이면 스레드 2 가 닫혀 있고, 시퀀스 8 부터의 로그가 없을 때 이 값을 DB 의 현재 SCN 으로 답한다. */
    private volatile long closedNow = -1;
    /** 0 이상이면 스레드 2 의 인스턴스가 열려 있고 현재 SCN 을 이 값으로 답한다. */
    private volatile long instanceNow = -1;

    private static SysDictionary dictionary(long scn) {
        SysDictionary dict = new SysDictionary(scn);
        dict.put(new SysUser("u", 100, "APP"));
        dict.put(new SysObj("o", 100, OBJ, OBJ + 1, "T", SysObj.TYPE_TABLE, 0));
        dict.put(new SysTab("t", OBJ, OBJ + 1, 4, 0, 0, 0));
        for (int i = 1; i <= 2; i++) {
            dict.put(new SysCol("c" + i, OBJ, i, i, i, "C" + i, 1, 10, SysCol.NO_VALUE, SysCol.NO_VALUE, 1, 873, true, 0));
        }
        return dict;
    }

    private LogFinder ofThread(int thread) {
        return new LogFinder() {
            @Override
            public long sequenceOf(long scn) {
                return thread == 1 ? 10 : 7;
            }

            @Override
            public long currentSequence() {
                return thread == 1 ? 10 : 7;
            }

            @Override
            public long oldestOpenScn() {
                return 0;
            }

            @Override
            public List<Path> find(long sequence) {
                return files.getOrDefault(thread + "/" + sequence, List.of());
            }

            @Override
            public long instanceScn() {
                return thread == 2 ? instanceNow : -1;
            }

            @Override
            public long closedScn(long sequence) {
                return thread == 2 && sequence == 8 ? closedNow : -1;
            }
        };
    }

    private final LogFinder finder = new LogFinder() {
        @Override
        public List<Integer> threads() {
            return List.of(1, 2);
        }

        @Override
        public LogFinder forThread(int thread) {
            return ofThread(thread);
        }

        @Override
        public long sequenceOf(long scn) {
            throw new IllegalStateException("asked without a thread");
        }

        @Override
        public long currentSequence() {
            throw new IllegalStateException("asked without a thread");
        }

        @Override
        public long oldestOpenScn() {
            throw new IllegalStateException("asked without a thread");
        }

        @Override
        public List<Path> find(long sequence) {
            throw new IllegalStateException("asked without a thread");
        }
    };

    private final DictionarySource dictionaries = new DictionarySource() {
        @Override
        public SysDictionary load(long scn) {
            loadedAt.add(scn);
            return dictionary(scn);
        }

        @Override
        public DbCharsets charsets() {
            return new DbCharsets("AL32UTF8", "AL16UTF16");
        }
    };

    private static void lwn(RedoFileBuilder b, long scn, byte[]... vectors) {
        b.startBlock().add(lwnRecord(scn, 1, 1, 1, 1, scn, concat(vectors)));
    }

    /** 시작, INSERT 하나, 커밋이 scn, scn+1, scn+2 에 있는 트랜잭션. usn 으로 스레드의 것을 가른다. */
    private static void tx(RedoFileBuilder b, int usn, long scn, int sqn) {
        lwn(b, scn, begin(usn, 3, sqn));
        lwn(b, scn + 1, undoWith(usn, 3, sqn, OBJ, kdoDelete(3, BDBA, sqn), suppHead(WHOLE, 0, 1, 1, BDBA, sqn)),
                rowWith(2, kdoInsert(2, BDBA, WHOLE, 2, sqn), ascii("a"), ascii("b")));
        lwn(b, scn + 2, commit(usn, 3, sqn, 0));
    }

    private void write(RedoFileBuilder b, int thread, long sequence, long firstScn) throws IOException {
        write(b, thread, sequence, firstScn, Scn.NONE);
    }

    private void write(RedoFileBuilder b, int thread, long sequence, long firstScn, long nextScn) throws IOException {
        Path path = b.write(dir.resolve("t" + thread + "s" + sequence), sequence, firstScn, nextScn);
        files.computeIfAbsent(thread + "/" + sequence, s -> new ArrayList<>()).add(path);
    }

    /** 두 스레드에 커밋이 번갈아 있다. 마지막 묶음은 다른 스레드의 앞선 것을 내보내게 하는 것이다. */
    private void twoThreads() throws IOException {
        RedoFileBuilder one = new RedoFileBuilder();
        tx(one, 2, 1010, 1);
        tx(one, 2, 1030, 2);
        lwn(one, 1050, begin(2, 3, 9));
        write(one, 1, 10, 1000);
        RedoFileBuilder two = new RedoFileBuilder();
        tx(two, 4, 1020, 1);
        tx(two, 4, 1040, 2);
        lwn(two, 1050, begin(4, 3, 9));
        write(two, 2, 7, 1005);
    }

    private Checkpoint checkpoint() throws IOException {
        return new Checkpoint(dir.resolve("chk").resolve("test.chk"));
    }

    private void run(Checkpoint checkpoint, Resume from, int want) throws Exception {
        RedoLogSource source = new RedoLogSource(finder, dictionaries, checkpoint, TableFilter.ofOwners(List.of("APP")),
                new PrintStream(logBytes, true), 20, null);
        Thread runner = Thread.currentThread();
        Thread watchdog = new Thread(() -> {
            try {
                Thread.sleep(10_000);
                runner.interrupt();
            } catch (InterruptedException e) {
                // 제때 끝났다.
            }
        });
        watchdog.start();
        try {
            source.run(from, new MessageSource.Sink() {
                @Override
                public void send(Message message) {
                    received.add(Long.toString(message.cScn()));
                    if (received.size() == want) {
                        runner.interrupt();
                    }
                }

                @Override
                public void restartPoint(Checkpoint.Restart point) {
                }
            });
        } catch (InterruptedException e) {
            // 멈추라고 한 것이다.
        } finally {
            watchdog.interrupt();
            watchdog.join();
            Thread.interrupted();
        }
        assertEquals(want, received.size(), "log: " + logBytes);
    }

    @Test
    void commitsOfTwoThreadsComeOutInScnOrder() throws Exception {
        twoThreads();
        Checkpoint checkpoint = checkpoint();
        run(checkpoint, new Resume(1005, 0L), 12);
        assertEquals(List.of("1012", "1012", "1012", "1022", "1022", "1022", "1032", "1032", "1032", "1042", "1042", "1042"),
                received);
        // 사전은 두 스레드의 첫 로그가 모두 시작한 뒤의 시점으로 읽는다.
        assertEquals(List.of(1005L), loadedAt);
        Checkpoint.Restart saved = checkpoint().restart();
        assertEquals(Map.of(1, 10L, 2, 7L), saved.threads());
        assertEquals(1005, saved.scn());
        assertTrue(logBytes.toString().contains("reading redo threads from sequences {1=10, 2=7}"), logBytes.toString());
    }

    @Test
    void restartReadsEachThreadFromItsSavedSequenceWithTheSavedDictionary() throws Exception {
        twoThreads();
        Checkpoint checkpoint = checkpoint();
        run(checkpoint, new Resume(1005, 0L), 12);
        received.clear();
        loadedAt.clear();
        run(checkpoint(), new Resume(1022, 2L), 6);
        assertEquals(List.of("1032", "1032", "1032", "1042", "1042", "1042"), received);
        assertEquals(List.of(), loadedAt);
    }

    @Test
    void aRestartPointOfOneThreadIsRefused() throws Exception {
        twoThreads();
        Checkpoint checkpoint = checkpoint();
        checkpoint.restart(new Checkpoint.Restart(10, 1000, io.redotap.dict.DictionaryCodec.encode(dictionary(1000), 1000)));
        RedoLogSource source = new RedoLogSource(finder, dictionaries, checkpoint, TableFilter.ofOwners(List.of("APP")),
                new PrintStream(logBytes, true), 20, null);
        assertThrows(RedoFormatException.class, () -> source.run(new Resume(1005, 0L), null));
    }

    /** 스레드 2 는 SCN 1025 에서 닫혔고, 스레드 1 은 그 뒤로도 커밋한다. */
    private void secondThreadClosed() throws IOException {
        RedoFileBuilder one = new RedoFileBuilder();
        tx(one, 2, 1010, 1);
        tx(one, 2, 1030, 2);
        tx(one, 2, 1060, 3);
        write(one, 1, 10, 1000);
        RedoFileBuilder two = new RedoFileBuilder();
        tx(two, 4, 1020, 1);
        write(two, 2, 7, 1005, 1025);
    }

    @Test
    void aClosedThreadDoesNotHoldTheOthersBack() throws Exception {
        secondThreadClosed();
        closedNow = 5000;
        run(checkpoint(), new Resume(1005, 0L), 12);
        assertEquals(List.of("1012", "1012", "1012", "1022", "1022", "1022", "1032", "1032", "1032", "1062", "1062", "1062"),
                received);
        assertTrue(logBytes.toString().contains("redo thread 2 is closed"), logBytes.toString());
    }

    @Test
    void aThreadThatOnlyStoppedWritingHoldsTheOthersBack() throws Exception {
        secondThreadClosed();
        RedoLogSource source = new RedoLogSource(finder, dictionaries, checkpoint(), TableFilter.ofOwners(List.of("APP")),
                new PrintStream(logBytes, true), 20, null);
        Thread runner = Thread.currentThread();
        Thread stopper = new Thread(() -> {
            try {
                Thread.sleep(1500);
            } catch (InterruptedException e) {
                // 그대로 멈춘다.
            }
            runner.interrupt();
        });
        stopper.start();
        try {
            source.run(new Resume(1005, 0L), new MessageSource.Sink() {
                @Override
                public void send(Message message) {
                    received.add(Long.toString(message.cScn()));
                }

                @Override
                public void restartPoint(Checkpoint.Restart point) {
                }
            });
        } catch (InterruptedException e) {
            // 멈추라고 한 것이다.
        } finally {
            stopper.join();
            Thread.interrupted();
        }
        // 닫혔다는 확인이 없으면 스레드 2 가 지나간 SCN 까지만 나간다.
        assertEquals(List.of("1012", "1012", "1012", "1022", "1022", "1022"), received);
    }

    /** 스레드 2 의 로그가 열려 있는데 SCN 1022 뒤로 아무것도 쓰이지 않는다. */
    private void secondThreadQuiet() throws IOException {
        RedoFileBuilder one = new RedoFileBuilder();
        tx(one, 2, 1010, 1);
        tx(one, 2, 1030, 2);
        tx(one, 2, 1060, 3);
        write(one, 1, 10, 1000);
        RedoFileBuilder two = new RedoFileBuilder();
        tx(two, 4, 1020, 1);
        write(two, 2, 7, 1005);
    }

    @Test
    void anOpenThreadThatWritesNothingIsPassedWithTheScnItsInstanceGave() throws Exception {
        secondThreadQuiet();
        instanceNow = 1040;
        long began = System.nanoTime();
        run(checkpoint(), new Resume(1005, 0L), 9);
        // 인스턴스가 1040 이라고 답했으니 1032 까지 나가고 1062 는 남는다.
        assertEquals(List.of("1012", "1012", "1012", "1022", "1022", "1022", "1032", "1032", "1032"), received);
        assertTrue(System.nanoTime() - began >= 4_500_000_000L, "the answer was used before it had settled");
        assertTrue(logBytes.toString().contains("redo thread 2 is open and writes nothing"), logBytes.toString());
    }
}
