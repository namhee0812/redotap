package io.redotap.stream;

import io.redotap.common.RedoFormatException;
import io.redotap.common.Scn;
import io.redotap.dict.DictionaryCodec;
import io.redotap.dict.DictionaryLoader;
import io.redotap.dict.SysDictionary;
import io.redotap.dict.TableMap;
import io.redotap.output.EventJson;
import io.redotap.output.RowPipeline;
import io.redotap.output.TableFilter;
import io.redotap.output.ValueDecoder;
import io.redotap.parser.Lwn;
import io.redotap.parser.RedoRecord;
import io.redotap.reader.RedoFileHeader;
import io.redotap.txn.Transaction;
import io.redotap.txn.TransactionAssembler;
import io.redotap.txn.TxDdl;
import io.redotap.txn.TxSwap;
import java.io.IOException;
import java.io.PrintStream;
import java.io.UncheckedIOException;
import java.sql.SQLException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * redo 를 한 번 읽어 커밋된 트랜잭션을 그룹마다의 대기열에 넣는다. 행과 메시지는 그룹의 스레드가 만든다.
 * 그룹은 따로 읽어 따라잡다가 {@link #attach} 로 받은 자리까지 보낸 뒤 대기열에서 이어 받는다.
 * 받는 쪽이 없는 그룹의 몫은 대기열에 넣지 않는다. 열린 트랜잭션은 그룹과 무관하게 모은다.
 */
public final class SharedReader implements Runnable {

    /** 사전 테이블의 연산에 붙이는 표시. 그룹의 표시는 아래 비트부터 쓴다. */
    private static final long SYSTEM_MARK = 1L << 63;
    /** 그룹 수의 상한. 표시가 비트 하나씩이다. */
    public static final int MAX_GROUPS = 60;
    private static final long RETRY_MILLIS = 5_000;
    private static final long REPEAT_LOG_NANOS = 60_000_000_000L;

    /** 로그에서 묶음 하나가 시작하는 자리. */
    public record Position(long sequence, long block) {
        /** 이 자리가 (sequence, block) 보다 앞인지. */
        public boolean before(long sequence, long block) {
            return this.sequence < sequence || (this.sequence == sequence && this.block < block);
        }
    }

    /**
     * 그룹이 대기열에서 받기 시작하는 조건.
     *
     * @param boundary 이 자리의 묶음까지는 대기열에 없다. 그룹이 따로 읽어 보내야 한다
     * @param coverScn 이 SCN 뒤에 시작한 트랜잭션만 대기열에 온전히 온다
     */
    public record Ticket(long epoch, Position boundary, long coverScn) {
    }

    /** 대기열에 든 트랜잭션. 여러 그룹이 같이 읽고, 마지막 그룹이 놓으면 내린 파일을 지운다. */
    static final class Held {
        final Transaction tx;
        final long timeNanos;
        final long memory;
        final long bytes;
        int refs;

        Held(Transaction tx, long timeNanos) {
            this.tx = tx;
            this.timeNanos = timeNanos;
            this.memory = tx.memoryBytes();
            this.bytes = memory + tx.swapWritten();
        }
    }

    /** 대기열의 한 칸. 트랜잭션과 그때의 그룹 테이블 표거나, 다시 시작할 자리다. */
    record Item(long epoch, Held held, TableMap tables, Checkpoint.Restart point) {
    }

    /** 그룹 하나의 대기열. lock 을 잡고 만진다. tables 는 읽는 스레드만 쓴다. */
    private static final class Group {
        final String name;
        final TableFilter filter;
        final long mark;
        final ArrayDeque<Item> queue = new ArrayDeque<>();
        long waitingBytes;
        boolean attached;
        long epoch;
        boolean live;
        TableMap tables;

        Group(String name, TableFilter filter, long mark) {
            this.name = name;
            this.filter = filter;
            this.mark = mark;
        }
    }

    private final LogFinder finder;
    private final DictionarySource dictionaries;
    private final Checkpoint checkpoint;
    private final TableFilter tracking;
    private final TxSwap swap;
    private final PrintStream log;
    private final long pollMillis;
    private final long queueMaxBytes;
    private final Map<String, Group> groups = new HashMap<>();
    private final Object lock = new Object();
    /** 처리하고 있거나 마지막으로 처리한 묶음의 자리. 읽을 준비가 안 됐으면 NULL. lock 을 잡고 만진다. */
    private Position current;
    private long coverScn;
    /** 대기열의 트랜잭션들이 메모리에 들고 있는 크기. */
    private final AtomicLong heldMemory = new AtomicLong();

    /**
     * @param owners 사전을 따라갈 소유자
     * @param filters 그룹 이름 → 그 그룹이 받는 테이블
     * @param checkpoint 이 읽기가 다시 시작할 자리를 적는 곳. 그룹의 것과 다른 파일이다
     * @param queueMaxBytes 그룹 하나의 대기열이 들 수 있는 크기. 넘으면 그 그룹의 대기열을 비우고 넣기를 멈춘다
     */
    public SharedReader(LogFinder finder, DictionarySource dictionaries, Checkpoint checkpoint, List<String> owners,
            Map<String, TableFilter> filters, PrintStream log, long pollMillis, TxSwap swap, long queueMaxBytes) {
        if (filters.size() > MAX_GROUPS) {
            throw new IllegalArgumentException("more than " + MAX_GROUPS + " groups");
        }
        this.finder = finder;
        this.dictionaries = dictionaries;
        this.checkpoint = checkpoint;
        this.tracking = TableFilter.none(owners);
        this.log = log;
        this.pollMillis = pollMillis;
        this.swap = swap;
        this.queueMaxBytes = queueMaxBytes;
        long mark = 1;
        for (Map.Entry<String, TableFilter> entry : new TreeMap<>(filters).entrySet()) {
            groups.put(entry.getKey(), new Group(entry.getKey(), entry.getValue(), mark));
            mark <<= 1;
        }
    }

    /**
     * 이 그룹의 몫을 대기열에 넣기 시작한다. 대기열에 남은 것은 버린다.
     *
     * @return 읽을 준비가 안 됐으면 NULL
     */
    public Ticket attach(String name) {
        Group group = groups.get(name);
        synchronized (lock) {
            if (current == null) {
                return null;
            }
            clear(group);
            group.attached = true;
            // 지금 처리하고 있는 묶음의 나머지는 넣지 않는다. 그 묶음은 그룹이 따로 읽어 보낸다.
            group.live = false;
            group.epoch++;
            return new Ticket(group.epoch, current, coverScn);
        }
    }

    /** ticket 으로 받기 시작한 대기열이 아직 이어지고 있는지. */
    public boolean valid(String name, Ticket ticket) {
        Group group = groups.get(name);
        synchronized (lock) {
            return group.attached && group.epoch == ticket.epoch();
        }
    }

    /** 이 그룹의 몫을 넣기를 멈추고 대기열을 비운다. */
    public void detach(String name) {
        Group group = groups.get(name);
        synchronized (lock) {
            clear(group);
            group.attached = false;
            lock.notifyAll();
        }
    }

    /**
     * 대기열의 다음 칸. 비어 있으면 기다린다. 받은 칸은 다 쓴 뒤 {@link #release} 로 놓는다.
     *
     * @return ticket 의 대기열이 끊겼으면 NULL
     */
    Item take(String name, Ticket ticket) throws InterruptedException {
        Group group = groups.get(name);
        synchronized (lock) {
            while (true) {
                if (!group.attached || group.epoch != ticket.epoch()) {
                    return null;
                }
                Item item = group.queue.poll();
                if (item != null) {
                    return item;
                }
                lock.wait();
            }
        }
    }

    void release(String name, Item item) {
        if (item.held() == null) {
            return;
        }
        Group group = groups.get(name);
        Transaction done;
        synchronized (lock) {
            if (group.attached && group.epoch == item.epoch()) {
                group.waitingBytes -= item.held().bytes;
            }
            done = drop(item.held());
        }
        if (done != null) {
            done.discard();
        }
    }

    /** lock 을 잡고 부른다. 마지막으로 놓았으면 지울 트랜잭션을 돌려준다. */
    private Transaction drop(Held held) {
        if (--held.refs > 0) {
            return null;
        }
        heldMemory.addAndGet(-held.memory);
        return held.tx;
    }

    /** lock 을 잡고 부른다. */
    private void clear(Group group) {
        for (Item item : group.queue) {
            if (item.held() != null) {
                Transaction done = drop(item.held());
                if (done != null) {
                    done.discard();
                }
            }
        }
        group.queue.clear();
        group.waitingBytes = 0;
    }

    /** 읽기를 멈출 때. 모든 그룹의 대기열을 끊는다. 그룹은 따로 읽기로 돌아간다. */
    private void reset() {
        synchronized (lock) {
            current = null;
            for (Group group : groups.values()) {
                clear(group);
                group.attached = false;
                group.live = false;
            }
            lock.notifyAll();
        }
    }

    /** 인터럽트될 때까지 읽는다. 오류로 멈추면 잠시 뒤 다시 시작할 자리부터 다시 읽는다. */
    @Override
    public void run() {
        String lastFailure = null;
        long lastLogged = 0;
        while (true) {
            try {
                read();
            } catch (InterruptedException e) {
                reset();
                return;
            } catch (IOException | RedoFormatException | SQLException | RuntimeException e) {
                String failure = String.valueOf(e instanceof UncheckedIOException ? e.getCause() : e);
                long now = System.nanoTime();
                if (!failure.equals(lastFailure) || now - lastLogged > REPEAT_LOG_NANOS) {
                    log.println("stopped, groups read on their own until it is back: " + failure);
                    lastFailure = failure;
                    lastLogged = now;
                }
            }
            reset();
            try {
                Thread.sleep(RETRY_MILLIS);
            } catch (InterruptedException e) {
                return;
            }
        }
    }

    /** 읽는 동안의 상태. 첫 파일을 열 때 만든다. */
    private final class Reading {
        final SysDictionary dict;
        final RowPipeline system;
        final EventJson json;
        final TransactionAssembler assembler;
        final List<Transaction> committed = new ArrayList<>();
        /** 읽은 로그의 첫 SCN → 시퀀스. 트랜잭션이 시작한 로그를 찾는 데 쓴다. */
        final TreeMap<Long, Long> firstScns = new TreeMap<>();
        /** 객체 번호 → 그 객체를 받는 그룹들의 표시. */
        Map<Long, Long> marks = Map.of();
        long sequence;
        long pointSequence;
        /** 마지막으로 처리한 커밋의 SCN. */
        long lastScn = Scn.NONE;

        /** saved 가 NULL 이면 사전을 DB 에서 로그의 첫 SCN 시점으로 읽는다. */
        Reading(RedoFileHeader header, byte[] saved) throws SQLException, RedoFormatException, IOException {
            dict = saved != null ? DictionaryCodec.decode(saved) : dictionaries.load(header.firstScn());
            DictionaryLoader.DbCharsets charsets = dictionaries.charsets();
            ValueDecoder decoder = new ValueDecoder(charsets.database(), charsets.national());
            system = new RowPipeline(dict, decoder.databaseCharset(), tracking);
            json = new EventJson(header.dbName(), decoder);
            pointSequence = header.sequence();
            assembler = new TransactionAssembler(header.majorVersion(), tx -> {
                if (!tx.rolledBack()) {
                    committed.add(tx);
                } else if (tx.swapWritten() > 0) {
                    log.println("transaction " + tx.xid() + " was rolled back, " + tx.swapWritten()
                            + " bytes had been written to " + swap.dir());
                }
            }, swap);
            assembler.objectMarks(obj -> marks.getOrDefault(obj, 0L));
            assembler.heldElsewhere(heldMemory::get);
            tables();
            for (Group group : groups.values()) {
                Set<String> known = new HashSet<>();
                group.tables.tables().forEach(t -> known.add(t.owner() + "." + t.name()));
                for (String table : group.filter.tables()) {
                    if (!known.contains(table)) {
                        log.println("group " + group.name + ": table " + table + " is not in the dictionary");
                    }
                }
            }
        }

        /** 지금의 사전으로 그룹마다의 테이블 표와 객체 표시를 다시 만든다. */
        void tables() {
            Map<Long, Long> next = new HashMap<>();
            for (Long obj : TableMap.build(dict, (owner, name) -> owner.equals(DictionaryLoader.SYSTEM_OWNER)).objs()) {
                next.put(obj, SYSTEM_MARK);
            }
            for (Group group : groups.values()) {
                group.tables = TableMap.build(dict, group.filter::wants);
                for (Long obj : group.tables.objs()) {
                    next.merge(obj, group.mark, (a, b) -> a | b);
                }
            }
            marks = next;
        }

        /**
         * next 를 처리하기 직전에 부른다. next 와 열려 있는 트랜잭션 중 가장 먼저 시작한 것이 든 로그가
         * 앞서 적은 것보다 뒤면 지금의 사전과 함께 다시 시작할 자리로 적고 그룹에도 알린다.
         * 지금의 사전에는 lastScn 까지의 커밋이 전부 들어 있고 그 뒤의 것은 없다.
         */
        void offerPoint(Transaction next) throws IOException {
            if (sequence <= pointSequence || lastScn == Scn.NONE || next.commitScn() <= lastScn) {
                return;
            }
            long oldest = assembler.oldestOpenBeginScn();
            if (oldest == Scn.NONE || next.beginScn() < oldest) {
                oldest = next.beginScn();
            }
            var entry = firstScns.floorEntry(oldest);
            long from = entry == null ? firstScns.firstEntry().getValue() : entry.getValue();
            if (from <= pointSequence) {
                return;
            }
            Checkpoint.Restart point = new Checkpoint.Restart(from, lastScn, DictionaryCodec.encode(dict, lastScn));
            checkpoint.restart(point);
            pointSequence = from;
            synchronized (lock) {
                for (Group group : groups.values()) {
                    if (group.live && group.attached) {
                        group.queue.add(new Item(group.epoch, null, null, point));
                    }
                }
                lock.notifyAll();
            }
        }

        void handle(Transaction tx, long timeNanos) throws RedoFormatException, IOException {
            offerPoint(tx);
            long targets = tx.marks();
            for (TxDdl ddl : tx.ddls()) {
                String owner = json.text(ddl.owner());
                String name = json.text(ddl.name());
                for (Group group : groups.values()) {
                    if (group.filter.wants(owner, name)) {
                        targets |= group.mark;
                    }
                }
            }
            boolean queued = false;
            try {
                boolean changed = false;
                if ((tx.marks() & SYSTEM_MARK) != 0) {
                    long before = system.rebuilds();
                    system.process(tx, row -> { });
                    changed = system.rebuilds() != before;
                }
                // 그룹에는 이 트랜잭션 앞의 표를 넘긴다. 바뀐 사전은 다음 트랜잭션부터 쓰인다.
                // 넘긴 뒤에는 그룹이 다 쓰고 파일을 지울 수 있어 이 트랜잭션을 더 읽지 않는다.
                queued = (targets & ~SYSTEM_MARK) != 0 && enqueue(tx, timeNanos, targets);
                if (changed) {
                    tables();
                }
            } finally {
                lastScn = tx.commitScn();
                if (!queued) {
                    if (tx.swapWritten() > 0) {
                        log.println("transaction " + tx.xid() + " was committed with " + tx.opCount() + " operations, "
                                + tx.swapWritten() + " bytes had been written to " + swap.dir() + ", no group takes it");
                    }
                    tx.discard();
                }
            }
        }

        /** 받는 그룹들의 대기열에 넣는다. 넣은 그룹이 없으면 false. */
        private boolean enqueue(Transaction tx, long timeNanos, long targets) {
            // 열린 것과 대기열의 것을 합쳐 기준을 넘으면 이 트랜잭션은 파일로 넘긴다.
            if (tx.memoryBytes() > 0
                    && assembler.memoryBytes() + heldMemory.get() + tx.memoryBytes() > assembler.swapLimit()) {
                assembler.swapOut(tx);
            }
            Held held = new Held(tx, timeNanos);
            synchronized (lock) {
                for (Group group : groups.values()) {
                    if (!group.live || !group.attached || (targets & group.mark) == 0) {
                        continue;
                    }
                    if (group.waitingBytes > 0 && group.waitingBytes + held.bytes > queueMaxBytes) {
                        log.println("group " + group.name + ": " + (group.waitingBytes >> 20)
                                + " MB waiting to be sent, the group reads on its own from here");
                        clear(group);
                        group.attached = false;
                        group.live = false;
                        continue;
                    }
                    group.queue.add(new Item(group.epoch, held, group.tables, null));
                    group.waitingBytes += held.bytes;
                    held.refs++;
                }
                if (held.refs > 0) {
                    heldMemory.addAndGet(held.memory);
                }
                lock.notifyAll();
                return held.refs > 0;
            }
        }
    }

    private void read() throws IOException, RedoFormatException, SQLException, InterruptedException {
        // 내려 둔 파일은 이어 쓰지 않는다. 읽기를 시작할 때마다 redo 에서 다시 만든다.
        swap.clear();
        LogFollower follower = new LogFollower(finder, log, pollMillis);
        Checkpoint.Restart saved = checkpoint.restart();
        long requested = saved != null ? saved.sequence() : finder.currentSequence();
        // 맨 처음에는 지금 열려 있는 트랜잭션이 시작한 로그부터 읽는다. 그래야 그 트랜잭션이 통째로 잡힌다.
        long first = saved != null ? requested : follower.firstSequence(Long.MAX_VALUE, requested);
        log.println("reading from sequence " + first + (saved != null && saved.dictionary() != null
                ? " with the dictionary saved at SCN " + saved.scn() : ""));
        Reading[] reading = {null};
        follower.follow(first, new LogFollower.Handler() {
            @Override
            public long open(long sequence, RedoFileHeader header) throws IOException, RedoFormatException, SQLException {
                if (reading[0] == null) {
                    try {
                        reading[0] = new Reading(header, saved == null ? null : saved.dictionary());
                    } catch (SQLException e) {
                        if (sequence == requested) {
                            throw e;
                        }
                        log.println("dictionary as of sequence " + sequence + " is not available, reading from sequence "
                                + requested + ": " + e.getMessage().trim());
                        return requested;
                    }
                    if (saved == null) {
                        // 이 뒤로는 DB 에서 지난 시점의 사전을 다시 읽지 않아도 된다.
                        checkpoint.restart(new Checkpoint.Restart(sequence, header.firstScn(),
                                DictionaryCodec.encode(reading[0].dict, header.firstScn())));
                    }
                    synchronized (lock) {
                        coverScn = header.firstScn();
                        current = new Position(sequence, 0);
                    }
                }
                reading[0].firstScns.put(header.firstScn(), sequence);
                reading[0].sequence = sequence;
                return -1;
            }

            @Override
            public void lwn(long sequence, long block, Lwn lwn) throws IOException, RedoFormatException {
                // 이 묶음부터 받을 그룹을 여기서 정한다. 묶음 가운데서 붙은 그룹은 다음 묶음부터 받는다.
                synchronized (lock) {
                    current = new Position(sequence, block);
                    for (Group group : groups.values()) {
                        group.live = group.attached;
                    }
                }
                long time = RedoLogSource.timeNanos(lwn.timestamp());
                Reading r = reading[0];
                for (RedoRecord record : lwn.records()) {
                    r.assembler.add(record);
                    for (Transaction tx : r.committed) {
                        r.handle(tx, time);
                    }
                    r.committed.clear();
                }
            }

            @Override
            public boolean stop(long sequence, long block) {
                return false;
            }
        });
    }
}
