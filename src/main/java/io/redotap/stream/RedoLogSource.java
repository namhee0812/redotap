package io.redotap.stream;

import io.redotap.common.RedoFormatException;
import io.redotap.common.Scn;
import io.redotap.dict.DictionaryCodec;
import io.redotap.dict.DictionaryLoader;
import io.redotap.dict.SysDictionary;
import io.redotap.output.EventJson;
import io.redotap.output.MessageBuilder;
import io.redotap.output.RowPipeline;
import io.redotap.output.TableFilter;
import io.redotap.output.ValueDecoder;
import io.redotap.parser.Lwn;
import io.redotap.parser.RedoRecord;
import io.redotap.reader.RedoFileHeader;
import io.redotap.txn.Transaction;
import io.redotap.txn.TransactionAssembler;
import io.redotap.txn.TxSwap;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.io.PrintStream;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.LongSupplier;

/**
 * redo 로그를 시퀀스 순서로 이어 읽어 메시지를 만든다. 쓰이고 있는 로그의 끝에 닿으면 새로 쓰이기를 기다리고,
 * 로그가 닫히면 다음 시퀀스로 넘어간다.
 * 부를 때마다 체크포인트의 시작 시퀀스부터 다시 읽는다. 같은 로그를 같은 사전으로 읽으므로 같은 위치가 나온다.
 */
public final class RedoLogSource implements MessageSource {


    private final LogFinder finder;
    private final Checkpoint checkpoint;
    private final DictionarySource dictionaries;
    private final TableFilter filter;
    /** NULL 이면 큰 트랜잭션도 메모리에만 둔다. */
    private final TxSwap swap;
    private final PrintStream log;
    private final long pollMillis;

    /** pollMillis 는 로그 끝에서 새 redo 를 다시 확인하기까지 쉬는 시간이다. */
    public RedoLogSource(LogFinder finder, DictionarySource dictionaries, Checkpoint checkpoint, TableFilter filter,
            PrintStream log, long pollMillis, TxSwap swap) {
        this.swap = swap;
        this.finder = finder;
        this.dictionaries = dictionaries;
        this.checkpoint = checkpoint;
        this.filter = filter;
        this.log = log;
        this.pollMillis = pollMillis;
    }

    /** redo 의 시각 원값을 epoch 나노초로 바꾼다. 원값은 DB 서버의 지역 시각이라 실행 환경의 시간대로 읽는다. */
    public static long timeNanos(long raw) {
        long t = raw;
        int second = (int) (t % 60);
        t /= 60;
        int minute = (int) (t % 60);
        t /= 60;
        int hour = (int) (t % 24);
        t /= 24;
        int day = (int) (t % 31) + 1;
        t /= 31;
        int month = (int) (t % 12) + 1;
        t /= 12;
        int year = (int) t + 1988;
        return LocalDateTime.of(year, month, day, hour, minute, second).atZone(ZoneId.systemDefault()).toEpochSecond()
                * 1_000_000_000L;
    }

    /** 읽는 동안의 상태. 첫 파일을 열 때 만든다. */
    private final class Reading {
        final SysDictionary dict;
        final RowPipeline rows;
        final MessageBuilder builder;
        final TransactionAssembler assembler;
        final List<Transaction> committed = new ArrayList<>();
        /** 스레드 번호 → 읽은 로그의 첫 SCN → 시퀀스. 트랜잭션이 시작한 로그를 찾는 데 쓴다. */
        final Map<Integer, TreeMap<Long, Long>> firstScns = new TreeMap<>();
        /** 스레드 번호 → 마지막으로 알린 다시 시작할 자리의 시퀀스. */
        final Map<Integer, Long> point = new TreeMap<>();
        /** redo 스레드가 여럿인지. 다시 시작할 자리를 적는 모양이 다르다. */
        final boolean threads;
        private long timeRaw = -1;
        private long timeNanos;
        /** 메시지를 보낸 마지막 트랜잭션의 커밋 SCN. 그 뒤로 자리를 알렸으면 {@link Scn#NONE}. */
        long sentScn = Scn.NONE;

