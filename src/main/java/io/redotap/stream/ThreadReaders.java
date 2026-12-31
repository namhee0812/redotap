package io.redotap.stream;

import io.redotap.common.RedoFormatException;
import io.redotap.parser.Lwn;
import io.redotap.reader.RedoFileHeader;
import java.io.IOException;
import java.io.PrintStream;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * redo 스레드마다 읽는 스레드를 하나씩 띄워 그 스레드의 로그를 따라가게 한다.
 * 읽은 것은 스레드마다의 줄에 쌓이고, 줄이 차면 그 스레드의 읽기가 멈춘다.
 */
final class ThreadReaders implements AutoCloseable {

    /** 읽는 쪽이 넘기는 것. 로그를 새로 연 것, 또는 완성된 묶음 하나. */
    sealed interface Event permits Opened, Read, Closed, Quiet {
    }

    /** 읽을 로그가 바뀌었다. 맨 처음 여는 로그에도 온다. */
    record Opened(long sequence, RedoFileHeader header) implements Event {
    }

    record Read(Lwn lwn) implements Event {
    }

    /** 스레드가 닫혀 있고 읽을 것이 더 없다. 다시 열려도 scn 아래로는 쓰지 않는다. */
    record Closed(long scn) implements Event {
    }

    /** 스레드가 열려 있는데 한동안 쓰지 않았다. 그 인스턴스가 scn 아래로는 더 쓰지 않는다. */
    record Quiet(long scn) implements Event {
    }

    // 스레드마다 미리 읽어 둘 묶음 수.
    private static final int QUEUE_EVENTS = 32;
    private static final long WAIT_MILLIS = 20;
    // 다음 로그가 없을 때 스레드가 닫혔는지 DB 에 묻는 간격.
    private static final long CLOSED_CHECK_NANOS = TimeUnit.MILLISECONDS.toNanos(500);
    // 열린 스레드는 평소 1초마다 쓴다. 이만큼 조용하면 인스턴스에 현재 SCN 을 묻기 시작한다.
    private static final long QUIET_AFTER_NANOS = TimeUnit.SECONDS.toNanos(2);
    private static final long ASK_EVERY_NANOS = TimeUnit.MILLISECONDS.toNanos(500);
    // 답을 받고 이만큼 지난 뒤에도 새 묶음이 없어야 그 답을 쓴다. 답보다 작은 SCN 의 redo 가 로그에 내려올 시간이다.
    private static final long SETTLE_NANOS = TimeUnit.SECONDS.toNanos(3);
    private static final long FIRST_NOTICE_NANOS = TimeUnit.SECONDS.toNanos(10);
    private static final long NOTICE_EVERY_NANOS = TimeUnit.SECONDS.toNanos(60);

    private final class Reader implements LogFollower.Handler {
        final int thread;
        final ArrayBlockingQueue<Event> queue = new ArrayBlockingQueue<>(QUEUE_EVENTS);
        Thread runner;
        long opened = -1;
        long checkedAt = System.nanoTime();
        long wroteAt = System.nanoTime();
        long askedAt;
        /** 인스턴스가 답한 SCN 과 그 답을 받은 때. 새 묶음이 오면 버린다. */
        final java.util.ArrayDeque<long[]> answers = new java.util.ArrayDeque<>();
        /** 묻는 스레드가 받아 온 답. {SCN, 받은 때, 물을 때의 round}. */
        final java.util.concurrent.ConcurrentLinkedQueue<long[]> arrived = new java.util.concurrent.ConcurrentLinkedQueue<>();
        final java.util.concurrent.atomic.AtomicBoolean asking = new java.util.concurrent.atomic.AtomicBoolean();
        /** 받아 둔 답을 버릴 때마다 오른다. 그 전에 물은 것의 답은 쓰지 않는다. */
        volatile long round;
        volatile boolean finished;

        final LogFinder finder;

        Reader(int thread, LogFinder finder) {
            this.thread = thread;
            this.finder = finder;
        }

        @Override
        public long open(long sequence, RedoFileHeader header) throws IOException {
            if (sequence != opened) {
                put(new Opened(sequence, header));
                opened = sequence;
            }
            return -1;
        }

        @Override
        public void lwn(long sequence, long block, Lwn lwn) throws IOException {
            wroteAt = System.nanoTime();
            forget();
            put(new Read(lwn));
        }

        @Override
        public boolean stop(long sequence, long block) {
            return stopped;
        }

        @Override
        public void quiet(long sequence, boolean partial) throws IOException, SQLException {
            long now = System.nanoTime();
            if (partial) {
                wroteAt = now;
                forget();
                return;
            }
            if (now - wroteAt < QUIET_AFTER_NANOS) {
                return;
            }
            for (long[] a = arrived.poll(); a != null; a = arrived.poll()) {
                if (a[2] == round) {
                    answers.addLast(a);
                }
            }
            // 방금 로그를 끝까지 읽고도 새 묶음이 없었다. 충분히 묵은 답 가운데 가장 새것을 쓴다.
            long settled = -1;
            while (!answers.isEmpty() && now - answers.peekFirst()[1] >= SETTLE_NANOS) {
                settled = answers.pollFirst()[0];
            }
            if (settled >= 0 && queue.isEmpty()) {
                put(new Quiet(settled));
            }
            // 내려가는 인스턴스에는 답이 수십 초 걸릴 수 있다. 읽기가 그것을 기다리지 않게 따로 묻고, 앞의 것이 끝나야 다시 묻는다.
            if (now - askedAt >= ASK_EVERY_NANOS && asking.compareAndSet(false, true)) {
                askedAt = now;
                long asked = round;
                Thread asker = new Thread(() -> {
                    try {
                        long scn = finder.instanceScn();
                        if (scn >= 0) {
                            arrived.add(new long[] {scn, System.nanoTime(), asked});
                        }
                    } catch (SQLException | RuntimeException e) {
                        // 답을 못 받은 것으로 한다.
                    } finally {
                        asking.set(false);
                    }
                }, "redotap-ask-" + thread);
                asker.setDaemon(true);
                asker.start();
            }
        }

