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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.redotap.common.RedoFormatException;
import io.redotap.common.Scn;
import io.redotap.dict.DictionaryCodec;
import io.redotap.dict.DictionaryLoader.DbCharsets;
import io.redotap.dict.SysCol;
import io.redotap.dict.SysDictionary;
import io.redotap.dict.SysObj;
import io.redotap.dict.SysTab;
import io.redotap.dict.SysUser;
import io.redotap.output.MessageBuilder.Message;
import io.redotap.testutil.RedoFileBuilder;
import java.io.ByteArrayOutputStream;
import io.redotap.output.TableFilter;
import io.redotap.txn.TxSwap;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class RedoLogSourceTest {

    private static final long OBJ = 500;
    private static final long BDBA = 0x01000010L;
    private static final int WHOLE = 0x2C;

    @TempDir
    Path dir;

    /** NULL 이면 내리지 않는다. */
    private TxSwap swap;

    private final Map<Long, List<Path>> files = new java.util.concurrent.ConcurrentHashMap<>();
    private final List<Long> loadedAt = new ArrayList<>();
    private final List<String> received = new ArrayList<>();
    private final List<Checkpoint.Restart> points = new ArrayList<>();
    private final ByteArrayOutputStream logBytes = new ByteArrayOutputStream();
    private int sequenceLookups;
    /** 이 SCN 부터는 sequence 11 에 있다고 답한다. 기본은 전부 sequence 10. */
    private long secondLogFrom = Long.MAX_VALUE;
    private long oldestOpen;
    private long currentSequence = 10;
    private long lostBefore;
    private long dictionaryLostBefore;

    /** 컬럼 둘짜리 테이블 APP.T. */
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

    private final LogFinder finder = new LogFinder() {
        @Override
        public long sequenceOf(long scn) throws SQLException {
            sequenceLookups++;
            if (scn < lostBefore) {
                throw new SQLException("no online or archived log holds SCN " + scn);
            }
            return scn >= secondLogFrom ? 11 : 10;
        }

        @Override
        public long currentSequence() {
            return currentSequence;
        }

        @Override
        public long oldestOpenScn() {
            return oldestOpen;
        }

        @Override
        public List<Path> find(long sequence) {
            return files.getOrDefault(sequence, List.of());
        }
    };

    private final DictionarySource dictionaries = new DictionarySource() {
        @Override
        public SysDictionary load(long scn) throws SQLException {
            loadedAt.add(scn);
            if (scn < dictionaryLostBefore) {
                throw new SQLException("ORA-01555: snapshot too old");
            }
            return dictionary(scn);
        }

        @Override
        public DbCharsets charsets() {
            return new DbCharsets("AL32UTF8", "AL16UTF16");
        }
    };

    /** 레코드 하나를 블록 하나짜리 묶음으로 더한다. */
    private static void lwn(RedoFileBuilder b, long scn, byte[]... vectors) {
        b.startBlock().add(lwnRecord(scn, 1, 1, 1, 1, scn, concat(vectors)));
    }

    private static void beginTx(RedoFileBuilder b, long scn, int sqn) {
        lwn(b, scn, begin(2, 3, sqn));
    }

    private static void insert(RedoFileBuilder b, long scn, int sqn, int slot) {
        lwn(b, scn, undoWith(2, 3, sqn, OBJ, kdoDelete(3, BDBA, slot), suppHead(WHOLE, 0, 1, 1, BDBA, slot)),
                rowWith(2, kdoInsert(2, BDBA, WHOLE, 2, slot), ascii("a"), ascii("b")));
    }

    private static void commitTx(RedoFileBuilder b, long scn, int sqn) {
        lwn(b, scn, commit(2, 3, sqn, 0));
    }

    /** 시작, INSERT 하나, 커밋이 scn, scn+1, scn+2 에 있는 트랜잭션. */
    private static void tx(RedoFileBuilder b, long scn, int sqn) {
        beginTx(b, scn, sqn);
        insert(b, scn + 1, sqn, sqn);
        commitTx(b, scn + 2, sqn);
    }

    private Path write(RedoFileBuilder b, String name, long sequence, long firstScn, long nextScn) throws IOException {
        Path path = b.write(dir.resolve(name), sequence, firstScn, nextScn);
        files.computeIfAbsent(sequence, s -> new ArrayList<>()).add(path);
        return path;
    }

    private Checkpoint checkpoint() throws IOException {
        return new Checkpoint(dir.resolve("chk").resolve("test.chk"));
    }

    /** want 개의 메시지를 받으면 멈춘다. 그만큼 오지 않으면 시간 제한으로 실패한다. */
    private void run(Checkpoint checkpoint, Resume from, int want) throws Exception {
        RedoLogSource source = new RedoLogSource(finder, dictionaries, checkpoint, TableFilter.ofOwners(List.of("APP")),
                new PrintStream(logBytes, true), 20, swap);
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
                    String op = message.json().contains("\"op\":\"begin\"") ? "B"
                            : message.json().contains("\"op\":\"commit\"") ? "C" : "R";
                    received.add(message.cScn() + "." + message.cIdx() + op);
                    if (received.size() == want) {
                        runner.interrupt();
                    }
                }

                @Override
                public void restartPoint(Checkpoint.Restart point) {
                    points.add(point);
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

    private void twoLogs() throws IOException {
        RedoFileBuilder first = new RedoFileBuilder();
        tx(first, 1010, 1);
        write(first, "redo10", 10, 1000, 2000);
        RedoFileBuilder second = new RedoFileBuilder();
        tx(second, 2010, 2);
        tx(second, 2020, 3);
        write(second, "redo11", 11, 2000, Scn.NONE);
    }

    @Test
    void readsAClosedLogThenFollowsTheNextSequence() throws Exception {
        twoLogs();
        run(checkpoint(), new Resume(1000, 0L), 9);
        assertEquals(List.of("1012.0B", "1012.1R", "1012.2C", "2012.0B", "2012.1R", "2012.2C", "2022.0B", "2022.1R",
                "2022.2C"), received);
        assertTrue(logBytes.toString().contains("reading from sequence 10"));
        assertTrue(logBytes.toString().contains("moving to sequence 11"));
        assertEquals(1, sequenceLookups);
        assertEquals(List.of(1000L), loadedAt);
    }

    @Test
    void transactionsMovedToDiskAreSentTheSameAndLeaveNoFile() throws Exception {
        twoLogs();
        swap = new TxSwap(dir.resolve("swap"), 1);
        run(checkpoint(), new Resume(1000, 0L), 9);
        assertEquals(List.of("1012.0B", "1012.1R", "1012.2C", "2012.0B", "2012.1R", "2012.2C", "2022.0B", "2022.1R",
                "2022.2C"), received);
        assertEquals(3, swap.files());
        assertTrue(logBytes.toString().contains("bytes had been written to"), logBytes.toString());
        try (var left = java.nio.file.Files.list(dir.resolve("swap"))) {
            assertEquals(0, left.count());
        }
    }

    @Test
    void firstStartSavesTheLoadedDictionaryAsTheRestartPoint() throws Exception {
        twoLogs();
        run(checkpoint(), new Resume(1000, 0L), 3);
        Checkpoint.Restart saved = checkpoint().restart();
        assertEquals(10, saved.sequence());
        assertEquals(1000, saved.scn());
        assertEquals(1, DictionaryCodec.decode(saved.dictionary()).tabs().size());
    }

    @Test
    void positionSkipsTransactionsAlreadyReceived() throws Exception {
        twoLogs();
        run(checkpoint(), new Resume(2012, 2L), 3);
        assertEquals(List.of("2022.0B", "2022.1R", "2022.2C"), received);
    }

    @Test
    void positionInTheMiddleOfATransactionResendsItFromBegin() throws Exception {
        twoLogs();
        run(checkpoint(), new Resume(2012, 1L), 6);
        assertEquals(List.of("2012.0B", "2012.1R", "2012.2C", "2022.0B", "2022.1R", "2022.2C"), received);
    }

    @Test
    void offersARestartPointWhenTheOldestOpenTransactionIsInALaterLog() throws Exception {
        twoLogs();
        run(checkpoint(), new Resume(1000, 0L), 9);
        // 1012 에 커밋한 것까지 받았으면 sequence 11 부터 읽어도 된다. 그 뒤로는 같은 로그라 더 알리지 않는다.
        assertEquals(1, points.size());
        assertEquals(11, points.get(0).sequence());
        assertEquals(1012, points.get(0).scn());
        assertEquals(1012, DictionaryCodec.decode(points.get(0).dictionary()).scn());
    }

    @Test
    void transactionSpanningTwoLogsComesOutWholeAndHoldsTheRestartPointBack() throws Exception {
        RedoFileBuilder first = new RedoFileBuilder();
        tx(first, 1010, 1);
        beginTx(first, 1020, 2);
        insert(first, 1021, 2, 2);
        write(first, "redo10", 10, 1000, 2000);
        RedoFileBuilder second = new RedoFileBuilder();
        insert(second, 2010, 2, 3);
        commitTx(second, 2011, 2);
        tx(second, 2020, 3);
        tx(second, 2030, 4);
        write(second, "redo11", 11, 2000, Scn.NONE);

        run(checkpoint(), new Resume(1000, 0L), 13);
        assertEquals(List.of("1012.0B", "1012.1R", "1012.2C", "2011.0B", "2011.1R", "2011.2R", "2011.3C", "2022.0B",
                "2022.1R", "2022.2C", "2032.0B", "2032.1R", "2032.2C"), received);
        // 걸친 트랜잭션이 커밋할 때는 그것이 시작한 sequence 10 이 필요하다. 그 뒤의 트랜잭션에서야 11 로 간다.
        assertEquals(1, points.size());
        assertEquals(11, points.get(0).sequence());
        assertEquals(2011, points.get(0).scn());
    }

    /** sequence 10 에서 시작해 sequence 11 에서 커밋하는 트랜잭션과 그 뒤의 트랜잭션 둘. */
    private void spanningLogs() throws IOException {
        RedoFileBuilder first = new RedoFileBuilder();
        tx(first, 1010, 1);
        beginTx(first, 1020, 2);
        insert(first, 1021, 2, 2);
        write(first, "redo10", 10, 1000, 2000);
        RedoFileBuilder second = new RedoFileBuilder();
        insert(second, 2010, 2, 3);
        commitTx(second, 2011, 2);
        tx(second, 2020, 3);
        tx(second, 2030, 4);
        write(second, "redo11", 11, 2000, Scn.NONE);
        secondLogFrom = 2000;
    }

    @Test
    void firstStartReadsFromTheLogOfTheOldestOpenTransaction() throws Exception {
        spanningLogs();
        oldestOpen = 1020;
        run(checkpoint(), new Resume(2000, 0L), 10);
        assertEquals(List.of("2011.0B", "2011.1R", "2011.2R", "2011.3C", "2022.0B", "2022.1R", "2022.2C", "2032.0B",
                "2032.1R", "2032.2C"), received);
        assertEquals(List.of(1000L), loadedAt);
        assertTrue(logBytes.toString().contains("a transaction is open since SCN 1020, reading from sequence 10"));
    }

    @Test
    void firstStartWithoutAnOlderOpenTransactionReadsFromTheRequestedLog() throws Exception {
        spanningLogs();
        oldestOpen = 2020;
        run(checkpoint(), new Resume(2000, 0L), 6);
        assertEquals(List.of("2022.0B", "2022.1R", "2022.2C", "2032.0B", "2032.1R", "2032.2C"), received);
        assertEquals(List.of(2000L), loadedAt);
        assertTrue(logBytes.toString().contains("reading from sequence 11"));
    }

    @Test
    void firstStartFallsBackWhenTheLogOfTheOpenTransactionIsGone() throws Exception {
        spanningLogs();
        oldestOpen = 1020;
        lostBefore = 2000;
        run(checkpoint(), new Resume(2000, 0L), 6);
        assertEquals(List.of("2022.0B", "2022.1R", "2022.2C", "2032.0B", "2032.1R", "2032.2C"), received);
        assertTrue(logBytes.toString().contains("a transaction is open since SCN 1020 and its log is not available"));
    }

    @Test
    void firstStartFallsBackWhenTheOlderDictionaryCannotBeLoaded() throws Exception {
        spanningLogs();
        oldestOpen = 1020;
        dictionaryLostBefore = 2000;
        run(checkpoint(), new Resume(2000, 0L), 6);
        assertEquals(List.of("2022.0B", "2022.1R", "2022.2C", "2032.0B", "2032.1R", "2032.2C"), received);
        assertEquals(List.of(1000L, 2000L), loadedAt);
        assertTrue(logBytes.toString().contains("dictionary as of sequence 10 is not available, reading from sequence 11"));
    }

    @Test
    void restartUsesTheSavedDictionaryAndSequenceWithoutAskingTheDatabase() throws Exception {
        twoLogs();
        Checkpoint checkpoint = checkpoint();
        checkpoint.restart(new Checkpoint.Restart(11, 1012, DictionaryCodec.encode(dictionary(1012), 1012)));
        run(checkpoint, new Resume(2012, 2L), 3);
        assertEquals(List.of("2022.0B", "2022.1R", "2022.2C"), received);
        assertEquals(0, sequenceLookups);
        assertEquals(List.of(), loadedAt);
        assertTrue(logBytes.toString().contains("reading from sequence 11 with the dictionary saved at SCN 1012"));
    }

    @Test
    void positionBeforeTheRestartPointIsRefused() throws Exception {
        twoLogs();
        Checkpoint checkpoint = checkpoint();
        checkpoint.restart(new Checkpoint.Restart(11, 1012, DictionaryCodec.encode(dictionary(1012), 1012)));
        RedoLogSource source = new RedoLogSource(finder, dictionaries, checkpoint, TableFilter.ofOwners(List.of("APP")),
                new PrintStream(logBytes, true), 20, null);
        RedoFormatException e = assertThrows(RedoFormatException.class,
                () -> source.run(new Resume(1011, 0L), null));
        assertTrue(e.getMessage().contains("before the restart point"));
    }

    @Test
    void positionBeforeTheFirstLogIsRefusedOnFirstStart() throws Exception {
        twoLogs();
        RedoLogSource source = new RedoLogSource(finder, dictionaries, checkpoint(), TableFilter.ofOwners(List.of("APP")),
                new PrintStream(logBytes, true), 20, null);
        RedoFormatException e = assertThrows(RedoFormatException.class, () -> source.run(new Resume(999, 0L), null));
        assertTrue(e.getMessage().contains("is before sequence 10"));
    }

    @Test
    void reusedOnlineLogIsPassedOverForTheArchivedCopy() throws Exception {
        // 온라인 로그 자리는 이미 sequence 12 로 재사용됐고, sequence 10 은 아카이브에만 있다.
        RedoFileBuilder reused = new RedoFileBuilder();
        tx(reused, 3010, 9);
        Path online = reused.write(dir.resolve("online"), 12, 3000, Scn.NONE);
        RedoFileBuilder archived = new RedoFileBuilder();
        tx(archived, 1010, 1);
        Path archive = archived.write(dir.resolve("arch10"), 10, 1000, 2000);
        files.put(10L, List.of(online, dir.resolve("deleted.arc"), archive));
        RedoFileBuilder second = new RedoFileBuilder();
        tx(second, 2010, 2);
        write(second, "redo11", 11, 2000, Scn.NONE);

        run(checkpoint(), new Resume(1000, 0L), 6);
        assertEquals(List.of("1012.0B", "1012.1R", "1012.2C", "2012.0B", "2012.1R", "2012.2C"), received);
    }

    @Test
    void waitsForALogThatIsNotThereYet() throws Exception {
        RedoFileBuilder first = new RedoFileBuilder();
        tx(first, 1010, 1);
        write(first, "redo10", 10, 1000, 2000);
        Thread later = new Thread(() -> {
            try {
                Thread.sleep(700);
                RedoFileBuilder second = new RedoFileBuilder();
                tx(second, 2010, 2);
                Path path = second.write(dir.resolve("redo11"), 11, 2000, Scn.NONE);
                files.put(11L, List.of(path));
            } catch (InterruptedException | IOException e) {
                throw new IllegalStateException(e);
            }
        });
        later.start();
        run(checkpoint(), new Resume(1000, 0L), 6);
        later.join();
        assertEquals("2012.2C", received.get(5));
    }

    @Test
    void closedLogEndingInsideAGroupIsAnError() throws Exception {
        RedoFileBuilder first = new RedoFileBuilder();
        tx(first, 1010, 1);
        // 블록 둘짜리 묶음인데 첫 블록만 있다.
        first.startBlock().add(lwnRecord(1020, 1, 1, 1, 2, 1020, begin(2, 3, 5)));
        write(first, "redo10", 10, 1000, 2000);
        RedoLogSource source = new RedoLogSource(finder, dictionaries, checkpoint(), TableFilter.ofOwners(List.of("APP")),
                new PrintStream(logBytes, true), 20, null);
        RedoFormatException e = assertThrows(RedoFormatException.class, () -> source.run(new Resume(1000, 0L),
                new MessageSource.Sink() {
                    @Override
                    public void send(Message message) {
                    }

                    @Override
                    public void restartPoint(Checkpoint.Restart point) {
                    }
                }));
        assertTrue(e.getMessage().contains("ends in the middle"), e.getMessage());
        assertFalse(Thread.currentThread().isInterrupted());
        assertNotNull(checkpoint().restart());
    }
}