        /** saved 가 NULL 이면 사전을 DB 에서 dictScn 시점으로 읽는다. header 는 처음 연 로그 중 아무것이다. */
        Reading(RedoFileHeader header, long dictScn, byte[] saved, boolean threads)
                throws SQLException, RedoFormatException, IOException {
            this.threads = threads;
            dict = saved != null ? DictionaryCodec.decode(saved) : dictionaries.load(dictScn);
            DictionaryLoader.DbCharsets charsets = dictionaries.charsets();
            ValueDecoder decoder = new ValueDecoder(charsets.database(), charsets.national());
            rows = new RowPipeline(dict, decoder.databaseCharset(), filter);
            for (String missing : rows.missingTables()) {
                log.println("table " + missing + " is not in the dictionary");
            }
            builder = new MessageBuilder(new EventJson(header.dbName(), decoder), filter);
            assembler = new TransactionAssembler(header.majorVersion(), tx -> {
                if (!tx.rolledBack()) {
                    committed.add(tx);
                } else if (tx.swapWritten() > 0) {
                    log.println("transaction " + tx.xid() + " was rolled back, " + tx.swapWritten()
                            + " bytes had been written to " + swap.dir());
                }
            }, swap);
            assembler.objectFilter(rows::wants);
        }

        /**
         * next 를 처리하기 직전에 부른다. next 와 열려 있는 트랜잭션 중 가장 먼저 시작한 것이 든 로그가
         * 앞서 알린 것보다 뒤면 지금의 사전과 함께 알린다. 지금의 사전에는 sentScn 까지의 커밋이 전부 들어 있다.
         */
        void offerPoint(Transaction next, Sink sink) {
            if (sentScn == Scn.NONE || next.commitScn() <= sentScn) {
                return;
            }
            long oldest = assembler.oldestOpenBeginScn();
            if (oldest == Scn.NONE || next.beginScn() < oldest) {
                oldest = next.beginScn();
            }
            // 스레드마다 그 SCN 이 든 로그부터 다시 읽으면 된다. 어느 스레드도 뒤로 가지 않고 하나라도 앞으로 갈 때만 알린다.
            Map<Integer, Long> from = new TreeMap<>();
            boolean forward = false;
            for (Map.Entry<Integer, TreeMap<Long, Long>> e : firstScns.entrySet()) {
                var entry = e.getValue().floorEntry(oldest);
                long sequence = entry == null ? e.getValue().firstEntry().getValue() : entry.getValue();
                long before = point.get(e.getKey());
                if (sequence < before) {
                    sentScn = Scn.NONE;
                    return;
                }
                forward |= sequence > before;
                from.put(e.getKey(), sequence);
            }
            if (forward) {
                byte[] encoded = DictionaryCodec.encode(dict, sentScn);
                sink.restartPoint(threads ? Checkpoint.Restart.ofThreads(from, sentScn, encoded)
                        : new Checkpoint.Restart(from.values().iterator().next(), sentScn, encoded));
                point.putAll(from);
            }
            sentScn = Scn.NONE;
        }

        /** thread 가 sequence 의 로그를 열었다. 맨 처음 연 것이 그 스레드의 다시 시작할 자리다. */
        void opened(int thread, long sequence, long firstScn) {
            firstScns.computeIfAbsent(thread, t -> new TreeMap<>()).put(firstScn, sequence);
            point.putIfAbsent(thread, sequence);
        }

        /** 묶음의 시각 원값을 나노초로. 같은 값이 이어지므로 마지막 것을 기억해 둔다. */
        long nanos(long raw) {
            if (raw != timeRaw) {
                timeNanos = timeNanos(raw);
                timeRaw = raw;
            }
            return timeNanos;
        }
    }

    /** 읽기를 끝낼 자리를 답하는 쪽. */
    public interface Stop {
        /**
         * 다음에 읽을 묶음이 sequence 의 block 에서 시작할 때, 읽지 않고 끝낼지.
         * oldestOpenBegin 은 지금 열려 있는 트랜잭션 중 가장 이른 시작 SCN 을 준다 (없으면 {@link Scn#NONE}).
         */
        boolean at(long sequence, long block, LongSupplier oldestOpenBegin);
    }

    @Override
    public void run(Resume from, Sink sink) throws IOException, RedoFormatException, SQLException, InterruptedException {
        runUntil(from, sink, null);
    }

