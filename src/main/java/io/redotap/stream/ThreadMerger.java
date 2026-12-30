package io.redotap.stream;

import io.redotap.common.RedoFormatException;
import io.redotap.parser.Lwn;
import io.redotap.parser.RedoRecord;
import java.io.IOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;

/**
 * redo 스레드마다 따로 읽은 묶음을 레코드 하나하나의 처리 순서로 합친다.
 * 순서는 SCN, 같으면 스레드 번호, 같은 스레드 안에서는 읽은 순서다.
 * 스레드의 확정 SCN 은 마지막으로 받은 묶음의 SCN 이고, 그 스레드에서 그보다 작은 SCN 의 레코드는 더 오지 않는다고 본다.
 * 한 번에 한 스레드만 부른다.
 */
public final class ThreadMerger {

    /** 합친 순서로 레코드를 받는 쪽. time 은 그 레코드가 든 묶음의 시각 원값이다. */
    public interface Out {
        void accept(int thread, long time, RedoRecord record) throws IOException, RedoFormatException;
    }

    private record Item(long time, RedoRecord record) {
    }

    private static final class Input {
        final int thread;
        final ArrayDeque<Item> pending = new ArrayDeque<>();
        long confirmed;
        boolean started;
        boolean ended;

        Input(int thread) {
            this.thread = thread;
        }
    }

    private final List<Input> inputs = new ArrayList<>();
    private long lateRecords;

    /** threads 는 합칠 스레드 번호 전부다. */
    public ThreadMerger(List<Integer> threads) {
        for (int thread : threads.stream().sorted().distinct().toList()) {
            inputs.add(new Input(thread));
        }
        if (inputs.isEmpty()) {
            throw new IllegalArgumentException("no threads");
        }
    }

    private Input input(int thread) {
        for (Input in : inputs) {
            if (in.thread == thread) {
                return in;
            }
        }
        throw new IllegalArgumentException("thread " + thread + " is not merged");
    }

    /** thread 에서 읽은 다음 묶음. 그 스레드의 확정 SCN 이 이 묶음의 SCN 으로 오른다. */
    public void add(int thread, Lwn lwn) {
        Input in = input(thread);
        if (in.ended) {
            throw new IllegalStateException("thread " + thread + " has ended");
        }
        for (RedoRecord record : lwn.records()) {
            if (in.started && Long.compareUnsigned(record.scn(), in.confirmed) < 0) {
                lateRecords++;
            }
            in.pending.add(new Item(lwn.timestamp(), record));
        }
        if (!in.started || Long.compareUnsigned(lwn.scn(), in.confirmed) > 0) {
            in.confirmed = lwn.scn();
        }
        in.started = true;
    }

    /** thread 에서 더 오지 않는다. 다른 스레드가 이 스레드를 기다리지 않게 된다. */
    /**
     * 레코드 없이 확정 SCN 만 올린다. 닫힌 스레드가 이 SCN 아래로는 더 쓰지 않는다는 것을 바깥에서 확인했을 때 쓴다.
     * 낮은 값은 무시한다.
     */
    public void confirm(int thread, long scn) {
        Input in = input(thread);
        if (!in.started || Long.compareUnsigned(scn, in.confirmed) > 0) {
            in.confirmed = scn;
            in.started = true;
        }
    }

    public void end(int thread) {
        input(thread).ended = true;
    }

    /** 지금 순서가 정해진 레코드를 전부 내보낸다. 다른 스레드의 다음 묶음을 봐야 정해지는 것은 남긴다. */
    public void drain(Out out) throws IOException, RedoFormatException {
        while (true) {
            Input first = null;
            for (Input in : inputs) {
                if (!in.pending.isEmpty() && (first == null || Long.compareUnsigned(in.pending.peek().record().scn(),
                        first.pending.peek().record().scn()) < 0)) {
                    first = in;
                }
            }
            if (first == null || !settled(first)) {
                return;
            }
            Item item = first.pending.poll();
            out.accept(first.thread, item.time(), item.record());
        }
    }

    /**
     * candidate 의 맨 앞 레코드보다 먼저 나갈 것이 다른 스레드에서 더 올 수 없는지.
     * 번호가 작은 스레드는 같은 SCN 에서 앞서므로 확정 SCN 이 넘어야 하고, 큰 스레드는 같아도 된다.
     */
    private boolean settled(Input candidate) {
        long scn = candidate.pending.peek().record().scn();
        for (Input other : inputs) {
            if (other == candidate || other.ended || !other.pending.isEmpty()) {
                continue;
            }
            if (!other.started) {
                return false;
            }
            int c = Long.compareUnsigned(other.confirmed, scn);
            if (other.thread < candidate.thread ? c <= 0 : c < 0) {
                return false;
            }
        }
        return true;
    }

    /** 아직 묶음을 더 받아야 하는 스레드 중 확정 SCN 이 가장 낮은 것. 없으면 -1. 파일을 번갈아 읽을 때 다음에 읽을 쪽이다. */
    public int behind() {
        Input lowest = null;
        for (Input in : inputs) {
            if (in.ended) {
                continue;
            }
            if (!in.started) {
                return in.thread;
            }
            if (lowest == null || Long.compareUnsigned(in.confirmed, lowest.confirmed) < 0) {
                lowest = in;
            }
        }
        return lowest == null ? -1 : lowest.thread;
    }

    /** 내보내지 못하고 남아 있는 레코드 수. */
    public long pending() {
        long n = 0;
        for (Input in : inputs) {
            n += in.pending.size();
        }
        return n;
    }

    /** 자기 스레드의 확정 SCN 보다 작은 SCN 으로 온 레코드 수. 0 이어야 한다. */
    public long lateRecords() {
        return lateRecords;
    }
}