        private void forget() {
            answers.clear();
            round++;
        }

        @Override
        public void missing(long sequence) throws IOException, SQLException {
            forget();
            long now = System.nanoTime();
            // 앞서 넣은 것을 아직 가져가지 않았으면 묻지 않는다. 오래된 값이 쌓이지 않게 한다.
            if (now - checkedAt < CLOSED_CHECK_NANOS || !queue.isEmpty()) {
                return;
            }
            checkedAt = now;
            long scn = finder.closedScn(sequence);
            if (scn >= 0) {
                put(new Closed(scn));
            }
        }

        private void put(Event event) throws IOException {
            try {
                while (!stopped) {
                    if (queue.offer(event, WAIT_MILLIS, TimeUnit.MILLISECONDS)) {
                        return;
                    }
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            throw new IOException("reading of thread " + thread + " was stopped");
        }
    }

    private final Map<Integer, Reader> readers = new TreeMap<>();
    private final PrintStream log;
    private volatile boolean stopped;
    private volatile Throwable failure;

    /** first 의 스레드마다 그 시퀀스부터 읽기 시작한다. */
    ThreadReaders(Map<Integer, LogFinder> finders, Map<Integer, Long> first, PrintStream log, long pollMillis) {
        this.log = log;
        for (Map.Entry<Integer, Long> e : first.entrySet()) {
            int thread = e.getKey();
            long sequence = e.getValue();
            Reader reader = new Reader(thread, finders.get(thread));
            LogFollower follower = new LogFollower(finders.get(thread), new PrefixLog(log, "thread " + thread + ": "), pollMillis);
            reader.runner = new Thread(() -> {
                try {
                    follower.follow(sequence, reader);
                } catch (InterruptedException e2) {
                    // close 가 멈춘 것이다.
                } catch (Throwable e2) {
                    if (!stopped && failure == null) {
                        failure = e2;
                    }
                } finally {
                    reader.finished = true;
                }
            }, "redotap-reader-" + thread);
            reader.runner.setDaemon(true);
            readers.put(thread, reader);
        }
        for (Reader reader : readers.values()) {
            reader.runner.start();
        }
    }

    /**
     * thread 가 읽은 다음 것을 기다려 받는다. 어느 스레드든 읽다가 실패했으면 그 오류로 끝난다.
     * 오래 기다리면 어느 스레드를 기다리는지 로그에 적는다.
     */
    Event take(int thread) throws IOException, RedoFormatException, SQLException, InterruptedException {
        Reader reader = readers.get(thread);
        long began = System.nanoTime();
        long nextNotice = FIRST_NOTICE_NANOS;
        while (true) {
            Event event = reader.queue.poll(WAIT_MILLIS, TimeUnit.MILLISECONDS);
            if (event != null) {
                if (nextNotice != FIRST_NOTICE_NANOS) {
                    log.println("redo thread " + thread + " moved on after "
                            + TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - began) + " seconds");
                }
                return event;
            }
            rethrow();
            if (reader.finished) {
                throw new IOException("reading of thread " + thread + " ended");
            }
            long waited = System.nanoTime() - began;
            if (waited >= nextNotice) {
                log.println("waiting for redo thread " + thread + " for " + TimeUnit.NANOSECONDS.toSeconds(waited)
                        + " seconds, " + queued(thread) + " lwns of other threads are held");
                nextNotice = waited + NOTICE_EVERY_NANOS;
            }
        }
    }

    private int queued(int except) {
        int n = 0;
        for (Reader reader : readers.values()) {
            if (reader.thread != except) {
                n += reader.queue.size();
            }
        }
        return n;
    }

    private void rethrow() throws IOException, RedoFormatException, SQLException {
        Throwable e = failure;
        if (e == null) {
            return;
        }
        if (e instanceof IOException io) {
            throw io;
        }
        if (e instanceof RedoFormatException format) {
            throw format;
        }
        if (e instanceof SQLException sql) {
            throw sql;
        }
        if (e instanceof RuntimeException runtime) {
            throw runtime;
        }
        if (e instanceof Error error) {
            throw error;
        }
        throw new IOException(e);
    }

    /** 읽는 스레드를 모두 멈추고 끝나기를 기다린다. */
    @Override
    public void close() {
        stopped = true;
        List<Thread> runners = new ArrayList<>();
        for (Reader reader : readers.values()) {
            reader.runner.interrupt();
            runners.add(reader.runner);
        }
        boolean interrupted = false;
        for (Thread runner : runners) {
            while (runner.isAlive()) {
                try {
                    runner.join();
                } catch (InterruptedException e) {
                    interrupted = true;
                }
            }
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
    }
}