    /**
     * stop 이 끝내라고 할 때까지 읽어 보낸다. 그때 열려 있던 트랜잭션은 버린다.
     *
     * @return 보낸 메시지의 위치를 매긴 빌더. 이어서 보낼 메시지의 순번은 여기서 이어진다
     */
    public MessageBuilder runUntil(Resume from, Sink sink, Stop stop)
            throws IOException, RedoFormatException, SQLException, InterruptedException {
        // 내려 둔 파일은 이어 쓰지 않는다. 읽기를 시작할 때마다 redo 에서 다시 만든다.
        if (swap != null) {
            swap.clear();
        }
        try {
            return read(from, sink, stop);
        } catch (UncheckedIOException e) {
            throw e.getCause();
        } finally {
            if (swap != null) {
                swap.clear();
            }
        }
    }

    private MessageBuilder read(Resume from, Sink sink, Stop stop)
            throws IOException, RedoFormatException, SQLException, InterruptedException {
        List<Integer> threads = finder.threads();
        if (threads.size() > 1) {
            if (stop != null) {
                throw new RedoFormatException("table groups are not read from a database with " + threads.size()
                        + " redo threads");
            }
            return readThreads(threads, from, sink);
        }
        LogFollower follower = new LogFollower(finder, log, pollMillis);
        Checkpoint.Restart saved = checkpoint.restart();
        long first = saved != null ? saved.sequence() : finder.sequenceOf(from.scn());
        // 맨 처음에는 지금 열려 있는 트랜잭션이 시작한 로그부터 읽는다. 그래야 그 트랜잭션이 통째로 잡힌다.
        long requested = first;
        if (saved == null) {
            first = follower.firstSequence(from.scn(), requested);
        }
        if (saved != null && from.scn() < saved.scn()) {
            throw new RedoFormatException("requested SCN " + from.scn() + " is before the restart point at sequence "
                    + first + ", SCN " + saved.scn());
        }
        log.println("reading from sequence " + first + (saved != null && saved.dictionary() != null
                ? " with the dictionary saved at SCN " + saved.scn() : ""));
        Reading[] reading = {null};
        follower.follow(first, new LogFollower.Handler() {
            @Override
            public long open(long sequence, RedoFileHeader header) throws IOException, RedoFormatException, SQLException {
                if (reading[0] == null) {
                    if (from.scn() < header.firstScn()) {
                        throw new RedoFormatException("requested SCN " + from.scn() + " is before sequence "
                                + sequence + " which starts at SCN " + header.firstScn());
                    }
                    try {
                        reading[0] = new Reading(header, header.firstScn(), saved == null ? null : saved.dictionary(), false);
                    } catch (SQLException e) {
                        if (sequence == requested) {
                            throw e;
                        }
                        log.println("dictionary as of sequence " + sequence + " is not available, reading from sequence "
                                + requested + ": transactions that began before it are not captured: " + e.getMessage().trim());
                        return requested;
                    }
                    if (saved == null) {
                        // 이 뒤로는 DB 에서 지난 시점의 사전을 다시 읽지 않아도 된다.
                        checkpoint.restart(new Checkpoint.Restart(sequence, header.firstScn(),
                                DictionaryCodec.encode(reading[0].dict, header.firstScn())));
                    }
                }
                reading[0].opened(1, sequence, header.firstScn());
                return -1;
            }

            @Override
            public void lwn(long sequence, long block, Lwn lwn) throws IOException, RedoFormatException {
                process(reading[0], lwn, from, sink);
            }

            @Override
            public boolean stop(long sequence, long block) {
                return stop != null && stop.at(sequence, block, reading[0].assembler::oldestOpenBeginScn);
            }
        });
        return reading[0].builder;
    }

    /** 사전을 그 시점으로 읽지 못했다. 더 뒤의 로그부터 다시 해 본다. */
    private static final class DictionaryUnavailable extends Exception {
        private static final long serialVersionUID = 1L;

        DictionaryUnavailable(SQLException cause) {
            super(cause);
        }
    }

