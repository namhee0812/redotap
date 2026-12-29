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
import static org.junit.jupiter.api.Assertions.assertTrue;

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
import io.redotap.txn.TxSwap;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SharedReaderTest {

    private static final long OBJ_T = 500;
    private static final long OBJ_U = 600;
    private static final long BDBA = 0x01000010L;
    private static final int WHOLE = 0x2C;
    private static final Pattern TABLE = Pattern.compile("\"table\":\"(\\w+)\"");

    @TempDir
    Path dir;

    private final Map<Long, List<Path>> files = new ConcurrentHashMap<>();
    private final ByteArrayOutputStream logBytes = new ByteArrayOutputStream();
    private final PrintStream log = new PrintStream(logBytes, true);
    private final List<Thread> threads = new ArrayList<>();
    private volatile long currentSequence = 10;
    private long queueMax = Long.MAX_VALUE;
    private long swapLimit = 1 << 20;
    private SharedReader shared;

    private final LogFinder finder = new LogFinder() {
        @Override
        public long sequenceOf(long scn) {
            return 10;
        }

        @Override
        public long currentSequence() {
            return currentSequence;
        }

        @Override
        public long oldestOpenScn() {
            return 0;
        }

        @Override
        public List<Path> find(long sequence) {
            return files.getOrDefault(sequence, List.of());
        }
    };

    private final DictionarySource dictionaries = new DictionarySource() {
        @Override
        public SysDictionary load(long scn) {
            SysDictionary dict = new SysDictionary(scn);
            dict.put(new SysUser("u", 100, "APP"));
            table(dict, OBJ_T, "T");
            table(dict, OBJ_U, "U");
            return dict;
        }

        @Override
        public DbCharsets charsets() {
            return new DbCharsets("AL32UTF8", "AL16UTF16");
        }
    };

    private static void table(SysDictionary dict, long obj, String name) {
        dict.put(new SysObj("o" + obj, 100, obj, obj + 1, name, SysObj.TYPE_TABLE, 0));
        dict.put(new SysTab("t" + obj, obj, obj + 1, 4, 0, 0, 0));
        for (int i = 1; i <= 2; i++) {
            dict.put(new SysCol("c" + obj + i, obj, i, i, i, "C" + i, 1, 10, SysCol.NO_VALUE, SysCol.NO_VALUE, 1, 873, true, 0));
        }
    }

    private static void lwn(RedoFileBuilder b, long scn, byte[]... vectors) {
        b.startBlock().add(lwnRecord(scn, 1, 1, 1, 1, scn, concat(vectors)));
    }

    private static void insert(RedoFileBuilder b, long scn, int slot, int sqn, long obj) {
        lwn(b, scn, undoWith(2, slot, sqn, obj, kdoDelete(3, BDBA, sqn), suppHead(WHOLE, 0, 1, 1, BDBA, sqn)),
                rowWith(2, kdoInsert(2, BDBA, WHOLE, 2, sqn), ascii("a"), ascii("b")));
    }

    /** 시작, 테이블마다 INSERT 하나, 커밋이 scn 부터 차례로 있는 트랜잭션. */
    private static void tx(RedoFileBuilder b, long scn, int sqn, long... objs) {
        lwn(b, scn, begin(2, 3, sqn));
        for (int i = 0; i < objs.length; i++) {
            insert(b, scn + 1 + i, 3, sqn, objs[i]);
        }
        lwn(b, scn + 9, commit(2, 3, sqn, 0));
    }

    private void write(RedoFileBuilder b, long sequence, long firstScn, long nextScn) throws IOException {
        files.put(sequence, List.of(b.write(dir.resolve("redo" + sequence), sequence, firstScn, nextScn)));
    }

    private static TableFilter filter(String table) {
        return new TableFilter(List.of("APP"), List.of("APP." + table));
    }

    private RedoLogSource own(String group, String table) throws IOException {
        return new RedoLogSource(finder, dictionaries, new Checkpoint(dir.resolve("chk").resolve("test.chk-" + group)),
                filter(table), new PrefixLog(log, group + ": "), 20, new TxSwap(dir.resolve("swap").resolve(group), 1 << 20));
    }

    private void startShared() throws IOException {
        Map<String, TableFilter> filters = new LinkedHashMap<>();
        filters.put("t", filter("T"));
        filters.put("u", filter("U"));
        shared = new SharedReader(finder, dictionaries, new Checkpoint(dir.resolve("chk").resolve("test.chk.shared")),
                List.of("APP"), filters, new PrefixLog(log, "shared: "), 20, new TxSwap(dir.resolve("swap"), swapLimit),
                queueMax);
        start(shared);
    }

    private Thread start(Runnable body) {
        Thread thread = new Thread(body);
        threads.add(thread);
        thread.start();
        return thread;
    }

    @AfterEach
    void stop() throws InterruptedException {
        for (Thread thread : threads) {
            thread.interrupt();
        }
        for (Thread thread : threads) {
            thread.join(5000);
            assertFalse(thread.isAlive(), "thread still runs. log: " + logBytes);
        }
    }

    private static String label(Message message) {
        String json = message.json();
        Matcher table = TABLE.matcher(json);
        String op = json.contains("\"op\":\"begin\"") ? "B" : json.contains("\"op\":\"commit\"") ? "C"
                : "R" + (table.find() ? table.group(1) : "?");
        return message.cScn() + "." + message.cIdx() + op;
    }

    /** source 를 스레드에서 돌려 받은 메시지를 모은다. each 는 메시지를 받을 때마다 부른다. */
    private List<String> receive(MessageSource source, Resume from, Consumer<Message> each) {
        List<String> received = new CopyOnWriteArrayList<>();
        start(() -> {
            try {
                source.run(from, new MessageSource.Sink() {
                    @Override
                    public void send(Message message) {
                        each.accept(message);
                        received.add(label(message));
                    }

                    @Override
                    public void restartPoint(Checkpoint.Restart point) {
                    }
                });
            } catch (InterruptedException e) {
                // 테스트가 끝났다.
            } catch (Exception e) {
                received.add("FAILED " + e);
            }
        });
        return received;
    }

    private void waitFor(BooleanSupplier done) throws InterruptedException {
        long until = System.nanoTime() + 10_000_000_000L;
        while (!done.getAsBoolean()) {
            assertTrue(System.nanoTime() < until, "timed out. log: " + logBytes);
            Thread.sleep(10);
        }
    }

    private boolean logged(String text) {
        return logBytes.toString().contains(text);
    }

    /** 그 테이블만 고른 읽기가 혼자 내는 메시지 want 개. 그룹이 받은 것과 대조할 기준이다. */
    private List<String> alone(String table, int want) throws Exception {
        RedoLogSource source = new RedoLogSource(finder, dictionaries,
                new Checkpoint(dir.resolve("chk").resolve("alone.chk-" + table)), filter(table),
                new PrintStream(new ByteArrayOutputStream()), 20, null);
        List<String> received = receive(source, new Resume(1000, 0L), message -> { });
        waitFor(() -> received.size() >= want);
        return new ArrayList<>(received);
    }

    private void firstLog() throws IOException {
        RedoFileBuilder first = new RedoFileBuilder();
        tx(first, 1010, 1, OBJ_T);
        tx(first, 1020, 2, OBJ_U);
        tx(first, 1030, 3, OBJ_T, OBJ_U);
        write(first, 10, 1000, 2000);
    }

    private void secondLog() throws IOException {
        RedoFileBuilder second = new RedoFileBuilder();
        tx(second, 2010, 4, OBJ_U);
        tx(second, 2020, 5, OBJ_U, OBJ_T);
        tx(second, 2030, 6, OBJ_T);
        write(second, 11, 2000, Scn.NONE);
    }

    @Test
    void eachGroupReceivesWhatAReaderOfItsTablesAloneWouldSend() throws Exception {
        firstLog();
        startShared();
        List<String> t = receive(new GroupSource("t", shared, own("t", "T"), new PrefixLog(log, "t: ")), new Resume(1000, 0L),
                message -> { });
        List<String> u = receive(new GroupSource("u", shared, own("u", "U"), new PrefixLog(log, "u: ")), new Resume(1000, 0L),
                message -> { });
        waitFor(() -> logged("t: caught up at sequence 10") && logged("u: caught up at sequence 10"));
        assertEquals(List.of("1019.0B", "1019.1RT", "1019.2C", "1039.0B", "1039.1RT", "1039.2C"), t);
        assertEquals(List.of("1029.0B", "1029.1RU", "1029.2C", "1039.0B", "1039.1RU", "1039.2C"), u);
        // 이 뒤의 로그는 같이 읽는 쪽이 한 번 읽어 나눠 준다.
        secondLog();
        waitFor(() -> t.size() >= 12 && u.size() >= 12);
        assertEquals(alone("T", 12), t);
        assertEquals(alone("U", 12), u);
        assertEquals(List.of("2029.0B", "2029.1RT", "2029.2C", "2039.0B", "2039.1RT", "2039.2C"), t.subList(6, 12));
        // 따로 읽던 쪽이 첫 로그를 다 읽고 다음 시퀀스로 넘어간 뒤에 경계를 받는 순서도 있다. 그때도 둘째 로그는 읽지 않는다.
        assertFalse(logged("u: reading from sequence 11") || logged("t: reading from sequence 11"), logBytes.toString());
    }

    @Test
    void aGroupThatFallsTooFarBehindReadsOnItsOwnAndComesBack() throws Exception {
        firstLog();
        queueMax = 1;
        startShared();
        // 대기열에서 받은 첫 메시지에서 멈춰 있는다. 그동안 뒤의 트랜잭션이 대기열의 한도를 넘는다.
        List<String> t = receive(new GroupSource("t", shared, own("t", "T"), new PrefixLog(log, "t: ")), new Resume(1000, 0L),
                message -> {
                    if (message.cScn() == 2019 && message.cIdx() == 0) {
                        try {
                            waitFor(() -> logged("waiting to be sent"));
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                    }
                });
        waitFor(() -> logged("t: caught up at sequence 10"));
        RedoFileBuilder second = new RedoFileBuilder();
        tx(second, 2010, 4, OBJ_T);
        tx(second, 2020, 5, OBJ_T);
        tx(second, 2030, 6, OBJ_T);
        write(second, 11, 2000, Scn.NONE);
        waitFor(() -> t.size() >= 15);
        assertEquals(alone("T", 15), t);
        assertTrue(logged("t: the shared reader no longer holds this group"), logBytes.toString());
        assertTrue(logged("t: caught up at sequence 11"), logBytes.toString());
    }

    @Test
    void aGroupDoesNotTakeTheQueueWhileATransactionOlderThanTheSharedReaderIsOpen() throws Exception {
        // 같이 읽는 쪽은 sequence 11 부터 읽어 sequence 10 에서 시작한 트랜잭션을 갖지 못한다.
        RedoFileBuilder first = new RedoFileBuilder();
        lwn(first, 1010, begin(2, 7, 9));
        insert(first, 1011, 7, 9, OBJ_T);
        write(first, 10, 1000, 2000);
        RedoFileBuilder second = new RedoFileBuilder();
        tx(second, 2010, 4, OBJ_T);
        write(second, 11, 2000, 3000);
        currentSequence = 11;
        startShared();
        List<String> t = receive(new GroupSource("t", shared, own("t", "T"), new PrefixLog(log, "t: ")), new Resume(1000, 0L),
                message -> { });
        waitFor(() -> t.size() >= 3 && logged("shared: moving to sequence 12"));
        Thread.sleep(300);
        assertFalse(logged("t: caught up"), logBytes.toString());
        RedoFileBuilder third = new RedoFileBuilder();
        lwn(third, 3010, commit(2, 7, 9, 0));
        tx(third, 3020, 5, OBJ_T);
        write(third, 12, 3000, 4000);
        waitFor(() -> logged("t: caught up at sequence 12"));
        RedoFileBuilder fourth = new RedoFileBuilder();
        tx(fourth, 4010, 6, OBJ_T);
        write(fourth, 13, 4000, Scn.NONE);
        waitFor(() -> t.size() >= 12);
        assertEquals(List.of("2019.0B", "2019.1RT", "2019.2C", "3010.0B", "3010.1RT", "3010.2C", "3029.0B", "3029.1RT",
                "3029.2C", "4019.0B", "4019.1RT", "4019.2C"), t);
    }

    @Test
    void aTransactionGoesToTheGroupsFromItsFileWhenMemoryIsShortAndTheFileIsRemoved() throws Exception {
        firstLog();
        swapLimit = 1;
        startShared();
        List<String> t = receive(new GroupSource("t", shared, own("t", "T"), new PrefixLog(log, "t: ")), new Resume(1000, 0L),
                message -> { });
        List<String> u = receive(new GroupSource("u", shared, own("u", "U"), new PrefixLog(log, "u: ")), new Resume(1000, 0L),
                message -> { });
        waitFor(() -> logged("t: caught up at sequence 10") && logged("u: caught up at sequence 10"));
        secondLog();
        waitFor(() -> t.size() >= 12 && u.size() >= 12);
        assertEquals(alone("T", 12), t);
        assertEquals(alone("U", 12), u);
        waitFor(() -> {
            try (var left = Files.list(dir.resolve("swap"))) {
                return left.noneMatch(path -> path.toString().endsWith(".swap"));
            } catch (IOException e) {
                return false;
            }
        });
    }

    @Test
    void afterAReconnectTheGroupContinuesFromThePositionItGives() throws Exception {
        firstLog();
        secondLog();
        startShared();
        Thread[] runner = {null};
        List<String> first = new CopyOnWriteArrayList<>();
        GroupSource source = new GroupSource("t", shared, own("t", "T"), new PrefixLog(log, "t: "));
        runner[0] = start(() -> {
            try {
                source.run(new Resume(1000, 0L), new MessageSource.Sink() {
                    @Override
                    public void send(Message message) throws IOException {
                        // 받는 쪽이 다섯 개를 받고 끊겼다.
                        if (first.size() == 5) {
                            throw new IOException("connection closed");
                        }
                        first.add(label(message));
                    }

                    @Override
                    public void restartPoint(Checkpoint.Restart point) {
                    }
                });
            } catch (Exception e) {
                // 끊은 것이다.
            }
        });
        runner[0].join(10_000);
        assertEquals(5, first.size(), logBytes.toString());
        // 트랜잭션 가운데서 끊겼다. 그 트랜잭션은 begin 부터 다시 온다.
        List<String> second = receive(source, new Resume(1039, 1L), message -> { });
        waitFor(() -> second.size() >= 9);
        assertEquals(alone("T", 12).subList(3, 12), second);
    }
}