    /**
     * redo 스레드가 여럿인 DB 를 읽는다. 스레드마다 따로 읽어 레코드를 SCN 순서로 합친 뒤 하나의 흐름으로 처리한다.
     * 끝나지 않는다. 인터럽트되거나 오류가 나면 읽는 스레드를 멈추고 나간다.
     */
    private MessageBuilder readThreads(List<Integer> threads, Resume from, Sink sink)
            throws IOException, RedoFormatException, SQLException, InterruptedException {
        Checkpoint.Restart saved = checkpoint.restart();
        if (saved != null && (saved.threads() == null || !saved.threads().keySet().equals(Set.copyOf(threads)))) {
            throw new RedoFormatException("the restart point is for redo threads "
                    + (saved.threads() == null ? "[1]" : new TreeMap<>(saved.threads()).keySet()) + " and the database has " + threads);
        }
        if (saved != null && from.scn() < saved.scn()) {
            throw new RedoFormatException("requested SCN " + from.scn() + " is before the restart point at SCN " + saved.scn());
        }
        Map<Integer, LogFinder> finders = new TreeMap<>();
        Map<Integer, Long> requested = new TreeMap<>();
        Map<Integer, Long> first = new TreeMap<>();
        for (int thread : threads) {
            LogFinder one = finder.forThread(thread);
            finders.put(thread, one);
            if (saved != null) {
                first.put(thread, saved.threads().get(thread));
            } else {
                long sequence = one.sequenceOf(from.scn());
                requested.put(thread, sequence);
                // 지금 열려 있는 트랜잭션이 시작한 로그부터 읽는다. 스레드마다 그 SCN 이 든 로그가 다르다.
                first.put(thread, new LogFollower(one, new PrefixLog(log, "thread " + thread + ": "), pollMillis)
                        .firstSequence(from.scn(), sequence));
            }
        }
        try {
            return readThreads(finders, first, saved, from, sink);
        } catch (DictionaryUnavailable e) {
            if (saved != null || first.equals(requested)) {
                throw (SQLException) e.getCause();
            }
            log.println("dictionary as of sequences " + first + " is not available, reading from sequences " + requested
                    + ": transactions that began before them are not captured: " + e.getCause().getMessage().trim());
        }
        try {
            return readThreads(finders, requested, null, from, sink);
        } catch (DictionaryUnavailable e) {
            throw (SQLException) e.getCause();
        }
    }

    private MessageBuilder readThreads(Map<Integer, LogFinder> finders, Map<Integer, Long> first, Checkpoint.Restart saved,
            Resume from, Sink sink)
            throws IOException, RedoFormatException, SQLException, InterruptedException, DictionaryUnavailable {
        log.println("reading redo threads from sequences " + first + (saved != null && saved.dictionary() != null
                ? " with the dictionary saved at SCN " + saved.scn() : ""));
        try (ThreadReaders readers = new ThreadReaders(finders, first, log, pollMillis)) {
            // 스레드마다 처음 여는 로그의 헤더를 먼저 받는다. 사전은 그 로그들이 모두 시작한 뒤의 시점으로 읽는다.
            Map<Integer, ThreadReaders.Opened> heads = new TreeMap<>();
            long dictScn = 0;
            for (int thread : first.keySet()) {
                ThreadReaders.Opened head = (ThreadReaders.Opened) readers.take(thread);
                if (from.scn() < head.header().firstScn()) {
                    throw new RedoFormatException("requested SCN " + from.scn() + " is before sequence " + head.sequence()
                            + " of thread " + thread + " which starts at SCN " + head.header().firstScn());
                }
                heads.put(thread, head);
                dictScn = Math.max(dictScn, head.header().firstScn());
            }
            RedoFileHeader any = heads.values().iterator().next().header();
            Reading reading;
            try {
                reading = new Reading(any, dictScn, saved == null ? null : saved.dictionary(), true);
            } catch (SQLException e) {
                throw new DictionaryUnavailable(e);
            }
            Map<Integer, Long> opened = new TreeMap<>();
            for (Map.Entry<Integer, ThreadReaders.Opened> e : heads.entrySet()) {
                reading.opened(e.getKey(), e.getValue().sequence(), e.getValue().header().firstScn());
                opened.put(e.getKey(), e.getValue().sequence());
            }
            if (saved == null) {
                checkpoint.restart(Checkpoint.Restart.ofThreads(opened, dictScn, DictionaryCodec.encode(reading.dict, dictScn)));
            }
            ThreadMerger merger = new ThreadMerger(List.copyOf(first.keySet()));
            ThreadMerger.Out out = (thread, raw, record) -> process(reading, reading.nanos(raw), record, from, sink);
            Set<Integer> closed = new java.util.HashSet<>();
            Set<Integer> quiet = new java.util.HashSet<>();
            long late = 0;
            while (true) {
                int thread = merger.behind();
                ThreadReaders.Event event = readers.take(thread);
                if (event instanceof ThreadReaders.Opened o) {
                    reading.opened(thread, o.sequence(), o.header().firstScn());
                } else if (event instanceof ThreadReaders.Closed c) {
                    if (closed.add(thread)) {
                        log.println("redo thread " + thread + " is closed, the others are read on without it");
                    }
                    merger.confirm(thread, c.scn());
                    merger.drain(out);
                } else if (event instanceof ThreadReaders.Quiet q) {
                    if (quiet.add(thread)) {
                        log.println("redo thread " + thread + " is open and writes nothing, the others are read on without it");
                    }
                    merger.confirm(thread, q.scn());
                    merger.drain(out);
                } else {
                    if (closed.remove(thread)) {
                        log.println("redo thread " + thread + " is open again");
                    }
                    if (quiet.remove(thread)) {
                        log.println("redo thread " + thread + " writes again");
                    }
                    merger.add(thread, ((ThreadReaders.Read) event).lwn());
                    merger.drain(out);
                }
                if (merger.lateRecords() > late) {
                    late = merger.lateRecords();
                    log.println("redo thread " + thread + " wrote records below an SCN it had passed, " + late
                            + " so far: their order against the other threads is not kept");
                }
            }
        }
    }

    /** 트랜잭션에서 내보낼 행 변경의 수를 세는 쪽. */
    interface RowCount {
        long of(Transaction tx) throws RedoFormatException;
    }

    /** 받는 쪽이 이미 받은 트랜잭션인지. 순번까지 봐야 하면 행 수를 먼저 세고, 건너뛸 때는 그 순번을 쓴다. */
    static boolean skips(MessageBuilder builder, RowCount rows, Transaction tx, Resume from) throws RedoFormatException {
        if (!from.needsLastIndex(tx.commitScn())) {
            return from.skips(tx.commitScn(), 0);
        }
        long size = builder.size(tx, rows.of(tx));
        if (size == 0) {
            return true;
        }
        if (from.skips(tx.commitScn(), builder.firstIdx(tx) + size - 1)) {
            builder.skip(tx, size);
            return true;
        }
        return false;
    }

    private void process(Reading reading, Lwn lwn, Resume from, Sink sink)
            throws RedoFormatException, IOException {
        long time = timeNanos(lwn.timestamp());
        for (RedoRecord record : lwn.records()) {
            process(reading, time, record, from, sink);
        }
    }

    /** 레코드 하나를 조립기에 넣고, 그것으로 끝난 트랜잭션을 보낸다. time 은 그 레코드가 든 묶음의 시각이다. */
    private void process(Reading reading, long time, RedoRecord record, Resume from, Sink sink)
            throws RedoFormatException, IOException {
        reading.assembler.add(record);
        for (Transaction tx : reading.committed) {
            reading.offerPoint(tx, sink);
            try {
                if (skips(reading.builder, reading.rows::countOutput, tx, from)) {
                    // 보내지 않아도 사전 변경은 반영해야 한다.
                    reading.rows.process(tx, row -> { });
                    continue;
                }
                if (reading.builder.send(tx, to -> reading.rows.process(tx, to), time, sink::send) > 0) {
                    reading.sentScn = tx.commitScn();
                }
            } finally {
                if (tx.swapWritten() > 0) {
                    log.println("transaction " + tx.xid() + " was committed with " + tx.opCount() + " operations, "
                            + tx.swapWritten() + " bytes had been written to " + swap.dir());
                }
                tx.discard();
            }
        }
        reading.committed.clear();
    }
}
